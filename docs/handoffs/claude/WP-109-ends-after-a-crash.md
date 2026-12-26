# WP-109 handoff: every workflow gets its end, also after a crash

Status: implemented and author-checked for one replica. No independent review. WP-109 stays partial. The behaviour is described in
[lifecycle, 9.14](../../lifecycle.md), the reasons in
[ADR 0030](../../adr/0030-record-the-end-of-a-workflow-with-the-deletion-of-its-engine-records.md). The area belongs to GPT in the
execution plan; the work crossed areas under the delivery agreement.

## Why

Random crashes during WP-106 showed a rejected workflow that stayed `CANCEL_REQUESTED` for ever. A test that stops the application at the
different points of a cancellation and a completion then showed the other gaps: without the change, nine of its ten workflows kept a wrong
status or stayed in the engine. The tenth was not cancelled and went on as it should.

## Changed

- Migration **V77.15** adds `task.instance.engine_end`. No new rights are needed: the application role already updates this table.
- `EngineStateWriter` (first called `EngineEndWriter`) replaces the JPA writer in `CheckpointingHandlersProducer`. It records the end with
  the deletion of the engine's records.
- `WorkflowEngine.end` ends a workflow that was not started in this process (`RestoredWorkflowInstance.end`). It shares its claim with
  `startRestored`, so only one of them takes effect. `EngineLaunch.discard` uses it too. Before, the engine refused to discard a prepared
  workflow, and it stayed in memory until the next restart.
- `Reconciler`:
  - completes rows from the recorded end (repair kind `end`), before any other rule;
  - ends cancelled workflows that the engine has not started or does not hold;
  - removes ended workflows that a restart has brought back (`engine.leftover`);
  - goes on with the next workflow if one repair fails (`failed` in its report). Before, one failing repair ended every pass at the same
    place, so the rows after it were never repaired.
- `EngineStatusSync`: a `FAULTED` status that was only read does not decide a requested cancellation. This held for `polled` only, and now
  holds for `adopted` too.

## Changed tests

- `FakeEngine` accepted a cancellation of a workflow that was not started. The real engine refuses it, which is why no test showed the
  fault. The fake now behaves like the real one. Two tests of `ReconcilerRepairTest` expect an end without a start instead of a cancel:
  `waitExpiringDuringResumeEpochWriteIsNotResumed` and `lifetimeExpiringDuringResumeEpochWriteIsNotResumed`.
- `aCancelTheEngineNoLongerHoldsWaitsForItsReport` is replaced by
  `aCancelledWorkflowThatMayHaveEndedOrRunElsewhereWaitsForItsReport` and `aCancelledWorkflowThatWasNotStartedAgainIsEnded`.
- The four cancellation scenarios of `LifecycleRecoveryIT` ran with the test-only reader and the proposed schema V81. They now run the
  application as it ships. `committedPendingCancellationReceiptSurvivesProcessLoss` is now
  `aCancellationThatOnlyTheEngineKnowsSurvivesProcessLoss`.

New: `CancelRestartTest`, `RecordedEndTest`, `EndWithoutStartTest`, `EngineEndMigrationTest` and six more tests in `ReconcilerRepairTest`.

## For the work on several replicas

- `agentic.reconciler.multi-replica=true` turns off everything that ends a workflow without a start. `Reconciler.isOnlyHere` is the one place
  where an owner lease has to be asked instead.
- The recorded end holds with several replicas too. It also keeps a replica from going on with a workflow that another one has ended.
- `CancellableRestoredWorkflowInstance`, `CancellablePersistenceReader`, `PendingCancellationReceiptWriter`,
  `PendingCancellationReceiptRecovery` and `db/proposed/V81` are unchanged. The owner-lease tests and the Kubernetes experiments use them.
  With one replica nothing needs them any more.
- `CancellableRestoredWorkflowInstance` can be cancelled before its start, so `FlowWorkflowEngine.end` leaves it alone. At first it did not:
  after a failed removal the same pass of the reconciler removed the records a second time, and the registry could show the end before the
  receipt was stored. The application does not use this class. The fault showed in a full build, as a test that failed now and then
  (`reconcilerReissuesFailedCancellationAndObserverConfirmsIt`). The test now counts the removals and fails on the old code each time.

## Not done

- Several replicas, role grants and T12: see the remaining tasks of WP-109. Escalation timers have a [handoff of their own](WP-109-escalation-timers.md).
- An overdue wait that the engine could not restore still becomes `FAILED`.
- **Rolling update:** the version before V77.15 does not record ends. It must be stopped before the new one starts.
