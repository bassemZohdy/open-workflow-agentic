-- WP-105/WP-108: what a service answered to a workflow step that calls it through the effect ledger. The ledger knows only
-- that the call was confirmed. If the process stops before the step is recorded, or if a later attempt of a retry comes to
-- the step again, the workflow goes on with this answer, and the service is not called a second time.
--
-- The rows are deleted with the other execution records of the workflow, when it ends.

create table effect.reply (
    thread_name     varchar(68)  not null,
    node_id         varchar(128) not null,
    idempotency_key varchar(200) not null,
    application_id  text         not null,
    workflow_id     text         not null, -- task.instance.engine_instance_id
    output          bytea        not null, -- in the form in which the engine records the output of a step
    received_at     timestamptz  not null default clock_timestamp(),
    primary key (thread_name, node_id, idempotency_key),
    foreign key (thread_name, node_id, idempotency_key)
        references effect.ledger (thread_name, node_id, idempotency_key)
);
create index effect_reply_workflow on effect.reply (application_id, workflow_id);
