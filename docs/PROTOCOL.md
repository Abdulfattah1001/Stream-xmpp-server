# Protocol

XMPP ([RFC 6120](https://www.rfc-editor.org/rfc/rfc6120), [6121](https://www.rfc-editor.org/rfc/rfc6121)) with the
extensions below. The other half is `XmppClientNew`. This is a map: the handlers' comments have the exact elements.

A person's address is `u_<id>@<domain>`, a group's `<id>@groups.<domain>`.

## Standard extensions

| Namespace | What for |
|---|---|
| `urn:xmpp:sm:3` | Confirming what arrived, resuming a lost connection |
| `urn:xmpp:csi:0` | `<inactive/>`: connected, but the app isn't open. Such a phone doesn't show as online |
| `urn:xmpp:receipts`, `http://jabber.org/protocol/chatstates` | Delivered; typing |
| `urn:xmpp:carbons:2`, `urn:xmpp:forward:0` | Copies for the sender's other devices |
| `urn:xmpp:delay`, `urn:xmpp:blocking`, `urn:xmpp:message-correct:0`, `urn:xmpp:reply:0` | As in their XEPs |

Some use the same namespace with small differences. Don't expect other XMPP apps to work.

## Our own

| Namespace | What for | Handler |
|---|---|---|
| `urn:xmpp:e2ee:0` | An encrypted message | `EncryptedMessageHandler` |
| `urn:omnyrex:devices:0` | The copies of a message for each device | `EncryptedMessageHandler` |
| `urn:xmpp:server:receipts` | "The server has it" | `EncryptedMessageHandler` |
| `urn:xmpp:call-invites:0` | Ringing: invite, ringing, accept, reject, retract, end | `EncryptedMessageHandler` |
| `urn:xmpp:delete:0`, `urn:xmpp:reactions:0` | Delete for everyone; reactions | `EncryptedMessageHandler`, `ReactionHandler` |
| `urn:xmpp:group:0` | Everything about groups | `muc/GroupHandler` |
| `urn:xmpp:status:0` | Statuses: `publish`, `fetch`, `delete`, `viewed`, `views` | `StatusHandler` |
| `urn:xmpp:crdt-note:0` | Shared notes | `CRDTNoteHandler` |
| `urn:xmpp:profile-sync:1` | "This profile changed", and catching up after being away | `sync/SyncManager` |
| `urn:xmpp:device:0` | Linked devices and their keys | `CarbonHandler` |
| `urn:xmpp:custom:privacy:0`, `urn:xmpp:custom:block:0` | Who sees last seen, photo, about; blocking | `PrivacyHandler`, `BlockHandler` |
| `urn:xmpp:schedule:0` | Scheduled messages | `ScheduledMessageHandler` |

## Groups

Commands are IQs to the group, with one of these actions:

| | |
|---|---|
| `create`, `add`, `remove`, `leave`, `role`, `info`, `settings` | Changes. Whoever isn't allowed gets `forbidden` |
| `link`, `link-preview`, `join` | Invite links. `ttl` (seconds), `uses` (people) and `approval` (`1`: an admin lets each person in) change the link; 0 = no limit |
| `join-requests`, `join-refuse` | Who waits to join the groups I'm an admin of; saying no. Saying yes is `add` |
| `delete` | Delete the group for everyone (admins) |
| `skdm-batch`, `skdm-request` | Handing members the key to read the sender's messages; asking for a missing one |
| `snapshot`, `sync`, `read` | The group as it is now; what I missed; read up to here |

Every event in a group has a number (`gseq`). A phone that sees a gap asks for the missing ones. If they're older than 30 days
the answer is `group-resync`: fetch the group again.

The **epoch** goes up when someone leaves or is removed. A message with an old epoch is refused with `epoch-mismatch`; the
phone makes a new key, hands it out and sends again. So someone who left can't read what comes after.
