# ADR-0032: Start an interrupted workflow again only if the engine had not begun it

**Status:** Proposed; implemented for one replica

**Changed by:** [ADR 0042](0042-only-the-process-that-holds-a-workflow-goes-on-with-it.md). With several replicas, rule 5 now applies only to workflows that another replica holds.

**Date:** 2026-12-25

**Owners:** WP-109 (timers, deadlines and failover); extends [ADR 0019](0019-how-workflow-instances-are-started-queried-cancelled-and-resumed.md)

## Context and observed evidence

ADR 0019 writes the registry row first and records the engine's id before the engine runs anything. The engine then stores its first record of the workflow in a transaction of its own, and runs no step before this record is committed.

The reconciler repaired a crash before the id, because it can still prepare the workflow, and a crash after the first record, because the engine then restores the workflow. Between them nothing is left but the id:

1. **The row says `STARTING`.** The reconciler had nothing to start. It counted three attempts and set the row to `FAILED`, although the start had been accepted and nothing was wrong with the workflow. A test that sends events while the application is stopped at random showed this.
2. **The row says `RUNNING`.** The engine reports this status before it stores anything. No later report came, and a running workflow has no deadline by default. So the row stayed `RUNNING` for ever, with one audit row per hour.

In both cases none of the workflow's steps has run. But the registry could not tell these workflows from others that the engine does not hold: their records are damaged or were deleted, and their steps have run.

## Decision

1. **The registry shows whether the engine has begun a workflow** (`task.instance.engine_start`). `PREPARED` is written together with the engine's id, and `STARTED` in the transaction of the engine's first record.
2. **Only a workflow that is `PREPARED` is started again.** The engine must not hold it, and no end may be recorded. It keeps its engine id, its definition version and its stored input, and starts from its first step. The resume epoch does not change.
3. **Every repeated start counts as an attempt**, also if it succeeds, because the start itself could be what stops the process. After `agentic.reconciler.start-max-attempts` the row becomes `FAILED`.
4. **Everything else keeps its doubt.** If the engine had begun the workflow, or if an earlier version prepared it, nobody can say which steps have run. A `STARTING` row is given up after the last attempt, and any other row is audited, as before.
5. **Only one replica may decide by itself.** With `agentic.reconciler.multi-replica=true` nothing is started again. Another replica could be about to start the workflow. This needs the owner lease of WP-109.

## Consequences

- An accepted start is finished after a crash at any point, with one replica. If the process stops again each time, the row says `FAILED` in the end.
- Each start costs one more update of the registry row, in a transaction that the engine makes anyway. If this update fails, the first record is rolled back too, and the commit gate stops the process like after any other failed checkpoint. The next process starts the workflow again.
- The registry and the engine's records have to stay in the same database, as for ADR 0030.
- The first pass that may start a workflow again comes `agentic.reconciler.start-stale-after` (60 seconds) after the last change of its row. An operator can ask for it at once.
- A workflow begins once, even if two processes with one-replica settings overlap and the first is paused for longer than that. The registry refuses a beginning if the workflow has begun or ended already. The paused process then does not go on with this workflow, and its others are not affected.
- Definitions whose persistence is turned off in the engine (`quarkus.flow.persistence.exclude-workflows`) are never started again: nothing would show that they have begun.

## Alternatives not taken

| Alternative | Why not |
|---|---|
| Start a workflow again if the engine has no record of it and no end is recorded | A record that was lost or deleted by hand looks the same. All steps would then run a second time |
| Give the workflow a new engine id | The recorded id is fixed. A late report under the first id would find no row, and the logs would name two workflows |
| Let the registry say `RUNNING` only after the first record | This helps with the second case only, and the registry would learn of every start later |
| Write the engine's first record together with its id | The engine would restore the workflow like any other. But the format of its records belongs to the engine |
| Leave it to the client, who can send the request again with a new key | The client has its answer already and does not look again. An event or a schedule that starts a workflow has nobody who could |

## Open

For the owner of ADR 0019: confirm rule 2, which completes its section on starting.

Not decided here: the same rules with several replicas.
