# Minimal, surgical patches

Each block is an exact before/after you can paste into the named file. The two
companion classes (`SecureXml.java`, `ConnectionGuard.java`) are drop-ins — copy them
into `app/src/main/java/streammessenger/security/hardening/` (or change their package).
Nothing here is applied automatically; apply what you agree with.

---

## Patch 1 — Enforce stanza/stream size + StAX limits (FINDINGS #1)

**File:** `connection/ConnectionHandler.java`

In `resolveInputStream(...)`, wrap both returns:

```java
// before
if (ssl != null && !ssl.isClosed()) return ssl.getInputStream();
...
if (!socket.isClosed()) return socket.getInputStream();

// after
if (ssl != null && !ssl.isClosed())
    return SecureXml.boundedStream(ssl.getInputStream());
...
if (!socket.isClosed())
    return SecureXml.boundedStream(socket.getInputStream());
```

Replace `buildSecureXMLFactory()` body:

```java
private XMLInputFactory buildSecureXMLFactory() {
    return SecureXml.hardenedFactory();
}
```

Add the import: `import streammessenger.security.hardening.SecureXml;`
Then delete the two unused `StanzaSizeLimitingInputStream` copies.

---

## Patch 2 — Short pre-auth timeout + per-IP connection cap (FINDINGS #2)

**File:** `Server.java`

`configureSocket` — tighten the *initial* timeout; raise it only after auth:

```java
// before
socket.setSoTimeout(360_000);

// after
socket.setSoTimeout(20_000);   // handshake/auth window; raise post-auth in the session
```
(Then, where the session transitions to AUTHENTICATED, call
`session.getActiveSocket().setSoTimeout(360_000);` for the established-session keepalive.)

`acceptLoop` — add the guard (field: `private final ConnectionGuard guard =
new ConnectionGuard(50, config.getMaxPoolSize());`):

```java
Socket connection = serverSocket.accept();
configureSocket(connection);

if (!guard.tryAcquire(connection.getInetAddress())) {
    metrics.connectionRejected();
    sendResourceConstraint(connection);
    connection.close();
    continue;
}
// existing saturation check + jobPool.execute(...)
```

Release in `ConnectionHandler.cleanup(...)` (pass the guard in, or expose a callback):
`guard.release(socket.getInetAddress());`

**Strategic note:** per #2, the durable fix is virtual-thread-per-connection
(`Thread.ofVirtual().start(handler)`) instead of the bounded platform-thread pool, so a
slow reader never pins a scarce thread.

---

## Patch 3 — Centralize the auth gate on iq/message (FINDINGS #3)

**File:** `stream/XMPPStreamProcessor.java`

At the top of both the `case "iq"` and `case "message"` branches (mirror the existing
`presence` branch), before any dispatch:

```java
if (!session.isAuthenticated()) {
    logger.warning("Unauthenticated <" + localName + "> sessionId=" + session.getSessionId());
    session.writeStreamError(NOT_AUTHORIZED, "Authentication required");
    consumeElement(reader);
    return;
}
```

**File:** `stanza/LastActivityHandler.java` — null-guard the attributes and uid:

```java
var toAttr = element.getAttributeByName(new QName("to"));
var idAttr = element.getAttributeByName(new QName("id"));
if (toAttr == null || idAttr == null || session.getUid() == null) return; // or send bad-request
String toJid = toAttr.getValue();
String iqId  = idAttr.getValue();
```

---

## Patch 4 — Bind to the configured address (FINDINGS #5)

**File:** `Server.java`

```java
// before
serverSocket = new ServerSocket(PORT);

// after
serverSocket = new ServerSocket(PORT, 128, java.net.InetAddress.getByName(address));
```

---

## Patch 5 — Replace assertion-based control flow (FINDINGS #9)

**File:** `auth/AuthManager.authenticate(...)`

```java
// before
assert uid.isPresent();
Optional<String> contactId = db.getUserContactId(uid.get());

// after
if (uid.isEmpty()) {
    recordFailure(clientIp); metrics.authFailure();
    session.setSessionState(SessionState.STARTTLS_NEGOTIATED);
    throw new AuthenticationException("Invalid credentials",
            AuthenticationException.Reason.INVALID_CREDENTIALS);
}
Optional<String> contactId = db.getUserContactId(uid.get());
```

---

## Patch 6 — Real client IP behind the proxy (FINDINGS #4, #8) — design task

Not a one-liner. Enable nginx `proxy_protocol` on the upstream and parse the PROXY v1/v2
header as the first bytes of the connection (before the XML stream), then:

- `session.setRealRemoteIp(parsedIp)` and use it for `AuthManager` lockout,
  `AccessController`, and all logging/rate-limiting.
- Replace the implicit `isProxyTls = remoteAddr==loopback` trust with an explicit
  `config.trustProxyOn(port)` flag, so "TLS already terminated" is a configured fact,
  not inferred from a source IP.

---

## Patch 7 — Wire the existing RateLimiter (FINDINGS #7)

In `XMPPStreamProcessor`, before dispatching `message`/`iq`/`presence`, consult
`RateLimiter` keyed on `session.getUid()` with per-type budgets; on exceed, drop the
stanza and optionally return `policy-violation`. The MUC path already does this via
`rateOk` in `GroupService.submitMessage` — extend the same idea to 1:1 and IQ.

---

## Cleanup (FINDINGS #6, #10)

- Delete `FirebaseTokenVerifier` + `SASLMechanism.decodeFirebaseAuthToken` **or** route
  auth through them via a real JWT library; do not keep two unused verifiers.
- De-duplicate the two group stacks (`streammessenger.group.*` vs `streammessenger.muc.*`)
  and the two `StanzaSizeLimitingInputStream` copies.
- Guarantee (or escape) `encryptedContent` in `XMPPStreamProcessor.buildOfflineStanza`.
