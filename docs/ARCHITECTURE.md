# Architecture

```mermaid
flowchart LR
  A[Phone] -- XMPP over TLS --> P[nginx] --> S[XmppServer]
  A -- HTTPS --> M[Message API]
  A -- media --> L[OmnyrexCalls + LiveKit]
  S --- D[(MySQL)]
  M --- D
  S -- push --> F[Firebase] --> A
```

Everything runs in one process, and who is connected is kept in its memory (`SessionRegistry`). **Two copies side by side
don't know about each other's phones**, so for now the server grows by getting a bigger machine.

## A message, step by step

1. `ConnectionHandler` accepts the connection and `XMPPStreamProcessor` reads it, stanza by stanza.
2. The phone signs in with its session token from the Message API (`AuthManager`), or resumes a connection it lost
   (`xep/sm`, XEP-0198).
3. `EncryptedMessageHandler` takes a one-to-one message. It holds a separate encrypted copy for each of the receiver's
   devices, and the sender's own other devices.
4. The message is written to `message_queue`, then the sender is told the server has it, then it goes to every device that is
   connected.
5. It leaves the queue when the device confirms it. A device that connects later gets what's waiting, in order.
6. If the receiver isn't connected, or doesn't confirm within 15 seconds, a push wakes the phone. Types on the
   `SILENT_TYPES` list never do.

The server passes on what's inside without reading it. It checks who sent it, whether the receiver blocked them, and
the size.

## Where things are

Under `app/src/main/java/streammessenger/`:

| Package | What it does |
|---|---|
| `App`, `Server` | Start; puts all the parts together |
| `config` | Settings |
| `connection`, `stream`, `session` | Sockets and TLS, reading XML, who is connected |
| `auth` | Signing in |
| `stanza` | One handler per kind of stanza: messages and call ringing, statuses, reactions, shared notes, privacy, blocking |
| `muc` | **Groups.** Each group is a `GroupActor` that takes its commands one by one and numbers every event, so all members see the same order. `GroupRepository` stores them, `GroupReceipts` counts who got and read what |
| `sync`, `profile` | Tells contacts about changed names and photos: a small "changed" note, and the phone fetches the rest |
| `repository`, `db` | The queue of waiting messages, SQL, the hourly cleanup |
| `mutlidevice` | Linked devices and copies of sent messages (the folder's name is misspelt) |
| `push` | Firebase |
| `security`, `crypto` | Limits per address and per person; phone number encryption |
| `metrics` | Counters |

### Older code that is still here

- `group/` is the first group system. The app uses `muc/`; some of `group/` is still registered.
- `call/CallSignalingHandler` is from when phones connected to each other, and then Twilio. Calls today are rung with
  messages (`EncryptedMessageHandler`), and their sound and picture go through `OmnyrexCalls`.
- `api/AuthController` (3008) and `api/BotApiHandler` (5224): the app uses the Message API for both.
- `CollaborativeNoteHandler`, `BlogHandler`: replaced or not used by the app.

## Ringing

`OmnyrexCalls` makes the room. The caller sends an invite with the room's name and the call's media key, encrypted for each of
the other's devices. This server checks that the person can be called (blocked, busy, phone unable to ring), rings by
message and by push, passes on accept, reject and hang-up, and writes both call logs. A room named `a-…` is a voice call,
`v-…` a video call. Group calls don't ring: they are announced by a message in the group.
