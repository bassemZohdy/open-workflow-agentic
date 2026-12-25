-- WP-109: whether the engine has begun a workflow, if nothing is left of its start but the engine's id.
--
-- This id is recorded before the workflow starts, and the engine runs no step before it has stored its first record of the
-- workflow. PREPARED is written with the id, and STARTED in the transaction of that first record. So if the process stops
-- in between, the workflow stays PREPARED: none of its steps has run, and it can be started again.
--
-- An earlier version recorded neither. Its workflows keep null, and nothing is concluded about them.
alter table task.instance add column engine_start text
    constraint instance_engine_start_check
        check (engine_start is null or engine_start in ('PREPARED', 'STARTED') and engine_instance_id is not null);
