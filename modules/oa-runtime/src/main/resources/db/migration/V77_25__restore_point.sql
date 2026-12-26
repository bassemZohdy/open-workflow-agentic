-- WP-401: what a restored database does not know.

-- After a backup has been restored, everything between lost_from (the state of the backup) and lost_until (the end of the old
-- database) is lost. A workflow of that time can have made calls that the effect ledger does not know. If nothing is lost,
-- the two are the same.
create table task.restore_point (
    id          bigint      generated always as identity primary key,
    lost_from   timestamptz not null,
    lost_until  timestamptz not null,
    note        text        not null check (length(note) between 1 and 500),
    recorded_at timestamptz not null default clock_timestamp(),
    recorded_by text        not null default session_user,
    check (lost_from <= lost_until and lost_until <= recorded_at)
);

-- Which databases the application has used. A copy has the rows of its original, and is another database itself.
create table task.database_identity (
    id           bigint      generated always as identity primary key,
    server       bigint      not null,
    database_oid bigint      not null,
    timeline     text        not null, -- a new one begins when a server is restored to a point in time, or replaced by its standby
    first_used   timestamptz not null default clock_timestamp()
);
