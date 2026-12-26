-- WP-109: how the engine ended a workflow, if the registry does not know it.
--
-- The engine deletes its records of a workflow at its end, and the registry is told in a transaction of its own. If the
-- process stops in between, or the registry cannot be written at that moment, nothing else says how the workflow ended.
-- So the end is recorded here in the transaction that deletes the engine's records, unless the registry has it already.
alter table task.instance add column engine_end text
    constraint instance_engine_end_check check (engine_end in ('COMPLETED', 'FAULTED', 'CANCELLED', 'UNKNOWN'));

-- An earlier version did not record the end. If the engine no longer has one of these workflows, its end is not known.
update task.instance set engine_end = 'UNKNOWN'
    where engine_instance_id is not null and status not in ('COMPLETED', 'FAILED', 'CANCELLED');
