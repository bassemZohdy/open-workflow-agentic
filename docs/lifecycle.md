# Run lifecycle and the instance registry (WP-105, slice 105a)

**Status:** WP-105a, WP-105b, WP-105c and WP-105d implemented (the reconciler is section 9, the outbox and projection are section 10, the operations API is section 11) · **Decisions:** [ADR 0019](adr/0019-how-workflow-instances-are-started-queried-cancelled-and-resumed.md), [ADR 0020](adr/0020-checkpoint-scoping-and-state-evolution.md), [ADR 0023](adr/0023-workflow-to-agent-bridge.md) · **Plan:** [section 2, canonical progress](plan/README.md)

This slice makes the platform's own record of a run authoritative for lifecycle status, definition version and request idempotency. Quarkus Flow executes the pinned definition; it is not the record of what was asked for or what state the run is in. The reconciler (105c) is section 9; the outbox and projection (105b) are section 10; the operations API (105d) is section 11. Section 6 lists the seams they use.

## 1. Tables (schema `task`, migrations V10 to V13)

| Table | Row | Notes |
|---|---|---|
| `task.instance` | One workflow instance | Id is our ULID. Unique `(tenant, idempotency_key)` and unique `engine_instance_id`. Index on `(status, updated_at)` for the reconciler. `retried_from` (V50, nullable, a foreign key to the same table, indexed) names the FAILED instance this one retries. A partial unique index allows at most one non-terminal retry per failed instance (section 11.3). |
| `task.agent_task` | One agent task (ownership row, ADR 0020) | Id is the task contract id. Unique `thread_name` (the derived `ThreadId`). FK to the instance. Holds the contract as JSON. `graph_version`, `state_schema_version` and `latest_checkpoint_id` are nullable and written by later slices. |
| `task.instance_event` | One history row per change of an instance | Primary key `(instance_id, version)`. `version` is the row version after the change, so history runs 0, 1, 2 with no gaps. |
| `task.agent_task_event` | One history row per change of an agent task | Same shape, keyed by `(agent_task_id, version)`. |

Every row has a `version` for optimistic locking. Both event tables are **append-only in the database**: a trigger refuses `UPDATE`, `DELETE` and `TRUNCATE` for any role (V13). A history row is written in the same transaction as the change it records.

Columns of `task.instance`: `id`, `tenant`, `owner_kind`, `owner_id`, `idempotency_key`, `request_fingerprint` (SHA-256 of the definition id, version and canonical input), `definition_id` (`namespace/name`), `definition_version`, `input` (JSON, at most 64 KiB), `status`, `engine_instance_id`, `start_attempts`, `last_error` (exception class name, never its message), `wait_deadline` (nullable, ADR 0019 Deadlines), `version`, `created_at`, `updated_at`.

## 2. State machines

Both are pure code in `io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle` (`InstanceStateMachine`, `AgentTaskStateMachine`). An illegal change throws `IllegalTransitionException`. A terminal state has no exit. A change that keeps the same status is not a transition: the store records it in history with `from` equal to `to` (used for a failed start attempt and for the engine id). `StateMachineTest` checks every pair of states against the edge list written out as literals.

### 2.1 Instance (registry) status

```mermaid
stateDiagram-v2
    [*] --> STARTING: request accepted (row inserted)
    STARTING --> RUNNING: engine accepted the start
    STARTING --> FAILED: start abandoned (reconciler, WP-105c)
    STARTING --> CANCEL_REQUESTED: cancel before the start was confirmed (engine id recorded)
    STARTING --> CANCELLED: cancel with no engine instance id recorded (issue #24)
    RUNNING --> WAITING: listen or human task registered
    RUNNING --> COMPLETED
    RUNNING --> FAILED
    RUNNING --> CANCEL_REQUESTED
    WAITING --> RUNNING: event or decision received
    WAITING --> COMPLETED
    WAITING --> FAILED: deadline passed
    WAITING --> CANCEL_REQUESTED
    CANCEL_REQUESTED --> CANCELLED: engine confirmed the removal
    CANCEL_REQUESTED --> COMPLETED: finished before the cancel took effect
    CANCEL_REQUESTED --> FAILED
    COMPLETED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
```

| State | Meaning |
|---|---|
| `STARTING` | Registered. The engine has not confirmed the start. A failed attempt keeps the row here with `start_attempts` and `last_error`. |
| `RUNNING` | The engine accepted the start. Waiting and completion are reported by the engine observer (105b). |
| `WAITING` | The instance waits for an event or a human decision. Written by 105b. |
| `CANCEL_REQUESTED` | A cancel was asked for; the engine removal is asynchronous (WP-003 Q05). |
| `CANCELLED`, `COMPLETED`, `FAILED` | Terminal. `CANCELLED` comes from `CANCEL_REQUESTED` on the engine's report, or directly from `STARTING` when no engine instance id is recorded (`InstanceStateMachine`; the store checks the engine id rule on every write). A `FAILED` row is never reopened: a retry creates a new instance linked to it (section 11.3). |

### 2.2 Agent task status

The contract's `AgentTaskStatus` names the states. `PENDING` is the created state and the only one a new row may have. `RESUMING` was added for ADR 0023 decision 7; `WAITING_FOR_HUMAN` keeps the name the contract already uses.

```mermaid
stateDiagram-v2
    [*] --> PENDING: task created (insert, version 0)
    PENDING --> RUNNING
    PENDING --> FAILED
    PENDING --> CANCELLED
    RUNNING --> WAITING_FOR_HUMAN: interrupt at a checkpoint (M05)
    RUNNING --> COMPLETED
    RUNNING --> FAILED
    RUNNING --> CANCELLED
    WAITING_FOR_HUMAN --> RESUMING: human decision received
    WAITING_FOR_HUMAN --> FAILED: deadline passed
    WAITING_FOR_HUMAN --> CANCELLED
    RESUMING --> RUNNING: graph resumed from its checkpoint
    RESUMING --> WAITING_FOR_HUMAN: interrupted again
    RESUMING --> FAILED
    RESUMING --> CANCELLED
    COMPLETED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
```

Why these states. `RESUMING` separates "interrupted, waiting for a decision" from "resumed and executing", so the reconciler can restart a resumed run after a crash without confusing it with a waiting one (ADR 0023). `WAITING_FOR_HUMAN` is entered only from `RUNNING` because an interrupt happens inside a step. `PENDING` has no direct edge to `WAITING_FOR_HUMAN` or `COMPLETED`: a task must run before it can wait or finish.

## 3. Start sequence (ADR 0019, Start)

```mermaid
sequenceDiagram
    participant C as Client
    participant R as InstanceResource
    participant S as InstanceService
    participant DB as task.instance
    participant E as Flow engine
    C->>R: POST /instances (key, definition, version, input)
    R->>S: start(StartRequest)
    S->>E: hasDefinition(definition, version)?
    alt not held
        S-->>R: DefinitionNotFoundException
        R-->>C: 422, no row
    end
    S->>DB: tx1: insert STARTING ... on conflict (tenant, key) do nothing
    alt key already exists
        DB-->>S: existing row
        alt same fingerprint
            S-->>R: existing row, created = false
            R-->>C: 200, same body, nothing started
        else different request
            S-->>R: IdempotencyKeyReusedException
            R-->>C: 409
        end
    else inserted
        S->>E: prepare: definition.instance(input) gives the engine id
        S->>DB: tx2: engine_instance_id set (STARTING, history)
        S->>E: start() (not awaited)
        alt start accepted
            S->>DB: tx3: RUNNING (history)
            R-->>C: 202, Location, status RUNNING
        else prepare or start threw
            S->>DB: STARTING, start_attempts + 1, last_error (history)
            R-->>C: 202, status STARTING
        end
    end
```

Points that matter:

- **One engine start per key.** Only the request whose insert succeeded calls the engine. Concurrent identical requests wait on the unique key and then see the row. `ConcurrentStartTest` runs twenty threads through a barrier and asserts one row, one prepare, one start and three history rows.
- **The engine id is recorded before the engine runs anything.** `definition.instance(input)` already has the id, so tx2 stores it before `start()`. A crash after `start()` therefore leaves a row that names the engine instance the engine may already have persisted. The row also shows whether the engine has begun the workflow (9.15).
- **Our id, not the engine's.** The external instance id is our ULID, generated before the engine is involved, so that the idempotent insert can happen first. The engine id is kept in `engine_instance_id`. ADR 0019, amended on 2026-10-19, makes our ULID the external id; see section 7.
- **Start never waits.** `start()` is called and its future is not awaited. The request returns when the engine has accepted the instance.
- **A cancel before the engine id is recorded is final.** A `STARTING` row with no engine instance id goes to `CANCELLED` directly (section 11.3). The start's own write of the engine id is a version change, so a start that loses the race to the cancel does not run the prepared instance; the response reports the row as the operator left it.
- **Reads come from the registry only.** `GET /instances/{id}` never reads the Flow tables and returns 404 for another tenant's id.

## 4. REST contract

| Request | Response |
|---|---|
| `POST /instances` with `{definitionId, definitionVersion, input, idempotencyKey}` and headers `X-Tenant`, `X-Subject`, `X-Scopes` (scope `oa.operate`) | 202 and `Location` for a new instance; 200 with the same body for a repeated key by the same owner; 409 for a key used by a different owner, with a different request or original grant, or with unknown legacy grant provenance; 422 unknown definition; 400 malformed; 401 no caller; 403 without `oa.operate`; 503 policy decision unavailable |
| `GET /instances/{id}` (scope `oa.inspect`) | 200 with `{id, definitionId, definitionVersion, status, engineInstanceId, startAttempts, version, createdAt, updatedAt}`; 404 unknown, malformed or another tenant's id; 401 no caller; 403 without `oa.inspect`; 503 policy decision unavailable |

**Policy on the instance API (WP-103).** The three routes (`POST /instances`, `GET /instances/{id}`, `POST /instances/{id}/reauthorize`) ask the policy enforcement point for their own action before anything else: `instance:start` and `instance:reauthorize` need the documented scope `oa.operate`, `instance:get` needs `oa.inspect` (no new permission model; the resources are distinct from `operation:*`). The order is: caller (401, 503), policy decision (403 DENY, 503 when the engine, a timeout, the 64-evaluation bulkhead or the decision audit fails), then body and path (400, 404), then the effect. An unscoped or wrongly scoped caller therefore learns nothing from the body or the id (a malformed id is 403, not 404, without the scope). None of the three routes is a safe-recovery operation, so there is no emergency fallback: with the policy unavailable nothing starts, is read, is re-authorized or is resumed. A read stays tenant-wide for every caller who holds `oa.inspect` (no owner-only rule is added here). Re-authorization still needs the exact starter, tenant and grant checks of the identity layer on top of `oa.operate`.

**Freshness of a verified token.** The signed expiry (and nothing else) is checked again after the blocking policy and audit and immediately before the first effect (the start, the authority write, the immediate resume), and once more after the response is built and immediately before it is returned. A caller whose token ended meanwhile gets 401 (503 when that cannot be decided) and no instance view. This withholds output only: a start, a renewal or a resume that already happened is not undone, and the same idempotency key finds the started instance again. The development-header seam has no signed expiry and is not rechecked (it exists only in dev and test profiles).

Errors are RFC 9457 problem documents with the correlation id. The caller comes from `CallerContextResolver`. It reads `X-Tenant` and `X-Subject` only when `agentic.dev.trust-caller-headers=true`. The default is false, and the flag is refused outside the profiles in `agentic.dev.header-seam-profiles`. With neither the seam nor a verified token, every instance endpoint answers 401.

## 5. Failure modes

| Failure | What is stored | What happens next | Covered by |
|---|---|---|---|
| Definition not held by the engine | Nothing | 422; no row | `InstanceApiTest.anUnknownDefinitionIsRejectedAndNoRowIsCreated` |
| Same key, different request | Nothing changes | 409 | `InstanceApiTest.theSameKeyForADifferentRequest...` |
| Two identical requests at once | One row | One start; the other gets 200 | `ConcurrentStartTest` |
| Engine `prepare` throws | Row `STARTING`, attempt 1, `last_error` class, no engine id | 202 with `STARTING`. Repeats do not retry. The reconciler finds the row (WP-105c) | `EngineFailureTest` |
| Engine `start` throws | Row `STARTING`, engine id set, attempt 1, `last_error` | Same. The engine may have persisted the instance, so the reconciler must check before it starts again | `EngineFailureTest` |
| Registry write fails before the engine is prepared | Row `STARTING` may exist with no engine id, or no row | The response is 503 with the correlation id, and the same request can be sent again. The reconciler can find a `STARTING` row with no engine id and prepare it | `DatabaseOutageTest` for a database that cannot be reached |
| Crash after tx2 and before the engine has stored its first record | `STARTING` or `RUNNING` with engine id, Flow has no instance | None of the steps has run, and the row shows it. The reconciler starts the workflow again under the same engine id and counts the attempt (9.15); at the limit the row is `FAILED` (`start.exhausted`) | `ReconcilerRepairTest.aStartThatACrashInterruptedIsRepeated`, `InterruptedStartTest`, `LifecycleRecoveryIT` |
| Crash after `start()` but before tx3 | `STARTING` with engine id, Flow may have persisted it | Reconciler checks the engine. A running instance moves the row to `RUNNING`; a pending one is started. It never calls `prepare` again for that row | `ReconcilerRepairTest.aStartingRowTheEngineHoldsAsPendingIsStartedWithoutAnEpochChange` |
| Illegal status change | Nothing | `IllegalTransitionException`, no history row | `InstanceApiTest.anIllegalTransitionIsRejected...` |
| Stale version | Nothing | `StaleVersionException`, reload and decide again | `InstanceApiTest.aStaleVersionIsRejected...` |
| Edit of history | Refused by trigger | SQL error | `InstanceApiTest.historyIsAppendOnlyInTheDatabase` |
| Another tenant reads an id | Nothing | 404; the id is not revealed | `InstanceApiTest.anotherTenant...` |
| Cancel of a `STARTING` row with no engine id | Row `CANCELLED` with history and outbox row, operator as actor | Start that prepared at the same moment is not run; a racing cancel that read an older version gets 409 `stale` | `RetryAndDirectCancelTest.aCancelOfAStartingRowWithNoEngineIdGoesStraightToCancelled`, `OperationsConcurrencyTest.aCancelThatLandsWhileTheStartIsPreparedStopsTheStartBeforeItRuns`, `ReconcilerRepairTest.aRowCancelledWhileThePreparedInstanceIsBeingMadeIsNeverStarted` |
| Cancel of a `STARTING` row with an engine id | `CANCEL_REQUESTED` with the operator's history row | The reconciler sends the engine cancel; `CANCELLED` only on the engine's report | `RetryAndDirectCancelTest.aCancelOfAStartingRowWithAnEngineIdStillGoesThroughCancelRequested` |
| Retry of a `FAILED` row | Failed row unchanged; new row with `retried_from` and the operator's history row | New instance started through the normal start path; response names both ids | `RetryAndDirectCancelTest.aRetryOfAFailedInstanceCreatesALinkedInstanceWithTheSameDefinitionAndInput` |
| Repeat of the same retry call | Nothing new | Same new instance; nothing started again | `RetryAndDirectCancelTest.aRepeatOfTheSameRetryCallReturnsTheSameInstanceAndStartsNothingAgain`, `theDerivedKeyMakesTheRetryIdempotentBelowTheOperationsLayer` |
| Second retry while the first is not terminal | Nothing new | 409 `refused-live-retry` | `RetryAndDirectCancelTest.aSecondRetryWhileTheFirstIsLiveIsRefusedAndCreatesNothing` |

Failure of a registry write after a successful engine start is the case that needs the reconciler most. The engine then runs an instance the registry does not show as running. That gap is closed in 105c, and until then the row stays `STARTING`, which is visible to any reader.

## 6. What slices 105b, 105c and 105d must add

Seams that exist now:

- `InstanceStore.replace` and `TaskStore.replace` are the only write paths. Each guards identity, version and transitions, and writes history in the same transaction.
- `JdbcTaskStore` implements `TaskStore`, so the runtime's ownership check is `findByThread` before any read, write or resume.
- `FlowWorkflowEngine` is the only class that calls Flow for start. Query and cancel for Flow go through the same adapter.
- The index `instance_status_updated_idx` supports the reconciler's scans.

**105b (outbox and projection)**
- Engine observer: write `WAITING`, `COMPLETED`, `FAILED` and `RUNNING` (resume) from engine events. No code in 105a writes these edges. They are in the state machine already.
- Transactional outbox: a row written in the same transaction as each history row. The writer is `JdbcInstanceStore.replace` and `JdbcTaskStore.replace`. Add a hook to the transaction so the outbox row and the history row commit together. 105a does not add it.
- `task_view` projection fed from the outbox, redelivered until acknowledged. The projection is never a source of truth.

**105c (reconciler, built: section 9)**
- Wait for definition warm-up at startup. Then, periodically and at startup: rows `STARTING` older than a threshold; rows `RUNNING` or `WAITING` whose engine instance is not active in memory, started through `activeInstance(id)` and `start()` (ADR 0019, resume; WP-003 Q02, Q11); rows `CANCEL_REQUESTED` that are stuck; `wait_deadline` passed.
- Agent runs in `RUNNING` or `RESUMING` are eligible for the reconciler when their liveness lease has expired or is missing (ADR 0023, decision 7, amended 2026-10-19: a run is alive while it holds a lease that its worker renews by heartbeat). Bridge A runs are restarted by the workflow instead.
- Every repair is audited. A repair never gives a row a second engine id.
- Retries: set `quarkus.flow.http.client.resilience.retry.max-retries=0` (ADR 0019 Retries, ADR 0023 decision 3). Not done in 105a; it changes the behavior of the shipped definition's HTTP call and belongs with the reconciler's tests.

