# Configuration

Settings come from a properties file, given as the first argument (default `config.properties`). Secrets come from
environment variables. In production those belong to the service that starts the server (its systemd unit, for example); a
shell's `~/.bashrc` isn't read there.

## Environment variables

| Variable | Needed | What it is |
|---|---|---|
| `DB_PASSWORD` | always | Password of `db.user` |
| `PHONE_ENCRYPTION_KEY` | always | 64 hex characters: `openssl rand -hex 32`. Losing it makes the phone numbers stored with it unreadable |
| `KEYSTORE_PASSWORD`, `KEY_PASSWORD` | `ENV=DEV` | For the certificate in `devTlsCertPath` |
| `FIREBASE_CREDENTIALS` | for push | Path of the Firebase service account file. Or `FIREBASE_SERVICE_ACCOUNT_B64`, the same file in base64 |
| `BOT_ADMIN_KEY` | for the old bot API | Lets an administrator register bots |

Without Firebase credentials the server runs, but phones that are offline aren't woken. `client_email` with `PRIVATE_KEY`
still works in their place; they break as soon as the two don't belong to the same key.

## Properties

```properties
# DEV: this server does TLS itself (STARTTLS), with the certificate below.
# PROD: a proxy in front (nginx) does TLS.
ENV=DEV
devTlsCertPath=certs/dev-keystore.p12
# Required when ENV=PROD, though the proxy holds the real certificate
prodTlsCertPath=

port=5222
botApiPort=5224
address=0.0.0.0
# Where the old HTTP APIs (botApiPort, 3008) listen. They have no TLS: only this machine, unless a proxy elsewhere needs them
httpAddress=127.0.0.1
# Must be the Message API's XMPP_DOMAIN
domainName=chat.omnyrex.com

db.url=jdbc:mysql://127.0.0.1:3306/<database>
db.user=<user>
# Bring the database up to date at the start (DATABASE.md)
db.migrate=true
db.pool.min=5
db.pool.max=20
# Milliseconds to wait for a free connection
db.pool.timeout=30000

fcmProjectId=<firebase project>

# For uploads
cloudinary_cloudname=
cloudinary_api_key=
cloudinary_api_secret=

# Behind a proxy that sends the PROXY protocol, to know each phone's real address.
# It's believed only from these networks
proxyProtocolEnabled=false
trustedProxyCidrs=127.0.0.1/32,::1/128
```

`ENV` is `PROD` if left out. The server stops at the start, naming what's missing, without `db.url`, `db.user`, the
certificate path or a required secret.

A certificate for development:

```bash
keytool -genkeypair -alias dev -keyalg RSA -keysize 2048 -validity 365 \
  -keystore certs/dev-keystore.p12 -storetype PKCS12 -dname "CN=localhost"
```
