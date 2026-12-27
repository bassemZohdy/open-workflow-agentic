# ADR-0030: Record the end of a workflow with the deletion of its engine records

**Status:** Proposed; implemented for one replica

**Changed by:** [ADR 0042](0042-only-the-process-that-holds-a-workflow-goes-on-with-it.md). With several replicas, rule 6 now applies only to workflows that another replica holds.

**Date:** 2026-12-24

**Owners:** WP-109 (timers, deadlines and failover); extends [ADR 0019](0019-how-workflow-instances-are-started-queried-cancelled-and-resumed.md)

## Context and observed evidence

ADR 0019 records `CANCELLED` only when the engine reports it, and leaves the rest to the reconciler. It has no rule for a requested cancellation whose report never comes.

A test stopped the application at the different points of a cancellation and started it again. Seven of eight cancelled workflows stayed `CANCEL_REQUESTED` for ever, and the engine kept the records of the eighth. A completed workflow stayed `RUNNING`. The causes:

1. **Two transactions.** The engine deletes its records of a workflow in one transaction, and the registry is told in another one, before or after it. A crash in between, or a registry that cannot be written at that moment, leaves the registry behind. Then nothing says any more whether the workflow completed, failed or was cancelled.
2. **A refused cancellation.** The engine cancels only what it has started. After a restart it holds each workflow without starting it, and it refuses to cancel one that waits for its authority, is past its deadline or was cancelled before the crash.
3. **Workflows that the engine does not hold.** Their records are damaged, their definition is no longer deployed, or the crash came before the first record. No report can ever come.

Starting a workflow only to cancel it is no solution: a step could run that must not run any more.

## Decision

1. **The engine's records and the end change together.** The transaction that deletes the engine's records also writes how the workflow ended to its registry row (`task.instance.engine_end`), unless the row has its final status already. So there is always one of three things: the engine's records, the recorded end or the final status.
2. **The registry follows the recorded end.** The reconciler completes a row that is behind, with the usual history, outbox and audit rows. A requested cancellation can end as `COMPLETED` or `FAILED` this way, if that is what happened. The recorded end comes before every other rule, including a deadline that has passed since.
3. **A cancelled workflow that the engine has not started is ended without a start.** None of its steps runs, and nobody can start it afterwards. It is reported and recorded like any other cancellation. This also holds for a workflow that the engine does not hold, as long as no end is recorded: then it surely has not ended.
4. **A cancelled workflow whose definition is gone becomes `CANCELLED`.** It cannot go on without the definition.
5. **What the engine brings back after its end is removed.** If the registry has the end, the reconciler ends the workflow in the engine in the same way.
6. **Only one replica may decide by itself.** With `agentic.reconciler.multi-replica=true`, rules 3 to 5 are off. A workflow that this replica does not hold can run in another one. This needs the owner lease of WP-109.
7. **Workflows from before the migration keep their doubt.** They are marked `UNKNOWN`. If the engine holds one, it has not ended and rule 3 applies. If not, its end stays unknown and is audited.

## Consequences

- Cancelling a workflow takes effect at once, also in the time after a restart in which it has not gone on yet.
- After a restart, a cancelled workflow ends with the first pass of the reconciler, or with the first pass that comes `agentic.reconciler.cancel-reissue-after` (30 seconds) after the request if that is later.
- Each end costs one more update of the registry row, in a transaction that the engine makes anyway. If this update fails, the deletion is rolled back too, and the commit gate stops the process like after any other failed checkpoint. The next start brings the workflow back.
- The registry and the engine's records have to stay in the same database. They already had to for the consumption of events (ADR 0025).
- The version before this one must be stopped before the new one starts. It deletes the engine's records without recording the end.
- The buffer of unreported cancellations in `FlowEngineObserver` is no longer needed for correctness. It stays because it is quicker.
- The proposed receipt of a cancellation (`db/proposed/V81`) and its test-only reader are no longer needed for one replica. They stay as the base of the experiments with several replicas.

## Alternatives not taken

| Alternative | Why not |
|---|---|
| Write the final registry status in the engine's transaction | The status also needs its version, history and outbox rows, and the state machine has to be asked. A conflict with another writer would then fail the engine's checkpoint, which stops the process |
| A table of receipts, as proposed in V81 | It covers cancellations of restored workflows only. One more table would need its own retention and rights for what is one value of the registry row |
| Start the workflow and cancel it at once | Its first step could run after the deadline or without authority |
| Change the status of the held workflow and cancel it | The engine then still holds it, and a later start runs it. This was tried in an experiment of WP-109 |
| Set the row to `CANCELLED` after a time without a report | A workflow that completed would be called cancelled, and one that still runs elsewhere would be called ended |

## Open

For the owner of ADR 0019: confirm rules 3 and 4, which complete its section on cancelling.

Not decided here: the same rules with several replicas, and the records of workflows that the engine cannot read.
