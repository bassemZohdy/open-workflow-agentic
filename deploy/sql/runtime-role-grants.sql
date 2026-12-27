-- All that the running application may do in its database (deploy/runtime-role.md, ADR 0046). Run it as the owner of the schema
-- after each migration, before the new release starts. Replace the placeholder with the role. Can be repeated: it takes
-- everything away first, in one transaction, so a running application notices nothing.
begin;
revoke create on schema public from public;
revoke all on schema task, audit, human, inbox, identity, effect, public from __RUNTIME_ROLE__;
revoke all on all tables in schema task, audit, human, inbox, identity, effect, public from __RUNTIME_ROLE__;
revoke all on all sequences in schema task, audit, human, inbox, identity, effect, public from __RUNTIME_ROLE__;
grant usage on schema task, audit, human, inbox, identity, effect, public to __RUNTIME_ROLE__;

-- Read all, and add to what is a record for good. The database refuses to change or remove these.
grant select on all tables in schema task, audit, human, inbox, identity, effect to __RUNTIME_ROLE__;
grant select on public.flyway_schema_history to __RUNTIME_ROLE__;
grant insert on
    audit.event, audit.head_log, audit.source_binding,
    effect.audit_delivery, effect.audit_scope, effect.audit_source, effect.compensation, effect.event,
    effect.manual_decision, effect.manual_decision_applied,
    human.decision, human.transition, human.wake_stage,
    identity.issued_token_binding,
    inbox.checkpoint_audit_source, inbox.checkpoint_receipt, inbox.listen_item, inbox.listen_member, inbox.set_aside,
    inbox.wait_profile,
    task.agent_task_event, task.agent_tool_profile, task.database_identity, task.definition_content, task.instance_event,
    task.instance_lifetime, task.instance_trace, task.repair_event, task.resource_call, task.resource_call_binding,
    task.resource_execution, task.resource_execution_audit_source, task.resource_execution_outcome, task.resource_occurrence
    to __RUNTIME_ROLE__;

-- Add, and change only the state. What a row is about stays as it was.
grant insert, update (state, attempted, detail, recorded_at) on effect.ledger to __RUNTIME_ROLE__;
grant update (ack_source_key, acked_at) on effect.audit_delivery to __RUNTIME_ROLE__;
grant insert, update (reason, last_seen, closed_at) on effect.manual_resolution to __RUNTIME_ROLE__;
grant insert, update (version, status, assignee_id, escalation_level) on human.task to __RUNTIME_ROLE__;
grant insert, update (wake_state) on human.pending to __RUNTIME_ROLE__;
grant insert, update (status, version, revoked_at, revoked_by_id, revoke_reason) on identity.delegation_grant to __RUNTIME_ROLE__;
grant insert, update (grant_id, state, state_reason, state_since, updated_at) on identity.instance_authority to __RUNTIME_ROLE__;
grant insert, update (state, acknowledged_at, attempts, reserved_at, task_digest, claim_owner, claim_epoch) on inbox.delivery
    to __RUNTIME_ROLE__;
grant insert, update (last_sequence, capture_complete, write_owner, write_epoch) on inbox.listen_group to __RUNTIME_ROLE__;
grant insert, update (owner, epoch, state, acquired_at, renewed_at, expires_at) on inbox.task_claim to __RUNTIME_ROLE__;
grant insert, update (steps) on task.agent_node_budget to __RUNTIME_ROLE__;
grant insert, update (status, version, updated_at) on task.agent_task to __RUNTIME_ROLE__;
grant insert, update (calls) on task.agent_tool_budget to __RUNTIME_ROLE__;
grant insert, update (status, engine_instance_id, start_attempts, last_error, wait_deadline, resume_epoch, version, updated_at,
    engine_start, engine_end, holder) on task.instance to __RUNTIME_ROLE__;
grant insert, update (attempts, last_error, next_attempt_at, failed_at, published_at) on task.outbox to __RUNTIME_ROLE__;

-- Working data, which the application also removes.
grant insert, delete on audit.payload_blob, effect.reply to __RUNTIME_ROLE__;
grant insert, delete, update (approvals) on task.running_definition to __RUNTIME_ROLE__;
grant insert, delete, update (record_order, around) on task.step_place to __RUNTIME_ROLE__;
grant insert, delete, update (next_attempt_at) on task.handled_failure to __RUNTIME_ROLE__;
grant insert, delete, update (around, ends_at) on task.pause to __RUNTIME_ROLE__;
grant insert, delete, update (around, ends_at) on task.time_limit to __RUNTIME_ROLE__;
grant usage on sequence effect.manual_decision_decision_id_seq to __RUNTIME_ROLE__;
grant usage on sequence task.step_place_record_order_seq to __RUNTIME_ROLE__; -- For the order of both.
grant insert, delete, update (data_json, retain_until) on inbox.message to __RUNTIME_ROLE__;
grant insert, delete, update (wait_key, matched_at) on inbox.signal to __RUNTIME_ROLE__;
grant insert, delete, update (uses) on identity.token_use to __RUNTIME_ROLE__;
grant insert, delete, update (state, response_status, response_body, completed_at, created_at, operator_kind, operator_id)
    on task.operation_request to __RUNTIME_ROLE__;
grant insert, delete, update (expires_at, ended_at) on task.runtime_process to __RUNTIME_ROLE__;
grant insert, delete, update (checked_until) on task.schedule to __RUNTIME_ROLE__;
grant insert, delete, update on task.task_view to __RUNTIME_ROLE__;

-- The tables of the libraries: the workflow engine, the scheduler and the agent.
grant select, insert, update, delete on public.workflowinstanceentity, public.workflowmetadataentity, public.taskinfoentity,
    public.taskmetadataentity, public.hashmappinginfoentity, public.cloudevententity, public.scheduled_tasks to __RUNTIME_ROLE__;
grant select, insert, update on public.lg4jthread, public.lg4jcheckpoint to __RUNTIME_ROLE__;
commit;
