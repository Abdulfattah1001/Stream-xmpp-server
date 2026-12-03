# StreamMessenger XMPP Server — Security & Architecture Review

**Scope:** `app/src/main/java/streammessenger/**` (176 Java files), focus on the
authentication, connection, stream-processing, delivery and MUC (`muc` branch) paths.
**Posture:** authorized white-box review of the owner's own code + external
("black-box") attack reasoning against the live protocol.
**Date:** 2026-11-28

> This whole `security-review/` folder is self-contained and safe to delete:
> `rm -rf security-review`. The `patches/` folder holds the original drop-in classes
> and exact diffs for reference.

### Applied status (2026-11-28)

The following were applied to the production source and are in `CHANGELOG.md`:

- **#1 stanza DoS** — applied as `security/hardening/SecureXml.java` (per-stanza Woodstox
  limits; the cumulative byte-cap from the draft was intentionally **dropped** because
  XMPP is one long document and a whole-stream cap breaks healthy sessions).
- **#2 slowloris** — applied the per-IP/global `ConnectionGuard`. The 360 s read-timeout
  reduction was **deferred** (needs client ping-cadence validation to avoid dropping idle
  authenticated clients).
- **#3 central auth gate** — applied on `iq`/`message` + `LastActivityHandler` guards.
- **#4 real client IP behind proxy** — applied: PROXY protocol v1/v2 parsing
  (`ProxyProtocolHeader`), trusted-source gating (`CidrMatcher`), `Session.clientIp()`,
  and `AuthManager` lockout/logging now key on the real client IP. Opt-in via
  `proxyProtocolEnabled` + `trustedProxyCidrs`. **Note:** `ConnectionGuard`'s per-IP
  cap still keys on the socket peer, so behind a proxy it is per-proxy, not per-client,
  until the guard is moved to key on `session.clientIp()` (its global cap is unaffected).
  This also resolves most of **#8** (lockout can no longer be globally poisoned to loopback).
- **#5 bind address** — applied.
- **#9 assertion control flow** — applied.

Deferred by design (need config/behavioral decisions, tracked in `CHANGELOG.md`):
**#6** dead-code removal, **#7** rate-limiter wiring, per-client keying of
`ConnectionGuard`, **#10** stack de-duplication.

---

## 0. TL;DR — what actually holds up, and what doesn't

**Done well (verified):**
- 1:1 messages are **not sender-spoofable**: the client only sets `to`; the server
  stamps `from` from the authenticated session (`EncryptedMessageHandler.buildEncryptedStanza`
  uses `sender.getUid()`). 
- **XXE is closed**: `ConnectionHandler.buildSecureXMLFactory()` disables DTD, external
  entities and entity-reference replacement — billion-laughs and file/SSRF-via-entity are out.
- **SQL is parameterized**: every query uses `PreparedStatement` + `Jdbc.placeholders(n)`;
  no user input is concatenated into SQL.
- **MUC authorization is genuinely solid**: one single-threaded `GroupActor` per group
  serializes all mutations, the command's `sender` is always `session.getUid()` (never
  client-supplied — see `Cmd`), and `validate()` enforces membership/role/send-policy before
  every message and system op. This is the strongest part of the codebase.
- Session tokens are 128-bit `SecureRandom`, stored hashed, checked for revocation.

**The real problems (ranked):**

