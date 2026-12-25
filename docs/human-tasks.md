# Human tasks (WP-106, WP-109)

**Status:** Active, with the limits in section 12 · **Code:** `oa-runtime`, package `io.github.bassemzohdy.openworkflow.agentic.runtime.human` · **Requirements:** [M05](requirements/README.md), with parts of M11 and M15 · **Decision:** [ADR 0029](adr/0029-decide-human-tasks-in-one-durable-service.md) · **Schema:** migrations V77.12, V77.14 and V77.16

A human task is a question that a workflow asks a person and then waits for. This document describes who may answer it, what is stored, and what happens when something fails.

| Part | State |
|---|---|
| Assign, delegate, reassign, escalate, withdraw, approve and reject over HTTP | Active in `app-runtime` |
| Access policy, separation of duties, history and audit of every change | Active |
| Closing tasks that are overdue or that no workflow waits for | Active |
| Opening the task when a workflow comes to an approved step | Active |
| Continuing the workflow after an approval, stopping it after a rejection, also after a restart | Active |
| Escalating a task that nobody decides in time | Active, for steps that are approved with a time for it |

Nobody is asked until a deployment approves a step (section 5). The shipped example `research-and-approve` still waits for another event, so it does not ask through this service.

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

These facts are fixed when the task opens: the wait, who started the work (the initiator), the agent that acts for them, the text, the risk tier, the separation of duties, the risk policy, the escalation path, the time for an escalation and the due time.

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

A task has `escalatesAt` if the platform will give it to somebody else at that time (section 7). It is null if that will not happen.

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

## 5. Asking a person in a workflow

Two things are needed: a step in the workflow definition that waits, and its approval in the configuration.

### The step in the definition

```yaml
do:
  - approval:
      listen:
        to:
          one:
            with:
              type: io.openworkflow.human.decision.v1
      timeout:
        after: PT8H
  - carryOut:
      call: http
      # ...
```

The output of the step is a list with one entry: `outcome` (`APPROVE` or `REJECT`), `decisionId`, `taskId` and `waitDigest`. The next step reads the outcome as `${ .[0].outcome }`. The comment and the person's name are not in it; they stay in the task's records.

A step like this can be in a loop, in a parallel branch, in a reusable function and in a `try`. When a loop or a retry comes to it again, that is a new question with a new task. These rules keep it reliable:

| Rule | If not |
|---|---|
| It listens to **one** event, without `foreach`, and names only the type and, if you like, the source `urn:openworkflow:human-decision` | The application does not start, or the step fails when it begins |
| No `try` around it limits the time of its attempts (`limit.duration` or `limit.attempt.duration`). Use the `timeout` of the step | The step fails when it begins |
| Its time limit is well above `agentic.persistence.commit-timeout` (30 seconds by default), because a decision needs that much time before the limit to reach the workflow | Nobody is asked, and the log has a warning |
| It is not in a sub-workflow (`run: workflow`) | Nobody is asked, and the log has a warning |

No published event can answer the question, whatever its type and source. Only a recorded decision does.

### Its approval in the configuration

The deployment lists the steps that may ask a person, and whom. A workflow that waits at any other step asks nobody: the log has a warning, and the workflow waits until its own time limit. A listed step that is incomplete or not valid stops the application from starting.

| Property under `agentic.human.steps.<name>` | Default | Meaning |
|---|---|---|
| `tenant`, `definition` (`namespace/name`), `definition-version`, `position` | required | The wait: whose workflow, and where it listens. The position is the engine's own, for example `do/1/approval` for the second task |
| `title`, `instructions` | required | What the person reads |
| `risk-tier` | required | `LOW`, `MEDIUM` or `HIGH`; recorded and given to the access policy |
| `policy-id`, `policy-version` | required | The approved risk policy behind the tier and the separation; recorded with the task |
| `separation` | `INITIATOR_MUST_NOT_ACT` | Or `NONE` |
| `assignee` | none | User id of the person who gets the task; without one it opens unassigned |
| `escalation-path` | none | User ids in order, at most 16 |
| `escalate-after` | none | How long somebody can have the task before the platform gives it to the next person on the path: 1 second to 30 days, and less than `due-in`. Without it only people escalate |
| `due-in` | `PT24H` | 1 second to 30 days. The task is due earlier if the workflow stops waiting earlier (section 7) |
| `on-rejection` | `STOP` | What a rejection does. `STOP` cancels the workflow. `CONTINUE` lets it go on with the outcome `REJECT`, which its definition must then tell from an approval |

| Other property | Default | Meaning |
|---|---|---|
| `agentic.human.policy-folder` | `policy/human-tasks` | Classpath folder of the access policy. Without a usable policy every request is refused with 503 |
| `agentic.human.sweep-cron` | `0 * * * * ?` | When ended tasks are closed, and undecided ones escalated |
| `agentic.human.wake-interval` | `PT2S` | How often decisions are looked up that another replica recorded, 100 milliseconds to 1 minute. One recorded by the same process is delivered at once |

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

