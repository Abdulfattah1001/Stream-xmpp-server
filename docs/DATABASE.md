# Database

MySQL 8, shared with the Message API: that service owns accounts, sessions, devices and keys, and this one reads them. This
one owns waiting messages (`message_queue`), groups (`group_*`), statuses (`status_posts` and their views), contacts and
calls.

## Where the tables come from

- The group tables are created at the start if they aren't there (`muc/GroupRepository`).
- `MessageQueueRepository` widens a `message_queue.kind` column that is too narrow, at the start.
- `app/src/main/resources/db/migration/` has the rest. The server runs what the database hasn't had when it starts
  (`DatabaseMigrator`, Flyway; its history is in `xmpp_schema_history`). A database from before this has the tables
  already, and nothing in it changes. `db.migrate=false` in `config.properties` turns it off.
- They refer to `users` and `groups`: on an empty database run the Message API's `npm run migrate` first.
- `app/src/main/java/streammessenger/db/schema.sql` is an old draft. Don't run it.

If a migration fails the server doesn't start, and says why.

## Changing a table

1. Add a file `V<number>__<what_it_does>.sql` (two underscores). Never change one that has been run.
2. Only add: a new column that may be empty, a new table. The released server must keep working on the new schema, so that it
   can be put back.
3. Try it on a copy of the real schema, not only on a fresh one.
4. Say in `CHANGELOG.md` what it changes. It runs when this version starts.

## What is deleted, every hour

`CleanupTask`: statuses a day after they expire or are deleted, stored messages after their expiry or 30 days, logged-out sessions
after 30 days. A group's log keeps 30 days (`GroupService`).
