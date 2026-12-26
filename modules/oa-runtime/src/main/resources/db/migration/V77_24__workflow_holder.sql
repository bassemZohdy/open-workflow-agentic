-- WP-109: which process runs a workflow. Another one may go on with it only after this process has ended, or has not renewed
-- its lease in time. Whoever has lost a workflow can no longer record anything for it.

create table task.runtime_process (
    id         uuid        primary key,
    started_at timestamptz not null default clock_timestamp(),
    expires_at timestamptz not null, -- by the clock of the database
    ended_at   timestamptz null -- it stopped, or another process replaced it. It cannot come back
);

-- Null until the engine begins the workflow, and for those that ran before this migration. Without a foreign key: a process
-- that is no longer in the table has ended.
alter table task.instance add column holder uuid null;
