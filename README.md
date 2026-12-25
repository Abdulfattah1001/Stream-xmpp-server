# XmppServer

The chat server behind [Omnyrex Messenger](https://omnyrex.com/messaging): Java 21, plain sockets and virtual threads,
MySQL. It speaks XMPP with its own extensions.

It delivers messages, groups, presence, receipts, statuses and shared notes, rings phones for calls, keeps what someone
offline hasn't received, and sends the push that wakes their phone. Messages, group messages, statuses and call keys
arrive encrypted by the phones; the server can't read them. It does see who writes to whom, and when.

| Not here | Where |
|---|---|
| Accounts, sign-in codes, contacts, encryption keys, bots | Message API (`message`), on the same database |
| Sound and picture of calls, classes, recordings | `OmnyrexCalls` |
| The client side of this protocol | `XmppClientNew` |

## Run it

You need JDK 21 and the MySQL 8 database of the Message API. Set that service up first: it creates the accounts and
sessions this one reads.

1. Copy the settings in [docs/CONFIGURATION.md](docs/CONFIGURATION.md) into `app/config.properties` (not in git), and set
   the secrets as environment variables.
2. Build and start:

   ```bash
   ./gradlew :app:installDist
   cd app && build/install/app/bin/app config.properties
   ```

3. Tests: `./gradlew test`. They're few: they cover the proxy header and the database cleanup. The cleanup test needs a
   MySQL (`CLEANUP_TEST_DB`, ending in `_test`) and is skipped without one. Everything else is tried with the app on two phones.

| Port | What | Open to the internet? |
|---|---|---|
| 5222 (`port`) | Chat connections. In production behind a proxy that does TLS on 5223 | Only through the proxy |
| 5224 (`botApiPort`) | Old bot API, over HTTP | **No** |
| 3008 | Old sign-in API, over HTTP; the app doesn't use it | **No** |

The last two answer only on the machine itself (`httpAddress` in `config.properties`).

## Read on

- [Architecture](docs/ARCHITECTURE.md): what happens to a message, and where to find it in the code
- [Protocol](docs/PROTOCOL.md): the extensions the app uses
- [Configuration](docs/CONFIGURATION.md) · [Database](docs/DATABASE.md) · [Deployment](docs/DEPLOYMENT.md)
- [Contributing](CONTRIBUTING.md) · [Security](SECURITY.md) · [Changes](CHANGELOG.md)

## Licence

`LICENSE.md` is still empty: no licence has been written down yet.
