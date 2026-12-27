-- WP-302: which calls of a running workflow go through the effect ledger, and with which header. A new release can lack an
-- approval. An interrupted call would then be made again without its key, and the service would do the same thing twice.
-- Null for a workflow that began before this version.
alter table task.running_definition add column approvals jsonb;
