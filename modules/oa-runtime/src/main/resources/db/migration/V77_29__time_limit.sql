-- WP-109: when the time limit of a running step is over. The engine counted each limit again after a restart. With a release
-- each day, "ask again after two days" would never have happened.
--
-- Only limits of more than a minute have a row (TimeLimits). It is written before the step begins and deleted in the
-- transaction that records the end of the step, or with all records of the workflow.

create table task.time_limit (
    application_id text        not null,
    workflow_id    text        not null, -- task.instance.engine_instance_id
    position       text        not null,
    kind           text        not null check (kind in ('STEP', 'RETRY')), -- its "timeout", or the time of all its attempts
    around         jsonb       not null check (jsonb_typeof(around) = 'array'), -- as in task.pause
    ends_at        timestamptz not null,
    primary key (application_id, workflow_id, position, kind)
);