## 7. Opening, escalating and closing

As soon as a workflow comes to an approved step, the platform registers its wait and opens the task, both in one transaction. The initiator and the agent come from the instance's own records, everything else from the approved step.

If the configured person may not hold the task, it opens unassigned and the log has a warning. **User ids are not checked against a directory**, because the platform has none. A task for a mistyped id waits until someone reassigns it.

**When a task is due.** The earliest of these counts:

- `due-in` of the approved step;
- the time limit of the step, or of a step around it, less `agentic.persistence.commit-timeout`;
- `agentic.reconciler.wait-deadline` (24 hours by default), after which the platform ends every wait. A longer `due-in` has no effect without a longer value there.

In the last two cases the task is due a little earlier still, by a tenth of the time but at most a minute, so that a decision in the last moment can reach the workflow.

**When nobody decides.** With `escalate-after`, a task that has not changed for that long goes to the next person on the escalation path who may hold it. An open task that nobody has taken does too.

- The time starts again with every change, so everyone who gets the task has all of it. But the task never escalates at or after its due time. If it is due too early from the beginning, for example because the step has a short time limit, the log has a warning.
- The previous holder can no longer decide it. The history says `ESCALATED` with the platform as the actor.
- When nobody is left on the path, the task stays where it is until it is due.
- **Nobody is notified.** The next person sees the task in their list.
- The time is fixed when the task opens. Tasks that were opened without one, also those from before V77.16, are escalated by people only.

**A scheduled sweep does both**, one run at a time across all replicas: it sets overdue tasks to `EXPIRED` and tasks that no workflow waits for to `CANCELLED`, and then escalates. If it is late, for example because the application was down or stopped in the middle of a sweep:

- Closing late does no harm, because such a task cannot be decided anyway.
- An escalation comes later too, and one step at a time: the next person still has the full time. An overdue task is closed, not escalated.

**Withdrawing a task and letting it expire do not wake the workflow.** It keeps waiting until the time limit of its own step. Give the step a `timeout`, and handle the timeout error in a `try` if the workflow should ask again or go another way.

## 8. The decision reaches the workflow

A recorded decision is delivered to the one step that asked, at once by the process that recorded it. In a deployment with several replicas, the one that runs the workflow finds it within `agentic.human.wake-interval`.

| Decision | Effect |
|---|---|
| Approved | The step completes and the workflow goes on, once |
| Rejected, `on-rejection` is `STOP` | The workflow is cancelled in the name of the person who rejected, with the reason `human.task.rejected` in its history. A `try` in the definition cannot prevent it |
| Rejected, `on-rejection` is `CONTINUE` | As an approval, with the outcome `REJECT` |

**A decision is delivered once, or not yet.** Its row in `human.pending` starts as `BLOCKED`. To release it, the process must hold the lease of the waiting step, and the wait must be live. The database checks both again, together with the event, which carries ids and the outcome only. The workflow's checkpoint shows that the decision has arrived. An attempt that fails is repeated after 30 seconds, when its lease has ended, with a warning in the log.

**An approval does not replace the authority of the workflow.** If the delegation grant that the workflow runs under has ended, the decision waits until a person renews it ([identity.md](identity.md), section 5). A rejection stops the workflow without a grant.

**After a restart** the workflow waits again and everything goes on where it was:

- An open question keeps its task, its holder and its due time. The engine starts the time limit of the step again, so the workflow can go on waiting for up to that long after its task has expired.
- A decision that had not arrived is delivered. If the old process died while it was delivering it, that takes about half a minute, until the lease of that attempt has ended.
- A question whose time passed meanwhile is asked again, with a new task.

**A decision that comes too late.** Nobody can decide a task after its due time. A decision can still miss its workflow, for example when the process was down until the step's time was over. Then an approval has no effect, and after the restart the person is asked again. A rejection stops the workflow if it is still running, also with `CONTINUE`.

## 9. Storage and permissions

| Table | Content |
|---|---|
| `human.task` | One row per task. Only version, status, assignee and escalation level ever change |
| `human.transition` | The history: one row per version, never changed |
| `human.decision` | At most one per task, never changed |
| `human.pending` | Whether each decision has been released to its workflow |
| `human.wake_stage` | The event, wait and lease that a released decision was bound to |

The database checks the rules again at commit. It refuses a version without its history row and audit event, a decision without its completed task, an initiator or agent that differs from the instance's records, a skipped version, and any change of history, and an escalation by the platform before the approved time. A write that bypasses the service therefore cannot move a task unnoticed.

[deploy/human-task-roles.md](../deploy/human-task-roles.md) has the grants for a restricted database role.

Rows are never deleted or redacted. Titles, instructions, comments, reasons and user ids stay until a retention rule for these tables exists. None is defined yet.

## 10. Audit, metrics and traces

