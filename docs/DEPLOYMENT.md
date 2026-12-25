# Deployment

## Before the first time

- nginx, or another proxy, takes connections on **5223 with TLS from the first byte**: that's where the released app connects. It
  passes them on to `port`; `ENV=PROD`. For the phones' real addresses turn on the PROXY
  protocol at both ends (`proxyProtocolEnabled`), otherwise the limit on connections per address counts everyone as one.
- The firewall lets in 5223 only. **5222 must not be reachable from outside.** 5224 and 3008 answer only on the machine itself (`httpAddress`).
- Environment variables are set in the service that starts the server, not in a shell's profile.

## Each time

1. Read the new part of `CHANGELOG.md`: it says what changes in the database, and what has to go live first. The usual order is
   Message API, calls service, this server, then the app.
2. Back up the database.
3. The server changes the database itself when it starts ([DATABASE.md](DATABASE.md)); its database user must be allowed to create and alter tables.
4. Build with `./gradlew :app:installDist` (a folder) or `./gradlew :app:shadowJar` (one file, `app/build/libs/app-all.jar`). Keep what's running now, so you can go back.
5. Replace it and restart. Phones reconnect by themselves.
6. Check the log: no `[FATAL]`, no `FCM login refused`, no `Push disabled`.
7. Check with two phones: a message each way, one to a phone whose app is closed, one in a group, and a call.

## Going back

Put the previous folder back and restart. Leave the new columns and tables: the older version ignores them.
