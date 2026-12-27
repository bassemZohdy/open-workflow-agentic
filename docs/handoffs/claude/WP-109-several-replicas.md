# WP-109 handoff: several replicas share the workflows of one database

Status: implemented and author-checked. No independent review. WP-109 stays partial. The behaviour is described in
[lifecycle, 9.22](../../lifecycle.md), the reasons in
[ADR 0042](../../adr/0042-only-the-process-that-holds-a-workflow-goes-on-with-it.md).

## Changed

- Migration **V77.24** adds `task.runtime_process` (one lease for each process) and `task.instance.holder`. The application role needs
  `select`, `insert`, `update` and `delete` on the new table.
- `WorkflowHolders` renews the lease and decides claims. `Holders` is its interface for the reconciler; without records it behaves as before.
- `CheckpointLock` is the lock that every checkpoint takes already, now in a class of its own. A claim takes it too, without waiting.
- `CancellationAwareJpaOperations` checks the holder after it has this lock (`HeldElsewhereException`). `PersistenceCommitGate` holds only
  this workflow then. The removal of the records of a lost workflow counts as done, because they belong to the other process.
- `EngineStateWriter` writes the holder with the engine's first record.
- `StepRecordingOperations.scanAll` restores only what this process may take.
- `Reconciler.here` takes a workflow over and restores it (`WorkflowEngine.restore`). `lostWorkflows` ends what another process has taken
  (`WorkflowEngine.abandon`).
- `EngineStatusSync` and `JdbcInstanceStore.replace` refuse what the engine of a former holder reports.

An engine that wraps another one has to pass `restore` and `abandon` on. The test engine did not at first, and workflows were given back
again and again. The log now tells when a replica cannot go on with a workflow.

## Tests

| Case | Test |
|---|---|
| Rules for claims, also of eight processes at once, and while the holder stores something | `WorkflowHoldersTest` |
| One of two replicas is killed. Before that, nobody takes its workflow, although several leases pass | `LifecycleRecoveryIT` |
| One of two replicas is paused, loses its workflow, comes back and gets the event first | `LifecycleRecoveryIT` |
| With one replica, a new process replaces an old one that still runs | `LifecycleRecoveryIT` |
| A replica is lost while workflows wait for a person and for a time limit. An answer over the other replica reaches the one that runs the workflow, and an answer after the loss is carried out once (T12) | `HumanTaskFailoverTest` |
| 200 workflows wait for a silent service. One process is killed, or silently loses its connection to the database, or both lose it | `ReplicaLoadTest` |

`ReplicaLoadTest` came later (WP-110) and failed at first. A lost process still held locks in the database, because the server did not notice
the loss: `RuntimeProcess` names the sessions, and `WorkflowHolders.endLostSessions` ends them. And it called services although it could
not record the answers: `WorkflowHolders.mayCall` closes the queue of `ServiceCalls`. With 150 workflows on each process, a takeover took 10
to 12 seconds with a lease of 5 seconds. A process that was lost or cut off had 22 calls repeated, two cut off together 59.
In the CI it was 89 once, with 80 allowed. The bound was wrong: an answer frees its place before it is recorded, so new calls begin until the first
checkpoint fails. The test now lets each process find out about the loss with one answer, before the service answers all others.

Two deliberately broken versions are noticed: one without the check in checkpoints, in which the old process deletes the records of the
workflow, and one that takes workflows although the lease is valid.

## Not done

- Kubernetes, node loss and replicas with different releases are not tested.
- With several replicas, a workflow that another one runs as a step is not restored.
- The draft of a lease for each workflow (`db/proposed/V82`, `WorkflowOwner*`) is still in the repository and not connected.