Every change writes one audit event on the chain `human`, in the same transaction: `human.decision.recorded` for a decision, `human.task.<kind>` for everything else, for example `human.task.reassigned` ([audit.md](audit.md), section 9b). It names the task, version, status, people and actor. It never contains the title, instructions, comment or reason. The policy enforcement point also writes `policy.decision` for every request it judged, refusals included.

One chain serves all tenants, so human task changes commit one after the other across the deployment.

| Signal | Name | Labels |
|---|---|---|
| Metric (counter) | `agentic.human.actions` | `action`, `outcome` |
| Span | `oa.human-task.action` | `oa.human-task.schema`, `oa.human-task.action`, `oa.human-task.outcome` |

- `action` is `decide`, `claim`, `assign`, `reassign`, `delegate`, `escalate`, `cancel`, `get`, `list`, `history`, `open` or `close`. `auto_escalate` is an escalation by the platform. `wake` is the delivery of a decision to its workflow, `stop` is what a rejection does to it.
- `outcome` is `recorded`, `replayed`, `read` or `unchanged` for work that succeeded, and `invalid`, `denied`, `not_found`, `conflict`, `unavailable`, `unauthorized` or `error` for work that did not. `open` with `denied` means that a workflow waits at a step that nobody approved. `wake` with `unchanged` means that the workflow could not go on yet.

Neither carries a person, task, tenant or text.

## 11. Tests

| Test | Proves |
|---|---|
| `HumanTaskApiTest` (app-runtime) | Acceptance T02 over real HTTP with verified tokens, the bundled policy and PostgreSQL: the initiator and the agent cannot approve by any route, a colleague can; every step is authorized, recorded and audited; reads, paging and error answers; a decision that another replica recorded |
| `HumanTaskDecisionTest` | Refused callers change nothing; policy denial, failure, timeout and audit failure; facts, authority or due time that change during the policy call; concurrent decisions; exact repeats; lost commit reply; process exit after the commit |
| `HumanTaskRoutingTest` | Every routing action, who may get a task, escalation, withdrawal |
| `HumanTaskReadTest` | Who sees which tasks |
| `HumanTaskWorkflowTest` (app-runtime) | Real workflows over HTTP: approval, rejection, asking again after a timeout, parallel questions, withdrawn tasks, steps that nobody approved, and cancellations that race with decisions |
| `HumanTaskEscalationTest` (app-runtime) | A real workflow whose question goes to the next person by the schedule of the application and is decided there, and one that nobody decides at all |
| `HumanTaskRestartTest` (app-runtime) | A crash of the real application while questions are open and decisions are on their way; the next start continues all of them, and escalates what was due meanwhile |
| `WaitingStepsTest`, `GovernedListensTest` | Which steps can wait for a person and until when, with the real engine |
| `HumanTaskLifecycleTest` | Opening, reopening after a restart, due times, the sweep; escalations by the platform: the order, the full time for each person, who is skipped, two sweeps at once, a decision at the same time |
| `HumanTaskSchemaTest` | The database refuses forged, skipped, incomplete and late writes, and errors do not carry the refused row |
| `HumanWakeStageTest`, `HumanWakeCheckpointTest` (app-runtime) | Releasing and delivering a single decision, with failures and process crashes at chosen points |
| `HumanTaskRolesTest` | The permission template, on a restricted role |
| `HumanTaskStepsTest`, `HumanTaskTelemetryTest`, `HumanTaskChangeTest`, `HumanDecisionTest` | Settings, signals and contracts |

## 12. Limits and open points

**Limits**

- A step in a sub-workflow cannot ask a person: the platform's registry does not know the sub-workflow's instance.
- While another parallel branch is running, only the step's own time limit ends its wait. `agentic.reconciler.wait-deadline` counts for a workflow as a whole, when all of it waits. So give a question in a parallel branch a `timeout`.
- One thread per process opens tasks and delivers decisions, one after the other.
- If the process stops in the moment in which a rejected workflow is being stopped, the instance becomes `CANCELLED` after the next start
  ([lifecycle.md](lifecycle.md), section 9.14). With several replicas it can stay `CANCEL_REQUESTED` (WP-109). It does not go on in either
  case.

**Not built:** telling people that they got a task; a retention rule; a user directory; an approver inbox (WP-603).

**For the product owner.** The code uses the first choice in each row until these are confirmed:

| Question | Now |
|---|---|
| Scope names | `human-task:decide`, `human-task:route`, `human-task:cancel` |
| May an initiator withdraw a task they may not decide? | Yes, with `human-task:cancel` |
| Which scope takes a task (`CLAIM`)? | `human-task:route`, so someone with only `human-task:decide` has to be given their tasks |
| Who reads what? | As in section 2 |
| Who approves the risk policy that a step names? | Nobody checks it: its id and version are recorded as configured |
| Does a rejection stop the workflow? | Yes, unless the approved step says `CONTINUE` |
