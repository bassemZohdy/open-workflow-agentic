# Human tasks (WP-106)

**Status:** Partly active, see the table below · **Code:** `oa-runtime`, package `io.github.bassemzohdy.openworkflow.agentic.runtime.human` · **Requirements:** [M05](requirements/README.md), with parts of M11 and M15 · **Decision:** [ADR 0029](adr/0029-decide-human-tasks-in-one-durable-service.md) · **Schema:** migration V77.12

A human task is a question that a workflow asks a person and then waits for. This document describes who may answer it, what is stored, and what happens when something fails.

| Part | State |
|---|---|
| Assign, delegate, reassign, escalate, withdraw, approve and reject over HTTP | Active in `app-runtime` |
| Access policy, separation of duties, history and audit of every change | Active |
| Closing tasks that are overdue or that no workflow waits for | Active |
| Opening the task of a waiting workflow | Implemented and tested, but **nothing in the application calls it yet** |
| Waking the workflow after a decision | **Not active.** The decision is stored together with a wake-up that stays blocked |
| Escalation by timer | Not implemented (WP-109) |

So today no workflow creates a human task by itself, and a recorded decision does not continue a workflow.

## 1. The model

A task belongs to one wait of one workflow instance: one occurrence of a `listen` task. An occurrence has one task for good, also when a restart registers the wait again.

| Status | Meaning | Can become |
|---|---|---|
| `OPEN` | Nobody holds the task | `IN_PROGRESS`, `CANCELLED`, `EXPIRED` |
| `IN_PROGRESS` | One person holds it | `IN_PROGRESS` with another person, `COMPLETED`, `CANCELLED`, `EXPIRED` |
| `COMPLETED` | That person approved or rejected | nothing |
| `CANCELLED` | It was withdrawn, or the workflow no longer waits | nothing |
| `EXPIRED` | Its due time passed | nothing |

Every change makes the next version of the task, with one history row and one audit event.

These facts are fixed when the task opens: the wait, who started the work (the initiator), the agent that acts for them, the text, the risk tier, the separation of duties, the risk policy, the escalation path and the due time.

## 2. Who may do what

| Action | Scope | Task must be | Rule |
|---|---|---|---|
| Approve, reject | `human-task:decide` | `IN_PROGRESS` | Only the person who holds the task |
| `CLAIM` | `human-task:route` | `OPEN` | The caller takes it |
| `ASSIGN` | `human-task:route` | `OPEN` | Names a person |
| `REASSIGN` | `human-task:route` | `IN_PROGRESS` | Names another person |
| `DELEGATE` | `human-task:route` | `IN_PROGRESS` | Only the person who holds the task; names another person |
| `ESCALATE` | `human-task:route` | `OPEN`, `IN_PROGRESS` | Goes to the next person on the approved path who may hold it |
| `CANCEL` | `human-task:cancel` | `OPEN`, `IN_PROGRESS` | Withdraws the task |
| Read | any of the three | any | `human-task:decide` alone shows only the tasks the caller holds; the other two show all tasks of the tenant |

In addition, for every action:

- The caller must present a verified token of a person who acts for themselves. Delegated tokens and development headers are refused.
- A caller only reaches tasks of their own tenant. A task they may not see is the same as none: 404.
- A closed or overdue task accepts nothing.
- The access policy must allow it ([policy.md](policy.md)). The bundled one is `policy/human-tasks/human-tasks.cedar`. It can only narrow the rules above.

The actor and the tenant always come from the token. A request body cannot name them.

## 3. Separation of duties

**The person who started the work** is the owner in the instance registry. With `INITIATOR_MUST_NOT_ACT`, the default, they can neither decide nor route the task, and nobody can give it to them. They can still withdraw it if they hold `human-task:cancel`. A step can be approved with `NONE`; then the initiator may act like anyone else.

**Whoever did the work without being a person** never decides, routes, withdraws or gets the task, whatever the separation says. That is:

- the agent of the grant that the instance started under or runs under now;
- every agent that received a part of such a grant;
- a service, workflow or agent that started the instance itself.

They are refused by what their token says they are, and also by their id. The second check matters because a token without the `sub_kind` claim counts as a person ([identity.md](identity.md), section 10). It covers only the instance that the task belongs to. A tenant-wide rule would be unsafe: any user can name any id as the agent of a grant, and could lock a colleague out that way.

The separation comes from the approved step (section 5). It is stored with the task and does not change afterwards.

## 4. HTTP API

| Request | Result |
|---|---|
| `GET /human-tasks?mine=&status=&cursor=&limit=` | The tasks the caller sees, in creation order, without instructions and decisions |
| `GET /human-tasks/{id}` | One task with its instructions, escalation path and decision |
| `GET /human-tasks/{id}/history?cursor=&limit=` | One entry per version, oldest first |
| `POST /human-tasks/{id}/decision` | Approve or reject |
| `POST /human-tasks/{id}/actions` | `CLAIM`, `ASSIGN`, `REASSIGN`, `DELEGATE`, `ESCALATE` or `CANCEL` |