| # | Severity | Issue | File(s) |
|---|----------|-------|---------|
| 1 | High | **Stanza size limit is dead code** → unbounded-stanza memory-exhaustion DoS | `ConnectionHandler`, both `StanzaSizeLimitingInputStream` copies |
| 2 | High | **Thread-per-connection + 360 s idle timeout + no per-IP cap** → trivial slowloris / connection-exhaustion DoS | `Server.acceptLoop`, `configureSocket` |
| 3 | High | **Auth enforcement is per-handler, not centralized** — `iq`/`message` are not gated in the dispatcher; `IQHandler` and `LastActivityHandler` run pre-auth (NPE / info-leak) | `XMPPStreamProcessor`, `IQHandler`, `LastActivityHandler` |
| 4 | Medium | **Reverse-proxy design loses the real client IP** → per-IP lockout & IP blocklist collapse to `127.0.0.1`; `isProxyTls` trusts loopback source for "already encrypted" | `ConnectionHandler.runConnectionLifecycle`, `Session.isSecure`, `AuthManager` |
| 5 | Medium | **Server binds `0.0.0.0` regardless of configured address**; plaintext port is wider than intended | `Server` (`new ServerSocket(PORT)`) |
| 6 | Medium | **Hand-rolled JWT & JSON parsing** in `FirebaseTokenVerifier` (string `indexOf`), and the whole class + `SASLMechanism.decodeFirebaseAuthToken` is **dead code** (live path is session tokens) — latent footgun | `FirebaseTokenVerifier`, `SASLMechanism` |
| 7 | Medium | **`RateLimiter` is built but never called** — no message/presence/IQ flood control | `security/RateLimiter`, all handlers |
| 8 | Low | **Auth lockout keyed on spoofable/shared IP** enables victim lockout DoS and is bypassable via IP rotation | `AuthManager.failureTracker` |
| 9 | Low | **`assert uid.isPresent()`** for control flow — assertions are off in prod | `AuthManager.authenticate` |
| 10 | Low | **Raw ciphertext re-emitted unescaped** from offline store; **two** copies of the group stack (`group.*` vs `muc.*`) and of the size-limiter = maintenance/attack-surface debt | `XMPPStreamProcessor.buildOfflineStanza`, project layout |

---

## 1. HIGH — Unbounded stanza → memory-exhaustion DoS (size limiter is dead code)

**What I found.** `StanzaSizeLimitingInputStream` exists **twice**
(`stanza/` and `util/`), each capping reads at 64 KB. Neither is ever instantiated.
`ConnectionHandler.resolveInputStream()` hands the **raw** socket/SSL stream straight
to the StAX reader:

```java
SSLSocket ssl = session.getSSLSocket();
if (ssl != null && !ssl.isClosed()) return ssl.getInputStream();  // no size guard
...
return socket.getInputStream();                                   // no size guard
```

The dependency is `stax:stax-api:1.0.1` — the **API only**, so parsing falls to the
JDK's default StAX impl. There are no configured StAX limits
(`maxElementDepth`, `maxAttributeSize`, `maxChildElements`, entity expansion caps).

**External attack.** After TLS + SASL (or even during `<auth>`, since
`AuthHandler.extractPayload` concatenates characters with no cap), a client sends a
single stanza with a multi-hundred-MB text body or a deeply nested element tree. StAX
buffers it; the 64 KB intent is never enforced. A handful of connections OOM the JVM.
`AuthHandler.extractPayload` makes this reachable **before** authentication.

**Fix.** Wire a bounded stream **and** harden the factory. See
`patches/SecureXml.java` and the `ConnectionHandler` diff in `patches/PATCHES.md`.

---

## 2. HIGH — Slowloris / connection-exhaustion (blocking thread-per-connection)

**What I found.** Each accepted socket runs a full blocking lifecycle on a pooled
thread (`buildJobPool`: bounded `maxPoolSize`, queue 500, `CallerRunsPolicy`), with
`socket.setSoTimeout(360_000)` — a **6-minute** idle read timeout — and **no per-IP
connection cap**.

**External attack (slowloris).** Open `maxPoolSize` connections, complete TLS, then
send one byte every few minutes. Every worker thread blocks in `reader.nextEvent()`
for up to 6 minutes per read. The pool and the 500-slot queue fill; `CallerRunsPolicy`
then runs new handlers **on the acceptor thread itself**, stalling `accept()`. The
server stops taking new clients with a few hundred near-idle sockets from one host.

**Why it matters for a "WhatsApp rival":** thread-per-connection with blocking I/O
fundamentally caps concurrency at the thread count. This is an architectural ceiling,
not just a tuning issue — real scale needs NIO/Netty or virtual-thread-per-connection
with aggressive early-stage timeouts.

