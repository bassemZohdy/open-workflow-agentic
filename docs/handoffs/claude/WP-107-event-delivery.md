# WP-107 handoff: external events reach their workflows

Status: implemented and author-checked for one replica, for steps that listen to one, any or all of several events. No independent review.
WP-107 stays partial and T13 stays `planned`. The behaviour is described in [lifecycle, 12.2 to 12.5](../../lifecycle.md), the reasons in
[ADR 0031](../../adr/0031-answer-listens-for-approved-producers-only-from-the-inbox.md). The area belongs to GPT in the execution plan; the
work crossed areas under the delivery agreement.

## Why

The platform stored the events of approved producers and answered 202, but no workflow ever got one. The parts for a safe delivery existed
(receipt, dispatch protocol, task lease, checkpoint proof), each with its own tests, and nothing connected them for external events.

## Changed

- `GovernedListens` is the engine's event consumer now. For each `listen` it decides who answers: a person, an approved producer
  (`ProducerBindings`) or the configured transport. It replaces `HumanWakeRegistrations`; `WaitingSteps` and `WaitingStep` hold the steps that
  wait, for people and for events alike.
- `EventWaits` works through the waiting steps on one thread, wakes up at each receipt and looks regularly. `TakenEvents` records which event a
  step has. `EventDelivery` takes the lease, reserves the deliveries and hands the events to the engine.
- `EventIngress` answers 410 for a new event whose workflow can no longer use it. `JdbcEventInbox.receive` decides that under the lock of the
  instance.
- `InboxCheckpointMarker` carries the time limit of the step. `InboxCheckpointJpaOperations` rolls back a checkpoint that comes too late for it
  (`OverdueCheckpointException`), and `PersistenceCommitGate` then holds only this run of the step. Human decisions have this protection too.
- A workflow in the status `RUNNING` can take an event, because another of its parallel steps may be waiting. Before, only `WAITING` counted.
- A checkpoint that finds its delivery taken over by the next run counts as too late. Before, it would have stopped the process.
- A cancellation that meets a delivery is no longer logged as an error.
- `WriteOnceHashFactory` inserts larger values directly instead of through the entity manager. The pool had warned at each of these checkpoints:
  the pinned module uses the entity manager after Hibernate has given its connection back. If the insert fails, the factory marks the transaction
  for rollback itself, because the container only logs what is thrown at that point.
- New setting: `agentic.events.delivery-interval`. No migration, no new rights.

## Proof for the cases of ADR 0025

| Case | Test |
|---|---|
| Receipt before registration | `ExternalEventWorkflowTest.anEventCanComeBeforeItsStep`; across a crash: `early` in `ExternalEventRestartTest` |
| Crash before the callback | `ExternalEventRestartTest`, points `RECEIVED`, `TAKEN` and `OWNED` |
| Crash after the callback, before the checkpoint | The same, point `HANDED_OVER`. Effects outside the platform are WP-108 |
| Checkpoint commit fails | `CheckpointLifecycleTest`, `SharedValuesTest`, and `InboxCheckpointFinalizerTest` for commits that come too late |
| Commit succeeds, acknowledgement fails | `ExternalEventRestartTest`, point `RECORDED` |
| Sequential loop restart | The same, `parcels`: the first of three rounds is over at the crash |
| Parallel positions | The same, `checks`: one of two parallel steps is done at the crash, the other one has just taken its event |
| Cancellation before the reservation | `ExternalEventWorkflowTest.aCancelledWorkflowDoesNotGoOn` and `aCancellationCanComeAtTheSameTimeAsTheEvent` |
| Failed compensation | Open |

`ExternalEventRestartTest` runs the application in two processes on one database. Triggers stop the first one at each point, and it halts while 24
more events are arriving. A run of a step that gave up before the crash (`half`) and a producer that is withdrawn between the two lives
(`withdrawn`) are in it too.

The requirements R1 and R3 of the [earlier handoff](WP-107.md) hold: deliveries run as `system:event-recovery` with an audit record for each
attempt, and the cancellation is checked again under the lock of the instance. R2, the manual resolution, is done as setting an unused
event aside: `POST /operations/instances/{id}/events/set-aside`, the policy resource `operation:set-aside-event` (planned as
`resolve-signal`) and the scope `oa.recover`. See [lifecycle, 11.3](../../lifecycle.md).

## Changed tests

- `HumanWakeRegistrationsTest` is now `WaitingStepsTest`. The rules for who answers are in `GovernedListensTest`.
- `WriteOnceHashFactoryTest` is gone. `SharedValuesTest` has its cases against the real database, and also fails if the pool logs a warning.
- `AtomicEventBrokerTest`, `ExplicitEventBrokerTest`, `HumanWakeSdkBehaviorTest` and `HumanWakeCheckpointTest` use the new names. Their
  expectations are the same.
- `SdkInboxSelectionTest` expected that a workflow in the status `RUNNING` gets no event. Now it can: while one parallel step works, another
  one can wait. The test now expects that only a recorded wait gets an event.
- `PersistenceCommitGateTest` runs its case for an obsolete checkpoint with both kinds, the cancelled and the late one.

## For operators

- `GET /operations/instances/{id}` shows in `events` how many events came and the latest that no step has used, without their content.
- Approve a producer with the names of the steps that wait for its events (`correlations`). A value that is not the name of a step is still
  accepted at receipt, but no step will take the event.
- Events that the previous version stored are delivered as well, if their correlation is the name of a step and their retention has not ended.

## For later work

- **`until` another event** was added later, see [ADR 0041](../../adr/0041-collect-events-until-another-one-comes.md). It does not use the group
  records. `ExternalEventWorkflowTest` and `ExternalEventRestartTest` cover it, and notice three broken copies: one that also collects what comes
  after the end, one that does not look for the end first, and one that forgets a collection after a restart. No test covers the rule that all
  filters of a step are looked up in one statement; that race is too narrow. In one run, 128 collected events were delivered within a second.
- **`until` with a condition** works the same way. `EventWaits` evaluates it with the predicate of the engine. The engine evaluates it again at the
  delivery, so a condition that depends on the time can leave the step waiting.
  `ExternalEventRestartTest` notices a copy that ignores the order of receipt when an event comes back after a restart.
- **`foreach`** is refused for all events, and a loop takes its place ([ADR 0043](../../adr/0043-handle-events-one-by-one-with-a-loop.md)). A probe
  with two events of another source showed why: `[begin 0, begin 0, end 0, end 0]`, and with a failing step the workflow was still `RUNNING`
  after 12 seconds. In the engine, `ListenExecutor.processCe` starts the steps without waiting and drops their failure. `all` with several events
  of one type stays refused, too. The group records (V71, V72, `JdbcListenGroups`) and `ListenGroupSnapshots` are still not connected.
- **Several replicas:** the leases and the database rules fence a second process, and the regular look finds events that another process received.
  Nothing has tested this with two processes that run the same workflow. WP-109 decides who runs it.
- **Used events:** their content can be redacted after the end of their workflow (`agentic.inbox.used-retention`, off by default). The rows stay.
- **More throughput:** the numbers in [lifecycle, 12.2](../../lifecycle.md) are for one delivery thread. The leases allow more.

## Not done

- Events that start a workflow (now in [their own handoff](WP-107-event-starts.md)) and the compensation part of T13.
- An approval that is withdrawn takes effect at the next start of the process, not at once.
- Whether the caller's authority still holds at the very moment of the commit of a receipt (remaining task 4 of WP-107).
