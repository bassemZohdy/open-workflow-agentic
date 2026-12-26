-- WP-105/WP-109: how far the planned times of each approved schedule have been looked at.
--
-- This decides nothing about how often a planned time starts a workflow: the idempotency key of the instance is made from
-- the time, so it is once at most. The row says which times still count. After an outage these are the ones that were
-- missed, and for a new schedule only the ones after it was approved.
create table task.schedule (
    tenant        text        not null check (length(tenant) between 1 and 256),
    name          text        not null check (length(name) between 1 and 128),
    checked_until timestamptz not null,
    primary key (tenant, name)
);