**105d (operations API, built: section 11)**
- Inspect, cancel, retry, pause and recover, authorized. Cancel moves `RUNNING`, `WAITING` or `STARTING` (with an engine id) to `CANCEL_REQUESTED`, and a `STARTING` row with no engine id to `CANCELLED` (ADR 0019, amendment 4, issue #24). Retry restarts a `STARTING` row, and creates a new linked instance for a `FAILED` row (ADR 0019, amendment 3, issue #23). Each call writes history with the operator as actor (section 11.3).
- Authentication is a verified bearer token (WP-102). The development headers are a profile-guarded seam (section 11.8).

**Outside the four slices but needed by the plan**
- The code that inserts `agent_task` rows and sets `graph_version` and `state_schema_version` (WP-201, WP-302). `AgentTaskRecord` has no pinning fields, so the columns are written by SQL there, or the record is extended with a decision.
- Owner-scoped reads (who may read which instance). WP-102.

## 7. Deviations and open points for the owner

These are not ADR edits. The ADRs were left unchanged, as the brief asks.

1. **Our id, not the engine's, is the external id (resolved 2026-10-19).** ADR 0019 first said "The instance id is the engine's monotonic ULID, which we keep as the external id". The start has to insert a row before the engine is prepared so that the idempotency key is decided first, so the external id is ours. The owner confirmed this, and ADR 0019 was amended. The engine id is stored in `engine_instance_id`.
2. **Engine id recorded before `start()`.** ADR 0019 Start lists the steps as insert, start, then record the id and set RUNNING. The Flow API gives the id from `definition.instance(input)`, before `start()`. Recording it first closes a gap after a crash. This is a refinement of the ADR's order.
3. **Query scope (resolved 2026-10-19).** ADR 0019 first said "a query by id is scoped by definition id and version; an id alone is not a valid key". The owner decided the lookup is scoped by tenant and id, because a ULID is unique on its own, and ADR 0019 was amended. `GET /instances/{id}` is scoped by tenant. The definition id and version are columns on the row, not part of the lookup key.
4. **Input stored inline.** ADR 0019 allows "input reference or input". The input is stored inline as `jsonb`, limited to 64 KiB. Larger inputs need a reference, which is a later decision.
5. **Failed start is not `FAILED`.** A failed attempt stays `STARTING`. ADR 0019 does not say what happens after repeated failures. The state machine allows `STARTING -> FAILED`, reserved for the reconciler after it gives up.
6. **Pinning fields absent from `AgentTaskRecord`.** ADR 0020 decision 4 requires the agent task to record graph version and state schema version. The columns exist; the record in `oa-contracts` does not carry them. Adding them changes a public record, so this was not done in 105a. Owner decision (2026-10-19, ADR 0020 amended): the fields are added to `AgentTaskRecord` at WP-302, not earlier.
7. **Retry configuration not applied.** ADR 0019 and ADR 0023 require the Flow HTTP client retry to be zero. Not configured in 105a (section 6).
8. **`RESUMING` added to `AgentTaskStatus`.** ADR 0023 uses the state name. The contract enum did not have it. It is additive, and no existing use changes.

## 8. Not verified

- No fault injection of a registry write between the engine call and the database; the failure rows are produced by the engine test double only.
- The real engine is used for start only. Whether the registry reflects the engine's later states is not tested, because 105b does not exist yet.
- The concurrency test uses twenty threads against one Postgres database on one machine; it shows the unique key works, not behavior under a multi-node deployment.

## 9. Reconciler (WP-105c)

Code: `Reconciler`, `EngineStatusSync`, `FlowEngineObserver`, `RegistryScan`, `RepairStore`, `AgentRunPolicy`, `LifecycleSettings`, `LifecycleFaults` in `oa-runtime`; the probe and its switches in `app-runtime`. Schema: V35 (`task.instance.resume_epoch`), V36 (`agent_task` bridge and lease), V37 (`task.repair_event`, append-only), V38 (wait-deadline index).

### 9.1 What Flow can and cannot report

| Topic | Observable | Used for | Evidence |
|---|---|---|---|
| Definitions warmed up and restored | Yes. Flow fires the CDI event `WorkflowApplicationReadyEvent` after warm-up. `WorkflowRestore` observes that event at the default observer priority; Flow's own restore is off. | The reconciler starts only after this event, observed at a later priority, so the restore has finished. A missing event is reported after `agentic.reconciler.warmup-timeout`. | Source of `WorkflowApplicationInitializer` and `FlowPersistenceRestore` (1.5.1). Process test scenario A. |
| Restored instance | Not before its start: since SDK 7.35.4 `activeInstance(id)` returns only what was started. Flow's own restore starts everything that it finds (since 1.4.0), so `quarkus.flow.persistence.auto-restore` has to be `false`; with `true` the application does not start. | `WorkflowRestore` reads the workflows and `HeldWorkflows` keeps them, PENDING, until `startRestored` calls `start()`. The runtime builds the instance itself (9.13). | WP-003 Q02, Q11; process test scenario A. |
| Status transitions RUNNING, WAITING, COMPLETED, FAULTED, CANCELLED | Yes. Every CDI bean of type `WorkflowExecutionListener` is bound into the application when it is built (bytecode of `WorkflowApplicationCreator`). `onWorkflowStatusChanged`, `onWorkflowCompleted`, `onWorkflowFailed`, `onWorkflowCancelled`. | `FlowEngineObserver` feeds `EngineStatusSync`. | `FlowStatusSyncTest`: WAITING, COMPLETED and FAILED reach the registry with the reconciler off. |
| Persisted waiting status | No. Only SUSPENDED is written (WP-003, fact 2). | The observer is the only source of WAITING. | WP-003. |
| Completed or cancelled instances after the fact | Not in Flow, which deletes its row (WP-003, fact 3). The runtime records the end in the registry row with this deletion (9.14). | The reconciler completes a row whose report was lost from the recorded end. | `RecordedEndTest`, `CancelRestartTest`. |
| Beginning of a workflow | Reported as RUNNING before Flow stores its first record of the workflow. No step runs before this record is committed. | The runtime records the beginning in the registry row with this record (9.15). A workflow without it can be started again. | `InterruptedStartTest`, `LifecycleRecoveryIT`. |
| Cancel timing | Asynchronous, about 100 to 250 ms (WP-003, Q05). | The registry records CANCELLED only on the engine's report or its recorded end. | `ReconcilerRepairTest.aStuckCancelIsSentAgainAndCompletesOnlyWhenTheEngineReports`. |
| Cancel of an instance that is not started | Refused by Flow, for a restored instance and for a prepared one. | The runtime ends it itself, without a start (9.14). | `EndWithoutStartTest`. |
| Listen events | Not buffered (WP-003, Q02). | The reconciler never replays an event; the probe sends its event after WAITING. | WP-003. |
| Instance id seen by a task | Yes. HTTP tasks send `X-Flow-Instance-Id` (WP-003, Q10). | The probe looks up the epoch of the instance from this header. | `DevLifecycleResource`; process test scenario A. |
| SUSPENDED | Reported, no registry state. | Ignored. | `EngineStatusSyncMappingTest`. |

Not observable with Flow 1.5.1: whether a side effect inside a task completed when the process died (the task reruns, WP-003 Q11). Not known either: how the engine ended an instance that a version before V77.15 started and that the engine no longer holds. Both are handled by audit, not by guessing (see 9.9).

### 9.2 Repairs

The application start path checks the existing instance-authority gate after registry insertion and after engine
preparation, then rechecks that the prepared row is still current before execution. An unavailable or revoked grant
leaves a committed start pending for later reconciliation. Explicit non-CDI callers must supply a gate if they require
this protection. A recovered unprepared start also checks the existing resume-authority gate before engine preparation
and again after the engine id and pending checkpoint repairs are committed. Revocation or an unavailable gate leaves the row pending;
a previously prepared instance can be adopted when authority returns. These checks do not make authority and engine
execution atomic or fence in-flight effects. How an event starts a workflow is in 12.6.

| Condition | Action | Test |
|---|---|---|
| `STARTING`, no engine id, unchanged for `start-stale-after` | Check authority, prepare and record the engine id, then recheck authority, checkpoint repair and lifetime before starting; denied work remains pending | `ReconcilerRepairTest.aStartingRowWithNoEngineIdIsPreparedAndStarted`; `ReconcilerRestoreGateTest` |
| `STARTING`, engine start threw | Count the attempt, keep the engine id, retry after backoff (doubling, capped at 10 minutes); the engine's instance is adopted if it exists | `ReconcilerRepairTest.aStartThatFailedOnceIsRetriedAndThenAccepted` |
| `STARTING`, engine holds the instance PENDING | Start it (no epoch change: the first start) | `ReconcilerRepairTest.aStartingRowTheEngineHoldsAsPendingIsStartedWithoutAnEpochChange` |
| `STARTING`, `RUNNING` or held in `WAITING`, no recorded end, engine holds nothing and had not begun the workflow | Start it again under the same engine id and count the attempt (9.15). With several replicas only the one that holds or takes the workflow does this (9.22) | `ReconcilerRepairTest.aStartThatACrashInterruptedIsRepeated`, `aStartThatIsInterruptedEachTimeIsGivenUp`, `InterruptedStartTest`, `LifecycleRecoveryIT` |
| `STARTING`, engine holds nothing for the engine id and may have begun the workflow | By default count the attempt and eventually fail; with several replicas only the one that holds or takes the workflow does this (9.22). Never prepare a second engine id. | `ReconcilerRepairTest.aWorkflowThatTheEngineMayHaveBegunIsNotStartedAgain`, `remotePreparedStartIsNotFailedByNonOwningReplicaAndOwnerCanAdoptIt` |
| `RUNNING` or `WAITING`, engine instance PENDING (restored) | Increment `resume_epoch` (history row written), then `startRestored`. The task runs again with the new epoch. | `ReconcilerRepairTest.aPendingRestoredInstanceIsStartedAndItsEpochGoesUp`; process scenario A |
| `RUNNING` or `WAITING`, engine holds the instance in another state | Record the engine's status (poll; catches a missed report) | `ReconcilerRepairTest.theEngineStatusIsWrittenToTheRowThroughTheObserverPath` |
| Any live status, engine recorded an end, and holds nothing or the instance is PENDING | Complete the row with the recorded end (repair kind `end`). This comes before every other rule for such an instance, also after a deadline and with several replicas | `ReconcilerRepairTest.aWorkflowGetsTheEndThatTheEngineRecorded`, `RecordedEndTest`, `CancelRestartTest` |
| `RUNNING` or `WAITING`, no recorded end, engine holds nothing and may have begun the workflow, for example because it could not be restored (9.13) | Audit `instance.absent` once an hour; status unchanged | `ReconcilerRepairTest.aWorkflowThatTheEngineMayHaveBegunIsNotStartedAgain`, `InterruptedStartTest` |
| Engine instance with no registry row | Audit `engine.unregistered`; not cancelled (9.9) | `ReconcilerRepairTest.anEngineInstanceNoRowRegistersIsReportedAndNeverCancelled` |
| `CANCEL_REQUESTED` unchanged for `cancel-reissue-after`, engine holds it | Send cancel again. Move to CANCELLED only when the engine reports it. | `ReconcilerRepairTest.aStuckCancelIsSentAgainAndCompletesOnlyWhenTheEngineReports` |
| `CANCEL_REQUESTED`, engine holds the instance PENDING, or holds nothing and recorded no end | End it without a start (9.14); the engine's report makes the row CANCELLED | `ReconcilerRepairTest.aCancelledWorkflowThatWasNotStartedAgainIsEnded`, `CancelRestartTest` |
| `CANCEL_REQUESTED`, no recorded end, engine does not have the definition | `CANCELLED` (repair kind `cancel`, outcome `ended`). The engine's records stay until the definition is back, and are then removed as a leftover | `ReconcilerRepairTest.aCancelledWorkflowWithoutItsDefinitionEndsUnlessAnotherReplicaCanRunIt`, `CancelRestartTest` |
| The same three cases while another replica holds the workflow, or the engine holds nothing and the end is `UNKNOWN` | Audit `cancel.unconfirmed` or `cancel` `refused` once an hour; wait for the report | `ReconcilerRepairTest.aCancelledWorkflowThatMayHaveEndedOrRunElsewhereWaitsForItsReport` |
| Terminal row, engine holds the instance PENDING | The process stopped before the engine deleted its records. End it without a start (repair kind `engine.leftover`), unless another replica holds it | `ReconcilerRepairTest.aWorkflowThatHasEndedIsRemovedFromTheEngineThatBroughtItBack`, `CancelRestartTest` |
| `CANCEL_REQUESTED` with no engine id (rows written before amendment 4 only) | Audit `cancel.unconfirmed`; not finished automatically. No new row can reach this state (issue #24) | Not covered by a test |
| `STARTING`, no engine id, row changed while the reconciler prepared the engine instance | The prepared instance is not started, and the engine is asked to discard it; refusal or failure is logged. Audit `start` `superseded`; the row keeps the operator's state | `ReconcilerRepairTest.aRowCancelledWhileThePreparedInstanceIsBeingMadeIsNeverStarted`, `InstanceLifetimePinTest.cancelledDuringRecoveryPreparationDiscardsTheUnregisteredEngineInstance` |
| `WAITING` with `wait_deadline` in the past, engine holds it | Record `CANCEL_REQUESTED` first (so the engine's CANCELLED report finds it), then ask the engine to cancel | `ReconcilerRepairTest.aWaitPastItsDeadlineIsCancelledAndTheRequestIsRecordedFirst` |
| `WAITING` past its deadline, no recorded end, engine holds nothing | By default `FAILED` with `deadline.no-engine-instance`; while another replica holds the workflow the row becomes `CANCEL_REQUESTED`, and that replica cancels it. | `ReconcilerRepairTest.aWaitPastItsDeadlineWithNoEngineInstanceFailsTheRow`, `remoteOwnerReceivesAnOverdueWaitCancellationInsteadOfAFalseFailure` |
| Agent run `RUNNING` or `RESUMING`, lease missing or expired | `AgentRunPolicy`: bridge A or B left to the workflow; bridge C would be restarted, but no restarter is registered in 105c (WP-201); unknown bridge reported; live lease untouched. Audited as `agent.run`. | `AgentRunPolicyTest` (the rule). Not run against `agent_task` rows: there is no insert path yet. |

Every repair writes a row in `task.repair_event` (actor `agentic-runtime`). Conditions that repeat without change are audited once per hour per subject, not on every pass.

**What needs no repair costs nothing.** Most workflows wait for days, and each pass looks at all of them. The pass reads them in pages and compares them with the engine in memory. It takes the lock and asks the database about a single workflow only if the two differ, or if the engine has to go on with it (`ReconcilerManyWorkflowsTest`). Before, a pass opened about five transactions for each workflow and took 11 seconds for 6,500 that all waited.

A repair that fails does not keep the others from being done. It is logged, counted as `failed` in the report of the pass, and tried again by the next one (`ReconcilerRepairTest.aRepairThatFailsDoesNotStopTheOthers`). A database that does not answer ends the pass. An operator who asks for a single repair still gets the error.

### 9.3 Locking and concurrency

- Each repair runs under a session advisory lock on the key of the registry row (first eight bytes of SHA-256 of `instance:<id>`). The lock is taken on a connection of its own and released after the repair. A reconciler that cannot take it counts `busy` and skips the row.
- After a restart, a pass resumes three workflows at the same time (`agentic.reconciler.parallel-repairs`). They use the places of the starts (`agentic.lifecycle.max-concurrent-starts`), and one of them is always left for new workflows. If no place is free, the pass waits for one, up to five seconds, but does so only once if that is in vain. Before, it skipped the workflow until the next pass, and clients that kept starting workflows kept the old ones from going on for minutes.
- The engine is never called while a row lock is held, and the lock never blocks the observer: the observer writes with the optimistic version check of `InstanceStore.replace`. On a stale version it reads the row again and plans again (`EngineStatusSync`).
- `InstanceService` keeps the state the observer recorded when `start()` returns late, and does not overwrite it (it returns the state it accepted).
- Test: `ReconcilerRepairTest.twoReconcilersNeverActOnTheSameRowAtOnce` holds one start in progress and runs a second reconciler: the second skips the row and no second engine instance is made.
- Scope: this covers reconcilers on one database. It does not stop two nodes from restoring the same live instance (9.9, item 1).

### 9.4 Warm-up

**The application starts only if it can use each of its workflow definitions.** Before anything else, `DefinitionCheck` loads them all. If one cannot be loaded, the application does not start, and the message names every such definition and the reason. Flow alone only logs a warning and serves the others. Then a start of this workflow gets 422, and its running workflows are not restored. If loading a definition needs something from the network, the application does not start until that is there. A definition with its own `schedule` is refused as well (section 13).

No sleep. The reconciler's startup pass is started by Flow's `WorkflowApplicationReadyEvent`, observed after Flow's restore. If the event does not come within `agentic.reconciler.warmup-timeout`, the state becomes `WARMUP_TIMED_OUT`, an error is logged, and no repair runs until it comes. The periodic pass starts after the startup pass and runs every `agentic.reconciler.interval`.

**The start does not wait for thousands of workflows.** The platform restores them before the application is ready, about 200 in a second (`WorkflowRestore`). The port is open by then, but `/q/health/ready` says no, so a platform that waits for it could end the process again and again. After `agentic.reconciler.restore-before-start` the rest is left out, and the reconciler restores it like the workflows of a lost process (9.22, point 3) while the application answers. A request to cancel such a workflow is accepted, an event for it is stored, and both take effect when it goes on. Without the reconciler the start restores all of them (`OverloadRestartTest`).

### 9.5 Settings

| Key | Default | Meaning |
|---|---|---|
| `agentic.reconciler.enabled` | `true` | Off in the boot tests (`%test`), which call `reconcileOnce()` themselves |
| `agentic.reconciler.interval` | `PT30S` | Pause between periodic passes |
| `agentic.reconciler.warmup-timeout` | `PT120S` | Wait for Flow's warm-up before giving up |
| `agentic.reconciler.start-stale-after` | `PT60S` | A `STARTING` row or an interrupted start (9.15) is repaired only when the row has not changed for this long |
| `agentic.reconciler.start-max-attempts` | `3` | Engine start attempts before `FAILED`. Every repeated start after a crash counts, too |
| `agentic.reconciler.start-backoff` | `PT5S` | Wait after the first failed attempt; doubles per attempt |
| `agentic.reconciler.cancel-reissue-after` | `PT30S` | A `CANCEL_REQUESTED` row is sent to the engine again after this time |
| `agentic.reconciler.wait-deadline` | `PT24H` | Wait given to a `WAITING` instance when the observer records it. During a `wait` step it counts from the end of that step |
| `agentic.reconciler.max-lifetime` | unset (no limit) | If a definition limits the whole workflow, the shorter limit counts (9.17). Maximum age from creation for `RUNNING` or `WAITING` instances; minimum one microsecond. New instances started with a limit retain an immutable absolute deadline, rounded down to database precision. A later tighter setting applies too, but a larger or removed setting cannot extend that original deadline. After the effective deadline, the reconciler requests cancellation or applies the missing-engine rule below (repair kind `lifetime`). |
| `agentic.reconciler.starting-lifetime-enabled` | `false` | Enable lifetime expiry for `STARTING` only after every start writer is upgraded to use the same instance advisory lock. An expired start with no engine id is cancelled; with an engine id, cancellation is requested even if this replica cannot see it. |
| `agentic.reconciler.multi-replica` | `false` | Whether several processes run at the same time on this database (9.22). Set it in all of them. Without it, a process that starts replaces all others |
| `agentic.replicas.lease` | `PT30S` | How long a process keeps its workflows without renewing its lease, from one second to ten minutes. It renews the lease every third of this time (9.22) |
| `agentic.reconciler.batch-size` | `100` | Rows per page of the scans |
| `agentic.reconciler.restore-before-start` | `PT10S` | How long workflows are restored before the application is ready (9.4). The reconciler goes on with the rest |
| `agentic.reconciler.parallel-repairs` | `3` | How many workflows a pass resumes or repairs at the same time. The effective number is at most `max-concurrent-starts` minus one, and at least one |
| `agentic.lifecycle.max-concurrent-starts` | `4` | Shared per-process limit for start admissions and reconciler repairs; must be positive. For a recognized Agroal datasource the effective limit is at most what the pool has left after a quarter of it, and after the connections that the [approved calls](#918-calls-through-the-effect-ledger) can hold; if nothing is left, the application does not start. When full, a new start key is rejected with 503 before insertion and a repair waits up to five seconds; a matching existing key remains readable. |
| `agentic.dev.fault.crash-at` | unset | Dev only: halt the process (`137`) at `after-insert`, `after-prepare`, `before-first-record` or `before-accept` |
| `agentic.dev.lifecycle-probes` | `false` | Dev only: expose `/dev/lifecycle/*` (probe effect, event injection). Never in a deployment. |

The original deadline is inserted in the instance creation transaction. Instances created before this migration,
instances started with no configured limit, and starts made by older replicas without this feature have no original
pin: the current setting applies to them. Update every replica before relying on pins across a rolling deployment;
older reconcilers do not read them. The runtime database role needs access to `task.instance_lifetime`. To roll out
starting-state expiry, keep `starting-lifetime-enabled` false until all replicas and other start writers have been
upgraded and use the shared advisory lock, then enable it on all replicas. On a new start, the service also checks its
original pinned lifetime after authority admission and immediately before the first engine execution. If either check
finds expiry, the row remains pending for the reconciler; a prepared engine is not started by that call. This uses the
service clock and does not stop an effect already in flight. The start holds a dedicated database
connection for this lock while preparing and launching. Starts and reconciler repairs share a process-local budget
for these locks which, for a recognized Agroal pool, leaves a quarter of the connections (at least one) to all others, after those
that the approved calls can hold. These are not reserved: registry operations and other components share them and may still time
out under load. Starts and approved calls hold a connection while they need another one, so without a common limit they could take
the whole pool and wait for each other. Other datasource types use the configured limit without pool-size detection. Do not shrink the pool
while the process is running; restart to recalculate the limit. The limit is per process, not a cluster-wide reservation.
Manually constructed reconcilers must be passed the same `StartAdmission` as the start service to share the budget.
An in-flight start can pass its deadline while holding the lock: expiry waits until a later reconciliation pass and
does not interrupt engine work. A request with an unconfirmed engine id can remain `CANCEL_REQUESTED` until the
engine confirms cancellation; absence from one replica's engine is not proof of termination. Enforcement depends on
reconciliation running. Human tasks have
timers of their own ([human-tasks.md](human-tasks.md), section 7).

Several replicas share one database only with `agentic.reconciler.multi-replica=true` in all of them (9.22). Stop all processes
of a version before V77.24 first: they neither record nor check which process holds a workflow.

The scans for overdue waits, exceeded lifetimes, stale starts and unconfirmed cancellations each go through all their rows
in every pass, in batches. Many workflows can reach their limit in the same moment: with an engine double and a local
database, one pass requested the cancellation of 3,000 overdue workflows in 5 seconds. A scan that has used a quarter of
`agentic.reconciler.interval` ends after its current batch, and the next pass goes on with the row behind it. So rows that
nobody can repair, for example a cancellation that waits for another replica, do not hide later ones, and neither does a
restart as long as they fit into that time. The position is only in memory: with more of them than that, about 10,000 by the
same measurement, a process that restarts all the time looks only at the first ones. Several replicas each go through all
rows, and skip those that another one is repairing. The scan of agent runs without a live process takes one batch in each pass
(`ReconcilerRepairTest`: `onePassEndsAllOverdueWorkflowsHoweverManyThereAre`, `aPassWithoutTimeLeavesTheRestToTheNextOne`,
`cancellationsThatNobodyCanConfirmDoNotHideLaterOnesAfterARestart`,
`agentRunsWithoutAProcessAreAllReportedHoweverManyThereAre`).

Before starting a restored instance, the reconciler also checks its own stored wait deadline and effective maximum
lifetime after authority and checkpoint preparation. A deadline is expired when the current time reaches it, including
the exact deadline instant. The reconciler requests cancellation or marks the instance failed even if the bounded
deadline scan has not reached it; a cancellation request is not proof that the engine stopped. This check is not an atomic fence around the engine start or a multi-replica lease.

The pinned Flow SDK refuses to cancel a restored `PENDING` instance. With one replica the runtime ends such an instance
itself, and a crash during a cancellation is repaired (9.14). With several replicas the
one that holds the workflow does this (9.22). An earlier experiment for that case remains: a test-only reader, the proposed receipt schema V81 and its
writer and consumer, which are off by default and refused outside the `itest` profile. They passed the Kubernetes failover
scenarios of the [recovery handoff](handoffs/WP-109-pending-cancellation-reproduction.md), which the application now passes without them. Never start expired work merely to
make cancellation succeed.

The proposed V82 workflow-owner lease is an isolated prerequisite, not an active owner mechanism. Its JDBC
primitive uses the database clock, retains increasing owner generations, and locks the registry and lease rows while
checking database work. PostgreSQL tests cover competing owners, expiry, stale generations, cancellation and
rollback after expiry, including a successor waiting for the earlier transaction. A post-work check can still precede
commit by enough time for a lease to expire; the locks prevent a successor from taking over until that transaction
ends. The proposed schema and primitive are not deployed or connected to normal application startup, restore,
checkpointing or external calls. An explicit JTA fence has also been tested around the SDK's actual JPA workflow-status operation: it takes the
existing checkpoint advisory lock before the registry and owner locks, and an expired owner's flushed write rolls
back before the successor commits. This is not installed in the normal writer. The pinned SDK can suppress failed
listener futures, so a rejected checkpoint alone does not stop subsequent execution. A separately composed candidate
writer now binds an immutable owner generation to the exact SDK context and fences the real JPA writer transaction;
component tests cover completed-task checkpoints and rejection of stale task, status and removal writes. A test also
confirms that the SDK can continue to the next task after an unbound writer rejects its initial checkpoint. The
candidate is not the normal application writer. Separate opt-in wrappers check the current database lease before a
selected workflow-level filter and before task execution. Tests cover the selected jq filter, transitions including
nested and named jumps, restore lookup, takeover between tasks, and use with the candidate JPA writer. In a
same-process SDK/JPA restore test, a current owner completes a persisted wait, while a replaced owner cannot commit the
wait checkpoint or start the next task. The test explicitly binds the claim and keeps the original engine in the same
process; it is not a crash or partition test. Filter-provider selection and compatibility across the full SDK remain
unproven. The check does not hold a lease across task execution:
a lease can expire immediately after the check. Production composition, cancellation cleanup and external-effect fencing remain open. These primitives cannot stop an in-flight external effect or establish
split-brain safety.

A separately composed, bounded process-local coordinator can acquire and renew one generation for a context supplied
by a trusted caller. A failed or uncertain renewal or shutdown revokes that exact context locally and leaves the
database lease to expire; it does not stop work already in flight. Tests cover renewal, failure while the database
lease remains live, a writer and an execution check blocked during revocation, and shutdown during a blocked
acquisition. An explicitly composed candidate restore reader can acquire a session for its own SDK context before starting.
Same-process database tests cover competing restores, takeover after expiry, concurrent starts and cancellation while
acquisition is blocked. A required caller-supplied post-acquisition check must revalidate authority, deadlines and
checkpoint preparation; the test fixture permits the start and is not a production policy. A context retired after
acquisition cannot be retried in place. This composition is not installed in application startup. Trusted context
provenance, pool and scheduler capacity, cross-process failure and production rollout remain open.

An explicit owner-resource fence can bind one complete resource execution entry to the exact SDK context and check
both its live lease and full-owner registry. Same-process SDK/PostgreSQL tests cover takeover and mismatched entry
and application, interruption, closure during a blocked registry lookup and serialization refusal. Its composite-test identity, policy, task/target
and audit delegates are permissive fixtures. It neither creates an execution entry nor installs production dispatch,
and cannot fence an in-flight external call or establish safety across process failures or partitions. The composite rechecks ownership after its audit delegate returns, so an owner lost during that
potentially blocking step refuses the next work. A same-process SDK/PostgreSQL test exercises the actual entry gate:
current ownership returns output; takeover during a callback refuses output; takeover during post-commit audit refuses
the callback while retaining the committed entry. The composite also rechecks identity after audit: an explicit identity-resource fence uses the opaque admitted
witness, canonical binding, server-pinned workload and live grant checks. Its explicit pairing requires the exact
identity delegate in the composite and supplies the same credential to the entry gate. The combined test refuses a grant revoked
during post-commit audit, while retaining the entry. Token verification, policy, task/target and audit are fixtures;
real provider interoperability and production composition remain open. An explicit research-policy delegate now
uses the same opaque witness to supply verified subject and scopes to the PEP, and the composite rechecks policy
after audit. Tests exercise denial, policy and decision-audit failures, and a post-commit policy change using fixture
decisions and audit. The pairing requires identity and policy delegates for the same witness and entry. Task/target
approval, tenant-specific policy, central audit and real policy/provider composition remain open; the current research
PEP call carries subject and scopes, not tenant or task-specific policy facts. A decision, credential or lease can still
become stale immediately after any check; this does not prove cross-process or external-effect safety. An explicit task
execution fence additionally re-reads the complete proposed-V78 allocation and database deadline before and after
a required current-approval check; the composite repeats task/target after audit. Tests use a fixture approval and
cover withdrawal during audit and deadline expiry during a blocking approval lookup. The fence also checks that the exact canonical credential belongs to the live task-grant ancestry and that its
leaf grant matches the allocated agent; identity pairing binds the identity, policy and task checks to the same
credential and entry. Same-process database tests cover a refreshed credential, unrelated grant and revocation
during approval. For a child allocation, the check also re-reads its parent task and requires matching ownership,
a usable status, and contract, grant and lifetime coverage. Database tests cover cancellation during approval or
audit and a parent contract that no longer covers the child. The approval callback is a fixture and no approved-target
catalog is supplied. V78 and this fence are not installed in production, and the checks cannot stop an external effect
already in flight.

The explicit entry gate now refuses a returned JDK future, completion stage or publisher and permanently
quarantines its slot, even if that object completes or is cancelled. Tests verify that the committed entry survives
and the escaped control no longer works. This per-gate bound cannot detect hidden asynchronous work behind other
values, stop a physical effect already started, or bound multiple independently constructed gates. Production
composition still requires a trusted synchronous worker or a protocol that proves actual termination. An explicit
managed async path now runs the synchronous callback on a fresh gate-owned virtual worker, with no queue or inherited
thread locals and a bounded worker-slot semaphore. Cancelling the waiter or closing the gate invalidates the attempt
without releasing that worker slot until the worker exits. Tests cover cancellation during admission and callback,
shutdown, retained entries, nested-stage quarantine and context isolation. This path is not installed in production;
managed workers also share a 64-slot bound across gates in the same classloader. A callback returning an observable detached result permanently reserves its shared slot, even after the result completes. Synchronous callers, other classloaders and hidden detached work are outside this bound; it cannot stop an in-flight effect. Credential-fence construction is confined to an explicit, non-CDI composition boundary which validates
identity, policy, task and credential pairing. Architecture tests also guard the async entry and this pairing factory
against calls from the scanned project packages outside that boundary. This static check is not a runtime privilege
boundary or protection from reflection. The boundary does not itself dispatch or supply production owner, target or audit.

When a previously restored, running timed task is cancelled, the pinned SDK can wrap the task cancellation as a
timeout failure after setting its own state to `CANCELLED`. The observer defers only the `CANCELLED` to `FAULTED`
transition, suppressing the following failure only if it is the SDK timeout wrapping a cancellation; it then waits
for the engine's cancellation report. Genuine timeout and unrelated failure reports remain failures. If that report
cannot be recorded, the observer keeps the actual cancellation event in a bounded in-memory buffer and the local
reconciler retries it on subsequent passes. The buffer is only the quicker way: after a crash or with a full buffer the
reconciler uses the end that the engine recorded (9.14). A report with no matching registry row is
not queued, because cancelled unregistered instances would otherwise occupy the buffer indefinitely. A `FAULTED` status that
the reconciler only reads never decides a requested cancellation, because the SDK shows it for a moment during this
cancellation.

The following experiments came before the solution in 9.14 and explain it. SDK characterization narrows the options: a synchronous workflow-start callback can cancel before a task on a new
in-memory instance, but the JPA-restored instance does not emit that callback. A task-start callback cancelled one
restored JPA listen instance and removed its database row in an isolated same-process test; however, a task whose
condition is false does not emit task-start at all. A failed listener future is swallowed by the SDK. These callbacks
are therefore not a general cancellation fence, and none of the experimental callbacks is wired into recovery.

A test-only task-executor wrapper also stopped a restored JPA listen instance before its task body and removed the
persisted instance. It preserved original builder identities when linking tasks; a naive wrapper broke normal task
transitions. However, the SDK evaluates a workflow input filter before the executor boundary: a failing input filter
prevents the cancellation guard from running. This experiment is not wired into recovery and is not a general fix.

A second test-only experiment wraps the jq filter as well as the executor. It stops the tested input filter before
evaluation, preserves one ordinary filtered workflow, and cancels restored JPA instances with and without a filter
in same-process tests. This does not prove compatibility with Quarkus's jq scope or other expression providers,
durable cancellation under process loss, concurrent starts, or multi-replica ownership. It is not wired into recovery.

Another JPA experiment manually changes a restored pending instance to `RUNNING` and cancels it without starting it.
The persisted record is removed, but the cancelled instance remains registered in the definition. A holder of that
instance can call `start()` afterward: the restored implementation resets its status and enters the workflow input
filter. The test arms an experimental filter guard to stop there, before any task runs. This status manipulation also
emits a `RUNNING` status change for work that never ran; it is not a production cancellation solution. The test uses
one process and does not establish cross-replica safety or recovery after a crash.

### 9.6 Entry points for 105d

Java methods on `Reconciler`, to be exposed by the operations API with its own authorization:

- `retry(tenant, instanceId)`: starts a `STARTING` row now, skipping the staleness and backoff checks.
- `recover(tenant, instanceId)`: repairs one row by its status, as a pass would, without the staleness checks.
- `reconcileOnce()`: one full pass.

Each returns counts. The operator's identity is not recorded by these methods; 105d writes its own history with the operator as actor before it calls them (section 11). No HTTP endpoint exists in 105c; the endpoints are in section 11.

### 9.7 The resume epoch seam (WP-108)

`task.instance.resume_epoch` counts the restarts the reconciler performed. It is incremented before `startRestored`, so the task that runs again sees the new value. A task reads it from its engine instance id through `RegistryScan.resumeEpochOfEngineInstance`. In YAML, the probe sends the engine id in `X-Flow-Instance-Id` and the endpoint looks the epoch up. Whether a YAML expression can read the epoch directly was not tested; the call above is the verified path. The epoch is diagnostic only: WP-108 derives an effect key from the scoped thread, node and persisted logical operation occurrence. Retrying or restarting that occurrence MUST reuse its key; including the changing epoch would permit a duplicate business effect. See [WP-108](handoffs/gpt/WP-108.md).

### 9.8 Retries and the circuit breaker of the HTTP client

`quarkus.flow.http.client.resilience.retry.max-retries=0` is set in `apps/app-runtime/src/main/resources/application.properties`. `FlowStatusSyncTest.aFailedEffectIsRecordedAsFailedAndTheCallIsNotRetriedByTheClient` shows one call to a failing endpoint. `FlowHttpRetryDefaultTest` runs the same flow with the Flow default of three retries and shows more than one call, so the property has the effect. The default retries also repeat a 500 response, which ADR 0019 does not say.

Flow also has one circuit breaker for all calls of all workflows. When 10 of 20 calls had failed, it refused every call for 5 seconds, also to services that worked, and a `try` could not catch that. So one failing service made workflows fail that never call it. `quarkus.flow.http.client.resilience.circuit-breaker.enabled=false` turns it off. `FailingServiceTest` fails with the default. What keeps a slow service from blocking the others is in 9.19.

A named client (`quarkus.flow.http.client.named.<name>`) has settings of its own, by default with three retries, a circuit breaker and no `read-timeout`. Set all three again for each.

### 9.9 Limits

1. **Two nodes may restore one live instance.** A node that restarts restores every instance in the Flow tables, including one another node is still running. The reconciler's locks do not prevent this. The fix is a lease held by the running node, which is WP-109 (failover). Single-node resume is the only case verified.
2. **Unregistered engine instances are reported, not cancelled.** An engine instance carries no tenant or idempotency key, so cancelling it by its input could cancel another tenant's identical request.
3. **The end of a workflow of an earlier version can stay unknown.** A version before V77.15 did not record how the engine ended a workflow. If it started the workflow and the engine no longer holds it, the registry keeps the row and audits it. So does a waiting or running workflow that the engine could not restore (9.13), until its deadline or a cancellation.
4. **Deadlines use the platform default.** `agentic.reconciler.wait-deadline` is recorded when the observer sees WAITING. It does not look at the time limits in the definition, only at the end of a `wait` step. If a parallel branch waited for somebody before the `wait` began, the deadline of that branch counts. Flow enforces those of the steps, also after a restart (9.16). For the one of the whole workflow see 9.17. The default missing-engine rule sets the row `FAILED` if the engine recorded no other end. For a workflow of a version before V77.15 it assumes that the instance did not complete unobserved. Multi-replica mode preserves an unconfirmed cancellation instead.
5. **Agent runs are decided, not restarted.** `AgentRunPolicy` is the rule. There is no `agent_task` insert path, no lease writer and no restarter yet (WP-201). The rule is not exercised against rows.
6. **An interrupted start is not always repeated.** For a workflow that a version before V77.17 prepared, a crash between the engine id and the first record still ends the workflow or leaves its row `RUNNING` (9.15).
7. **The unregistered-instance report can name an instance that was just prepared** and is not yet recorded. It is an audit row, not an action.
8. **Dev switches.** `agentic.dev.fault.crash-at` and `agentic.dev.lifecycle-probes` exist for tests. They are off by default and must never be set in a deployment.
9. **A sub-workflow is on its own.** For Flow, the workflow that a `run: workflow` step starts is a workflow like any other. Neither a time limit nor a cancellation of its parent stops it, and nothing enforces a `timeout` at the top of its own definition. The registry does not know it, so it has no owner, authority or deadline here, and its steps cannot ask a person. Do not use it for work that needs any of these.

### 9.10 Verification

Commands, run from the worktree root with `DB_URL=jdbc:postgresql://localhost:5432/wp105c`:

- `mvn -B verify`, the full build, including the `*IT` process tests (`LifecycleRecoveryIT`).
- `python3 tools/check_dependency_policy.py`, `python3 tools/render_requirements.py --check`, and the generator check from `docs/testing.md`.

Results on the committed tree (`mvn -B verify` exit 0, `BUILD SUCCESS`):

- oa-contracts 141 tests, oa-runtime 38, oa-testkit 96, app-runtime surefire 54, all passing. ArchUnit: `ArchitectureTest` passing in oa-contracts and oa-runtime.
- app-runtime failsafe: `LifecycleRecoveryIT`, 2 tests, 0 failures, 60.5 s. It starts child JVMs on the same database and kills them with SIGKILL. Scenario A (kill during the effect): without the reconciler the instance stays RUNNING and no epoch-1 call is logged; with it the effect runs again with epoch 1, the instance waits, the event completes it, and the key has one registry row and one resume repair. Scenario B (kill after the registry insert, dev fault point `after-insert`): the process halts with the row in STARTING and no engine id; a later process with the reconciler starts it and the key has one row.
- `python3 tools/check_dependency_policy.py`: `dependency policy: holds`, exit 0.
- `python3 tools/render_requirements.py --check`: `requirements docs up to date`, exit 0.
- `AcceptanceStatus --check`: `annotated test methods observed: 0 (passing: 0)`, `test-status.json is consistent with the build`, exit 0. No test is annotated `@Acceptance` in this slice; T16 belongs to 105d.

### 9.11 ADR statements that are wrong or incomplete

These are for the owner. The ADRs were not edited.

- ADR 0019, Cancel: "a reconciler moves rows stuck in `CANCEL_REQUESTED`". This is incomplete. When the engine holds no instance and sends no report, CANCELLED and COMPLETED cannot be told apart, and the ADR needs a rule for that outcome. Amendment 4 (2026-10-19) gives the rule for a row with no engine id (`CANCELLED` directly, issue #24). [ADR 0030](adr/0030-record-the-end-of-a-workflow-with-the-deletion-of-its-engine-records.md) proposes the rule for the others and is implemented (9.14); the owner has not confirmed it.
- ADR 0019, Deadlines: record the request before cancelling the engine; the default rule marks an instance `FAILED` when the engine holds nothing. While another replica holds the workflow, the cancellation is only requested, and that replica carries it out.
- ADR 0019, Start: records RUNNING after `start()` returns. The engine's report can arrive first, so the registry follows the engine's report when both happen. The ADR should say so.
- The resume epoch remains diagnostic. WP-108 keys use a persisted logical operation occurrence and remain unchanged across restart (section 9.7).
- ADR 0019, Retries: states the rule for the OWS retry. It does not say that the Flow default also repeats a 500 response (9.8).
- ADR 0023, decision 7: requires the reconciler to restart agent runs "recorded as RUNNING or RESUMING", but does not define when such a run is no longer alive. 105c adds the lease columns for that (V36); the agent path that writes them does not exist yet.
- ADR 0019, Query: "scoped by definition id and version" is still open (section 7, item 3).

### 9.12 Deviations from the brief

- The probe definition ships under `apps/app-runtime/src/main/resources/flow`, not under `src/test`. Flow reads definitions at build time, so a test-only copy cannot reach the packaged child process the process test runs.
- The 105a boot tests start the probe definition instead of `research-and-approve`. The latter calls an agent endpoint that does not exist here and fails within milliseconds, which made its status race the tests once the registry follows the engine.
- `%test.quarkus.http.test-port=0` replaces the fixed test port (8081), so parallel Maven runs do not collide.
- The observer covers the engine transitions the brief put in 105c (WAITING, RUNNING, COMPLETED, FAILED, CANCELLED). The 105b branch was merged into this one (`wp-105b-outbox-projection`). Its changes did not touch `FlowWorkflowEngine` or `InstanceService`, so those merged without conflict. The outbox row is written in `JdbcInstanceStore.replace`, which the observer and the reconciler use, so every transition they make writes its outbox row in the same transaction. The one write that bypasses `replace`, the resume epoch, writes its own outbox row in the same transaction (`ReconcilerRepairTest.everyRepairThatChangesARowWritesItsOutboxRowInTheSameTransaction`). Audit rows (`task.repair_event`) are not changes of state and have no outbox row.
- `retry` and `recover` are Java entry points only, as the brief asked.

### 9.13 Workflows that repeat steps

A workflow passes a position more than once if a step leads back to an earlier one, in a `for` loop, in a retried `try` and when it calls a function (the call and the function have the same position). The pinned persistence module had two faults with such workflows:

- It tells the records of steps apart by position alone. A workflow with a repeated step could not be restored after a restart, and it also stopped the restore of all workflows after it.
- It writes the start and the completion of a retried step under the same key. The first retry that succeeded could not be recorded, so the commit gate stopped the whole process (12.1).

The runtime now records with each step where it belongs, and restores workflows itself. Code: `StepRecordingOperations`, `StepHistory`, `RestoredWorkflowInstance` and `RestoringInstanceReader` in `oa-runtime`. Schema: V77.13 (`task.step_place`), written and deleted in the same transactions as Flow's own records.

After a restart:

- No completed step runs again. The step that was running runs again and keeps its number, which is part of the identity of its waits and calls.
- A loop goes on in its pass, and a retried `try` in its attempt.
- A `wait` ends when it would have ended without the restart (V77.28, `task.pause`). Its end is recorded before it begins. If it passed meanwhile, the workflow goes on at once. `RecordedWaitExecutor` runs each `wait` for this. A `wait` that began before the upgrade has no record and begins again once.
- A time limit of more than a minute ends when it would have ended without the restart (V77.29, 9.16).
- A failure that the workflow handled stays a failure (V77.19, `task.handled_failure`; [ADR 0035](adr/0035-record-a-failure-before-the-workflow-handles-it.md)). It is recorded before the first step of the `catch` starts, and the time of the next attempt before the delay. So the failed step does not run again, the handling goes on where it was, `retry` counts all attempts, and only the rest of the delay is left. `RecordedTryExecutor` runs each `try` for this. It also gives the error the name `error` if `catch.as` is missing, as the DSL says.
- Parallel branches first return to their places one after another. Only then does the next step run. So a condition around a running step sees the context of its own time.
- A suspended workflow stays suspended. The metadata of the workflow is kept.

Limits:

- A step that failed or timed out leaves no record of its own, so a later attempt can get the number of the failed one. Steps that got a human task or an event from the inbox are the exception: their recorded waits show how often they ran. So an old answer cannot reach a later question, and a step finds the event again that an earlier run took.
- If the process stops after a failure and before that is recorded, the failed step runs again. Nothing of the handling has happened then.
- A workflow that an earlier version stopped in a `catch` has no record of the failure. Its failed step runs again. If it fails again, the handling goes on where it was; if not, the workflow goes on as if it had not failed.
- If the process stopped after a step in a parallel branch had changed the context and before that step was recorded, a change in another branch can have kept that change. The step then makes it again.

A workflow is left out, and the others are restored, if its records are damaged, name a step that its definition does not have, belong to other content of the definition (9.21), or have repeated steps from a version before V77.13, which did not record the round. The log has an error with the engine's id of the workflow and the reason. Its registry row stays as it is and is reported as `instance.absent`; by default a waiting one fails at its deadline (9.2). There is no other repair. Records from an earlier version without repeated steps are restored as before.

Tests: `StepHistoryTest` crashes in memory after every checkpoint of definitions with loops, retries, functions and parallel branches, and compares the steps and the result with an undisturbed run. `RepeatedStepsRestoreTest` does this against PostgreSQL, with a second crash soon after the first.

### 9.14 The end of a workflow, also after a crash

Flow deletes its records of a workflow at its end, and the registry is told in a transaction of its own. The order depends on the end: the registry comes first for a completion, a failure and most cancellations, and last for the cancellation of a step with a time limit. If the process stopped in between, or the registry could not be written at that moment, the two disagreed for ever. A cancellation had a second gap: Flow refuses to cancel an instance that it has not started since the restart.

Three rules close these gaps ([ADR 0030](adr/0030-record-the-end-of-a-workflow-with-the-deletion-of-its-engine-records.md)):

1. **The end is recorded.** `EngineStateWriter` writes `COMPLETED`, `FAULTED` or `CANCELLED` to `task.instance.engine_end` in the transaction that deletes Flow's records, unless the registry has the end already. If the registry is behind, the reconciler completes the row from it. The history reason is `engine.recorded.<end>`.
2. **A workflow can be ended without a start.** This is for a cancelled workflow that the engine holds but has not started, or that it does not hold although no end is recorded: its records could not be read, or the crash came before its first record. `WorkflowEngine.end` runs none of its steps, reports and records the end like any cancellation, and nobody can start the workflow afterwards. A request to cancel takes effect at once, also while the workflow waits to go on after a restart.
3. **Leftovers are removed.** If the registry has the end and the engine still had its records at the crash, the restart brings the workflow back. The reconciler ends it in the same way instead of leaving it there.

`WorkflowEngine.end` and a start exclude each other, so a workflow either goes on or ends. The reconciler calls it only under the instance's advisory lock.

Limits:

- **Several replicas.** Rules 2 and 3 hold for the replica that holds or takes the workflow (9.22). Rule 1 holds for each one, and it also keeps a second replica from going on with a workflow that has ended.
- **Upgrade.** Migration V77.15 marks the workflows that are live at that moment as `UNKNOWN`. If the engine no longer has one of them, its end stays unknown (9.9, item 3). Stop the old version before the new one starts: it does not record ends.
- **A stopped commit gate.** If a required checkpoint has failed (12.1), the engine's records can no longer be deleted either. The next start restores the workflow, and it goes on or ends then.
- An overdue wait whose instance could not be restored still becomes `FAILED` (9.2). Its records in the engine stay until they can be read, and are then removed as a leftover.

Tests: `CancelRestartTest` stops the real application at every point of a cancellation, a completion and a failure, starts it again and compares all ends. `RecordedEndTest` lets the registry refuse the report. `EndWithoutStartTest` checks with the real engine that no step runs and that a start and an end at the same time have one winner. `LifecycleRecoveryIT` covers the packaged application, and `EngineEndMigrationTest` the upgrade.

### 9.15 A start that a crash interrupts

A start stores three things one after another: the registry row, the engine's id on this row, and Flow's first record of the workflow. Flow runs no step before this record is committed. If the process stops before the id is stored, the reconciler prepares the workflow. If it stops after the first record, Flow restores the workflow. In between nothing is left but the id. Such a row became `FAILED` after three attempts, or it stayed `RUNNING` for ever, because Flow reports this status before it stores anything.

The registry now shows how far the engine had come ([ADR 0032](adr/0032-start-an-interrupted-workflow-again-only-if-the-engine-had-not-begun-it.md)):

| `task.instance.engine_start` | Written | Meaning |
|---|---|---|
| `PREPARED` | Together with the engine's id | None of the workflow's steps has run |
| `STARTED` | By `EngineStateWriter`, in the transaction of Flow's first record | Steps may have run |
| empty | | There is no engine id yet, or a version before V77.17 prepared the workflow. Nothing is concluded |

If a workflow is `PREPARED`, the engine does not hold it and no end is recorded, the reconciler starts it again: under the same engine id, with the same definition version and its stored input, from the first step. The resume epoch does not change. The audit has the repair kind `start` with the outcomes `interrupted` and `started`.

- Every repeated start counts as an attempt, also if it succeeds, because the start itself could be what stops the process. After `agentic.reconciler.start-max-attempts` the row becomes `FAILED`.
- A pass waits for `agentic.reconciler.start-stale-after` and the backoff. `retry` and `recover` (9.6) start the workflow at once.
- A workflow that must not run now, for example because its delegation grant has ended, is held as after any restart (9.2). This does not count as an attempt.
- A cancellation that comes first wins. The workflow then ends without a start (9.14).
- A workflow begins once, and not after its end. If a process was paused before Flow's first record and another one has started or ended the workflow since, the registry refuses this record. The paused process does not run a step of this workflow, and its other workflows go on.

Limits:

- **Several replicas.** Only the replica that holds or takes the workflow starts it again (9.22).
- **Upgrade.** A version before V77.17 did not record any of this. If it prepared a workflow and the engine does not hold it, the old rules apply (9.2).
- Definitions that `quarkus.flow.persistence.exclude-workflows` names are never started again: Flow stores nothing of their workflows, so nothing would show that they have begun.

Tests: `LifecycleRecoveryIT` stops the packaged application at each point of a start before the first step and starts it again. `InterruptedStartTest` checks with the real engine that each step runs once, that the first record and `STARTED` share a transaction, and that a late beginning is refused. `ReconcilerRepairTest` has the rules, and `EngineStartMigrationTest` the upgrade.

### 9.16 Time limits of steps and groups

Every step can have a time limit, also a group, that is a step with steps inside it (`do`, `for`, `fork`, `try`). A `try` can also limit the time of each attempt and of all attempts together (`retry.limit`). When the time is over, Flow stops waiting for the step: the workflow goes another way, or it fails. But Flow does not stop the step. With Flow alone:

- Whenever a step inside a group ended, the next one began. So an effect could come long after the workflow had gone another way, and after a retry the steps of two attempts could run at the same time.
- A step that ended too late still changed the context of the workflow (`export`) and was recorded as completed. After a restart the workflow then went on behind this step, although it had already gone the other way.
- If the workflow had ended by then, the step could not be recorded. This counted as a lost checkpoint and stopped the whole process (12.1).

Flow waits for its listeners before it runs a step, and again when the step has ended. `TimeLimitGuard` is among the first of them, and it never answers if the time of the step or of a group around it is over. So a step does not begin, or its end is not recorded, and the other listeners do not hear of it. The answer to a late call is dropped even before `export`. The log names the step and the one whose time is over: with INFO if the step did not begin, and with WARN if its result does not count, because then its effect has probably happened. This also holds for groups inside groups, for the next pass of a loop, for each branch of a `fork`, and for the steps of a `catch` when all attempts together are out of time.

The time counts from the start of the step or of the attempt. Flow starts its own timer a little later, when the first steps give their thread back, and this timer ends the step at the same time. If steps keep the thread for longer than the limit, Flow alone would let the group complete. Now it runs out of time.

**After a restart** Flow alone begins each time limit again. With a release every day, "ask again after two days" would never happen. `TimeLimits` therefore gives each running step one end, which the timer of Flow, the guard and the waits for events (12.3) all use:

- A limit of more than a minute keeps its end, for a step or a group (`timeout`) and for all attempts of a `try` together (`retry.limit.duration`). The end is recorded before the step begins (V77.29, `task.time_limit`). The time goes on while the application is down.
- If it is over by then, or nearly, the step still gets a minute. A call that the restart interrupted is made again, and without time for it each release could make workflows fail.
- A step that waits for an event or a person does not get this minute, because there is nothing to repeat: the workflow goes on at once as after every time limit, and nobody is asked again for a moment. There is one exception. If a person had rejected in time and the workflow does not know it yet, the step waits for that, so that the rejection stops the workflow.
- A limit of up to a minute, and that of a single attempt (`retry.limit.attempt.duration`), begin again.
- A step that began before the upgrade has no record. Its limit begins again once.

After a time limit, and after the delay of a retry, Flow goes on in the only timer thread of the JVM. While a listener worked there, for example on a checkpoint, no other time limit in the process could end. `TimerThreadGuard`, also among the first listeners, lets the workflow go on in a thread of the application. It also gives the timer thread the class loader of the application, because the work that comes from there keeps it. With a wrong one, the first HTTP call of a process could make all later ones fail until a restart.

Limits:

- **A step that has begun is not stopped.** Its effect can still come after the time limit. The workflow does not know of it, only the log does.
- **The time limit can end while the step is being recorded.** If the workflow handles this in a `catch`, the database keeps what was recorded first (9.13): once the failure is recorded, it refuses the records of the steps in that attempt. If the process stops between the record of the step and that of the failure, the workflow goes on behind the step, and nothing of the handling has happened.
- **`export` of a late step that is not a call**, such as `listen` or `run`, still changes the context.
- **Sub-workflows** are not reached (9.9, item 9).

Tests: `TimeLimitGuardTest` and `TimerThreadGuardTest` have the cases with the real engine. In the application, `GroupTimeLimitTest` checks that a late step has no effect, `LateAnswerTest` lets a service answer too late, `RepeatedStepsRestoreTest.aTimeLimitGoesOnAfterARestart` and `HumanTaskRestartTest` restart workflows during a long limit, and `RepeatedStepsRestoreTest.aStepThatEndsAfterItsTimeLimitDoesNotCount` restarts a workflow after that.

### 9.17 The time limit of a whole workflow

A definition can limit the time of the whole workflow with a `timeout` at its top, by value or by the name of a limit in `use.timeouts`. Flow ignores it: with the engine alone, a workflow with a limit of 200 ms ran for 700 ms and completed. So the registry keeps the limit. `InstanceService` pins the deadline together with the new instance (`task.instance_lifetime`). If `agentic.reconciler.max-lifetime` is set as well, the shorter one counts. The reconciler cancels a workflow that is past its deadline, also after a restart. The history then has the reason `reconciler.lifetime.exceeded`.

- **The time counts from the creation of the instance.** It goes on while the application is down.
- **It is exact to the interval of the reconciler**, `agentic.reconciler.interval`, 30 seconds by default. Until then more steps can start. As with every cancellation, a step that has begun is not stopped.
- **The workflow ends as `CANCELLED`.** The workflow language describes a fault with a timeout error instead.
- **The limit has to be a fixed time** between a millisecond and 100 years. With one that is calculated, has an unknown name or is out of this range, the application does not start (9.4).
- **It holds for new workflows.** Those that an earlier version has started have no such deadline.
- **Sub-workflows** are not reached (9.9, item 9).

Tests: `WorkflowTimeLimitTest` has the ways to write a limit, `InstanceLifetimePinTest` that the shorter one is pinned, and `OverdueWorkflowTest` runs a workflow in the application that is cancelled after its limit.

### 9.18 Calls through the effect ledger

A restart repeats the step that was running, and a `retry` repeats all steps of an attempt. An approved `call: http` step does not ask its service for the same thing twice ([ADR 0036](adr/0036-call-services-from-workflow-steps-through-the-effect-ledger.md)). `EffectCalls` wraps the call of the engine:

1. It finds the key. `StepOccurrences` counts how often the step has completed before, in the same pass and in the same attempt of everything around it. The number of the attempt itself is not part of the key.
2. `DurableEffects` records the intent and the attempt, and waits until both are in the central audit trail.
3. The engine sends the request, with the key in a header.
4. The answer is stored (`effect.reply`, V77.20), and then the outcome.

| What happens | What the step does |
|---|---|
| The service answers with success | It goes on with the answer |
| The step runs again after that, because of a restart or a retry | It goes on with the stored answer. Nothing is sent |
| The service answers with a status in `rejected-statuses`, or cannot be reached at all | It fails with this error. The next attempt has a new key |
| Anything else: another error, a broken connection, no answer within `time-limit`, a crash | It repeats the call with the same key within `replay-window`, after 1, 2, 4 seconds and so on. The outcome is in `effect.manual_resolution` until it is known |
| `replay-window` is over, or zero | It waits until an [operator has recorded the outcome](#settle-a-call) |
| Somebody has recorded that the call was done, and the answer is not known | It fails with `urn:open-workflow-agentic:effect-without-answer`, status 409 |
| Somebody has recorded that it was not done | It fails with `urn:open-workflow-agentic:effect-not-done`, status 409. The next attempt has a new key |
| The request differs from the one that was made with this key | It fails with `urn:open-workflow-agentic:effect-conflict`, status 409 |
| The time of the step is over, or the workflow is cancelled or has ended | It sends nothing more, also if the workflow ends while the call is being recorded (`PurchaseTest`): then the call counts as not done. An unknown outcome stays open. A request that is on its way already cannot be taken back |

| Setting of `agentic.effects.calls.<name>` | Default | |
|---|---|---|
| `definition`, `definition-version`, `position` | | The step, for example `do/0/order/try/0/charge` |
| `undoes` | none | The name of the entry whose call this step takes back, see below |
| `key-header` | `Idempotency-Key` | The header for the key. The step must not set it itself |
| `replay-window` | `PT0S` | How long the service recognizes a key, up to 30 days |
| `rejected-statuses` | none | The error statuses that mean "not done, and it will not be done" |
| `time-limit` | `PT1M` | How long one call may take, up to an hour |
| `max-concurrent` | `2` | Calls at the same time in this process, up to 4 |

**Steps that are not approved.** A crash repeats them, and nobody would notice. So the application does not start if a `call: http` step with another method than GET, HEAD or OPTIONS is not approved, and names these steps. There are three ways on:

- Approve the step, if its service recognizes repeated requests or if an operator shall settle the open calls.
- List it in `agentic.effects.repeatable`, if a repetition does no harm. An entry is the definition, its version and the position, for example `agentic/report:1.0.0 do/2/notify`; commas separate the entries. The delivered list has the two examples, and your own list replaces it. Entries for definitions that do not exist are ignored.
- Set `agentic.effects.refuse-unapproved=false`. Then there is only a warning in the log.

Other kinds of calls, such as `call: openapi`, are not checked (`UndecidedCallsTest`).

The application does not start if an entry fits no step, or if the step is in a `listen` with `foreach`, or in a `try` that has both a `retry` and steps in its `catch`, unless one of these steps undoes the call.

- **The HTTP client must not repeat requests by itself**, otherwise the application does not start with an approved step. The shipped settings turn that off for the default client. A named client needs `resilience.retry.max-retries=0` too.
- **Do not list a status that can also mean "not yet known"**, such as 408, 429 of a gateway, 500 or 504.
- **Expressions in the request must give the same result again.** The address, the query and the body are compared, the headers are not.
- **Only workflows of the registry can do this.** In a sub-workflow (`run: workflow`) an approved step fails.
- **A retry by an operator (11.3) starts a new workflow** with other keys. It makes all calls again.
- **After a backup was restored**, each new call of a workflow from the backup counts as one that may have been made ([backup and restore](backup-and-restore.md)).

**Undoing a call** ([ADR 0040](adr/0040-undo-a-call-with-a-step-of-the-workflow.md)). If a workflow cannot go on, a step can take back what an earlier one did:

```yaml
- order:
    try:
      - charge: { call: http, ... }
      - ship: { call: http, ... }
    catch:
      do:
        - refund: { call: http, ... }
```

```properties
agentic.effects.calls.charge.position=do/0/order/try/0/charge
agentic.effects.calls.refund.position=do/0/order/catch/do/0/refund
agentic.effects.calls.refund.undoes=charge
```

| The earlier call | What `refund` does |
|---|---|
| Was done | It calls its service. When that has confirmed, the ledger shows the earlier call as `COMPENSATED` |
| Was rejected, or never made | Nothing. Its input is its output |
| Has an unknown outcome | It waits until the outcome is known |
| Is undone already | It goes on with the stored answer. Nothing is sent |

- **The service refuses the undo** (`rejected-statuses`): the step fails, and nothing is tried again. The earlier call still counts as done. It is in the queue for somebody, the metric `agentic_effects_outcomes_total` counts `not_undone`, an [alert](operations-observability.md#effect-not-undone) follows, and the operator view shows it under `unresolvedCalls` (11.1). Once somebody has undone it in another way, they [record that](#settle-a-call).
- **The outcome of the undo is unknown**: as for each other call. Here a service that cannot be reached counts as unknown too, because a refusal is final.
- **A later attempt of a `retry`** makes an undone call again, with a new key.
- **Places:** the undo comes after the earlier step in the same list, also if that one is inside a group or a `try` there, or in the `catch` of the `try` around it. The application does not start if the earlier step is in a loop or a parallel branch without the undo, or if a step in between leads back.
- **Nothing is undone by itself**, also not when a workflow is cancelled.
- An undo needs two database connections while it runs.

**Calls that wait for somebody** are listed in the operator view and closed by an operator, also after the workflow has ended: see "Settle a call" in 11.3. A waiting step looks at the ledger every five seconds, also while it pauses before it repeats the call.

Tests: `SettleCallsTest` for the decisions of operators. `UndoCallsTest`, `PurchaseTest` (T13) and `StepPlacesTest` for undoing. `EffectCallsTest` runs workflows whose service loses answers, rejects calls, is slow, stops or does not run. `EffectRestartTest` stops the process before and after the answer. `ApprovedCallsTest` has the approvals.

### 9.19 Slow services and overload

The engine occupies a thread for each call until the service has answered. `ServiceCalls` bounds that for `call: http` and `call: openapi` ([ADR 0037](adr/0037-bound-the-calls-to-each-service-and-let-the-others-wait.md)). Further calls wait without a thread until it is their turn, and the services take turns.

| Setting | Default | |
|---|---|---|
| `agentic.calls.max-concurrent-per-service` | `20` | Calls of this process at the same time to one scheme, host and port |
| `agentic.calls.max-concurrent` | `100` | The same for all services. With the calls of 9.18 it can be at most three quarters of `quarkus.thread-pool.max-threads`, otherwise the application does not start |
| `agentic.calls.max-waiting` | `1000` | While so many calls wait, no new workflow is started: 503, also for events and for a retry by an operator. Schedules try again at their next check |
| `quarkus.flow.http.client.read-timeout` | `300000` | Milliseconds without an answer after which a call ends with a communication error of status 408. Whether the service has done its work is then not known |

- **A waiting call is no failure.** But the time counts for the `timeout` of the step. If that is over before its turn, the call is not made. The same holds for a workflow that has ended.
- **After a restart** the waiting steps run again. Their service was not asked before.
- **A service that fails gets fewer calls, and no call fails because of that.** After five failures in a row it gets one call at a time. Each good answer doubles that, up to the usual limit. A failure is no answer at all, or the status 429, 502, 503 or 504; other errors belong to the single request. If the answer 429 or 503 has `Retry-After`, the service gets no call for that time, but for at most 5 minutes. The step whose call failed gets the error as before, and its `try` can handle or repeat it. The repetition goes through the same queue.
- **What to watch:** `agentic.calls.slowed.services`, `agentic.calls.running`, `agentic.calls.waiting`, `agentic.calls.waited` (how long) and `agentic.calls.refused.starts`. When starts are refused, the log names the service that most calls wait for, at most once a minute.

**Answers that are not JSON.** If a service succeeds without content, for example with 204, the result of the step is `null`. A `text/*` answer is a string. Before, both failed the step although the service had done its work. Other formats still fail it.

**JSON answers.** The platform reads them itself. The reader of Quarkus (3.39.5) uses the context of the request, and another thread clears that as soon as the answer has arrived. If that happened at the wrong moment, the step failed with a `NullPointerException` although the service had done its work. It was rare: CI found it once in a test with several hundred calls.

**A process that stops meanwhile.** The next one resumes all workflows at once, and the same limits hold. Only the calls whose answer was not recorded are made again.

**A process that cannot record answers** makes no further calls. That is so after a lost checkpoint (12.1), and with several replicas also without a valid lease (9.22). Before, it went through all waiting calls, although another process had to make every one of them again. It notices the loss when a checkpoint fails, at the latest after `agentic.persistence.commit-timeout`. Until then answered calls make place for new ones, so more calls than the limit can have to be repeated.

**The database.** A request that needs it while it cannot be reached gets 503 and can be repeated with the same key. A login may take 10 seconds and an answer 5 minutes (`loginTimeout` and `socketTimeout` of the driver, set in `application.properties`). Without the first limit, one login that a broken network swallowed was the last one of the process, because the pool opens its connections with one thread. Without the second, the outbox could wait for ever. A migration of a very large table can need more than 5 minutes for one statement. What happens to running workflows is in 12.1.

**The first calls.** The engine's HTTP client exists before the first workflow starts. Before, the first calls created it, and in one test run one of two simultaneous calls failed.

Tests: `OverloadTest` (T17), `OverloadRestartTest`, `DatabaseOutageTest`, `SilentDatabaseTest`, `FirstCallTest`, `ServiceCallsTest`, `SilentServiceTest`, `CallQueueTest`, `RetryAfterTest`.

### 9.20 Too many requests

One caller, or one tenant, cannot take all the time of the application ([ADR 0038](adr/0038-limit-the-requests-of-each-caller-and-tenant.md)). Who sends more than their share gets 429 with `Retry-After` in seconds, and nothing has happened. The same request can be sent again.

| Setting | Default | |
|---|---|---|
| `agentic.requests.per-caller` | `100` | Requests a second from one caller of a tenant. `0` for no limit |
| `agentic.requests.per-tenant` | `300` | The same for all callers of a tenant together. `0` for no limit |
| `agentic.requests.burst-seconds` | `5` | After a quiet time so many seconds' worth can come at once, by default 500 and 1,500 requests |

- **All interfaces that need a caller count together:** starts, reads, events, human tasks, operations, agents and the audit trail. Health checks and metrics have no limit.
- **Only verified callers count.** A request without a valid token gets 401 and uses up nobody's share. A flood of those has to be stopped before it reaches the application.
- **Each process counts for itself.** Three replicas together take up to three times as many.
- An operator shares the limit of the tenant with its other callers. If a tenant is over its limit, a cancellation can get 429 as well and has to be repeated.
- **What to watch:** `agentic.requests.refused` with the tag `limit` (`caller` or `tenant`).

Tests: `RequestLimitsTest`, `RequestLimitsApiTest`.

### 9.21 Releases, rollbacks and changed definitions

A workflow goes on with the definition it began with ([ADR 0039](adr/0039-continue-a-workflow-only-with-the-definition-it-began-with.md)). This is what a restart with another release does to the running workflows:

| The release has | Running workflows |
|---|---|
| Their version with the same content, and maybe newer ones | Go on. Both versions run side by side |
| Their version no longer, for example after a rollback | Stay as they are, and are reported as `instance.absent`. They go on when a release has the version again. A new start gets 422 |
| Their version with other content | The same. The log has an error for each of them: `its definition has other content now than when it began, under the same version` |

- **Keep each version in the releases until its last workflow has ended.** `select definition_id, definition_version, count(*) from task.instance where status not in ('COMPLETED', 'FAILED', 'CANCELLED') group by 1, 2` shows which are still needed.
- **Never change the content of a version that has been released.** Comments and the format may change.
- A workflow that is held does not run, but its time limits go on. By default one that waits fails at its deadline (9.2). It can be cancelled at any time.
- `task.definition_content` shows what a version said when a workflow began with it.
- **Keep the approvals of calls (`agentic.effects.calls`, 9.18) as long as the version.** A workflow whose calls lack an approval that they had when it began, have another `key-header` or undo something else is held as well ([ADR 0048](adr/0048-continue-a-workflow-only-with-the-approvals-of-its-calls.md)). Otherwise an interrupted call would be made again without its key. To withdraw an approval, set `replay-window=PT0S`. New approvals do no harm.
- Prompts, models, tools, policies and all other settings are not held. A new release changes them for running workflows, too.
- With several replicas the new release can replace the old one replica by replica. Each workflow is left to a replica that has its version, also if the only one that has it is lost: it then waits for the next one, and a start that was interrupted waits, too. **Start workflows of a new version only when all replicas have it**: one without it answers 422. This holds for replicas of the same build with different definitions. Different builds at the same time are not tested.

Tests: `VersionRolloutTest` (T28) runs five releases one after the other: the first, one with a second version, a rollback, one with changed content, and the correction. `RollingReleaseTest` replaces two replicas one after the other. `DefinitionContentTest` covers what counts as a change. `ApprovalRolloutTest` takes an approval away while a call is open, and changes its header.

### 9.22 Several replicas

Several processes can share the workflows of one database, and each workflow runs in one of them ([ADR 0042](adr/0042-only-the-process-that-holds-a-workflow-goes-on-with-it.md)). Set `agentic.reconciler.multi-replica=true` in all of them.

1. **One lease for each process.** `task.runtime_process` has a row for each process. The process renews its lease every third of `agentic.replicas.lease`, and gives it up when it stops. Only the clock of the database counts.
2. **One holder for each workflow.** `task.instance.holder` names the process. It is written with the engine's first record.
3. **Takeover.** If the holder has stopped or its lease has expired, the reconciler of another replica takes the workflow, restores it from the engine's records and goes on with it as after a restart (repair kinds `takeover` and `resume`). With the defaults this takes at most about a minute, and after an orderly stop at most half a minute.
4. **A process that lost a workflow stores nothing for it.** Every checkpoint checks the holder in its own transaction. This also holds for a process that was paused and does not know of its loss. Its other workflows go on. Its reconciler ends the lost workflow in its memory and logs `another process goes on with the workflow`.
5. **A short outage of the database takes nothing away.** If nobody took the workflows, the process renews its lease and goes on. During an outage all leases expire. So a process that comes back leaves the others one more lease of time before it takes their workflows.
6. **A process that may have lost its workflows calls no service for them.** The calls of 9.19 wait while its lease is not valid, and until it has stopped what it lost.
7. **What a lost process still blocks in the database ends.** All sessions of a process have its name (`application_name` is `open-workflow <id in task.runtime_process>`). The other processes end those that hold a lock, at each pass of the reconciler and each time they renew their lease. The second is needed because the reconciler can wait for such a lock itself. Otherwise a workflow could stay blocked after a broken network until the database server notices it, which takes about two hours with the usual settings of Linux.
8. **A process that lost a checkpoint (12.1) does not renew its lease.** It needs a restart, and the others do not wait for that.

With one replica (the default) a new process does not wait: when it starts, it declares all others ended. An old one that still runs can then store nothing. It logs `another process has replaced this one`, and it has to be stopped.

Limits:

- A step that was running when its process was lost runs again, with a higher resume epoch (9.7). A paused process can still finish a call that it had begun, but it cannot record the step.
- A workflow that nobody holds is left alone for `agentic.reconciler.start-stale-after`, because another replica could be about to begin it.
- With several replicas, a workflow that another one runs as a step is not restored. The step of the outer workflow starts a new one.
- A replica that cannot restore a workflow, for example without its definition, gives it back and does not try again until it is restarted.
- Workflows do not move from a busy replica to an idle one.
- All replicas need the same database user, because only that one, or a role with `pg_signal_backend`, can end their sessions. The [restricted role](../deploy/runtime-role.md) is enough; the tests with several replicas use it.

Point 7 also holds with one replica, for the process that a new one has replaced.

**Replicas of two versions.** During a release, replicas of the earlier version run beside those of the next one, on a database that the next one has already migrated. So a migration must leave everything as the earlier version needs it: add, and remove only in a later release. Try each release first, with an empty database:

```bash
python3 tools/try_rolling_release.py <earlier git ref> [--kill]
```

It builds both versions and replaces two replicas one after the other, while 21 workflows wait for a service, a person, events, a `wait`, or the delay of a retry. It fails if one of them does not complete, if a call that had its answer is made again, or if a repeated approved call has another key. The CI does not run it. A version from before V77.24 does not know that others can hold workflows and must not run beside a later one (9.23): with such a version the check fails.

Tests: `WorkflowHoldersTest` checks the rules for claims. `LifecycleRecoveryIT` runs two real processes on one database: one is killed, one is paused and comes back, and one is replaced. `ReplicaEventTest.aLockOfALostReplicaIsReleasedAlsoWhenTheReconcilerWaitsForIt` checks point 7. `ReplicaLoadTest` does the same with 200 workflows whose service does not answer: one process is killed, one loses its connection to the database, or both do. On Kubernetes, [`verify_takeover.py`](../experiments/wp109-kubernetes/README.md) checks the loss of a pod, a rolling update and the loss of a node. The CI does not run it.

### 9.23 A normal stop

A release stops the old process with SIGTERM. The engine then closes its connections to services before the application learns of the stop. A call that this cut counted as a failed step, and the workflow ended as `FAILED`. A crash did not have this effect.

`OrderlyStop` now comes first, while everything still works:

1. No step asks a service any more, and no event or human decision is handed to a waiting step.
2. The calls that run get up to `agentic.lifecycle.stop-patience` (10 seconds) for their answers. An answer in this time is recorded. Without running calls the process does not wait.
3. Then the commit gate (12.1) records nothing more. A call that is cut now changes nothing.
4. The next process, or another replica, goes on as after a crash. It makes the calls again that had no answer.

Limits:

- **A call without an answer is made twice**, once by each process, as after a crash. For services that recognize repeated requests, use the effect ledger (9.18).
- **The platform has to wait long enough before it kills.** Kubernetes waits 30 seconds by default. A longer patience needs a longer `terminationGracePeriodSeconds`.
- New requests are still accepted while the process waits. What they start is recorded or goes on in the next process. Take the process out of the load balancer first.
- `quarkus.shutdown.delay-enabled=true` is needed when the application is built. Without it nothing of this happens.

**The first upgrade from a version before V77.28.** The old version does not have this yet, and a new one cannot add it. Either stop it when no workflow waits for a service, or kill it (`SIGKILL`) instead of stopping it: then all workflows go on, and calls without an answer are made again. Never let it run beside the new one. It does not know that others can hold workflows, so both would make the same calls, and events could be lost for the workflows of the old one. Nothing detects this.

This was tried once with the packaged application of `c4e1bdb` and this version, on one database, with seven workflows: two waiting for a service, one of them in a loop, and one each for a call through the effect ledger, a person, two events, a `wait` and the delay of a retry. After `SIGKILL` all seven completed. After a normal stop of the old version the two that waited for a service had failed. From this version to itself all seven completed after a normal stop, too.

Tests: `LifecycleRecoveryIT.aNormalStopFailsNoWorkflow` stops the packaged application while two services have not answered, and fails without the build setting. `OrderlyStopTest` checks the order.

## 10. Outbox and projection (WP-105b)

Every change of an instance or an agent task writes an outbox row in the same transaction as its history row. A relay delivers the rows to consumers in order. The consumer `TaskViewProjector` keeps `task.task_view`, a read model with one row per instance. The projection is never a source of truth.

### 10.1 Tables (migrations V14 and V15)

| Table | Row | Notes |
|---|---|---|
| `task.outbox` | One event per history row | `id` is a bigint identity, so it gives the delivery order. `aggregate_type` (`INSTANCE` or `AGENT_TASK`), `aggregate_id`, `aggregate_version` (unique with the type), `partition_key` (the instance id, for both types), `event_type` (`instance.created`, `instance.updated` for a change that keeps the status, `instance.status_changed`, and the same three for `agent_task`), `payload` (jsonb: tenant, owner, definition id and version, previous and new status, reason, actor, occurred time), `occurred_at` (equal to the history row's time), `published_at`, `attempts`, `next_attempt_at`, `failed_at`, `last_error` (exception class name, never its message). |
| `task.task_view` | One row per instance | Instance id, tenant, owner, definition id and version, instance status and version, current agent task id, status and outbox id, `waiting_for_human` (generated: instance `WAITING` or agent task `WAITING_FOR_HUMAN`), last reason, last transition time, `last_outbox_id` applied, `updated_at`. |

Writes: `JdbcInstanceStore` (insert and replace) and `JdbcTaskStore` (insert and replace) call `OutboxEntry.writeTo` in their transaction. No other path writes outbox rows. `JdbcTaskStore` first locks the instance row, which serializes the writes of one instance, so the outbox id order of an instance is its commit order.

### 10.2 Sequence

```mermaid
sequenceDiagram
    participant S as Store (instance or agent task)
    participant DB as PostgreSQL
    participant R as OutboxRelay
    participant P as TaskViewProjector
    S->>DB: lock the instance row (agent writes), change the row
    S->>DB: history row and outbox row, commit
    R->>DB: claim a batch: FOR UPDATE SKIP LOCKED, id order, partition not blocked
    R->>P: apply(connection, event), inside a savepoint
    P->>DB: update task_view where last_outbox_id < event id
    R->>DB: published_at = now(), commit (same transaction)
```

The relay runs in each process on a single-thread executor (`OutboxRelayService`, every `agentic.outbox.relay.interval`, default 500 ms). db-scheduler is not used: the relay polls a table, it does not fire at a time, and several processes may poll at once because the claim skips locked rows. Configuration keys: `agentic.outbox.relay.enabled`, `.batch-size` (20), `.max-attempts` (5), `.backoff-base` (1 s), `.backoff-max` (1 min), `.interval`, `.lock-timeout-ms` (5000), `.statement-timeout-ms` (30000), and `.idle-transaction-timeout-ms` (30000). The database caps each relay transaction at these limits, or an already stricter database setting. If a consumer stalls while its transaction is idle, PostgreSQL can disconnect it, roll back its writes, and release claimed rows for another relay. Statement limits apply per statement, not to total batch duration; consumer code and network/connection acquisition can still block. Consumers must only write through the relay connection and remain idempotent.

### 10.3 Ordering and delivery guarantees

- **Order within an instance.** The relay claims a row only when no earlier row of its partition is unpublished. "Unpublished" includes rows in backoff, failed rows, and rows another relay holds. So a later event of an instance is never delivered before an earlier one. Other instances are not blocked by it.
- **No two relays on one instance.** Two relays cannot claim two rows of one partition at once, for the reason above. `OutboxRelayTest.fourRelaysDeliverEveryRowOnceAndInOrderWithinAnInstance` runs four relays over 300 events of 60 instances and checks that each event is delivered once and each instance's events in version order.
- **At least once.** A row is marked published in the same transaction as the consumer's writes. A crash before the commit redelivers the row. A row can also be redelivered when an operator re-queues it. Consumers must be idempotent (`OutboxConsumer` javadoc).
- **Idempotent projection.** Each view row stores `last_outbox_id`. An event is applied only when its id is greater, in the same statement as the change. A duplicate or an older event changes nothing (`TaskViewProjectionTest`, `OutboxRelayTest.aRowDeliveredTwiceChangesNothingTheSecondTime`).
- **Agent event before its instance.** Not possible in order. If it happens anyway (for example a manual edit), the projector refuses it, the relay retries with backoff, and the row stays unpublished.

### 10.4 Failure and poison rows

- A consumer that throws has its writes for that event rolled back to a savepoint. The row gets `attempts + 1`, and `next_attempt_at` moves by `backoff-base × 2^(attempts−1)`, capped at `backoff-max`.
- After `max-attempts` the row gets `failed_at` and `last_error`. The row stays in the table and is never dropped. It blocks the later rows of its own instance, so the view never shows a later state over an unapplied earlier one. Other instances continue.
- **Operator procedure.** `OutboxAdmin.failures(limit)` lists failed rows (class name of the last error, the time, the event). Fix the cause, then `OutboxAdmin.requeue(id)`. The row's attempts are reset and it is delivered again, in order. `requeue` returns false for a row that is not failed. The operations API (section 11) does not expose the requeue; it is a maintenance action for an operator with direct access.
- **Lag.** Micrometer gauges, read at most once a second: `agentic.outbox.unpublished` (count, failed rows included), `agentic.outbox.unpublished.oldest.age.seconds`, `agentic.outbox.failed`.

### 10.5 The projection

- `TaskViewProjector` is the only consumer in this slice. Instance events set the instance fields. Agent task events set the current agent task fields, so the current agent task of an instance is the one with the latest agent event.
- `updated_at` and `last_transition_at` are the time of the event, not the projector's clock. That is what makes a rebuild comparable with the live view.
- `TaskViewQuery` reads one tenant at a time, filters by status and definition, and pages by instance id (a ULID, so creation order). The cursor is the encoded last instance id. `snapshot()` is for verification.

### 10.6 Rebuild

`TaskViewRebuilder.rebuild()` deletes the view and recreates it in one transaction. It takes `share row exclusive` locks on the outbox and the view, so relays and the projector wait while it runs. It folds the **published** events from the history tables, the same set the projector has applied. An event that is not published yet (in backoff, failed, or still in flight) is in neither the live view nor the rebuild, and it appears in both once it is published.

`TaskViewRebuildTest` deletes every row and rebuilds, then compares the live rows with the rebuilt rows, field by field. `OutboxKillIT` checks the same against the registry after a process restart.

### 10.7 What 105c and 105d may rely on

- `task.outbox` holds every change of an instance and an agent task, in order, from the first insert. Rows are not deleted in this slice (no retention yet).
- `task.task_view` is for reading and for dashboards. Repairs and decisions read the registry and history (ADR 0002). The view may lag by the relay interval plus the backlog, shown by the lag gauges.
- 105c may use `OutboxAdmin.lag()` and `failures()` to detect stuck work. A failed row is not a reason to repair the instance; it is a projection problem.
- 105d may call `OutboxAdmin.requeue` and `TaskViewRebuilder.rebuild`. Rebuild takes locks, so it is a maintenance action, not a request-path action.
- Any new writer of a registry or agent task row must go through the stores and hold the instance row lock, or the partition order breaks.

### 10.8 Not in this slice

- Retention of published outbox rows.
- Consumers outside the database. A consumer must be local to the relay's transaction.
- The engine observer that writes `WAITING`, `COMPLETED` and `FAILED` from engine events is built in 105c (section 9). Its changes go through the same store, so they also write outbox rows.
- A multi-node deployment test. The kill test runs one process at a time against one Postgres. The four-relay test shares one JVM.

## 11. Operations API (WP-105d)

Code: `InstanceOperations`, `InstanceInspection`, `OperationKeys`, `OperationsProducers` (package `runtime.operations`); `OperationsResource` and `ProblemException` (`runtime.api`); `Pep.instanceOperation` (`runtime.policy`). Schema: V40 (`task.operation_request`). Policy: `modules/oa-runtime/src/main/resources/policy/operations`.

### 11.1 Endpoints

All routes act on one instance named in the path. The caller comes from `CallerContextResolver` (section 4).

| Method and path | Operation | Scope when the policy is available | Main policy unavailable (ERROR) | Success | Idempotency-Key |
|---|---|---|---|---|---|
| `GET /operations/instances/{id}` | inspect | `oa.inspect` | refused, 503 | 200 | not used |
| `POST /operations/instances/{id}/cancel` | cancel | `oa.operate` or `oa.recover` | allowed with `oa.recover` (safe recovery) | 202; 200 for a no-op, and 200 for a direct cancel of a `STARTING` row with no engine id | required |
| `POST /operations/instances/{id}/retry` | retry | `oa.operate` | refused, 503 | 202 (a `STARTING` row restarted, or a new linked instance for a `FAILED` row); 200 for a repeat of a retry of a `FAILED` row | required |
| `POST /operations/instances/{id}/pause` | pause | `oa.operate` or `oa.recover` | allowed with `oa.recover` | 501, see 11.3 | required |
| `POST /operations/instances/{id}/recover` | recover | `oa.operate` | refused, 503 | 200 | required |
| `POST /operations/instances/{id}/events/set-aside` | set-aside-event | `oa.recover` | refused, 503 | 200 | required |
| `POST /operations/instances/{id}/calls/settle` | resolve-effect | `oa.recover`, and a verified token | refused, 503 | 200 | required |

Inspect returns the registry row, the full history, the task view row (`taskView`, null until the projector has applied the instance), the outbox summary (`outbox`: unpublished rows, failed rows, the last failure's event type and exception class), the latest 100 repair events (`repairs`), and the received events (`events`: how many came, how many of them no step has used, and the latest 100 of those with their step, type, source, ID and times; `setAside` and `latestSetAside` are the same for events that an operator has set aside, with the operator, the time and the reason). The content of events is never shown. `unresolvedCalls` lists calls through the effect ledger that somebody has to look at, also after the end of the workflow: the latest 100 whose outcome nobody knows, or that the service refused to undo (9.18), each with `step`, `key` (what the service got with the call), `target`, `problem`, `undoneBy` and `since`. After the end of the workflow a call that a process did not finish is listed too. `progress` tells where the workflow is (below). Inspect writes nothing except its audit events. The `instance` of the response carries `retriedFrom`: the id of the FAILED instance this one retries, or null. `retries` lists the ids of the instances created to retry this one, oldest first.

`progress` is null before the engine has begun and after the workflow has ended, because the engine deletes its records then. Otherwise it has:

- `finished`: how many runs of steps are finished, and `latestSteps`: the latest 100 of them, oldest first, each with `step` (its place in the definition), `run` (1 for the first), `finishedAt` and `next`, the step that follows. A group of steps is a step as well.
- `open`: what has begun and is not decided, at most 100 of each kind:

| `kind` | Fields besides `step` | Meaning |
|---|---|---|
| `human task` | `since`, `humanTask`, `status`, `until` | A person has not answered yet |
| `service call` | `since`, `target`, `unknownSince` | The outcome of a call through the effect ledger is not known. With `unknownSince` it is in the queue for unknown outcomes. After a time limit the workflow can have gone on while the outcome stays open |
| `next attempt` | `until` | The step has failed and is repeated at that time |
| `pause` | `until` | A `wait` step ends at that time |

A place longer than 128 characters is a hash (`sp1-…`) in a `service call`. A step that waits for an event, and a call that does not go through the effect ledger, are not in `open`, because only the memory of the process that runs the workflow knows of them. The `next` of the latest finished steps leads to them. What the steps work with is never shown.

Resume from pause is not offered. The state machine has no paused state, so there is nothing to resume.

### 11.2 Authorization mapping

Each call builds one `AuthorizationRequest`: the subject is the operator (kind `USER`), the action is `OPERATION`, the resource is `operation:<name>`, and the task id is the instance id. The scopes come from the caller.

- Cancel and pause go through `Pep.operation`, and `SafeRecovery` names them. Inspect, retry, recover, set-aside-event and resolve-effect go through `Pep.instanceOperation`. `SafeRecovery` is unchanged and does not name them, so when the main decision is ERROR they are refused.
- The request has no instance field, so the instance id travels in the task id. This is a deviation from the shape in `docs/policy.md`, recorded for the owner (11.9).
- A DENY from the policy gives 403. An ERROR gives 503. Both leave the instance and its history unchanged.
- The bundled snapshot is `policy/operations/operations.cedar` (version `2026-12-26.1`). Its rules are listed in that file. Cancel and pause also accept `oa.recover`, so the operator who can recover the runtime can stop work in a normal run.
- The policy source is a classpath folder named by `agentic.operations.policy-folder`. If it cannot be loaded, no snapshot exists and every decision is ERROR. Only cancel and pause with `oa.recover` are then allowed.

### 11.3 Semantics

**Cancel.** `STARTING`, `RUNNING` and `WAITING` move to `CANCEL_REQUESTED`, except that a `STARTING` row with no engine instance id goes straight to `CANCELLED` (ADR 0019, amendment 4, issue #24). The history row has the operator as actor and the reason `operator.cancel`, and its outbox row is written in the same transaction.
- **Direct cancel.** The engine never started a row with no engine instance id, so the engine's report has nothing to confirm. The cancel is decided on the row version it read. A start that records the engine instance id at the same moment changes the row first, so the cancel's write is refused as stale (409 `stale`), and the cancel must be sent again; it then takes the `CANCEL_REQUESTED` path. If the cancel lands first, the start's own write is stale, so the prepared engine instance is never started (`InstanceService`, and the reconciler for a row it prepares). The response is 200 with `outcome` `cancelled`.
- **Cancel through the engine.** For a row with an engine instance id, the reconciler's `recover` sends the engine cancel now, or leaves it to the next pass if the engine does not answer. The row becomes `CANCELLED` only on the engine's report (ADR 0019). The response is 202.
- A terminal instance is a no-op: 200 with `outcome` `already-terminal`, and no history row.
- An instance already in `CANCEL_REQUESTED` is a no-op: 200 with `already-requested`.

**Retry of a `STARTING` row.** The history row has the operator as actor and the reason `operator.retry`, and the reconciler's `retry` then starts the row now, skipping backoff. The reconciler's attempt limit (`agentic.reconciler.start-max-attempts`) still applies, so a retry cannot exceed it. If the reconciler does nothing, the response is 409 `nothing-retried`, and the history row stays as the record of the request.

**Retry of a `FAILED` instance (ADR 0019, amendment 3, issue #23).** `FAILED` stays terminal, and the failed row is not changed. The operation creates a new instance:
- It has the same tenant, owner, definition id and version, and input (the stored canonical input), its own ULID, and `retried_from` set to the failed instance. Its status is `STARTING`, and it is then started through the normal start path (`InstanceService`): the engine instance is prepared, its id recorded, and the start accepted, as for `POST /instances`.
- The response is 202 with `outcome` `retry-created`, the new `instance` (its `retriedFrom` names the failed one) and the top-level `retriedFrom`, which names the failed instance. The new row's first history row and its outbox row carry the reason `operator.retry` and name the operator as actor.
- Its idempotency key is `retry-` followed by the SHA-256 hex digest of the failed instance id and the operation's Idempotency-Key (70 characters, within the key rule). A repeat of the same call finds the row its first call created: 200 with `outcome` `retry-existing`, and nothing starts. This holds even when the operations reservation is gone.
- **One live retry per failed instance (the rule chosen for issue #23).** A retry is live while its status is not terminal (`COMPLETED`, `FAILED` and `CANCELLED` are terminal). While one is live, a retry with another key is refused with 409 `refused-live-retry`, and nothing is created. The service checks this before it inserts. The partial unique index `instance_one_live_retry_uk` (V50) also refuses a concurrent second insert, which the store reports as the same 409, so two concurrent retries cannot both be created. Once the first retry is terminal, a new retry may be created, and the links form a chain.
- The start attempt limit counts per instance. A new instance starts its count at zero, so the limit does not bound a chain of retries. Each retry is an operator decision, recorded in history and audit.
- A retry whose pinned definition the engine no longer holds is refused with 422 `refused-definition`, and nothing is created.
- **Effects.** A retry re-runs the definition from its start with the same input. An effect that the failed run had already completed runs again. This holds for calls through the effect ledger too, because the keys belong to one instance (9.18). A definition that does not meet this must not be retried (ADR 0019, Retries). The engine does not enforce this rule.
- A retry of any other status (`RUNNING`, `WAITING`, `COMPLETED`, `CANCELLED`, `CANCEL_REQUESTED`) is refused with 409 `refused-status`, and nothing changes.

**Pause.** Authorized and audited, then answered with 501 `pause is not available`. No state holds work at a checkpoint: agent checkpoints are not built (WP-201). Nothing changes.

**Recover.** Refused with 409 for a terminal instance. Otherwise: a history row with the same status and the reason `operator.recover`, then the reconciler's `recover`, whose counts are returned in the body. A repair that another reconciler holds (`busy`) is a 409, and the same key can be used again.

**Set aside an event.** The body names a received event that no step has used, as inspect shows it, and says why: `{"source": …, "id": …, "reason": …}`, the reason with at most 500 characters. No step takes the event after that, not even one that begins to wait later. The workflow itself does not change, so there is no history row; it can have ended already.
- 200 with `outcome` `event-set-aside`, or `already-set-aside` if somebody did it before. Their reason stays.
- 409 `refused-taken` if a step has taken the event, and 404 `event-not-found` if the instance has no such event. If a step begins to wait at the same moment, either the step gets the event or the operator succeeds, never both: both need the lock of the instance.
- It cannot be undone. The producer can send a correct event with a new ID. A repeat of the same event stays a duplicate.
- If `agentic.inbox.retention-sweep-cron` is set, the content is redacted soon after, and the record goes with the event after `agentic.inbox.tombstone-retention`. The audit trail keeps the operator, the source and the ID. It does not contain the reason, which can name persons.

<a id="settle-a-call"></a>
**Settle a call** ([ADR 0047](adr/0047-let-operators-settle-the-calls-that-nobody-knows-the-outcome-of.md)). Somebody has asked the service, or has undone by hand what it refused to undo. The body is `{"key": …, "outcome": …, "reason": …}`, with the `key` from `unresolvedCalls`, and a reason with at most 500 characters that says how they know. The workflow can have ended.

| `outcome` | For | What follows |
|---|---|---|
| `done` | A call whose outcome is unknown | The ledger shows it as `CONFIRMED`. A step that waits for it fails with `effect-without-answer`, because its answer is not known. If the call was there to undo an earlier one, that one now counts as undone |
| `not-done` | The same | `FAILED`. A waiting step fails with `effect-not-done`, and the next attempt makes the call again. If it was there to undo an earlier call, that one is listed as "not undone" |
| `undone` | A call that is "not undone" | `COMPENSATED`. The entry is closed |

- 200 with `outcome` `call-settled`, or `already-settled` if this outcome was known before.
- 404 `call-not-found` if the instance has made no call with this key. 409 `refused-outcome` if another outcome is known, if the call was never made, or if `undone` does not apply. 409 `busy` while the call is being made.
- **It is final.** A wrong `not-done` makes the next attempt repeat a call that was done.
- The token is checked again when the outcome is written, so 401 is possible after a long wait. Development headers are not enough: 403.
- 503 after the outcome was recorded means that not all of it is in the audit trail yet. Send the same request again.
- `effect.manual_decision` keeps who decided, and the reason. The audit trail has the decision (`effect.manual-resolution-requested`), but not the reason.

**Concurrency.** Every state change goes through `InstanceStore.replace`, which takes the row lock and checks the version. A call decided on a version that has moved gets 409 `stale`, and nothing is overwritten. The reconciler's advisory lock on the instance makes its own repairs exclusive, so a repair that holds the lock makes retry and recover answer 409, and a cancel is re-sent by the reconciler. The idempotency reservation (11.5) makes two identical requests one operation. `InstanceService.start` does not run an instance whose row changed while the engine was being prepared: the start returns the row as the operator left it.

**Isolation.** An operation changes only the instance named in its path. Another tenant's id is 404, and the audit trail records that refusal without revealing the instance.

### 11.4 Error model

Errors are RFC 9457 problem documents with `correlationId`. The detail is written by the runtime for each case (`ProblemException`), so a 503 also says what was not done.

| Status | When | Changes made |
|---|---|---|
| 400 | A mutating call without an `Idempotency-Key`, or with a key that does not match `[A-Za-z0-9._:-]{1,128}`; an event to set aside without source, ID or reason; a call to settle without key, outcome or reason | none; not audited, because it names no operation |
| 401 | No trusted caller (the default); `authority-lost` | none; without a caller not audited |
| 403 | The policy denied the operation | none |
| 404 | No instance with this id in the caller's tenant, or a malformed id (not audited when malformed); `event-not-found`, `call-not-found` | none |
| 409 | `stale`, `busy`, `key-reused`, `in-progress`, `refused-status`, `refused-terminal`, `refused-live-retry`, `refused-taken`, `refused-outcome`, `nothing-retried`, `illegal-transition` | a history row may exist for a retry or recover that could not act (see 11.3); nothing is created for `refused-live-retry` |
| 422 | A retry of a FAILED instance whose pinned definition the engine does not hold (`refused-definition`) | none; no row is created |
| 501 | Pause | none |
| 503 | The policy decision is ERROR; the audit trail cannot record the attempt; or the registry is unavailable (the same key may be repeated) | none for the first two |

### 11.5 Idempotency

- A mutating call (cancel, retry, recover, set-aside-event, resolve-effect and pause) needs an `Idempotency-Key` header. The key is unique per tenant.
- The key identifies one request: its operation and its instance, for an event also its source, ID and reason, and for a call its key, outcome and reason. The same key with another request is 409 `key-reused`.
- The key is reserved in `task.operation_request` before the operation runs. A repeat of a completed request returns the stored status and body, and writes an audit event with outcome `replayed`. A repeat while the first call is still running is 409 `in-progress`.
- A call that is refused or fails releases its reservation, so the key can be used again. A call that completes stores its response and is never changed again.
- Pause does not store its response, because 501 is not a success.
- A retry of a FAILED instance derives the new instance's key from this key (section 11.3), so the start is idempotent in the registry itself, not only in the reservation.
- A crash after the reservation and before the response is stored leaves the row `PENDING`. The key then answers 409 `in-progress` for five minutes. After that a repeat of the same request takes over the reservation and runs the operation again. This does nothing twice, because each operation acts on the state that it finds: the repeat of a cancel finds the cancellation, and the repeat of a retry of a FAILED instance finds the instance that the first call created. The repeat can therefore have another status and outcome than the first call would have had. If the first call is alive after all, it cannot change the stored response of the repeat.

### 11.6 Audit

Every attempt writes events through the trail (WP-111), with the operator as actor:

1. `policy.decision`: written by the policy enforcement point (through the shared audit sink) for every decision, including the recovery rule's decision when it applies. Its version stamps carry the policy id and the policy-set version.
2. `operation.attempt`: written before any change, with `oa.outcome` `allowed`, `denied` or `error`, and the same stamps. If it cannot be written, the call is 503 and nothing changes.
3. `operation.result`: written after the call, with the outcome label: `inspected`, `cancel-requested`, `cancelled`, `already-requested`, `already-terminal` (recorded as `noop-terminal`), `retry-requested`, `retry-created`, `retry-existing`, `recover-requested`, `replayed`, `not-implemented`, `not-found`, `stale`, `busy`, `key-reused`, `in-progress`, `refused-status`, `refused-terminal`, `refused-live-retry`, `refused-definition`, `event-set-aside`, `already-set-aside`, `event-not-found`, `refused-taken`, `call-settled`, `already-settled`, `call-not-found`, `refused-outcome`, `authority-lost`, `authority-unavailable`, `nothing-retried`, `illegal-transition`, `store-unavailable` or `failed`.

Attributes of the operation events: `oa.tenant`, `oa.instance`, `oa.operation`, `oa.outcome`, `oa.decided-by`, and `oa.correlation` when the request has one. An event to set aside is named by `event.source` and `event.id`, a call to settle by `call.key` and `call.outcome`. The instance is `audit.event.instance_id`, and the type is `event_type`. A failed result event is logged; the attempt event is the record of intent. A failed attempt event refuses the call.

### 11.7 Operations writes that the history and outbox record

The history row and its outbox row are written by `InstanceStore.replace`, in one transaction, before the reconciler is called. The reconciler's own repairs keep their own history (`repair_event`, section 9).

### 11.8 Caller and scopes

- The caller comes from a verified bearer token (WP-102, `docs/identity.md` section 2): the tenant, the subject and the scopes
  are claims of a token whose signature, issuer, audience and expiry were checked. `X-Tenant`, `X-Subject` and `X-Scopes` are
  ignored on this path.
- The development header seam still exists for tests. It is honoured only if `agentic.dev.trust-caller-headers=true` **and** the
  active profile is in `agentic.dev.header-seam-profiles` (default `dev,test`); in any other profile the application refuses to
  start with the flag set. Without a verified token and without the seam, every operation is 401.
- `POST /instances` accepts an optional `delegationGrantId` (the caller's own active grant). The instance then runs for the
  caller, and `POST /instances/{id}/reauthorize` renews it after `reauthorization.required` (`docs/identity.md` section 5).

### 11.9 Not done, and open points for the owner

- **Authentication (WP-102).** Built, and run against the testkit's fake issuer only, not a real identity provider (`docs/identity.md` section 12). Owner-scoped reads and T16 are not covered by it.
- **Pause and resume.** Need checkpoint states that do not exist (WP-201). Pause answers 501; resume is not offered.
- **Retry from FAILED (issue #23, implemented).** The failed row is not reopened, so the engine instance rule of section 9.9 (items 1 and 6) does not apply to the new instance. The rule of one live retry per failed instance, and the 409 while one is live, are the implementer's choice for the owner to confirm (11.3). Also to confirm: a chain of retries is not bounded by the start attempt limit (11.3).
- **Cancel of a row with no engine id (issue #24, implemented).** It goes straight to `CANCELLED` (11.3). A row that was left in `CANCEL_REQUESTED` with no engine id before this change is not finished automatically; the reconciler audits it.
- **The request shape.** `AuthorizationRequest` has no instance field, so the instance id travels as the task id (11.2). The policy docs should name it.
- **Outbox requeue** is not exposed through the API.
- **ADR statements.** ADR 0019 says the cancel API returns 202 and that a reconciler moves stuck `CANCEL_REQUESTED` rows. Its amendments 3 and 4 (2026-10-19) now say what a retry of a `FAILED` row and a cancel of a row with no engine id do; its Decision text does not yet. ADR 0021 does not name instance operations among its enforcement points. The ADRs were not edited beyond the status lines of amendments 3 and 4.
- **Inspect history** is not paged. Instance histories are short; repair events are capped at 100.

### 11.10 Acceptance (T16)

T16 reads: "Inspect, cancel and retry individual tasks through authorized operations" (verifies M16 and M28). The tests cover:

- Inspect, cancel and retry on registry instances, with the operator as actor, the outbox row in the same transaction, the attempt and result audit events, and the refusals (403, 404, 409, 503) of section 11.4.
- The authorization decision itself: Cedar evaluates the bundled snapshot, and the degraded mode refuses retry and recover when the policy is unavailable.

They do not cover the following, so **T16 is not annotated** (`@Acceptance` is not applied):

- Authorization by an authenticated identity is verified against the testkit's fake issuer only (WP-102, docs/identity.md section 12).
- "Individual tasks" in the sense of agent tasks: the operations act on registry instances. Agent tasks have no insert path yet (WP-201).

### 11.11 Tests

| Test | What it proves |
|---|---|
| `PepInstanceOperationTest` (oa-runtime) | Inspect, retry and recover follow the main decision; ERROR refuses them; cancel and pause keep the recovery path; DENY is final |
| `PolicyDecisionAuditTest` (oa-runtime) | One audit event per decision, with its outcome, recovery flag and policy stamps; an append failure reaches the PEP |
| `OperationsApiTest` (app-runtime) | Each endpoint with allow, deny, not found, conflict, bad request; history actor; outbox row in the same transaction; attempt and result audit; replay; key reuse; no change to other instances; terminal no-ops |
| `EffectCallsTest`, `HumanTaskWorkflowTest` (app-runtime) | `progress` of real workflows: the finished step and the next one, a call without an answer, one whose outcome somebody has to look up, a pause between two attempts, an open human task; none of their data; null after the end |
| `OperationsDegradedTest` (app-runtime) | With no policy snapshot, cancel and pause with `oa.recover` are allowed and recorded as recovery decisions; the other operations are 503 and change nothing |
| `OperationsConcurrencyTest` (app-runtime) | Eight cancels with distinct keys apply the cancel once; a cancel racing a retry never undoes an accepted cancel; a cancel during the engine prepare stops the start before it runs |
| `OperationsCallerDefaultsTest` (app-runtime) | Without the trusted headers, scope claims are not read and every operation is 401 with no audit |
| `RetryAndDirectCancelTest` (app-runtime) | Direct cancel of a `STARTING` row with no engine id (history, outbox, audit, the prepared instance never started); cancel of a row with an engine id still via `CANCEL_REQUESTED`; retry of a FAILED row creates a linked instance with the same tenant, owner, definition, pinned version and input; the links in both directions in inspect; a repeat of the same call and of the derived key starts nothing; a repeat after an interrupted call takes over its key after five minutes, only one of several does, and the interrupted call cannot change its response; one live retry per failed instance (409), and a new one once the first is terminal; retry of any other status is 409 with no row; the operator is the actor of the new instance's first history row |
| `RetryLinkTest` (oa-runtime) | The derived retry key is deterministic, depends on the call and on the failed instance, and fits the key rule; a retry request has its own fingerprint; the link is carried by new rows and kept by a status change |
| `StateMachineTest` (oa-runtime) | The edge `STARTING -> CANCELLED` exists only while no engine instance id is recorded; no other edge depends on the engine id |
| `OperationsConcurrencyTest` (app-runtime) | A cancel during the engine prepare is direct (`CANCELLED`), and the prepared instance is never started |
| `OperationsDegradedTest` (app-runtime) | With the policy engine down, a retry of a FAILED instance is refused (503) and creates no linked instance |
| `ReconcilerRepairTest` (app-runtime) | A row cancelled while the reconciler prepares its engine instance is never started |

### 11.12 Verification

Run after the last code change, with `DB_URL=jdbc:postgresql://localhost:5432/wp105d` and `-Dquarkus.http.test-port=18475`. Results of the WP-105d run above are kept as they were; the issues #23 and #24 run is in section 11.13.

- `mvn -B verify`: `BUILD SUCCESS`, exit 0. Reactor results: oa-contracts 157 tests, oa-runtime 187, oa-testkit 96, app-runtime 109 (surefire) and a further 4 in the app-runtime reactor step, all with 0 failures and 0 errors.

### 11.13 Verification (issues #23 and #24)

Run after the last code change, with `DB_URL=jdbc:postgresql://localhost:5432/wp2324` and `-Dquarkus.http.test-port=18481`:

- `mvn -B verify`: `BUILD SUCCESS`, exit 0. Reactor results: oa-contracts 157 tests, oa-runtime 193, oa-testkit 96, app-runtime 123 (surefire) and a further 4 in the app-runtime reactor step, all with 0 failures and 0 errors.
- `python3 tools/check_dependency_policy.py`: `dependency policy: holds (oa-contracts is dependency-free on the main classpath; all licences allowed for their scope)`, exit 0.
- `python3 tools/render_requirements.py --check`: `requirements docs up to date`, exit 0.
- `AcceptanceStatus --check`: `annotated test methods observed: 0 (passing: 0); markers whose class has no entry in any surefire or failsafe report: 0`, `test-status.json is consistent with the build`, exit 0.
- `python3 tools/check_dependency_policy.py`: `dependency policy: holds (oa-contracts is dependency-free on the main classpath; all licences allowed for their scope)`, exit 0.
- `python3 tools/render_requirements.py --check`: `requirements docs up to date`, exit 0.
- `AcceptanceStatus --check`: `annotated test methods observed: 0 (passing: 0); markers whose class has no entry in any surefire or failsafe report: 0`, `test-status.json is consistent with the build`, exit 0. No test is annotated, so T16 is not recorded as passing.


## 12. External events (WP-107, partial)

`POST /instances/{id}/events/{correlation}` receives a structured CloudEvents 1.0
JSON envelope (`application/cloudevents+json`, maximum 64 KiB). `{correlation}` is
the name of the step that waits for the event (12.2). Events that start a workflow go
to `POST /events` (12.6). The caller must
have a verified bearer token and `oa.events.receive`, pass the dedicated event
PEP, and match an explicit `agentic.events.producers.<name>` deployment binding
for tenant, subject kind/id, source, event type, target definition and correlation
occurrence. Without producer bindings ingress is denied. The source
`urn:openworkflow:human-decision` is reserved for internal human-decision events:
external producer bindings using it are rejected at startup, and receipt through
this endpoint is denied. People record decisions through the human task API, and
the runtime itself brings them to the step that waits ([human-tasks.md](human-tasks.md)).
Development headers are accepted only through the existing explicit
development/test caller seam. A verified bearer is rechecked after policy and audit,
after the receipt's database locks are acquired and immediately before transaction
completion, and again before returning its result. Expiry at the transaction check
rolls back a new receipt. If authority expires during commit or result audit, the
receipt may already be durable; the response is withheld and a current caller can
retry the same event id. The last application-level check cannot prove authority
remained current throughout a blocked database commit.

The complete envelope is persisted before any listener wake. A new receipt is
202, an identical source/id retry is 200, and changed content or routing is 409.
A new event for a workflow that has ended, is being cancelled or is past its wait
deadline is 410: nothing is stored, and sending it again does not help.
Tenant/target metadata in the event is untrusted. Missing authentication is 401,
denial is 403, an absent/other-tenant/definition-denied target is 404, invalid input is 400/413/415,
and unavailable policy, database or audit is 503. Retry the same event id after
an uncertain response. Retention defaults to 24 hours and is bounded to 30 days;
a duplicate never extends its original retention. Audit and fixed-label receipt
metrics are emitted; raw payloads and bearer tokens are not logged.

A successful response confirms that the event is stored, not that the workflow has
used it. Section 12.2 describes how it gets there. The contract of the receipt is in
the [first WP-107 handoff](handoffs/gpt/WP-107.md).

### 12.1 Required checkpoint commit gate

The actual JPA persistence writer is wrapped at the existing handler injection
point. Workflow persistence exclusions and all-strategy correlation wiring
remain in the existing Quarkus Flow customizer; restore reads are described in
9.13. A success
observer receives immutable engine/definition/task-position/iteration identity
only after the actual writer future succeeds. It is an internal acknowledgement
seam, through which the events and human decisions of waiting steps go.

The SDK logs and swallows exceptional lifecycle futures. Returning a failed
future would therefore allow progress without the required checkpoint. On a
write exception, cancelled writer, unknown outcome or timeout, the gate leaves
its lifecycle stage pending without holding a waiting thread or connection. It
never converts a failure or late commit into progress. The process latches
unhealthy, readiness reports DOWN, and new starts/retries are refused before
registry/engine changes. Existing identical idempotency keys still return the
original result to the same owner; another owner receives a conflict. Cancellation writes may still be attempted independently.

`agentic.persistence.commit-timeout` defaults to PT30S (positive, at most PT5M).
For up to half of this time a checkpoint waits for a database connection. Until it has one, nothing has been written, so a full
pool or a short outage of the database loses nothing and does not stop the process (`SharedPoolTest`).
There is no automatic reset or retry using the mutable in-memory workflow
context. Restore from durable state in a healthy replacement process after
storage recovers; an uncertain in-flight commit needs that same recovery path.
The liveness check asks for that process: it reports DOWN when a checkpoint was lost
and the database works again. During the outage it stays UP, because a new process could
not do more. It asks the database in the background and answers at once. So a platform
that restarts what is not live repairs this by itself; elsewhere somebody has to restart
the process. `DatabaseOutageTest` cuts the connection while 60 workflows run, and then
lets the database be silent: the next process completes all of them.
The gate does not cancel a database operation already executing. Health exposes
operation/error class/time and counts, never workflow data or credentials.

Three refusals do not stop the process, because the checkpoint is obsolete, not lost:

- It comes too late for the time limit of its step (12.3). The gate holds only this
  run of the step.
- The registry already records the cancellation of the workflow, which must never
  continue. The gate holds only this workflow, and the cancellation removes its engine
  rows. This counts only if the registry row was read under the lock that also orders
  the cancellation.
- The workflow has ended, and the engine had given up the step before because of a time
  limit (9.16). The gate holds only this run of the step. This counts only if the end was
  read under the lock that also orders the removal of the engine rows.

All other workflows run on. A timeout of the gate, a lost or expired lease, an end that
only the registry knows and every storage failure still stop the process.

Two threads acknowledge the receipts of consumed events after a checkpoint. If
more work arrives than they and their queue of 16 can take, the threads that wrote
the checkpoints do it themselves: a burst is slower, but nothing is refused.
Afterwards the workflow continues on its engine's own threads, so its next steps
cannot delay the acknowledgement of others.

A value of more than 150 bytes that several steps of a workflow have is stored
once (`hashmappinginfoentity`), and the records of the steps refer to it. The
pinned module could insert it twice, and the duplicate key failed the
checkpoint. That happened whenever a step exported its own output as the context,
and sometimes when two parallel steps with the same value ended at the same time.
`WriteOnceHashFactory` inserts a value only if the workflow does not have it yet,
in the writer's transaction, which holds the lock of the workflow. It does not use
the entity manager for this. The entity manager would take another connection just
before the commit and keep it, and the pool would log "Closing 1 open connection(s)
prior to commit" for each checkpoint with such a value. If the insert fails, the
checkpoint is rolled back.

Repeated steps keep their identity across a restart, except after a failed or
timed-out one (9.13).

`CheckpointLifecycleTest` also exercises the real pinned SDK event/listen/lifecycle
path: its negative control advances after a failed writer future; the guarded
case holds the delivered wait before the next task, with no consumption observer
and unhealthy readiness. This is a regression of the barrier only. In particular,
TASK_STARTED is a no-op in the JPA writer and cannot establish consumption. The
tests of the whole way of an event are in 12.5.

Outbox observation health/age and unavailable-sample semantics, candidate
monitoring configuration and operator runbooks are specified in
[operational observations](operations-observability.md). Queue counts are repeated
database-wide observations per replica; never sum them or coerce missing data
to a healthy zero. Deployment/SLO and full end-to-end tracing gates remain open.

### 12.2 From the inbox to the waiting step

A step waits for an event with `listen`, and the producer addresses the step by its
name:

```yaml
- payment:
    listen:
      to:
        one:
          with:
            type: order.paid
          correlate:
            order:
              from: ${ .data.order }
              expect: ${ .order }
    timeout:
      after:
        hours: 4
```

This step gets the events that are sent to `POST /instances/{id}/events/payment`.
`correlate` is optional, because the instance and the name already say where an event
belongs.

**Which steps.** The deployment approves producers for definitions and event types.
For such a definition and type, only the inbox answers a `listen`. An event of the
engine's own transport can no longer wake it, whoever sent it. The tenant does not
matter for this: in a tenant without an approved producer nothing answers the step,
and the log says so. All other listens work as before. The approvals are read once, at
the start of the process.

**Which event.** A step takes the first event, in the order of receipt, that has its
name and type and matches its filter. The event can come before the step waits. Each
run of the step, for example in a loop, takes the next one. Steps that wait at the same
time for the same type need different names.

| The step listens to | It goes on with |
|---|---|
| `one` | The first event that matches |
| `any`, without `until` | The one that was received first |
| `any`, `until` another event | All that were received before that one, in the order of receipt |
| `any`, `until` a condition holds | All up to the one with which it holds, in the order of receipt |
| `all`, with different types | One event for each type, in the order of receipt |

A step that listens in another way fails when it begins to wait, because the platform
could not keep these promises. That is a step

- with `foreach`, whoever sends its events ([ADR 0043](adr/0043-handle-events-one-by-one-with-a-loop.md)). Use a loop, see below,
- with `until` and `all`, or an empty list of events,
- with `all` and two filters for the same type, or with the same filter twice. For three events of one type use `any` with
  `until: ${ length == 3 }`. If they differ, use parallel steps with different names,
- with `correlate` that does not say what it expects (`expect`),
- that waits for events of approved producers together with other events or people,
- with more than 128 filters,
- whose name has more than 96 characters, or others than letters, digits and `. _ : -`.

**Collecting events.** ([ADR 0041](adr/0041-collect-events-until-another-one-comes.md))

```yaml
- readings:
    listen:
      to:
        any:
          - with: { type: meter.read }
        until:
          one:
            with: { type: day.closed }
```

The step takes each `meter.read` as it arrives, and goes on when `day.closed` comes. Its output is the list of the
readings, without the event that ended it. If only `day.closed` comes, the list is empty. The producer sends all of them to
`POST /instances/{id}/events/readings` and has to be approved for both types. A restart keeps the collection, and so does
the next run of the step if a run ends by its time limit. A step can collect up to 128 events. If more come before the
last one, it does not go on, and the log says so; give it a time limit, so that the workflow notices.

Instead of an event, a condition can end the collection:

```yaml
        until: ${ (map(.value) | add) >= $workflow.input.limit }
```

It is evaluated after each event, on the list of all that the step has collected so far. The event with which it holds is the
last one in the output. The condition can use the events, the input and the context of the workflow, but not the time or
random numbers, because it is evaluated a second time when the step goes on. If it fails, for example because an
event has other data than it expects, the step does not go on, and the log says so.

**Handling events one by one.** Put the step into a loop:

```yaml
- readings:
    listen:
      to:
        any:
          - with: { type: meter.read }
          - with: { type: day.closed }
      read: envelope
- which:
    switch:
      - closed: { when: '${ .[0].type == "day.closed" }', then: summary }
      - read: { then: handle }
- handle:
    # what to do with .[0].data
    then: readings
- summary:
    # after the last event
```

Each round takes the next event, in the order of receipt, after the steps for the one before. Events that come meanwhile
wait in the inbox. A crash loses none of them, and repeats at most the step that was running.

**Once.** A step takes an event by recording it in the inbox. From then on the event
belongs to this step, also after a restart, and does not expire any more. The engine's
record of the completed step commits together with the proof that the event is used
(12.1). So the workflow goes on once with each event, wherever the process stops. If a
run of the step ends without having used its event, for example because its time is
over, the next run of the same step takes it over.

This does not cover what later steps do outside the platform. A plain `call: http` can
be repeated if the process stops before the call is recorded.

**What is not used.** The producer has got 202 for these events, and they stay in the
inbox until their retention ends:

- no filter of the step accepts the event;
- the step has gone on without it and does not run again;
- the step cannot read it, because it came as `data_base64` and is not JSON. A step with
  `read: envelope` takes any data;
- the approval of the producer was withdrawn after the receipt. This also holds for an
  event that a step had taken but not used.

**How long the content is kept.** The content of an event that a step has used is removed 30 days
after its workflow has ended (`agentic.inbox.used-retention`, checked once an hour; empty: never).
Before that a crash can make it necessary again. The rest of a used event stays, because the record
of the step refers to it, so a repeat is still recognized.

Events that no step has used stay unless `agentic.inbox.retention-sweep-cron` is set. Then their content
goes soon after their retention has ended, and the event itself after
`agentic.inbox.tombstone-retention` (90 days) more.

**After a restart** the workflow waits again and goes on with the events that its step
had taken. If the process died while it delivered one, this takes about half a minute,
until the lease of that attempt has ended.

**When.** The process that receives an event delivers it at once if it also runs the
workflow. Another process that runs the workflow finds it within
`agentic.events.delivery-interval` (2 seconds; 100 milliseconds to 1 minute). An
attempt that fails is repeated after 30 seconds. An event waits while its workflow may
not go on, for example because its delegation grant has ended.

**How long.** A workflow waits for `agentic.reconciler.wait-deadline` at most (9.5), which
is 24 hours by default, also if the time limit of its step is longer. After that it is
cancelled. An event that a step has taken has 30 days to reach it.

Each process serves up to 4 workflows at a time, and one workflow in order. With very many
waiting steps the regular look is less frequent, so that it takes at most a tenth of the
time.

Two processes, their service and PostgreSQL on one machine with 4 CPUs delivered 400 events
to 200 workflows in 13 seconds. Half of the events went to the wrong process, and each
workflow called a service after each event. The computer was the limit, so measure it in
your own installation.

### 12.3 Time limits of waiting steps

For the engine the checkpoint belongs to the step. If the time limit of the step passes
during the checkpoint, the workflow goes on as if nothing had come, although the
checkpoint is committed. The event would then be used up without effect. The platform
therefore keeps the end of each limit free:

| Time limit of the step | Last delivery, before the end | Last commit, before the end |
|---|---|---|
| Up to 10 seconds | 1 second | 0.5 seconds |
| Longer | A tenth of the limit, but not more than `agentic.persistence.commit-timeout` | Half of that |

- A checkpoint that comes later is rolled back. The step ends by its time limit, and its
  next run takes the event. Nothing else is held.
- If the checkpoint is committed in time but the workflow cannot go on before the limit,
  nobody knows which way it goes. This stops the process like a lost checkpoint (12.1),
  and the next start continues behind the step.
- The limits of the steps around it count in the same way. In a `try` that limits the
  time of its attempts, such a step is refused, because the engine would leave it without
  telling anyone.

So give a waiting step a limit of several seconds at least, better a minute. With one
second or less it never gets an event. A limit of more than a minute goes on during a
restart; a shorter one starts again (9.16).

Steps that wait for people keep the whole `agentic.persistence.commit-timeout` free.

### 12.4 Signals

| Signal | Name | Labels |
|---|---|---|
| Counter | `agentic.events.receipts` | `outcome`: `received`, `duplicate`, `late`, `denied`, `unavailable` |
| Counter | `agentic.events.starts` | `outcome`: `started`, `duplicate`, `denied`, `unavailable` |
| Counter | `agentic.events.deliveries` | `outcome`: `delivered`; `held`, when the workflow may not go on yet or an earlier attempt still owns the step; `error`; `unusable`, when a step cannot read an event |
| Span | `oa.event.delivery` | `oa.event.schema`, `oa.event.outcome` |

None of them names an event, a producer, a tenant or a workflow. The audit trail has
these: `event.receive.attempt`, then `event.received`, `event.receive.duplicate`,
`event.receive.late` or `event.receive.denied`; for a start `event.start.attempt`, then
`event.started`, `event.start.duplicate` or `event.start.denied`; for a delivery
`event.task.claimed`, `event.dispatch.attempt` and `event.checkpoint.observed`.

### 12.5 Tests

| Test | Proves |
|---|---|
| `ExternalEventWorkflowTest` (app-runtime) | Real workflows over HTTP: early, repeated, late, unreadable and foreign events; `one`, `any` and `all`; loops, parallel branches, a function, steps that gave up; a delegation grant that has ended; events that meet a cancellation or a time limit |
| `ExternalEventRestartTest` (app-runtime) | The application is stopped at five points between the receipt of an event and the next step, and in the middle of 24 more events and 16 starts by events. The next start continues each workflow once, and each of the 16 events has one workflow |
| `ReplicaEventTest` (app-runtime) | Two processes, 200 workflows and 400 events that reach any of the two. One process is lost, or its connection to the database, in the middle of it. Each workflow gets its own events, and each event is used once |
| `EventStartWorkflowTest` (app-runtime) | Events start real workflows over HTTP: repeated, changed, at the same time, not approved; an interrupted start; the event and its workflow are stored together or not at all |
| `EventStartsTest`, `StartRoutesTest` | Every refusal of a start, also when policy, audit or database are not available or the token expires meanwhile; which approvals are accepted |
| `TakenEventsTest` (app-runtime) | Taking, taking over and giving back an event, also at the same time, against PostgreSQL |
| `InboxCheckpointFinalizerTest` (app-runtime) | Checkpoints that come too late, with and without a next run that has the event already |
| `GovernedListensTest`, `WaitingStepsTest`, `WaitingLoopTest` | Which listens the platform answers or refuses, time limits, the passes, with the real engine |
| `JdbcEventInboxTest`, `EventIngressTest`, `EventIngressApiTest` | The receipt, also of late events |

### 12.6 Events that start a workflow

An approved producer starts a workflow with `POST /events` and the scope
`oa.events.start`. The body is a structured CloudEvent as above. Which workflow it starts
is decided by the deployment, never by the event:

```properties
agentic.events.starts.new-order.tenant=tenant-1
agentic.events.starts.new-order.kind=SERVICE
agentic.events.starts.new-order.subject=issuer-service-account-subject
agentic.events.starts.new-order.source=urn:example:orders
agentic.events.starts.new-order.type=com.example.order.created
agentic.events.starts.new-order.definition=agentic/order-process
agentic.events.starts.new-order.version=1.0.0
agentic.events.starts.new-order.owner=order-intake
```

Each entry approves one type of event from one source of one producer. If two entries fit
the same event, the application does not start. The entries are read once, at the start of
the process. They are independent of the approvals in 12.2: a producer that may start a
workflow may not send events to a running one, and the other way round.

**What runs.** The data of the event is the input. It has to be a JSON object. Without
data the input is empty. Decimal numbers are kept as a double, like in a start over the
API. The workflow runs in the name of the service `owner`. It has no
delegated rights. It does not run in the name of the producer, and the platform does not
know which person was behind the event. So nobody is kept away from its human tasks as the
person who started the work ([human-tasks.md](human-tasks.md)), also not that person.

**Once.** Tenant, source and id identify an event. It starts one workflow, however often
and to whichever process it is sent. A repeat gets the workflow of the first time, also if
the deployment has approved another version since then. The event is stored in the same
transaction as its workflow, so there is never one without the other.

**After a crash.** If the producer got no answer or 503, it sends the same event again. If
the event has a workflow already, it gets 200 with it. The reconciler starts a workflow
that is stored but was not started (9.2, 9.15), at the earliest
`agentic.reconciler.start-stale-after` (60 seconds) after the last change of its row.

| Answer | Meaning |
|---|---|
| 202 | A new workflow. `Location` and `instanceId` name it |
| 200 | This event had started that workflow before |
| 400, 413, 415 | Not a structured CloudEvent, or its data cannot be an input |
| 401, 403 | No valid token, no scope, or nothing is approved for this producer, source and type |
| 409 | The tenant has used this source and id for other content, or for an event to a running workflow |
| 503 | Policy, audit or database are not available, the definition is not deployed, or too many workflows are starting or calls are waiting (9.19). Send the same event again |

One process starts at most `agentic.lifecycle.max-concurrent-starts` (4) workflows at the
same time. Producers with bursts have to repeat what gets 503. That a definition is not
deployed is noticed when its first event comes. The log then has an error.

The content of the event is removed like that of other events that no step took, if
`agentic.inbox.retention-sweep-cron` is set. The input stays with the workflow. The inbox
knows the event for `agentic.inbox.tombstone-retention` (90 days) longer. After that a
repeat still finds its workflow, but gets 409 if another version is approved by then.

A definition cannot name these events itself, with `schedule`. The application does not
start then (section 13).

### 12.7 Not built

- Starting one workflow with several events, choosing the workflow by the data of the
  event, and changing the data before it becomes the input.
- Giving an event to another step or workflow by hand. An operator can only set it aside (11.3).

## 13. Starts at fixed times

The deployment can have workflows started at fixed times:

```properties
agentic.schedule.starts.daily-report.tenant=tenant-1
agentic.schedule.starts.daily-report.definition=agentic/daily-report
agentic.schedule.starts.daily-report.version=1.0.0
agentic.schedule.starts.daily-report.owner=reporting
agentic.schedule.starts.daily-report.cron=0 0 6 ? * MON-FRI
agentic.schedule.starts.daily-report.zone=Europe/Berlin
agentic.schedule.starts.daily-report.input={"recipients":["finance"]}
agentic.schedule.starts.daily-report.time-field=plannedTime
```

The workflow runs in the name of the service `owner`, without delegated rights, like one
that an event starts (12.6). `input` is optional and has to be a JSON object. With
`time-field` this field of the input gets the planned time, as `2026-12-25T05:00:00Z`. Use
this time in the workflow instead of the present one, because a start can be late. The
entries are read once, at the start of the process. If one of them cannot be used, the
application does not start, and the message names the entry.

**Timetable.** `cron` is a Quartz expression with six or seven fields, beginning with the
seconds. The second has to be fixed, so a workflow starts at most once a minute. `zone` is
the time zone of the expression, by default UTC. When the clock is put forward, a time of
day that does not exist that day is left out. When it is put back, a time that is planned
once a day counts once, and an hourly timetable counts both hours. There are no holidays.

**When it starts.** `agentic.schedule.check-cron` says when the platform looks for times
that have come, by default at the beginning of each minute. So the workflow of 06:00:30
starts at 06:01. After a crash during such a check the next one can take up to 50 seconds
longer ([ADR 0013](adr/0013-use-db-scheduler-for-time-based-triggers.md)).

**Once.** The tenant, the name of the entry and the planned time identify a start. There is
one workflow for it, however many processes look at it. The name is part of it: an entry
with a new name is a new schedule.

**After an outage** only the latest of the missed times starts a workflow, as soon as the
application runs again. The others are not made up for. The log has a warning, and the
audit record of the start has their number and the first of them. If the application was
down for a week, the daily report is written once.

**After a restore** the times that the database has lost start nothing, because they may have
started their workflows before ([backup and restore](backup-and-restore.md)).

**New and changed entries.** The times of a new entry count from the first start of the
application with it. If an entry is changed, the times since the last check count by the new
timetable. If it is removed for more than a day and then comes back, it counts as new.

**If a start fails**, the time stays due, and every check tries again until a later time
takes its place. That is the case if the definition is not deployed, if too many workflows
are starting, or if database or audit are not available. Other schedules are not held up.
A workflow that is stored but was interrupted is started by the reconciler (9.2, 9.15).

A workflow is also started if the one of the time before still runs.

**Definitions with their own `schedule`** are refused: the application does not start, and
the message names them. The engine would ignore the times (`every`, `cron`, `after`)
without a word. With `on` it would start the workflow by itself, in memory only, whenever
another workflow emits a fitting event: without a row in the registry, an owner, a policy
decision or audit. Remove the `schedule` and approve the times or events in the settings.

A caller of the API cannot use a key that the platform makes itself (`schedule-`, `event-`
or `retry-` and 64 hexadecimal digits). The start gets 400. Otherwise somebody could take
the place of a start that is still to come.

| Signal | Name | Labels |
|---|---|---|
| Counter | `agentic.schedule.starts` | `outcome`: `started`; `duplicate`, when the time had its workflow already; `missed`, once for each time that was not made up for; `failed`, once for each attempt |
| Audit | `schedule.started` | The planned time, the workflow, whether it is new, the missed times and a hash of the entry |

The start is in the history of the instance with the reason `start.schedule` and the
service `system:schedule`.

| Test | Proves |
|---|---|
| `TimetableTest` | Which expressions are accepted; the times when the clock changes, in several zones; each time is due once, whenever somebody looks |
| `ScheduledStartsTest` | One start for each time, after an outage, a changed entry, a wrong clock, and a failure of each part; which entries are accepted |
| `ScheduledWorkflowTest` (app-runtime) | The running application starts real workflows by itself and makes up for a missed time; a missing definition holds up nothing else |
| `ScheduleRestartTest` (app-runtime) | The process is stopped after a start and before the time is noted, and another time passes while it is down: one workflow for each |
| `UnusableDefinitionsTest` (app-runtime) | The application does not start with a definition that has its own `schedule`, whichever kind |

Not built: skipping a time while the workflow before still runs, a latest time for a late
start, calendars with holidays (requirement H14), and changing schedules without a restart.
