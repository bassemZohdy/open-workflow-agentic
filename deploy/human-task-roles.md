# Human task permissions

Apply migration V77.16 first. Replace `__HUMAN_TASK_ROLE__` in
[human-task-grants.sql](sql/human-task-grants.sql) with the approved role identifier, then apply it as the migration
owner. The role opens, escalates and closes tasks, runs the human task API and delivers decisions to their workflows
([human tasks](../docs/human-tasks.md)). The runtime has one datasource, so this is the role of the runtime.

| Table | Permission |
|---|---|
| `human.task` | select, insert, and update of `version`, `status`, `assignee_id` and `escalation_level` only |
| `human.transition`, `human.decision` | select, insert |
| `human.pending` | select, insert, and update of `wake_state` only |
| `human.wake_stage` | select, insert |

The role cannot change or remove history, a decision or the facts a task was opened with. It can mark a decision as released to
its workflow, but only once, together with the matching event, and while it owns the step that waits. The database checks this.

This is an additive template. The service also uses tables of other features. Their privileges are approved and managed
separately, and a role without them cannot open, change or close a task, or release a decision:

| Table | Needed for |
|---|---|
| `task.instance`: select, and update of one column to be allowed to lock the row | the workflow that waits, and who started it |
| `inbox.delivery`: select, insert, update of `state` | the registered wait |
| `inbox.wait_profile`, `inbox.signal`: select, insert | the wait's route and event type, and the decision's place in the inbox |
| `inbox.message`: select, insert, update of `data_json` | the event that carries the decision |
| `inbox.task_claim`: select, insert, update of `owner`, `epoch` and `expires_at` | the lease of the waiting step |
| `identity.instance_authority`, `identity.delegation_grant`: select | the agent that acts in the workflow |
| `audit.event`, `audit.head_log`: select, insert | the audit event of every change |

After the release, the runtime hands the event to the workflow, records the checkpoint and acknowledges it, or it cancels the
workflow. That needs the runtime's usual privileges on the registry, the inbox, the outbox and the workflow engine's tables, see also
[checkpoint audit permissions](checkpoint-audit-roles.md). To restore any workflow, the runtime reads `human.task` and `human.decision`.

The template creates no credentials, removes no earlier or inherited grants and selects no datasource. Use a distinct,
non-owner, non-elevated role and check its effective permissions in the actual deployment.

`HumanTaskRolesTest` applies this exact template and the privileges above to a fresh restricted role on real PostgreSQL. It
opens, routes, escalates, decides, reads, releases and closes tasks with that role, and shows that the database refuses everything else. It does
not cover what follows the release, and it does not prove deployed permissions.
