# Changelog

All notable changes to this project are documented here

## [Unreleased]

- **Fixed: messages lost to a phone that was offline for more than 5 minutes.** What had been written to its dead connection stayed marked as sent when that connection's saved state expired, and only a restart of the server sent it again. It goes back in the queue now, also when the phone signs in anew before its old connection is found dead. (branch `offline-delivery`; revert point: tag `pre-offline-delivery-2026-12-26`)
- **A message that waited for its device says when it was sent** (`<delay stamp>`, in milliseconds). It showed the time it arrived, on phones and in the web Messenger, and disappearing messages lasted longer than on the sender's phone. Also one that was written to a connection that was already dead and is sent again when the phone resumes its session. Messages that are delivered at once are unchanged.
- **A reaction wakes the phone of the person it's for**, so the app can show a notification while it's closed. The push says nothing about it: no name, no emoji.
- **Fixed: the server didn't start from the single jar** (`app-all.jar`): "Cannot invoke AwsSecretsManagerSupport…". The jar kept only one of the two lists of Flyway's plugins. They're merged now, gRPC's too. `installDist` never had the problem.
- **Fixed: a group's permissions couldn't be changed** on a database made by this server. "Add other members" was stored in a column that didn't take the words the app sends, so the whole change failed. The column is changed at start.
- **Fixed: someone removed from a group while offline never heard of it.** Their phone kept showing the group as if nothing had happened, and every message they wrote failed.
- **Fixed: old group messages were never deleted.** The hourly job asked for a column that doesn't exist. Now a message goes once everybody has it (after a day at the earliest), or after 30 days.
- **Invite links can expire, be for a number of people, or need an admin's yes.** `<link ttl uses approval>`; `<join>` answers `<pending/>` when an admin has to agree, admins get `<join-request>`, `<join-requests>` lists who waits and `<join-refuse>` says no. Letting someone in is an ordinary `<add>`. A link that is reset keeps its settings.
- **A group can be deleted for everyone**: `<delete>`, admins only. Members get a signed `group_deleted` event, also those who are away.
- `skdm-batch` leaves out people who aren't in the group instead of refusing everyone's key.
- Read receipts are worked out only for groups that somebody connected is in. Groups can't be made with more than 1024 people. Messages, link tokens and member lists of groups are no longer written to the log.
- **The database is brought up to date when the server starts.** `DatabaseMigrator` was never called, and the SQL it should run was partly invalid and in the wrong folder. `V1__base.sql` has every table this server needs; tried on an empty database and on one that has them all, where nothing changes. Turn off with `db.migrate=false`.
- **The old HTTP APIs (5224 bots, 3008 sign-in) answer only on the machine itself**, not on every address. If something on another machine used them, set `httpAddress`.
- **CI runs** (the folder was called `workflow`, and it was written for PostgreSQL and Maven): the tests, the migrations on a real MySQL, and the build. The deploy steps were for another project and are gone.
- **Docs rewritten from the code.** They described another project: PostgreSQL, Maven, `npm test`, a sign-up address and files that don't exist. New: `docs/PROTOCOL.md`. `CONTRIBUTION.md` is now `CONTRIBUTING.md` and `CODE-OF-CONDUCT.md` is `CODE_OF_CONDUCT.md`, the names GitHub looks for.

## [Production] - 2026-12-24

Released to production: everything below, down to the next `##` heading.

### call upgrades (branch `call-upgrades`; revert point: tag `pre-call-upgrades-2026-12-24`)