```json
{ "decisionId": "01JFVZ6H3W0Q8N5T2R7K4M9XEC", "expectedVersion": 1, "outcome": "APPROVE", "comment": "Checked against the contract." }
{ "requestId": "01JFVZ7B5D1E9P3S6V8Y2A4CGH", "expectedVersion": 0, "action": "ASSIGN", "assignee": "user-2", "reason": "Knows this customer." }
```

`decisionId` and `requestId` are ULIDs that the caller creates. `expectedVersion` is the version the caller saw. `comment` (16,384 characters) and `reason` (1,000) are optional. Only `ASSIGN`, `REASSIGN` and `DELEGATE` take an `assignee`.

A change answers 200 with a receipt: `taskId`, `requestId`, `version`, `result`, `status`, `assignee`, `recordedAt` and `replayed`. **Repeating the same request is always safe.** It returns the first receipt with `replayed: true` and changes nothing. The same id with other content is 409.

| Status | Meaning |
|---|---|
| 400 | The request is not valid; nothing was changed |
| 401 | No usable credential, or the token ended during the request |
| 403 | The caller may not do this |
| 404 | No such task for this caller |
| 409 | The task, its wait or the request id no longer fits; read the task again |
| 503 | The answer is not known now; repeat the same request |

Errors are RFC 9457 problem documents.

## 5. Approved steps

The deployment lists the workflow waits that need a person. Without a step, no task opens. A step that is incomplete or not valid stops the application from starting.

| Property under `agentic.human.steps.<name>` | Default | Meaning |
|---|---|---|
| `tenant`, `definition` (`namespace/name`), `definition-version`, `position` | required | The wait: whose workflow, and where it listens. The position is the engine's own, for example `do/1/approval` for the second task |
| `title`, `instructions` | required | What the person reads |
| `risk-tier` | required | `LOW`, `MEDIUM` or `HIGH`; recorded and given to the access policy |
| `policy-id`, `policy-version` | required | The approved risk policy behind the tier and the separation; recorded with the task |
| `separation` | `INITIATOR_MUST_NOT_ACT` | Or `NONE` |
| `assignee` | none | User id of the person who gets the task; without one it opens unassigned |
| `escalation-path` | none | User ids in order, at most 16 |
| `due-in` | `PT24H` | 1 second to 30 days; the wait's own deadline applies when it is earlier |

| Other property | Default | Meaning |
|---|---|---|
| `agentic.human.policy-folder` | `policy/human-tasks` | Classpath folder of the access policy. Without a usable policy every request is refused with 503 |
| `agentic.human.sweep-cron` | `0 * * * * ?` | When ended tasks are closed |

## 6. How a change is made

1. The caller is verified. Development headers and delegated tokens stop here.
2. An exact repeat returns the first receipt, after checking that the stored rows and the audit event still agree with it.
3. The task is read, and the policy enforcement point judges the stored facts. It records its decision. No database lock is held meanwhile.
4. One transaction locks the instance, the wait and the task. If any judged fact has changed, the request is refused. Otherwise it writes the new version, the history row and the audit event, and for a decision also the decision and its blocked wake-up.
5. Before the commit, the token and the due time are checked again. The database checks at commit, by its own clock, that the workflow still waits and that a decision is in time.
6. The token is checked once more before the answer.

| What goes wrong | Answer | Stored |
|---|---|---|
| The policy denies | 403 | The refusal in the audit trail |
| The policy engine fails or is late, or its audit event cannot be written | 503 | No change |
| The task is reassigned, closed or overdue while the policy is asked | 409 | No change |
| The token ends before the commit | 401 | No change |
| The token ends after the commit | 401 | The change. Repeating the request with a new token returns its receipt |
| The database fails, or its reply is lost | 503 | Not known. Repeating the request tells it |
| Two different requests at the same time | One 200, one 409 | One change |
| The process dies | No answer | All of the change or nothing |

## 7. Opening and closing

`HumanTaskLifecycle.open(wait)` opens the task of a registered wait. It has no endpoint. The wait's route must be `human:<task id>` and its event type `io.openworkflow.human.decision.v1`. The initiator and the agent come from the instance's own records, everything else from the approved step.

If the configured person may not hold the task, it opens unassigned and the log has a warning. **User ids are not checked against a directory**, because the platform has none. A task for a mistyped id waits until someone reassigns it.

A scheduled sweep, one run at a time across all replicas, sets overdue tasks to `EXPIRED` and tasks that no workflow waits for to `CANCELLED`. A late sweep does no harm: such a task cannot be decided anyway.

**Cancelling a task and letting it expire do not wake the workflow.** It keeps waiting until the timeout of its own `listen` task.

