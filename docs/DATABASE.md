# Database

MySQL 8, shared with the Message API: that service owns accounts, sessions, devices and keys, and this one reads them. This
one owns waiting messages (`message_queue`), groups (`group_*`), statuses (`status_posts` and their views), contacts and
calls.

## Where the tables come from

- The group tables are created at the start if they aren't there (`muc/GroupRepository`).
- `MessageQueueRepository` widens a `message_queue.kind` column that is too narrow, at the start.
- `app/src/main/db/resources/db/migrations/` has the rest: `init.sql`, `V2__encrypted_status.sql`. **Run these by hand.**
- `app/src/main/java/streammessenger/db/schema.sql` is an old draft. Don't run it.

> **Migrations don't run by themselves.** `DatabaseMigrator` (Flyway) is written, but nothing calls it, and it looks in
> `classpath:db/migration`, where there are no files. Before turning it on: move the files there, name `init.sql` as a
> version, and try it on a copy of the production database, which was partly changed by hand.

## Changing a table

1. Add a file `V<number>__<what_it_does>.sql` (two underscores). Never change one that has been run.
2. Only add: a new column that may be empty, a new table. The released server must keep working on the new schema, so that it
   can be put back.
3. Try it on a copy of the real schema, not only on a fresh one.
4. Say in `CHANGELOG.md` that it has to be run before this version starts.

## What is deleted, every hour

`CleanupTask`: statuses a day after they expire or are deleted, stored messages after their expiry or 30 days, logged-out sessions
after 30 days. A group's log keeps 30 days (`GroupService`).
