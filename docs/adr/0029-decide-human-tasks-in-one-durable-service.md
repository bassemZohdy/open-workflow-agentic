# ADR-0029: Decide human tasks in one durable service and release each decision to one waiting step

**Status:** Proposed; implemented. The product-owner questions at the end are open

**Date:** 2026-12-24

**Owners:** WP-106 (human task service); consumers are WP-109, WP-208 and WP-603

## Context and observed evidence

M05 asks for durable and auditable assignment, delegation, reassignment, decision and escalation, with a separation of duties that follows an approved risk policy. Consequential agents must not approve their own work.

Before this decision the repository had contracts (`HumanDecision`, `HumanActionFacts`), a policy enforcement point for human actions, and tested building blocks that deliver a stored decision to one waiting listener. The human tables existed only as SQL in test resources. Three prototype classes wrote to them, no person could reach them, and nothing in production created a task.

Four facts shaped the design:

1. A policy decision takes time, and so does its audit event. A task can be reassigned, closed or overdue by the time the answer arrives.
2. A commit can succeed although its reply is lost.
3. A token without the subject-kind claim counts as a person. An agent's service account can therefore look like one.
4. Any user can create a delegation grant that names any id as its agent. Being named in a grant proves nothing outside the instance that runs under it.

## Decision

1. **One service makes every change a person asks for.** `HumanTaskService` decides, routes, withdraws and reads. `HumanTaskLifecycle` does what the platform does by itself: open, escalate and close. The REST resource only translates. The prototype classes are replaced, not kept beside it.
2. **Retained facts, not the request, are judged.** Initiator and agent come from the instance registry and its grants; risk tier, separation and escalation path come from an approved step. A request names only an id, a version, an action and, where it applies, a target person and a text.
3. **No lock while the policy is asked.** The facts are read, judged, and compared again under lock in the writing transaction. Any difference refuses the request.
4. **A person's change, its history row and its audit event commit together.** For a decision, so do the decision and its wake-up. The database repeats these rules at commit, so that a bug or a direct write cannot get around them.
5. **The caller's request id makes a repeat safe.** The same id with the same content returns the first receipt; with other content it conflicts. A lost reply is answered with 503, and repeating the request tells the outcome.
6. **The worker rule goes by id within the instance.** The agent of the instance's first or current grant, everyone who received a part of one of them, and a non-person that started the instance are judged as what they are there, whatever their token says. The rule does not reach beyond that instance.
7. **The risk policy and the access policy are recorded separately.** The task keeps the approved policy that set its tier and separation. Each change records the access policy that allowed it. They are two policies with two owners, so they are not compared.
8. **A committed decision does not wake a workflow by itself.** Its wake-up starts `BLOCKED` and is released only for a live wait, by the current owner of the workflow task.
9. **Nobody is asked by accident.** Only a workflow wait with an approved step gets a task. The default is separation of duties, no assignee and no escalation.
10. **The listener of a human wait never goes to the event bus.** The engine's event consumer keeps it apart, in the process that runs the workflow (`GovernedListens`). `HumanTaskWaits` opens its task and hands it the decision. So no published event can answer a question, whatever its type and source.
11. **A rejection stops the workflow, unless the approved step says otherwise.** A definition that forgets to look at the outcome must not carry out rejected work. With `CONTINUE` the definition gets the outcome and has to tell the two apart. A rejection that can no longer reach its step stops the workflow in any case. An approval that can no longer reach its step has no effect.
12. **A repeated step is a new question.** Loops, retries and a question that ran out get a new task and a new wait. After a restart, a question that can still be answered keeps its task.
13. **Unsupported definitions fail early.** A listen for a human decision that the platform cannot answer exactly once stops the application or fails its step. A step that nobody approved, that has too little time or that is in a sub-workflow asks nobody, and the log says so.
14. **Time moves a task up the approved path, if the step says so** (WP-109). The time is approved with the step and counts from the last change of the task, so each person has all of it. A late sweep moves a task one step, not several. The database refuses an escalation by the platform that comes too early or leaves the path. No timer is stored: the history says when the time began.

## Consequences

- An approval is refused in cases where it might have been fine, for example when someone reassigns the task and back during the policy call. The caller reads the task again and repeats.
- All human changes commit one after the other, because they share one audit chain. That fits the pace of people. It would not fit bulk changes.
- Cancelling a task or letting it expire leaves the workflow waiting until its own timeout. A workflow that needs an answer about that must have one.
- A decision needs time to reach its step, so a task is due some time before the step gives up (at least `agentic.persistence.commit-timeout`). A step with a shorter time limit cannot ask a person.
- The event carries the outcome but neither the comment nor the person. A definition that needs them has to read the task.
- One attempt owns the waiting step for 30 seconds, and its lease is not given back after a failure. That excludes a second delivery, and it is why a repeated attempt comes half a minute later.
- One thread per process opens and delivers. It is enough for the pace of people and keeps the order simple.
- A repeat of a recorded request is answered without a new policy decision, but it needs the scope of the action and an unchanged stored result.
- The rules exist twice, in Java for clear answers and in the database as the last line. Both have tests, and both must change together.
- Task text and people's comments stay in the `human` schema. No retention rule covers them yet.

## Alternatives not taken

| Alternative | Why not |
|---|---|
| Hold the task lock while the policy is asked | A slow policy engine would block the task, the instance and the wait |
| Let the policy engine alone enforce separation | A deployment's own rule could then forget it. The policy can only narrow the built-in rules |
| Refuse everyone who is an agent anywhere in the tenant | One user could lock a colleague out by naming them in a grant |
| Require the deciding policy to be the policy named by the task | The first prototype did. It ties every open task to one access-policy version, so an update of the access rules would strand them |
| Wake the workflow in the deciding transaction | The listener may live in another process, and only its checkpoint proves that the decision arrived (ADR 0025, ADR 0026) |
| Publish the decision as an ordinary event | Any listener with a matching filter would get it, more than once after a restart, and anyone who can publish could forge an approval |
| Let every rejection continue with its outcome | The default would then depend on each definition checking it. The first one that does not would carry out rejected work |
| Keep the deadline open for a decision that was recorded in time | The rule for event waits would then differ from the one for human waits, and an approval could be carried out long after its time limit |

## Open

For the product owner: the scope names; whether an initiator may withdraw a task that they may not decide; which scope claims a task; who may read; who approves the risk policy that a step names; and whether a rejection stops the workflow. [Human tasks](../human-tasks.md), section 12, lists what the code does until then.

Not decided here: how people learn that they got a task, questions from sub-workflows, and retention.