**Fix (incremental, no rewrite):**
- Short handshake/auth timeout (e.g. 15–30 s) until `AUTHENTICATED`, then raise it.
- Per-IP concurrent-connection semaphore (`patches/ConnectionGuard.java`).
- Prefer `Thread.ofVirtual()` per connection over the fixed pool so one slow reader
  can't consume a scarce platform thread (JDK 21 virtual threads are already used
  elsewhere in this code, e.g. `AuthManager`).

---

## 3. HIGH — Authentication enforced per-handler instead of centrally

**What I found.** In `XMPPStreamProcessor`, only the **`presence`** branch calls
`session.isAuthenticated()` before dispatch. The **`iq`** and **`message`** branches
dispatch straight to handlers and rely on each handler to re-check. Most do, but:

- `IQHandler.handle()` has **no** top-level auth gate and routes to bind, roster,
  pubsub, privacy, blocking, HTTP-upload-slot, notes and call sub-handlers.
- `LastActivityHandler.handle()` has **no** gate and immediately does
  `element.getAttributeByName(new QName("to")).getValue()` (NPE if `to` absent) and
  `presence.canSeeLastSeen(targetUid, session.getUid())` with a possibly-null
  `getUid()` — a pre-auth NPE / presence-oracle path.

Audit of `stanza/*Handler` self-checks:

```
NO CHECK : AuthHandler (expected), IQHandler, LastActivityHandler
AUTH-CHECK: everything else
```

**External attack.** Send `<iq type='get'>` with a `jabber:iq:last` child before
authenticating. Depending on wiring you get an NPE (thread/log noise, error paths) or
a last-seen oracle. Even where sub-handlers catch it, correctness of a security
boundary should not depend on every leaf remembering to check.

**Fix.** Gate `iq` and `message` in the dispatcher exactly like `presence`
(allow only `auth`, stream-management and stream-open pre-auth). Diff in
`patches/PATCHES.md`. Add a null-guard in `LastActivityHandler`.

---

## 4. MEDIUM — Reverse-proxy design erases the real client IP

**What I found.**
```java
boolean isProxyTls = "127.0.0.1".equals(remoteAddr) || "0:0:0:0:0:0:0:1".equals(remoteAddr);
if (isProxyTls) { session.setSessionState(STARTTLS_NEGOTIATED); session.setProxyTls(true); ... }
```
and `Session.isSecure()` returns `true` whenever `isProxyTls`. No PROXY-protocol
header and no `X-Forwarded-For` equivalent is parsed, so when nginx terminates TLS
**every** client appears as `127.0.0.1`.

