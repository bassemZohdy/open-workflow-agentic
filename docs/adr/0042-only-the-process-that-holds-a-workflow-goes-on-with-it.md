# ADR-0042: Only the process that holds a workflow goes on with it

**Status:** Proposed; implemented

**Date:** 2026-12-26

**Owners:** WP-109 (timers, deadlines and failover); extends [ADR 0019](0019-how-workflow-instances-are-started-queried-cancelled-and-resumed.md), [ADR 0030](0030-record-the-end-of-a-workflow-with-the-deletion-of-its-engine-records.md) and [ADR 0032](0032-start-an-interrupted-workflow-again-only-if-the-engine-had-not-begun-it.md)

## Context and observed evidence

The engine keeps a workflow in the memory of one process and restores all stored workflows when a process starts. It does not know other processes. If two of them share a database:

1. **Both restore the same workflows**, and the reconciler of each one starts them. The steps then run twice.
2. **Nobody takes over.** If one process is lost, its workflows wait until some process is started again.
3. **Nobody can judge.** A workflow that this process does not hold may run in another one. So `agentic.reconciler.multi-replica=true` turned off everything that ends or repeats a workflow by itself (ADR 0030, rule 6; ADR 0032, rule 5).

A process that was only paused, or could not reach the database for a while, is a case of its own. It comes back and goes on as if nothing had happened, although another one has taken its workflows.

The repository has an unused draft for this: one lease for each workflow (`db/proposed/V82`), renewed by a pool of workers.

## Decision

1. **Each process has one lease** (`task.runtime_process`). It renews the lease every third of `agentic.replicas.lease` (30 seconds by default). Only the clock of the database counts.
2. **The registry shows which process holds a workflow** (`task.instance.holder`). This is written in the transaction of the engine's first record, or when a process takes the workflow over.
3. **A workflow is taken over only from a process that is gone:** it has stopped, its lease has expired, or it was replaced. One statement in the database decides, so only one of several gets the workflow. The new holder restores it from the engine's records and goes on as after a restart, with a higher resume epoch.
4. **Every checkpoint checks the holder in its own transaction**, under the lock of the workflow that it takes anyway. A takeover needs the same lock, so none comes between the check and the commit. A process that has lost a workflow can store nothing for it, whatever it still believes. Its steps never continue, its other workflows go on, and the reconciler removes the lost workflow from its memory. What its engine reports about it does not count.
5. **An expired lease alone loses nothing.** If nobody took the workflows in the meantime, the process renews its lease and goes on. While the database is away, nobody can renew. So a process whose own lease had expired leaves the others the time of one more lease before it takes their workflows.
6. **With one replica, a new process does not wait.** It declares all others ended when it starts. If the old one still runs, it can no longer store anything, and says so in the log.
7. **With several replicas** (`agentic.reconciler.multi-replica=true` in all of them), the rules for ends and interrupted starts now hold, too, for the workflows that a process holds. A workflow that nobody holds yet is left alone for `agentic.reconciler.start-stale-after`, because another process could be about to begin it.
8. **A replica gives back what it cannot restore**, for example because it does not have the definition. Another one can then try.
9. **A process without a valid lease begins no calls of services.** After it has renewed an expired lease, it first stops the workflows that it lost.
10. **The others end the database sessions of a lost process that still hold locks.** Each session has the name of its process. A process that only came back later loses these sessions, and may need a restart because of that.
11. **A process that lost a checkpoint lets its lease expire** if there can be others. It cannot go on with its workflows until it is restarted.

Rules 9 to 11 and the second part of rule 5 come from a test in which two processes carry 200 to 300 workflows. When one of them silently lost its connection, two workflows stayed blocked: the server kept its session, with the lock of a call that waited for its answer. The same process made more than a hundred calls for which it could record no answer, and the other one made all of them again.

## Consequences

- The workflows of a lost process go on after at most the lease and one pass of the reconciler: about a minute with the defaults. After an orderly stop it is one pass.
- A step that was running at the loss runs again, as after a crash. Calls of services stay safe through the effect ledger and its keys (ADR 0036, ADR 0040). A paused process can still finish a call that it had begun, but not record the step.
- Each checkpoint reads one more row, by an index. The lease costs one small update for each process and ten seconds.
- A process that cannot reach the database for longer than the lease loses its workflows to others that can.
- All replicas need the same database user, because otherwise they cannot end the sessions of each other.
- All replicas need the same setting. A process that is started without it replaces all others.

## Alternatives

- **One lease for each workflow** (the draft). With 10,000 waiting workflows and a lease of 30 seconds this is about 1,000 updates per second only for renewals. It would allow to move single workflows between processes, which nobody needs now.
- **A leader that runs everything.** The other replicas would not share the load, and the takeover needs the same protection.
- **Flow's lease extension for Kubernetes** (`experiments/wp109-kubernetes`). It binds failover to one platform, and does not stop a paused process from writing.
- **Locks of a database session.** They end with the connection, also when only a connection pool renews it, and do not show who holds what.

## Open

- A workflow that another one runs as a step has no row in the registry. With several replicas it is not restored; the step of the outer workflow runs again and starts a new one.
- Workflows are not moved from a busy replica to an idle one.
- The lease has a default, not a measured value. The product owner can decide how fast a failover must be.
- The draft of the lease for each workflow stays in the repository until its removal is approved.