## 8. The decision and its wake-up

A committed decision is not permission to wake a workflow. Its row in `human.pending` starts as `BLOCKED`. `HumanWakeStage` can release it only while the wait is live and for the current owner of the workflow task, and the wake-up event carries ids only, not the decision's text. `HumanWakeDispatcher`, `HumanWakeRegistrations` and `HumanWakeRecovery` deliver it to the one waiting listener, also after a restart.

These parts are tested together with the real engine, including process crashes, but no component of the application uses them yet ([handoff](handoffs/gpt/WP-106-targeted-human-dispatch.md)).

## 9. Storage and permissions

| Table | Content |
|---|---|
| `human.task` | One row per task. Only version, status, assignee and escalation level ever change |
| `human.transition` | The history: one row per version, never changed |
| `human.decision` | At most one per task, never changed |
| `human.pending` | The wake-up of each decision |
| `human.wake_stage` | The receipt, wait and task owner a released wake-up was bound to |

The database checks the rules again at commit. It refuses a version without its history row and audit event, a decision without its completed task, an initiator or agent that differs from the instance's records, a skipped version, and any change of history. A write that bypasses the service therefore cannot move a task unnoticed.

[deploy/human-task-roles.md](../deploy/human-task-roles.md) has the grants for a restricted database role.

Rows are never deleted or redacted. Titles, instructions, comments, reasons and user ids stay until a retention rule for these tables exists. None is defined yet.

## 10. Audit, metrics and traces

Every change writes one audit event on the chain `human`, in the same transaction: `human.decision.recorded` for a decision, `human.task.<kind>` for everything else, for example `human.task.reassigned` ([audit.md](audit.md), section 9b). It names the task, version, status, people and actor. It never contains the title, instructions, comment or reason. The policy enforcement point also writes `policy.decision` for every request it judged, refusals included.

One chain serves all tenants, so human task changes commit one after the other across the deployment.

| Signal | Name | Labels |
|---|---|---|
| Metric (counter) | `agentic.human.actions` | `action`, `outcome` |
| Span | `oa.human-task.action` | `oa.human-task.schema`, `oa.human-task.action`, `oa.human-task.outcome` |

- `action` is `decide`, `claim`, `assign`, `reassign`, `delegate`, `escalate`, `cancel`, `get`, `list`, `history`, `open` or `close`.
- `outcome` is `recorded`, `replayed`, `read` or `unchanged` for work that succeeded, and `invalid`, `denied`, `not_found`, `conflict`, `unavailable`, `unauthorized` or `error` for work that did not.

Neither carries a person, task, tenant or text.

## 11. Tests

| Test | Proves |
|---|---|
| `HumanTaskApiTest` (app-runtime) | Acceptance T02 over real HTTP with verified tokens, the bundled policy and PostgreSQL: the initiator and the agent cannot approve by any route, a colleague can; every step is authorized, recorded and audited; reads, paging and error answers |
| `HumanTaskDecisionTest` | Refused callers change nothing; policy denial, failure, timeout and audit failure; facts, authority or due time that change during the policy call; concurrent decisions; exact repeats; lost commit reply; process exit after the commit |
| `HumanTaskRoutingTest` | Every routing action, who may get a task, escalation, withdrawal |
| `HumanTaskReadTest` | Who sees which tasks |
| `HumanTaskLifecycleTest` | Opening, reopening after a restart, due times, the sweep |
| `HumanTaskSchemaTest` | The database refuses forged, skipped, incomplete and late writes, and errors do not carry the refused row |
| `HumanWakeStageTest`, `HumanWakeCheckpointTest` (app-runtime) | Releasing and delivering a wake-up with the real engine, including process crashes |
| `HumanTaskRolesTest` | The permission template, on a restricted role |
| `HumanTaskStepsTest`, `HumanTaskTelemetryTest`, `HumanTaskChangeTest`, `HumanDecisionTest` | Settings, signals and contracts |

T02 covers who may approve. It does not cover the wake-up: in these tests the wait is registered and the task opened by the test, because the application does not do that yet.

## 12. Open points

**Not built:** registering the wait and opening its task from a running workflow; delivering the wake-up, also after a restart; a database role for that dispatcher; escalation timers (WP-109); a retention rule; a user directory; an approver inbox (WP-603).

**For the product owner.** The code uses the first choice in each row until these are confirmed:

| Question | Now |
|---|---|
| Scope names | `human-task:decide`, `human-task:route`, `human-task:cancel` |
| May an initiator withdraw a task they may not decide? | Yes, with `human-task:cancel` |
| Which scope takes a task (`CLAIM`)? | `human-task:route`, so someone with only `human-task:decide` has to be given their tasks |
| Who reads what? | As in section 2 |
| Who approves the risk policy that a step names? | Nobody checks it: its id and version are recorded as configured |