**Consequences (all verified against the code):**
- `AuthManager` per-IP failure lockout now keys on `127.0.0.1` for all proxied users
  → either one attacker locks out everyone, or lockout is meaningless. (#8)
- `AccessController` IP/CIDR blocklist is useless behind the proxy.
- Auth logs attribute every login to `127.0.0.1`.
- `isSecure()`/TLS-required checks are satisfied by **source == loopback**, so any
  local process (or an SSRF that can open a loopback TCP connection) authenticates
  in plaintext and is treated as "secure". Not remotely spoofable over TCP, but it is
  a trust-the-network decision that should be explicit, not implicit on source IP.

**Fix.** Terminate PROXY protocol v1/v2 (nginx `proxy_protocol`) or read a trusted
`X-Forwarded-For`, and set `session.setRealRemoteIp(...)` + an explicit
`session.setTlsTerminatedByProxy(true)` flag. Rate-limit / block / log on the real IP.
Gate the loopback-trust behavior behind a config flag, not a hardcoded IP compare.

---

## 5. MEDIUM — Listener binds all interfaces regardless of config

`Server` holds an `address` field (default `0.0.0.0`) but binds with
`serverSocket = new ServerSocket(PORT);` — which **ignores** the address and listens
on **all** interfaces. An operator who sets `address=127.0.0.1` (expecting the
plaintext/STARTTLS port to be private behind nginx) still exposes it publicly.
**Fix:** `new ServerSocket(PORT, backlog, InetAddress.getByName(address))`.

---

## 6. MEDIUM — Hand-rolled JWT/JSON verification, and it's dead code

`FirebaseTokenVerifier` parses JWT header/payload with naive string `indexOf`
(`extractJsonString`/`extractJsonLong`) rather than a JSON library. It does get the
important things right (rejects non-`RS256`, checks `iss`/`aud`/`exp`/`iat`, verifies
the RSA signature) — but string-scan JSON parsing is fragile (duplicate-key / nested /
whitespace edge cases) and is exactly the class of code where auth bypasses hide.

Critically, **the live XMPP auth path does not use it**: `AuthHandler` calls
`AuthManager.authenticateUserToken()` → opaque session tokens. The Firebase verifier
and `SASLMechanism.decodeFirebaseAuthToken()` (which, separately, calls the Firebase
**Admin** SDK `verifyIdTokenAsync`) are unreferenced by the stream path. Two parallel,
unused token-verification mechanisms are latent risk: someone wires the string-parser
path in later and inherits its edge cases.

**Fix.** Pick one. If Firebase is needed, use the Admin SDK (already a dependency) or a
real JWT library (e.g. `nimbus-jose-jwt`) and delete the hand-rolled verifier. If not,
delete both and keep session tokens.

---

## 7. MEDIUM — Flood control built but never invoked

`security/RateLimiter` is a singleton with no call sites in any handler. There is no
per-user/per-session cap on message, presence, IQ or SKDM rate (the MUC path has a
`rateOk` predicate on `submitMessage`, but 1:1 and IQ have none). An authenticated
client can flood the delivery pipeline and the DB offline-store.
**Fix.** Apply a token-bucket (the existing `RateLimiter`) in `XMPPStreamProcessor`
keyed on `session.getUid()` before dispatch, with per-stanza-type budgets.

---

## 8–10 — Lower severity

- **#8 Lockout DoS / bypass:** `failureTracker` keyed on IP (see #4). An attacker can
  lock a shared NAT egress IP (collateral DoS) and, conversely, rotate IPs to defeat
  the 5-try limit. Prefer per-account throttling + global anomaly limits over pure
  per-IP.
- **#9 `assert uid.isPresent()`** in `AuthManager.authenticate` — assertions are
  disabled in production JVMs; if the Optional were ever empty this is a raw
  `NoSuchElementException`, not a clean auth failure. Use an explicit `if (uid.isEmpty())`.
- **#10 Debt:** offline messages re-emit `msg.encryptedContent()` **unescaped** into XML
  (`buildOfflineStanza`) — safe only if ciphertext is guaranteed base64 at ingest; make
  that guarantee explicit or escape it. Two full group stacks (`streammessenger.group.*`
  and `streammessenger.muc.*`) and two size-limiter copies should be de-duplicated; dead
  code is attack surface.

---

## How the "external attack" went

Without a running instance I validated exploitability by tracing the untrusted-input
path from socket → StAX → dispatcher → handler → DB/delivery:

1. **Sender spoofing** (classic XMPP): tried to find any path where a client-supplied
   `from` is trusted for routing/storage. **None** — server always restamps. ✅ server wins.
2. **XXE / billion laughs** via the `<auth>`/stream XML: blocked by the secure factory. ✅
3. **SQLi** via JIDs / tokens / group ids: all parameterized. ✅
4. **MUC privilege escalation** (post as non-member, self-promote to admin, SKDM a
   non-member): blocked by `GroupActor.validate()` + session-derived `sender`. ✅
5. **Pre-auth reachability**: `iq`/`message` dispatch is not gated → `IQHandler` /
   `LastActivityHandler` reachable before SASL. ⚠️ finding #3.
6. **Resource exhaustion**: unbounded stanza (#1) and slowloris (#2) are the most
   practical real-world takedowns and need no credentials.

Net: the **confidentiality/integrity** boundaries (spoofing, injection, group authz)
are well built; the **availability** boundary and **defense-in-depth consistency**
(centralized auth gate, real client IP, wiring the guards that already exist) are where
this server is exposed.
