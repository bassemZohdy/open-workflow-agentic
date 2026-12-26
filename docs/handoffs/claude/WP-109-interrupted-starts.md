# WP-109 handoff: a start that a crash interrupts is finished

Status: implemented and author-checked for one replica. No independent review. WP-109 stays partial. The behaviour is described in
[lifecycle, 9.15](../../lifecycle.md), the reasons in
[ADR 0032](../../adr/0032-start-an-interrupted-workflow-again-only-if-the-engine-had-not-begun-it.md). The area belongs to GPT in the
execution plan; the work crossed areas under the delivery agreement.

## Why

While events were sent to an application that was stopped at random, some accepted workflows ended as `FAILED` although nothing was wrong
with them. The crash had come after the engine's id was recorded and before the engine stored anything. A little later in a start the same
crash left a row that said `RUNNING` for ever. Both can happen with every start, also over the API.

## Changed

- Migration **V77.17** adds `task.instance.engine_start`. No new rights are needed: the application role already updates this table.
- `JdbcInstanceStore.replace` writes `PREPARED` when the engine's id is recorded for a `STARTING` row.
- `EngineEndWriter` is now `EngineStateWriter`. It writes `STARTED` in the transaction of the engine's first record. It refuses this record if
  the workflow has begun or ended elsewhere (`LateBeginningException`); the commit gate then holds only this workflow.
- `WorkflowEngine.prepareAgain` prepares a workflow under an id that it already has (`InterruptedStart`). `startRestored` starts it, so a
  start and an end exclude each other as before.
- `Reconciler.startAgain` is used for `STARTING`, `RUNNING` and held rows. `recover` now also skips the waiting times for a `RUNNING` row.
- New fault point `before-first-record` for `agentic.dev.fault.crash-at`.

## Changed tests

- `ReconcilerRepairTest.aStartingRowTheEngineNeverHeardOfIsFailedAfterTheLimit` expected the old behaviour. It is replaced by
  `aStartThatACrashInterruptedIsRepeated`, `aStartThatIsInterruptedEachTimeIsGivenUp` and
  `aWorkflowThatTheEngineMayHaveBegunIsNotStartedAgain`.
- `LifecycleRecoveryIT.aKillBetweenTheRegistryRowAndTheEngineStartIsRepairedByTheReconciler` is now
  `aKillBeforeTheEngineHasBegunTheWorkflowIsRepairedByTheReconciler` and runs for three fault points instead of one.
- `EngineEndMigrationTest` wrote rows into an old schema with the present store, which writes the new column when it records the engine's
  id before a start. It uses SQL instead.

## Tests

| Case | Test |
|---|---|
| The packaged application stops after the insert, after the engine's id and before the first record, and is started again | `LifecycleRecoveryIT` |
| Each step runs once, the engine's records are written, a second repair does nothing | `InterruptedStartTest` |
| The first record and the mark share one transaction; the registry says `RUNNING` before | `InterruptedStartTest` |
| The workflow has begun or ended elsewhere while this process was paused, or ends in the same moment | `InterruptedStartTest` |
| The engine takes the former id, and prepares nothing without the definition or if it stores no records of it | `PreparedAgainTest` |
| Interrupted every time; waiting times; no authority; several replicas; no definition; cancelled meanwhile | `ReconcilerRepairTest` |
| Nothing is started again if the engine may have begun the workflow | `ReconcilerRepairTest`, `InterruptedStartTest` |
| Upgrade of a database with live workflows | `EngineStartMigrationTest` |

To check these tests, 32 deliberately broken versions of the code were run against them. 30 were noticed at once. The other two showed that
`ReconcilerRepairTest` did not check the waiting time of a held workflow, nor that a cancelled start is not counted in the audit. It does
now, and all 32 are noticed.

## For the work on several replicas

`agentic.reconciler.multi-replica=true` turns the repetition off. The refusal of a late beginning holds with several replicas, too. An owner
lease has to show that no other replica is about to start the workflow; the conditions are in `Reconciler.repairStarting` and
`repairRegistryRow`.

## Not done

- Several replicas.
- Workflows that a version before V77.17 prepared are treated as before: `FAILED` after the last attempt, or an audit row once an hour.
- Nothing decides about a `RUNNING` row whose engine records were lost after the workflow had begun. An operator sees `instance.absent` and
  can cancel it.
