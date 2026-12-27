-- WP-109: when a "wait" step ends. The pinned persistence module records only steps that completed, so after a restart each
-- wait began again. With a release each day, a wait of two days would never have ended.
--
-- A row is written before the wait and deleted in the transaction that records the end of the step. Like the rows of
-- task.step_place it completes the SDK's own records and is deleted with them.

create table task.pause (
    application_id text        not null,
    workflow_id    text        not null, -- task.instance.engine_instance_id
    position       text        not null, -- only one run of a step can wait at a time
    -- The lists of steps around the step, as in task.step_place. With others it is another run: the row was left by a run that
    -- a time limit ended.
    around         jsonb       not null check (jsonb_typeof(around) = 'array'),
    ends_at        timestamptz not null,
    primary key (application_id, workflow_id, position)
);
