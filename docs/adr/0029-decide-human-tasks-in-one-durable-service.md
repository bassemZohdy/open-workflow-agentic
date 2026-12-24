# ADR-0029: Decide human tasks in one durable service and keep the wake-up blocked

**Status:** Proposed; implemented for people's actions, opening and closing. Delivery of the wake-up is not activated, and the product-owner questions at the end are open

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

1. **One service makes every change a person asks for.** `HumanTaskService` decides, routes, withdraws and reads. `HumanTaskLifecycle` does what the platform does by itself: open and close. The REST resource only translates. The prototype classes are replaced, not kept beside it.
2. **Retained facts, not the request, are judged.** Initiator and agent come from the instance registry and its grants; risk tier, separation and escalation path come from an approved step. A request names only an id, a version, an action and, where it applies, a target person and a text.
3. **No lock while the policy is asked.** The facts are read, judged, and compared again under lock in the writing transaction. Any difference refuses the request.
4. **A person's change, its history row and its audit event commit together.** For a decision, so do the decision and its wake-up. The database repeats these rules at commit, so that a bug or a direct write cannot get around them.
5. **The caller's request id makes a repeat safe.** The same id with the same content returns the first receipt; with other content it conflicts. A lost reply is answered with 503, and repeating the request tells the outcome.
6. **The worker rule goes by id within the instance.** The agent of the instance's first or current grant, everyone who received a part of one of them, and a non-person that started the instance are judged as what they are there, whatever their token says. The rule does not reach beyond that instance.
7. **The risk policy and the access policy are recorded separately.** The task keeps the approved policy that set its tier and separation. Each change records the access policy that allowed it. They are two policies with two owners, so they are not compared.
8. **A committed decision does not wake a workflow.** Its wake-up starts `BLOCKED` and is released only for a live wait, by the current owner of the workflow task.
9. **Nobody is asked by accident.** Only a workflow wait with an approved step gets a task. The default is separation of duties, no assignee and no escalation.

## Consequences

- An approval is refused in cases where it might have been fine, for example when someone reassigns the task and back during the policy call. The caller reads the task again and repeats.
- All human changes commit one after the other, because they share one audit chain. That fits the pace of people. It would not fit bulk changes.
- Cancelling a task or letting it expire leaves the workflow waiting until its own timeout. A workflow that needs an answer about that must have one.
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

## Open

For the product owner: the scope names; whether an initiator may withdraw a task that they may not decide; which scope claims a task; who may read; and who approves the risk policy that a step names. [Human tasks](../human-tasks.md), section 12, lists what the code does until then.

Not decided here: how a running workflow registers its wait and opens the task, how the wake-up is delivered in production and after a restart, escalation by timer, and retention.
