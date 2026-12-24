-- Apply after V77.12 as migration owner. Replace the role identifier placeholder.
-- Additive human-task permissions only. The privileges on the registry, inbox, identity and audit tables that the service
-- also needs are listed in deploy/human-task-roles.md and managed separately.
grant usage on schema human to __HUMAN_TASK_ROLE__;
grant select, insert on human.task, human.transition, human.decision, human.pending to __HUMAN_TASK_ROLE__;
-- The only facts of a task that ever change. Everything else is fixed when the task opens.
grant update (version, status, assignee_id, escalation_level) on human.task to __HUMAN_TASK_ROLE__;
