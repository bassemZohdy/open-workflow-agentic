-- WP-109: a failure that a workflow handles. The pinned persistence module records only steps that completed. When the process
-- stopped while a workflow handled a failure, the failed step ran again after the restart, and if it succeeded then, the
-- workflow went on as if nothing had failed, although a part of the handling had been done.
--
-- A row is written before the first step of the "catch" starts, or before the delay of the next attempt. Like the rows of
-- task.step_place it completes the SDK's own records and is deleted with them.

create table task.handled_failure (
    application_id  text        not null,
    workflow_id     text        not null, -- task.instance.engine_instance_id
    position        text        not null, -- of the "try"
    number          integer     not null check (number > 0), -- which run of it
    attempt         integer     not null check (attempt >= 0),
    -- The lists of steps around the "try", as in task.step_place.
    around          jsonb       not null check (jsonb_typeof(around) = 'array'),
    -- The error as JSON. Not jsonb, which refuses some characters that a service can answer with.
    error           text        not null,
    -- When the next attempt begins. Null until that is decided, after the steps of the "catch".
    next_attempt_at timestamptz,
    -- Shares its values with task.step_place, so it shows what was recorded before the failure and what after it.
    record_order    bigint      not null default nextval(pg_get_serial_sequence('task.step_place', 'record_order')),
    primary key (application_id, workflow_id, position, number, attempt)
);