- **Voice calls are logged and announced as voice calls.** The kind comes from the room's name (`a-…` is voice); every call used to say video. An app that hangs up with `had-video='true'` turns the log entry into a video call, for a voice call that got a camera on the way.
- **Calls can be end-to-end encrypted.** The invite and the call push carry the call's media key, encrypted by the caller for each of the callee's devices; the server passes it on and can't read it. `<accept e2ee='true'>` tells the caller the key was read (reason "e2ee"). Apps that send no key work as before.
- **Database cleanup works.** Most of it was written for another database (PostgreSQL's `INTERVAL '24 hours'`, and tables this one never had), so it failed every hour. It now deletes statuses a day after they expire or are deleted, saved connections and old logged-out sessions, and also **messages nobody collected before their expiry** (`message_queue`, never cleared until now, and `offline_messages`). In batches of 5000, so the first run on a big backlog doesn't lock the tables. `CleanupTaskTest` runs it against a scratch MySQL (see the test).

### calls (branch `calls-and-usernames`; revert point: tag `pre-calls-and-usernames-2026-12-23`)

- **A phone that can't ring says so.** `<reject reason='unavailable'>` (its notifications are off) tells the caller "unavailable" at once instead of 45 seconds of "Calling…", and is logged as a missed call. Ignored while another of that person's devices is connected: it may be ringing.

### group chat (branch `muc-patches`; revert point: tag `pre-muc-patches-2026-12-04`)

- **A phone woken by a push no longer shows as online.** It connects with `<inactive xmlns='urn:xmpp:csi:0'/>` before `<enable/>`/`<resume/>` (app 1.0.5): `onUserOnline` skips sessions that aren't active, so contacts aren't told, and only sessions that were announced (`Session.announced`) move last seen, in the heartbeat and when they close. `<active/>` announces it as before. `<inactive/>` before login no longer calls `onSessionGone(null)` (a null key in the offline map threw). Older apps never send `<inactive/>`: nothing changes for them.
- **`screen_policy` is a silent type** (no push): someone's screenshot choice for a chat, applied by the other phone.
- **Group messages wake phones that look online but aren't.** A member with a socket that still looked open (phone asleep, network lost) got no push for group messages, so no notification until they opened the app. Now, as for 1:1, a member whose main phone hasn't acknowledged the message after 15 s gets the wake push.
- **Push login from one service account file; the private key is no longer written to the log.** "FCM push failed … invalid_grant: Invalid JWT Signature" came from `client_email` (properties file) and `PRIVATE_KEY` (environment) not belonging to the same live key. The server now prefers the whole service account JSON, `FIREBASE_CREDENTIALS` (file path) or `FIREBASE_SERVICE_ACCOUNT_B64`, and checks the login at start, saying what to do if Google refuses it. `PRIVATE_KEY` still works as a fallback. It used to be printed to the log at every start.
- **`status_key_request` is a silent type** (no push), like `status_key`.
- **`live_location` is a silent type**: live location updates (every 15 s or so while someone shares) never wake a phone with a push; it gets them when it connects.
- **Privacy: profile sync hides a photo or About from whoever isn't allowed to see it, and groups respect "who can add me".** Creating a group with, or adding, someone who only lets their contacts add them (and doesn't have the creator in theirs) is refused with `not-allowed`. Same rules as the web API (`roster/PrivacyRules`). Last seen was already applied, but the app never sent the setting; it does now, through the web API.
- **Fix: group pushes were never sent.** The group service was given a notifier that only wrote to the log. It wakes offline members now, also when they're added to a group.
- Edits of shared notes (`note_sync`) don't push.
- **Fix: contacts stayed "offline", and their photo, about and statuses weren't announced, after the server restarted** (a resumed connection has no contact list), or when contacts were added while connected. The list is read again whenever the app comes alive, and every minute.
- **Fix: statuses reached nobody** ("audience=0 requested=1") when the poster's contacts weren't saved here. The people their phone sends a status to are saved as their contacts now. People who blocked the poster are left out.
- **Fix: "last seen: my contacts"** went by who has me as a contact, not by my contacts, and failed for someone not connected.
- **Fix: removing a reaction** reached the other person only on a server whose domain is `localhost`.
- **Fix: nobody could stay connected on a server without the group tables.** `group_info`, `group_member` and `group_log` were only made by hand. They're created at startup now.
- **Retry requests** (`to_dev`) reach only the device that sent the message, and name the one asking.
- **Typing notices** reach every device of the recipient, once each, and never the sender's own. Receipts for one's own messages are dropped.
- **Notes to self** go to the sender's other devices only, with no push.
- **`device_sync` messages** go only to the sender's own other devices, never to anybody else.
- **Fix: profile changes reached contacts late or never.** The change log was polled every 5000 s (now 5 s), each update leaked a database connection, and the user's own other sessions weren't told. `profile-get` always answers, `profile-sync since=N` lists what changed, and publishing gets a reply.
- **Status and block notices reach every session** of a user; pushed block IQs have an id (the app crashed without one).
- **Push content from a linked device names the device** (`slot~ciphertext`), so the receiving phone decrypts it with the right session.
- **A phone that's been logged out is disconnected within 5 seconds** (`RevokedLoginSweeper`), so an account is only in use on one main phone. It can't come back through stream resume either: resume skipped sign-in and only needed the stream id, so it now re-checks the login.
- **Fix: a database error during login signed the user out of the app** (it looked like a wrong password). The connection is now just closed and the app retries.
- **Linked devices:** each has its own message queue (`message_queue.to_device`, added at startup), group position and sender keys; receipts, reactions and deletes reach all of them; calls ring everywhere and stop when answered. Pushes go to the main phone only.
- **Fix: reactions were never delivered.** The live database's `message_queue.kind` column (created outside `init.sql`) is an ENUM/short column that doesn't allow `reaction`, so every reaction failed with "Data truncated for column 'kind'" and the client resent it forever. `MessageQueueRepository` widens the column to `VARCHAR(32)` at startup when it's an ENUM or shorter than 16 (values and default kept).
- **Group creation is signed end to end:** the `created` event now carries the client's `nonce` (it had none, so its signature could never be checked).
- **Fix: invite links never worked.** The pool's connections don't autocommit, and `createLink` / `revokeLinks` never committed, so every new token was rolled back: the app showed a link the server didn't know ("This invite link doesn't work any more"). Link writes and lookups now commit.
- **Group requests no longer fail on an idle group:** group actors are dropped after 10 idle minutes and a new one loads its state on its own thread, so `stateOf` returned null for a moment. `link-preview` then answered item-not-found ("This invite link doesn't work any more" for nearly every shared link), and `snapshot`, `link` and `skdm-request` answered forbidden (a newly added member's roster fetch could fail). The IQ handlers now wait up to 5 s for the state (`GroupService.loadedStateOf`); the actor's state is volatile.
- **Server timestamps on group stanzas.** Group messages and group events now carry `ts` (server time, ms), so clients no longer date them by the phone's clock (late or offline delivery showed the wrong time).
- **A new sender key in the same epoch was swallowed.** SKDM queue rows were keyed `skdm:g:epoch:from>to`, and the queue keeps the old payload on a duplicate id, so a re-key without an epoch change (periodic rotation, reinstall, re-key after a failed send) never reached a recipient who was still offline. The id now ends with a 12-hex SHA-256 digest of the payload; the same key re-sent still dedupes. Ids are now about 60 characters: check that `message_queue.message_id` is at least VARCHAR(80).
- **Adding a member checks the user exists.** Any id was accepted and became a "member" (counted, sent SKDMs, blocking nothing but polluting the roster); it's now `item-not-found`. add / remove / role without a user are `bad-request`.
- **Invite links for groups (muc).** Links were made and joined through the old group system (`groups` / `group_members` / `group_invite_links`), which current groups aren't in: making a link failed (the admin isn't an admin there) and joining by link never made you a member. New IQs to `groups.<domain>`: `<link group reset?/>` (admins; returns the current token, or revokes all and makes a new one), `<link-preview token/>` (name, description, avatar, count, whether you're already a member; anyone holding the token), `<join group token nonce sig role='member'/>` (a signed self-add, ordered in the group log like an add; `conflict` if already a member, `item-not-found` for a bad or revoked token). Table `group_link` is created at startup if missing. The `<seq>` answer to membership commands now carries `group`.
- **"Add other members" permission:** members may add when `join_policy` is `all` (was: admins only, whatever the setting).

### review fixes (branch `review-fixes`; revert point: tag `pre-review-fixes-2026-12-03`)

#### Stage 1: push notifications
No push was being delivered at all. Causes and fixes:
- **1:1 messages never pushed.** Nothing called `sendMessageNotification`, and the offline hook in `Server.java` only logged. `EncryptedMessageHandler.notifyIfAway` now pushes when the recipient has no ready session, or when a session hasn't acknowledged the message after 15 s (a dead socket can still look connected). The push carries the Signal ciphertext, never plaintext, and leaves it out if it's over 3,000 chars (FCM limit 4 KB). Status keys, poll votes and status likes never push.
- **Every FCM request failed.** Call/group/status pushes had a trailing comma (invalid JSON, HTTP 400), and the OAuth token was read with its quotes attached (HTTP 401). FCM now goes through the Firebase Admin SDK (already a dependency), with credentials from `PRIVATE_KEY` and the configured client email and project. Missing or bad credentials are logged once at startup ("Push disabled: …").
- **Tokens read from the wrong table.** `getPushTarget` read only `devices`, while login and token refresh write `session_tokens`. It now uses the most recently updated token from either table.
- **Token updates failed.** `updatePushToken` used a subquery on the table it updates (MySQL error 1093); it now uses `ORDER BY … LIMIT 1`.
- **Dead tokens.** `clearPushToken` cleared the wrong table. It now clears both, and runs on `UNREGISTERED` / `SENDER_ID_MISMATCH` from FCM.
- **Groups.** Offline group members get a data-only wake push (coalesced per user by `OfflineNotifier`, now wired in).
- **Calls.** The incoming-call push was sent twice; it's now sent once, with a 30 s TTL so a late push doesn't ring after the call is over.
- The push executor no longer runs pushes on the caller's thread when its queue is full.

#### Stage 2: calls
- **Calls stayed open forever.** A call ended only through an `ended` with a valid state; reject only logged, a missed call was dropped without telling anyone, and a null state threw (`requireNonNull`). Users then got "already in a call". Every call now ends in one place, `finish()`, and a sweep ends calls whose two people have both been offline for two minutes (or that ran over 4 h).
- **Ring timeout 10 s → 45 s.** When it runs out, the caller gets `reject reason='no-answer'`, the callee's ringing stops (live `retract` + `call_cancel` push), and both get a MISSED summary. An accept after that closes the callee's screen instead of returning nothing.
- **Reject works.** Accepted as `<sid>` child or attribute; the caller is told (`reason='declined'`). Calling someone already in a call returns `reason='busy'` and logs a missed call for them.
- **Hang-up before an answer** = caller cancelled (callee stops ringing; MISSED) or callee declined (REJECTED).
- **Only the two participants can ring/accept/reject/end a call.** A call to someone who blocked you never rings.
- **Call log summary:** `duration` is now seconds from the answer (was milliseconds from the invite), `started-at` is the answer time, plus a new `status` (COMPLETED | MISSED | REJECTED). Same id `call-<sid>` for both people, so re-delivery doesn't duplicate it.
- Bad `duration`/`started-at` numbers from clients no longer throw.

#### Stage 4: receipts
- **Receipts are acknowledged.** A receipt now gets `server-received` (with the client's stanza id) only after it's durably queued for the other person. If queueing fails there's no ack, and the client resends it. Resends are harmless (same queue id).
- Receipts forwarded to the other person keep a fixed id, `rcpt-<type>-<messageId>`.
- **Stream Management counted `<iq>` and `<presence>` twice**, so `h` ran ahead of what the client sent and the client dropped unsent stanzas as "acked". Each stanza is now counted once.

#### Follow-up: call result reason
- Call summaries carry `reason` when a call wasn't completed: `busy`, `no-answer`, `cancelled` or `declined`.

#### Follow-up: reactions
- **A reaction could swallow the next stanza.** The reaction parser reads to the end of the `<message>`, but the message handler kept going and parsed on into whatever came next on that connection. It now stops after a reaction.
- **Reactions to offline people were dropped** (TODO), and removals looked up `uid@localhost`, so they may never have been delivered. Add and remove now go through the durable queue (id `react:<stanza id>`) and are acknowledged with `server-received` once queued. Reactions to someone who blocked you are accepted but not delivered.
- Reactions up to 32 UTF-16 units (was 8, which rejected ZWJ emojis like 👨‍👩‍👧).

### 2026-12-03

#### Status: end-to-end encrypted (Sender Keys)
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

### 2026-11-28

#### Security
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

#### Configuration (new properties)
- `proxyProtocolEnabled` (default `false`) — require/parse PROXY protocol from trusted proxies.
- `trustedProxyCidrs` (default `127.0.0.1/32,::1/128`) — comma-separated proxy source IPs/CIDRs.

#### Changed
- `ConnectionHandler` constructor takes a `ConnectionGuard`, the proxy-protocol flag and
  the trusted-proxy matcher (internal wiring only).

#### Tests
- `ProxyProtocolHeaderTest` — v1/v2 parsing, stream-position preservation, LOCAL/UNKNOWN,
  non-proxy rejection, and CIDR matching.

#### Known follow-ups (documented, not yet applied)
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