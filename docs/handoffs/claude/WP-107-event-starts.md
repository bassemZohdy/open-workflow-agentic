# WP-107 handoff: events start workflows

Status: implemented and author-checked for single events. No independent review. WP-105 and WP-107 stay partial. The behaviour is described in
[lifecycle, 12.6](../../lifecycle.md), the reasons in
[ADR 0033](../../adr/0033-start-one-workflow-per-approved-event-in-the-name-of-a-service.md). The area belongs to GPT in the execution plan; the
work crossed areas under the delivery agreement.

## Changed

- `EventStartResource` receives the events (`POST /events`). `EventStarts` checks them and starts the workflow, and `StartRoutes` holds what the
  deployment has approved (`agentic.events.starts`).
- `InstanceService.start` has a second form for a start that somebody other than the owner caused. The history names the producer, with the
  reason `start.event`.
- `JdbcEventInbox.receipt` finds the workflow of an earlier event. The inbox keeps the event under the correlation `(start)`. No step can have
  this name, and no producer can be approved for it.
- The bundled event policy has a second rule (`events.start-scoped-producer`), so its version and hash are new.
- A start is refused if its input has a number that is out of range, such as `1e999`, also over the API (400). Before, the registry stored the
  text "Infinity", and the workflow would have found that text after a restart.
- No migration, no new database rights.

## Answers to the intake

The [intake](../gpt/WP-107-event-start-intake.md) lists the evidence that a start by an event needs.

| Needed | Where |
|---|---|
| Redelivery, concurrent duplicates | `EventStartWorkflowTest.anEventThatComesOftenStartsOneWorkflow` (twelve senders at the same time), `EventStartsTest.theSameEventNeverStartsASecondWorkflow` |
| Restart, lost reply | `ExternalEventRestartTest`: the process halts in the middle of 16 starts. The next one gets all 16 events again, and each has one workflow that runs to its end. `EventStartWorkflowTest.anInterruptedStartIsFinishedAndTheEventFindsItsWorkflow` |
| Changed content, tenant or route under the same identity | `EventStartsTest.theSameEventNeverStartsASecondWorkflow`, `aProcessThatWasFasterDecides`, `anEventThatWasUsedForSomethingElseStartsNothing`, `theSameIdFromAnotherSourceIsAnotherEvent`; `EventStartWorkflowTest.theSameEventOfAnotherTenantIsAnotherEvent`. A changed route is no conflict: ADR 0033, rule 3 |
| Unknown or unapproved source, type or producer; malformed event; policy, audit or definition not available | `EventStartsTest`, `EventStartWorkflowTest.nothingElseStartsAWorkflow`, `EventIngressUnavailablePolicyTest`: no instance and no stored event |
| Token expires while policy, audit or database block | `EventStartsTest.theRightToStartIsJudgedAgainAfterEveryDelay` |
| Crash on each side of the commit | Before: `EventStartWorkflowTest.theEventAndItsWorkflowAreStoredTogetherOrNotAtAll`. After: `ExternalEventRestartTest`, and `LifecycleRecoveryIT` for each point of the start itself |
| Real PostgreSQL and engine | All `app-runtime` tests above |

A delegated grant cannot be used for such a start, because nobody is there who could give it. The provider evidence of a real identity provider is
the same as for the other events: the opt-in Keycloak classes do not cover this endpoint.

43 versions of the new code with one deliberate mistake each were tested. 36 made a test fail at once. The other seven were noticed after
tests had been added or made stricter:

- an event that belongs to another tenant, or that has the same id but another source;
- a caller that acts for somebody else;
- a repeat that comes while no workflow can be started;
- an event that another process had stored a moment before, with other content (two versions);
- a shipped policy that lets producers of events for running workflows start new ones. The code would still have refused them.

## The earlier prototype

`EventStartBinding`, `JdbcEventStartBinding`, the proposed migration V83 and their tests are not needed any more. The key of the instance, the stored
event and the audit trail hold what they would have held. They are unchanged and still not connected. Whoever removes them should keep the number V83
reserved.

## For operators

- Give the producer the scope `oa.events.start`. The approval alone is not enough.
- A deployment with its own event policy folder needs a rule for these starts ([policy.md](../../policy.md)).
- Stop old processes before the approval changes. Until then an event can start the old version in one process and the new one in another. It never
  starts both.

## Not done

- One workflow for several events, choosing the definition by the data, and changing the data on the way.
- A check at the start of the process that every approved definition is deployed. The first event shows it.
- Commit-time authority. The token is judged for the last time right before the start, as for a start over the API, and again before the answer.
  A receipt is also judged inside its transaction (remaining task 3 of WP-107).
