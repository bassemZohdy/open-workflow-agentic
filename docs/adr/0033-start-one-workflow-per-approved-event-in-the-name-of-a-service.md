# ADR-0033: Start one workflow per approved event, in the name of a service

**Status:** Accepted by the owner on 2027-01-02; implemented for single events

**Date:** 2026-12-25

**Owners:** WP-107 (event correlation and inbox) with WP-105 (lifecycle); uses [ADR 0019](0019-how-workflow-instances-are-started-queried-cancelled-and-resumed.md), [ADR 0031](0031-answer-listens-for-approved-producers-only-from-the-inbox.md) and [ADR 0032](0032-start-an-interrupted-workflow-again-only-if-the-engine-had-not-begun-it.md)

## Context and observed evidence

Only a caller of the API could start a workflow. Events could reach running workflows, but the inbox stores an event together with the instance that it is for. An event whose workflow does not exist yet had no place.

The pinned engine can start a workflow by itself when an event comes, if the definition has `schedule.on`. An experiment in the application showed:

1. The workflow started when another workflow of the same process emitted a fitting event with any source.
2. It exists in the engine only. The registry has no row for it, and nobody is its owner. No policy decision and no audit record belongs to it.
3. If the process is not running, the event is lost.

## Decision

1. **The deployment approves each start**: tenant, producer, source and type on one side, definition, version and owner on the other. The event cannot choose any of it. Two approvals for the same event stop the application at its start.
2. **One event starts one workflow.** An event is identified by tenant, source and id. The idempotency key of the instance is derived from them. The event is stored in the transaction that creates the instance.
3. **A repeat is judged by its content**, not by what is approved now. The same content gets the workflow of the first time, also if the approval names another version by then. Other content gets 409.
4. **The workflow runs in the name of a service** that the approval names. It has no delegated authority. The producer is recorded as the one who caused the start, in the history and in the audit trail.
5. **Starting needs its own right**: the scope `oa.events.start` and the policy action `OPERATION`. The right to send events to running workflows does not include it.
6. **The data of the event is the input**, unchanged. It has to be a JSON object.
7. **The producer repeats what was refused or uncertain, the platform finishes what was accepted.** 202 means that the event and its workflow are stored. If the process then stops, the reconciler starts the workflow.

## Consequences

- An accepted event has exactly one workflow, also after a crash and with several processes. That an interrupted start is finished without help holds for one replica (ADR 0032).
- No person is the initiator of such a workflow. The rule that the initiator does not decide keeps nobody away from its human tasks. If the source system knows the person who caused the event, the platform does not use that.
- A new version takes over with the next start of the process. Workflows that run already keep theirs.
- A definition that is approved but not deployed is noticed when its first event comes: the producer gets 503, and the log has an error.
- Bursts reach the limit for simultaneous starts. The producer has to repeat these events.
- The event is not a way to correct a workflow: sending the same id with better data is refused.

## Alternatives not taken

| Alternative | Why not |
|---|---|
| Let the engine start the workflows (`schedule.on`) | See the evidence above. Whoever can publish an event in the process could start a workflow, and nobody would answer for it |
| Let the event name the definition, for example in an extension attribute | The producer would decide what runs |
| Store the event first and let a worker start the workflow later | It would absorb bursts. But the inbox needs a second kind of row, and the producer gets 202 for events that can never start anything |
| Keep a table of its own that binds the event to the instance, as the proposed migration V83 does | The key of the instance, the stored event and the audit trail hold the same facts. Two records of one fact can disagree |
| Run the workflow in the name of the producer | The producer is an account of another system. As the owner it could withdraw human tasks, and a person who sends events would be excluded from deciding for no reason |
| Refuse a repeat after the approval has changed | The producer cannot know about the change. It would never learn what became of its event |

## Open

For the product owner: confirm that a repeat is judged by its content only (rule 3), and that these workflows run in the name of a service, so that nobody is excluded from their human tasks as the initiator (rule 4).

Not decided here: one workflow for several events. Starts at fixed times, and what happens to definitions that have a `schedule`: [ADR 0034](0034-start-workflows-at-fixed-times-only-from-approved-schedules.md).
