# Contributing

Set the server up first: see [README.md](README.md). By taking part you agree to the [code of conduct](CODE_OF_CONDUCT.md).

## Branches and commits

- Work on a branch. Before a large piece of work, tag where it starts (`pre-<topic>-<date>`).
- One commit per feature or fix, with its line in `CHANGELOG.md`.
- A commit message is a plain sentence about what changes: `Calls carry an end-to-end encrypted media key in the invite
  and the push`.
- If the app or the chat library has to change too, use the same branch name there, and say in the changelog which goes
  live first. Phones update slowly: the server must keep working with the released app.

## Rules for the code

- **The server can't read messages.** Nothing may need their contents, and nothing may log them.
- **Never log** tokens, keys, phone numbers or push tokens.
- **Close what you borrow.** Database connections go in try-with-resources, and changes are committed. The pool rolls back
  what wasn't.
- **SQL only with parameters** (`?`), for MySQL. `INTERVAL '24 hours'` is PostgreSQL and fails here.
- **Escape everything** a person wrote before putting it in XML.
- **Don't write to a socket directly**: go through the session, which keeps stanzas from mixing.
- **Many connections run at once.** Shared state needs a concurrent collection or a lock. A group's changes go through its
  `GroupActor`, one after the other.
- **Don't delete before delivery.** A stored message goes only once the phone has said it has it.
- **Check who's asking.** The sender is the signed-in session, never what the stanza says; a group action needs its member's role.
- **A new kind of message**: decide whether it should wake a phone. Silent ones must be listed as silent, or every one sends
  a push.
- A new dependency needs a reason in the pull request.

## Before you ask for a merge

- [ ] `./gradlew test :app:installDist` passes
- [ ] A bug fix has a test where the code can run without a phone
- [ ] Tried with the app on two phones: online, offline, and after the server restarts
- [ ] Tried with the released app, not only the new one
- [ ] Database changes follow [docs/DATABASE.md](docs/DATABASE.md)
- [ ] `CHANGELOG.md` and the docs say what changed

## Security problems

Follow [SECURITY.md](SECURITY.md). Please don't open an issue.
