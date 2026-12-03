# Changelog

All notable changes to this project are documented here

## [Unreleased] - 2026-12-03

### Status: end-to-end encrypted (Sender Keys)
The server now stores only ciphertext for status updates. Design: `StreamMessenger/docs/STATUS_E2EE.md`.

- **New tables** `status_posts` and `status_audience`, in
  `app/src/main/db/resources/db/migrations/V2__encrypted_status.sql`.
  - They are MySQL; the old status SQL was PostgreSQL syntax and failed on this database, so publishing never worked.
  - Flyway is disabled, so **run this file by hand once**.
- **`StatusHandler` rewritten** for `urn:xmpp:status:0`. Actions:
  - `publish`: base64 ciphertext plus audience. The audience is narrowed to the poster's `contact_edges`, and the reply lists who was accepted.
  - `fetch`: only statuses whose audience includes you, not expired, not deleted.
  - `delete`: owner only; the audience is told.
  - `viewed`: counts only if you are in the audience.
  - `views`: owner only.
  - Limits: payload up to 128 KB of base64, audience up to 5000, status id must be a UUID, 24 h expiry, hourly purge of rows that expired over a day ago.
  - The old parser lost track of element depth and could read past the end of the stanza. The new one doesn't.
- **Routing.** `XMPPStreamProcessor` now sends `<iq>` with a `urn:xmpp:status:0` child to the status handler. It was registered as `status-iq` but never reached.
- **`DatabaseManager`.** New MySQL methods:
  - `insertEncryptedStatus`, `fetchStatusesFor`, `statusAudienceJids`, `deleteOwnStatus`
  - `markStatusViewed`, `statusViewers`, `purgeExpiredStatuses`
  - The old PostgreSQL status methods are left in place but unused.

## [Unreleased] - 2026-11-28

### Security
Hardening from the security review (see `security-review/FINDINGS.md`).

- **XML stanza DoS hardening** — `buildSecureXMLFactory()` now applies per-stanza
  structural limits (element depth, attribute size/count, child count, text length)
  via the new `security.hardening.SecureXml`, in addition to the existing XXE
  protections. Prevents single-stanza memory exhaustion. The active StAX impl
  (Woodstox) enforces these per element, so long-lived streams are unaffected.
- **Connection-exhaustion / slowloris mitigation** — new `security.hardening.ConnectionGuard`
  enforces a per-source-IP concurrent-connection cap (50) and a global ceiling; the
  accept loop sheds excess connections before worker threads are exhausted. Slots are
  released on connection cleanup.
- **Centralized authentication gate** — `<iq>` and `<message>` are now rejected before
  dispatch when the session is unauthenticated (previously only `<presence>` was gated,
  leaving pre-auth reachability of some IQ handlers). `LastActivityHandler` additionally
  null-guards its attributes and session identity.
- **Bind to configured address** — the listener now binds the configured address instead
  of implicitly `0.0.0.0`, so a loopback-only deployment behind a reverse proxy is no
  longer exposed on all interfaces. `0.0.0.0` still binds the wildcard as before.
- **Auth control flow** — `AuthManager.authenticate` no longer relies on a Java
  `assert` (disabled in production) to guarantee a verified uid; it now fails closed.
- **Real client IP behind the reverse proxy (PROXY protocol)** — when
  `proxyProtocolEnabled=true`, connections from a trusted proxy must carry a HAProxy
  PROXY protocol header (v1 text or v2 binary), from which the true client IP is taken
  and used for auth-failure lockout and logging (new `ProxyProtocolHeader`,
  `CidrMatcher`, `Session.clientIp()`). Trusted sources are configured via
  `trustedProxyCidrs` (default loopback). A proxied connection with a missing/invalid
  header is rejected (fail closed). Direct (non-proxied) connections are unchanged.

### Configuration (new properties)
- `proxyProtocolEnabled` (default `false`) — require/parse PROXY protocol from trusted proxies.
- `trustedProxyCidrs` (default `127.0.0.1/32,::1/128`) — comma-separated proxy source IPs/CIDRs.

### Changed
- `ConnectionHandler` constructor takes a `ConnectionGuard`, the proxy-protocol flag and
  the trusted-proxy matcher (internal wiring only).

### Tests
- `ProxyProtocolHeaderTest` — v1/v2 parsing, stream-position preservation, LOCAL/UNKNOWN,
  non-proxy rejection, and CIDR matching.

### Known follow-ups (documented, not yet applied)
See `security-review/FINDINGS.md` §6, §7 — these need config/behavioral decisions:
- Wire the existing `RateLimiter` into 1:1 message/IQ/presence flood control.
- Remove dead auth code (`FirebaseTokenVerifier`, `SASLMechanism.decodeFirebaseAuthToken`)
  and de-duplicate the parallel group stacks (`group.*` vs `muc.*`).
- Tighten the pre-auth socket read timeout (currently 360s) once client ping cadence is
  confirmed, to close the slow-read window without dropping idle authenticated clients.

## [1.3.0] - 2026-10-3

### Added
- Added message delivery timestamp support
- Added `delivery_at` column to the offline_messages table

### Database
- Migration: `V3_add_delivered_at.sql`
- Migration is automatically applied during deployment

### Changed 
- Message delivery processing now records he delivery timestamp


### Fixed
- Fixed message delivery status not being persisted correctly.