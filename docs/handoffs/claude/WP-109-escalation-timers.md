# WP-109 handoff: human tasks escalate by timer

Status: implemented and author-checked. No independent review. WP-109 stays partial. The behaviour is described in
[human tasks](../../human-tasks.md), sections 5 and 7, and the reasons are rule 14 of
[ADR 0029](../../adr/0029-decide-human-tasks-in-one-durable-service.md). The area belongs to GPT in the execution plan; the work crossed
areas under the delivery agreement.

## Changed

- New setting `agentic.human.steps.<name>.escalate-after`. It needs an `escalation-path` and has to be shorter than `due-in`; otherwise the
  application does not start. Without it nothing changes: only people escalate.
- Migration **V77.16** adds `human.task.escalate_after_ms` and lets the platform write an `ESCALATED` version. No new rights are needed.
  At commit the database refuses an escalation by the platform that comes before the approved time, after the due time, or without a step
  forward on the path.
- `HumanTaskLifecycle.escalateUndecided` does the work, one task in each transaction. `HumanTaskSweepJob` runs it after `closeEnded`. One of
  them can fail without keeping the other from running.
- `HumanTaskStore.escalation` finds the next person, for people and for the platform.
- `HumanTaskStore.lock` takes the lock first and reads the task in a second statement. A single statement that has waited for the lock sees
  the new version of the task but not its new history row, and the time of the next escalation comes from that row.
- The HTTP API shows `escalatesAt` in each task. The metric `agentic.human.actions` has the new action `auto_escalate`.

## Decisions that nobody has confirmed

- The time counts from the last change of the task. So everyone who gets it has all of the time, also after a reassignment by a person.
- A sweep moves a task one step, however late it is. After an outage the next person still has the full time.
- An open task that nobody has taken escalates too.
- When nobody is left on the path, the task stays with its last holder until it is due.

## Tests

| Case | Test |
|---|---|
| Order, full time for each person, people who may not hold the task, the initiator where the step allows it | `HumanTaskLifecycleTest` |
| Two sweeps at once; a decision and a sweep at the same time; a task that a person passes on after the sweep found it | `HumanTaskLifecycleTest` |
| Too early, without a timer, not a step forward; a changed interval | `HumanTaskSchemaTest`, `HumanTaskRolesTest` |
| The schedule of the application and a real workflow | `HumanTaskEscalationTest` |
| The time passes while the application is down | `HumanTaskRestartTest` |
| `escalatesAt` over HTTP | `HumanTaskApiTest` |

42 changed copies of the new code were each noticed by a test. Eleven of them only after I had added tests or made them stricter:
`HumanTaskSchemaTest` checked no more than the error code, which a missing history row gives as well. Each of its cases now names the rule
that refuses the write, also the ones from WP-106. All these rules were in place.

## For operators

- **Nobody is notified.** The next person sees the task in their list. Until people can be told, choose a time that fits how often they look.
- Tasks that were opened before V77.16, or without the setting, are escalated by people only. A new setting counts for tasks that open after
  the restart.
- The sweep runs once a minute by default (`agentic.human.sweep-cron`), so an escalation comes up to a minute late.

## Not done

- `escalatesAt` can name a time although only the id of an agent that worked on the instance is left on the path. The platform then leaves
  the task where it is. The rule about agents needs the grants of the instance, which a list does not read for each task.
- Telling people that they got a task.
- Several replicas run one sweep at a time through db-scheduler, and the database admits one change per version. No test has run the sweep in
  two processes.
