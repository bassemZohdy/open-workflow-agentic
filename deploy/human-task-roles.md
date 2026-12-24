# Human task permissions

Apply migration V77.12 first. Replace `__HUMAN_TASK_ROLE__` in
[human-task-grants.sql](sql/human-task-grants.sql) with the approved role identifier, then apply it as the migration
owner. The role runs the human task API, opens tasks and closes ended ones ([human tasks](../docs/human-tasks.md)).

| Table | Permission |
|---|---|
| `human.task` | select, insert, and update of `version`, `status`, `assignee_id` and `escalation_level` only |
| `human.transition`, `human.decision`, `human.pending` | select, insert |
| `human.wake_stage` | none |

The role cannot change or remove history, a decision or the facts a task was opened with, and it cannot release a
decision's wake-up. Releasing it (update of `human.pending`, insert into `human.wake_stage`) belongs to a separate
dispatcher role, which has no template yet because no dispatcher runs in production.

This is an additive template. The service also uses tables of other features. Their privileges are approved and managed
separately, and a role without them cannot open, change or close a task:

| Table | Needed for |
|---|---|
| `task.instance`: select, and update of one column to be allowed to lock the row | the workflow that waits, and who started it |
| `inbox.delivery`: select, and update of one column to be allowed to lock the row | the registered wait |
| `inbox.wait_profile`: select | the wait's route and event type |
| `identity.instance_authority`, `identity.delegation_grant`: select | the agent that acts in the workflow |
| `audit.event`, `audit.head_log`: select, insert | the audit event of every change |

The template creates no credentials, removes no earlier or inherited grants and selects no datasource. Use a distinct,
non-owner, non-elevated role and check its effective permissions in the actual deployment.

`HumanTaskRolesTest` applies this exact template and the privileges above to a fresh restricted role on real PostgreSQL. It
opens, routes, decides, reads and closes tasks with that role, and shows that the database refuses everything else. That
test does not prove deployed permissions.
