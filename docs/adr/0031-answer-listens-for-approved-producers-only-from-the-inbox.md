# ADR-0031: Answer listens for approved producers only from the inbox

**Status:** Accepted by the owner on 2027-01-02; implemented for listens to one, any and all of several events

**Date:** 2026-12-25

**Owners:** WP-107 (event correlation and inbox); completes [ADR 0025](0025-acknowledge-inbox-delivery-only-after-durable-checkpoint.md) and uses the leases of [ADR 0026](0026-share-event-task-ownership-and-fence-checkpoints.md)

## Context and observed evidence

The platform received events from outside, checked their producers and stored them. Nobody brought them to a workflow. A running workflow could only listen to the engine's own events. Four observations in the pinned engine rule out the simple ways to connect the two:

1. **The engine's broker is a broadcast in memory.** A published event reaches every step in the process that listens for its type, whatever the tenant or the instance. If nobody listens at that moment, it is lost.
2. **A listening step leaves nothing in the engine's records.** After a restart it waits again from the beginning. An event that it had got but not completed with is unknown.
3. **A definition names no address for an event.** It has types and filters. A producer has to say which instance and which wait it means, also before the step waits.
4. **The checkpoint counts as time of the step.** If the step's time limit passes while its completion is recorded, the workflow takes the way of a timeout although the record says "completed".

## Decision

1. **The approval decides who answers.** If the deployment approves a producer for a definition and an event type, only the inbox answers the listens of this definition for this type. The configured transport keeps all others.
2. **Producers address a step by its name.** The correlation in the address of the event is the name of the step. Each run of the step takes the next event in the order of receipt.
3. **A step takes an event only when it can use it.** The filters are evaluated as the engine does it, before anything is recorded. The wait is then recorded together with its event. A step that only waits needs no row.
4. **The events of a step are delivered together.** `all` gets one event for each filter, in the order of receipt. `any` gets the one that was received first. One lease covers the step, and one checkpoint commits the completed step with the proof for each event.
5. **The next run takes over what an earlier one did not use.** The same transaction closes the wait of the earlier run, so a late checkpoint of that run is refused.
6. **What cannot be kept is refused.** `foreach`, `until`, `all` with several filters for one type, and the other cases in [lifecycle, 12.2](../lifecycle.md) fail the step when it begins to wait. They need the group records of WP-107, which are not connected yet. Since [ADR 0041](0041-collect-events-until-another-one-comes.md) a step can listen `until` another event comes or a condition holds.
7. **The end of a time limit is kept free.** An event is not delivered in the last tenth of the limit (at least 1 second, at most the commit timeout), and a checkpoint that comes later than half of that is rolled back.
8. **An event for a workflow that has ended is refused** with 410 instead of being stored. This also holds while the workflow is being cancelled and after its wait deadline.
9. **One thread per process delivers**, for the workflows that this process runs. The receipt wakes it at once. It also looks regularly, because another process can have received the event.

## Consequences

- An event has its effect on the workflow once, also when the process stops at any moment. Effects outside the platform still need the effect ledger of WP-108.
- Approving a producer changes the listens of the definition: events that are published to the engine itself no longer reach them. This is intended. It also has to be remembered when a producer is approved for a definition that runs already.
- The names of waiting steps become part of the interface to producers. Whoever renames a step has to change the approval too.
- An approval holds for the life of the process. To withdraw it, the process has to be restarted. Events of this producer that no workflow has used until then are not used any more, also if a step had taken them already.
- A waiting step needs a time limit of several seconds. With one second or less it never gets an event. If a checkpoint was committed in time but the workflow cannot go on before the limit, the process stops, because nobody knows which way the workflow goes. Half a second is left for this if the limit is 10 seconds or shorter.
- The retention time no longer applies to an event that a step has taken. The step has 30 days to use it. Its content stays in the database until a retention rule for used events exists.
- The engine's own transport is no way around the approval, but only for the approved types. A definition that listens for other types still trusts everybody who can publish to that transport.

## Alternatives not taken

| Alternative | Why not |
|---|---|
| Publish each stored event to the engine's broker | It reaches the steps of all tenants, is lost if nobody listens, and gives no proof that a workflow used it |
| Give each listen a correlation name of its own in the definition | One more name to keep in step with the approval. The name of the step is there already, and a producer can know it before the workflow starts |
| Record each wait when the step begins to wait | It costs a row for each run of each step, also without an event, and each run that gives up would have to close its row |
| Evaluate the filters when the event arrives, in the process that received it | That process may not run the workflow, and filters can use the workflow's data |
| Change the engine's timer so that it stops when the checkpoint begins | The timer is internal to the pinned engine and starts for every kind of step |
| Answer late events with 202 | The producer would never learn that no step can take the event |
| Deliver on several threads | One thread keeps the order and needs one connection. It was fast enough in the measurement in [lifecycle, 12.2](../lifecycle.md). The leases allow more later |

## Open

For the product owner: confirm that producers address steps by name (rule 2), that an approval takes the listen away from the engine's transport (rule 1), and the answer to late events (rule 8).

Not decided here: `foreach` and `until`, events that start a workflow ([ADR 0033](0033-start-one-workflow-per-approved-event-in-the-name-of-a-service.md)), resolving an event by hand, and how long the content of used events is kept.
