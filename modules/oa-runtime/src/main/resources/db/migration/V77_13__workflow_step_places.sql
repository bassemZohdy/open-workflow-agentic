-- WP-107: where each recorded step of a workflow belongs. The pinned persistence module records a step by its position and
-- number. That does not say in which round of a loop, or in which attempt of a retry, the step ran, so a workflow with
-- repeated steps could not be restored after a restart.
--
-- The rows complete the SDK's own records (public.taskinfoentity) and are written and deleted in the same transactions.
-- There is no foreign key, because Hibernate creates that table after the migrations have run. A step without a row was
-- recorded by an earlier version.

create table task.step_place (
    application_id text    not null,
    workflow_id    text    not null, -- task.instance.engine_instance_id
    position       text    not null,
    number         integer not null check (number > 0),
    -- The lists of steps around the step, from the outside in: the step around the list, the number of its run, which of
    -- its lists it is, and which attempt or pass. Empty for a step of the workflow's own list.
    around         jsonb   not null check (jsonb_typeof(around) = 'array'),
    -- Whether the step changes the context of the workflow ("export"). The recorded context of another step can hold the
    -- change of a step in a parallel branch that was not recorded.
    exports        boolean not null,
    -- A later record of the workflow has a higher value. Clocks are not used: they can be set back, and the computer that
    -- restores a workflow has another one.
    record_order   bigint  not null generated always as identity,
    primary key (application_id, workflow_id, position, number)
);
