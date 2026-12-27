package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.count;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.newKey;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.newTenant;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.OperationsSupport.scalar;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DefinitionRef;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.EngineEnd;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.EngineStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.EngineStatusSync;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceService;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.JdbcInstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.JdbcTaskStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.LifecycleSettings;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.RegistryScan;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.RepairStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.Reconciler;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.ResumeGate;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartRequest;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Each repair of the reconciler (WP-105c, scope items 2 and 4), driven by {@code reconcileOnce()} against the real
 * registry and a fake engine. The reconciler here runs only on the rows of the test's own tenant.
 */
@QuarkusTest
class ReconcilerRepairTest {

    /** Every row counts as stale at once, so one pass acts on the state the test just set up. */
    static final Duration TINY = Duration.ofNanos(1000);

    /**
     * Engine ids are unique in the registry and the database is shared between runs, so the fixed ids of these tests
     * carry a per-run suffix.
     */
    static final String RUN = UUID.randomUUID().toString().substring(0, 8);

    @Inject
    JdbcInstanceStore store;

    @Inject
    JdbcTaskStore tasks;

    @Inject
    RegistryScan scan;

    @Inject
    RepairStore repairs;

    @Inject
    EngineStatusSync sync;

    @Inject
    DataSource dataSource;

    private static LifecycleSettings settings(int maxAttempts) {
        return new LifecycleSettings(true, Duration.ofSeconds(30), Duration.ofSeconds(120), TINY, maxAttempts,
                TINY, TINY, Duration.ofHours(24), 100, Optional.empty());
    }

    private Reconciler reconciler(FakeEngine engine, String tenant, int maxAttempts) {
        return new Reconciler(store, engine, sync, scan, repairs, settings(maxAttempts), dataSource,
                Clock.systemUTC(), tenant::equals);
    }

    private InstanceRecord newRow(String tenant) {
        return newRow(tenant, FakeEngine.PROBE);
    }

    private InstanceRecord newRow(String tenant, DefinitionRef definition) {
        StartRequest request = new StartRequest(tenant, new Subject(SubjectKind.USER, "alice"), definition,
                Map.of("mode", "ok", "effectUrl", "http://127.0.0.1:1/unused"), newKey());
        InstanceRecord candidate = InstanceRecord.starting(UlidGenerator.shared().next(), request,
                Instant.now().truncatedTo(ChronoUnit.MICROS));
        return store.insertIfAbsent(candidate, "test.insert").record();
    }

    /** Moves a row through the store, as the start path or the engine observer would. */
    private InstanceRecord move(InstanceRecord row, InstanceStatus status, String engineId, Instant deadline) {
        return store.replace(row.successor(Instant.now().truncatedTo(ChronoUnit.MICROS), status, engineId,
                row.startAttempts(), row.lastError(), deadline), row.version(), "test.setup",
                InstanceService.RUNTIME_ACTOR);
    }

    private InstanceRecord reload(String tenant, InstanceRecord row) {
        return store.find(tenant, row.id()).orElseThrow();
    }

    /**
     * A cancel that lands while the reconciler prepares the engine instance (ADR 0019, amendment 4): the row changed, so
     * the prepared instance is never started and the row keeps the operator's decision.
     */
    @Test
    void aRowCancelledWhileThePreparedInstanceIsBeingMadeIsNeverStarted() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        InstanceRecord row = newRow(tenant);
        engine.duringPrepare = () -> store.replace(
                row.successor(Instant.now().truncatedTo(ChronoUnit.MICROS), InstanceStatus.CANCELLED, null, 0,
                        null, null),
                row.version(), "operator.cancel", InstanceService.RUNTIME_ACTOR);

        reconciler(engine, tenant, 3).reconcileOnce();

        assertEquals(InstanceStatus.CANCELLED, reload(tenant, row).status());
        assertEquals(1, engine.prepares.get());
        assertEquals(0, engine.starts.get(), "the prepared instance is never started");
    }

    @Test
    void aStartingRowWithNoEngineIdIsPreparedAndStarted() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        InstanceRecord row = newRow(tenant);

        var report = reconciler(engine, tenant, 3).reconcileOnce();

        InstanceRecord after = reload(tenant, row);
        assertEquals(InstanceStatus.RUNNING, after.status());
        assertNotNull(after.engineInstanceId());
        assertEquals(1, engine.prepares.get());
        assertEquals(1, engine.starts.get());
        assertTrue(report.count("starting.examined") >= 1);
    }

    @Test
    void aStartThatFailedOnceIsRetriedAndThenAccepted() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        engine.failNextStart = new IllegalStateException("simulated");
        InstanceRecord row = newRow(tenant);
        Reconciler reconciler = reconciler(engine, tenant, 3);

        reconciler.reconcileOnce();
        InstanceRecord failed = reload(tenant, row);
        assertEquals(InstanceStatus.STARTING, failed.status());
        assertEquals(1, failed.startAttempts());
        assertEquals("IllegalStateException", failed.lastError());

        reconciler.reconcileOnce();
        assertEquals(InstanceStatus.RUNNING, reload(tenant, row).status());
        // The engine kept the prepared instance (PENDING) after the failed start, so the retry starts that object.
        assertEquals(1, engine.starts.get());
        assertEquals(1, engine.restarts.get());
        assertEquals(1, engine.prepares.get(), "a row with an engine id is never prepared again");
    }

    // ---- an interrupted start (WP-109) -------------------------------------------------------------------------

    /**
     * What a crash leaves behind after the engine's id was recorded and before the engine stored anything of the workflow.
     * The registry can say RUNNING by then, because the engine reports that first.
     */
    private InstanceRecord interrupted(InstanceRecord row, InstanceStatus status) {
        String engineId = "interrupted-" + row.id().value();
        InstanceRecord prepared = move(row, InstanceStatus.STARTING, engineId, null);
        return status == InstanceStatus.STARTING ? prepared : move(prepared, status, engineId, null);
    }

    private void engineStart(InstanceRecord row, String state) {
        try (var connection = dataSource.getConnection(); var update = connection.prepareStatement(
                "update task.instance set engine_start = ? where id = ?")) {
            update.setString(1, state);
            update.setString(2, row.id().value());
            assertEquals(1, update.executeUpdate());
        } catch (java.sql.SQLException failed) {
            throw new IllegalStateException(failed);
        }
    }

    private Reconciler reconciler(FakeEngine engine, String tenant, ResumeGate gate) {
        return new Reconciler(store, engine, sync, scan, repairs, settings(3), dataSource, Clock.systemUTC(), tenant::equals,
                gate, ignored -> true);
    }

    /** Between two attempts to start a workflow it waits for an hour. */
    private Reconciler patient(FakeEngine engine, String tenant, Duration startStaleAfter) {
        return new Reconciler(store, engine, sync, scan, repairs,
                new LifecycleSettings(true, Duration.ofSeconds(30), Duration.ofSeconds(120), startStaleAfter, 3,
                        Duration.ofHours(1), Duration.ofSeconds(30), Duration.ofHours(24), 100, Optional.empty()),
                dataSource, Clock.systemUTC(), tenant::equals);
    }

    @ParameterizedTest
    @EnumSource(value = InstanceStatus.class, names = {"STARTING", "RUNNING"})
    void aStartThatACrashInterruptedIsRepeated(InstanceStatus before) {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        InstanceRecord row = interrupted(newRow(tenant), before);

        for (int pass = 0; pass < 2; pass++) {
            reconciler(engine, tenant, 3).reconcileOnce();
        }

        InstanceRecord after = reload(tenant, row);
        assertEquals(InstanceStatus.RUNNING, after.status());
        assertEquals(row.engineInstanceId(), after.engineInstanceId());
        assertEquals(1, after.startAttempts());
        assertEquals(List.of(row.engineInstanceId()), engine.preparedAgain);
        assertEquals(1, engine.restarts.get());
        assertEquals(0, engine.prepares.get(), "the workflow keeps its engine id");
        assertEquals(0L, scan.resumeEpoch(row.id().value()).orElseThrow(), "none of its steps has run before");
        assertEquals("interrupted started", repairs(row, "start"));
        assertEquals("", repairs(row, "instance.absent"));
    }

    /** The engine had stored something of it that is gone now, or an earlier version did not record whether it had. */
    @ParameterizedTest
    @CsvSource({"STARTING,STARTED", "STARTING,", "RUNNING,STARTED", "RUNNING,"})
    void aWorkflowThatTheEngineMayHaveBegunIsNotStartedAgain(InstanceStatus before, String engineStart) {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        InstanceRecord row = interrupted(newRow(tenant), before);
        engineStart(row, engineStart);
        Reconciler reconciler = reconciler(engine, tenant, 3);

        assertEquals(OptionalInt.empty(), reconciler.absent());
        for (int pass = 0; pass < 3; pass++) {
            reconciler.reconcileOnce();
        }
        assertEquals(before, reload(tenant, row).status());
        assertEquals(OptionalInt.of(before == InstanceStatus.STARTING ? 0 : 1), reconciler.absent());
        reconciler.reconcileOnce();
        // Nobody knows how a running workflow ended. One that never got further than its start is given up.
        assertEquals(before == InstanceStatus.STARTING ? InstanceStatus.FAILED : InstanceStatus.RUNNING,
                reload(tenant, row).status());
        assertEquals(before == InstanceStatus.STARTING ? 3 : 0, reload(tenant, row).startAttempts());
        assertEquals(before == InstanceStatus.STARTING ? "" : "unknown-outcome", repairs(row, "instance.absent"));
        assertEquals(List.of(), engine.preparedAgain);
        assertEquals(0, engine.prepares.get() + engine.starts.get() + engine.restarts.get());
    }

    /** The start itself could be what stops the process. */
    @Test
    void aStartThatIsInterruptedEachTimeIsGivenUp() {
        String tenant = newTenant();
        InstanceRecord row = interrupted(newRow(tenant), InstanceStatus.STARTING);
        for (int attempt = 1; attempt <= 3; attempt++) {
            FakeEngine nextProcess = new FakeEngine();
            reconciler(nextProcess, tenant, 3).reconcileOnce();
            assertEquals(1, nextProcess.restarts.get());
            assertEquals(attempt, reload(tenant, row).startAttempts());
            assertEquals(InstanceStatus.RUNNING, reload(tenant, row).status());
        }
        FakeEngine last = new FakeEngine();
        reconciler(last, tenant, 3).reconcileOnce();
        assertEquals(InstanceStatus.FAILED, reload(tenant, row).status());
        assertEquals(0, last.restarts.get());
        assertEquals(1L, events(row.id().value(), "reconciler.start.exhausted"));
    }

    /** A new process can begin its work while the one before it still starts workflows. */
    @Test
    void aRecentStartIsRepeatedOnlyWhenAnOperatorAsksForIt() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        Reconciler patient = patient(engine, tenant, Duration.ofHours(1));
        InstanceRecord row = interrupted(newRow(tenant), InstanceStatus.RUNNING);

        patient.reconcileOnce();
        assertEquals(List.of(), engine.preparedAgain);
        assertEquals("", repairs(row, "instance.absent"), "nothing is wrong yet");
        patient.recover(tenant, row.id().value());
        assertEquals(1, engine.restarts.get());

        // Interrupted once more: the next attempt has to wait for its time, too.
        engine.forget(row.engineInstanceId());
        Reconciler later = patient(engine, tenant, TINY);
        later.reconcileOnce();
        assertEquals(1, engine.restarts.get());
        later.recover(tenant, row.id().value());
        assertEquals(2, engine.restarts.get());
        assertEquals(2, reload(tenant, row).startAttempts());
    }

    /** A crash or a restart while a workflow must not run is not an attempt to start it. */
    @ParameterizedTest
    @EnumSource(value = InstanceStatus.class, names = {"STARTING", "RUNNING"})
    void anInterruptedStartWaitsForItsAuthority(InstanceStatus before) {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        InstanceRecord row = interrupted(newRow(tenant), before);
        var unavailable = new ResumeGate.Decision(ResumeGate.Outcome.UNAVAILABLE, "fixture");
        var ended = new ResumeGate.Decision(ResumeGate.Outcome.REAUTHORIZATION_REQUIRED, "fixture");

        for (int pass = 0; pass < 4; pass++) {
            reconciler(engine, tenant, ignored -> unavailable).reconcileOnce();
        }
        assertEquals(before, reload(tenant, row).status());
        for (int pass = 0; pass < 4; pass++) {
            reconciler(engine, tenant, ignored -> ended).reconcileOnce();
        }
        InstanceRecord held = reload(tenant, row);
        assertEquals(before == InstanceStatus.STARTING ? InstanceStatus.STARTING : InstanceStatus.WAITING, held.status());
        assertEquals(0, held.startAttempts());
        assertEquals(List.of(), engine.preparedAgain);

        // Whoever renews the authority asks for this repair. It does not have to wait for the time of the next attempt.
        patient(engine, tenant, Duration.ofHours(1)).recover(tenant, row.id().value());
        assertEquals(InstanceStatus.RUNNING, reload(tenant, row).status());
        assertEquals(1, reload(tenant, row).startAttempts());
        assertEquals(1, engine.restarts.get());
    }

    /** Another replica could be about to start it, or it runs there and its end is not yet known here. */
    @Test
    void withSeveralReplicasAnInterruptedStartIsNotRepeated() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        InstanceRecord row = interrupted(newRow(tenant), InstanceStatus.RUNNING);
        Reconciler reconciler = reconciler(engine, tenant, true);
        reconciler.reconcileOnce();
        assertEquals(List.of(), engine.preparedAgain);
        assertEquals(InstanceStatus.RUNNING, reload(tenant, row).status());
        assertEquals("unknown-outcome", repairs(row, "instance.absent"));
        assertEquals(OptionalInt.empty(), reconciler.absent(), "another replica can have it");
    }

    @ParameterizedTest
    @EnumSource(value = InstanceStatus.class, names = {"STARTING", "RUNNING"})
    void anInterruptedStartNeedsItsDefinition(InstanceStatus before) {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        InstanceRecord row = interrupted(newRow(tenant, new DefinitionRef("agentic/not-deployed", "0.1.0")), before);
        reconciler(engine, tenant, 3).reconcileOnce();
        InstanceRecord after = reload(tenant, row);
        assertEquals(before, after.status());
        assertEquals(before == InstanceStatus.STARTING ? 1 : 0, after.startAttempts());
        assertEquals(before == InstanceStatus.STARTING ? "" : "unknown-outcome", repairs(row, "instance.absent"));
        assertEquals(0, engine.restarts.get());
    }

    /** A cancellation wins as long as the workflow is not started. */
    @Test
    void anInterruptedStartThatIsCancelledMeanwhileIsNotRepeated() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        InstanceRecord row = interrupted(newRow(tenant), InstanceStatus.RUNNING);
        engine.duringPrepare = () -> move(reload(tenant, row), InstanceStatus.CANCEL_REQUESTED, row.engineInstanceId(), null);

        reconciler(engine, tenant, 3).reconcileOnce();

        assertEquals(List.of(row.engineInstanceId()), engine.preparedAgain);
        assertEquals(0, engine.restarts.get());
        assertEquals("", repairs(row, "start"), "it was no attempt");
        reconciler(engine, tenant, 3).reconcileOnce();
        assertEquals(List.of(row.engineInstanceId()), engine.ends);
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status(), "the engine's report completes it");
    }

    /** The engine has begun it before the reconciler looks, or this process still holds it back. */
    @Test
    void aWorkflowThatTheEngineHoldsIsNotPreparedAgain() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        InstanceRecord running = interrupted(newRow(tenant), InstanceStatus.RUNNING);
        InstanceRecord pending = interrupted(newRow(tenant), InstanceStatus.STARTING);
        engine.report(running.engineInstanceId(), EngineStatus.RUNNING);
        engine.report(pending.engineInstanceId(), EngineStatus.PENDING);
        reconciler(engine, tenant, 3).reconcileOnce();
        assertEquals(List.of(), engine.preparedAgain);
        assertEquals(1, engine.restarts.get());
        assertEquals(0, reload(tenant, running).startAttempts() + reload(tenant, pending).startAttempts());
        assertEquals(InstanceStatus.RUNNING, reload(tenant, pending).status());
    }

    @Test
    void aPendingRestoredInstanceIsStartedAndItsEpochGoesUp() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        String engineId = "restored-" + RUN;
        engine.report(engineId, EngineStatus.PENDING);
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        Reconciler reconciler = reconciler(engine, tenant, 3);
        assertEquals(0L, scan.resumeEpoch(row.id().value()).orElseThrow());

        reconciler.reconcileOnce();
        assertEquals(1, engine.restarts.get());
        assertEquals(1L, scan.resumeEpoch(row.id().value()).orElseThrow());
        assertEquals(InstanceStatus.RUNNING, reload(tenant, row).status());

        // The engine now reports RUNNING, so a further pass resumes nothing and the epoch stays.
        reconciler.reconcileOnce();
        assertEquals(1, engine.restarts.get());
        assertEquals(1L, scan.resumeEpoch(row.id().value()).orElseThrow());
    }

    @Test
    void aStartingRowTheEngineHoldsAsPendingIsStartedWithoutAnEpochChange() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        String engineId = "pending-start-" + RUN;
        engine.report(engineId, EngineStatus.PENDING);
        InstanceRecord row = move(newRow(tenant), InstanceStatus.STARTING, engineId, null);

        reconciler(engine, tenant, 3).reconcileOnce();

        assertEquals(InstanceStatus.RUNNING, reload(tenant, row).status());
        assertEquals(1, engine.restarts.get());
        assertEquals(0L, scan.resumeEpoch(row.id().value()).orElseThrow());
    }

    @Test
    void anEngineInstanceNoRowRegistersIsReportedAndNeverCancelled() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        String stray = engine.adopt(EngineStatus.RUNNING);
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, "registered-" + RUN, null);
        engine.report("registered-" + RUN, EngineStatus.RUNNING);

        var report = reconciler(engine, tenant, 3).reconcileOnce();

        assertTrue(report.count("unregistered") >= 1);
        assertEquals(0, engine.cancels.get());
        assertEquals(0, engine.prepares.get());
        assertEquals(InstanceStatus.RUNNING, reload(tenant, row).status());
        assertTrue(count(dataSource, "select count(*) from task.repair_event where kind = 'engine.unregistered' and subject = ?",
                stray) >= 1);
    }

    @Test
    void aStuckCancelIsSentAgainAndCompletesOnlyWhenTheEngineReports() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        String engineId = "cancel-" + RUN;
        engine.report(engineId, EngineStatus.RUNNING);
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        row = move(row, InstanceStatus.CANCEL_REQUESTED, engineId, null);
        Reconciler reconciler = reconciler(engine, tenant, 3);

        reconciler.reconcileOnce();
        assertEquals(1, engine.cancels.get());
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());

        // The engine ignores the request and still runs the instance: the cancel is sent again, and the registry
        // does not claim CANCELLED from a request alone.
        reconciler.reconcileOnce();
        assertEquals(2, engine.cancels.get());
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());

        // Only the engine's report completes it: here the engine reports CANCELLED and the poll records it.
        engine.report(engineId, EngineStatus.CANCELLED);
        reconciler.reconcileOnce();
        assertEquals(InstanceStatus.CANCELLED, reload(tenant, row).status());
    }

    /** How the engine ended the workflow, written with the deletion of its own records. */
    private void recordEnd(InstanceRecord row, EngineEnd end) {
        try (var connection = dataSource.getConnection(); var update = connection.prepareStatement(
                "update task.instance set engine_end = ? where id = ?")) {
            update.setString(1, end.name());
            update.setString(2, row.id().value());
            assertEquals(1, update.executeUpdate());
        } catch (java.sql.SQLException failed) {
            throw new IllegalStateException(failed);
        }
    }

    private String repairs(InstanceRecord row, String kind) {
        return scalar(dataSource, "select coalesce(string_agg(outcome, ' ' order by id), '') from task.repair_event "
                + "where subject = ? and kind = '" + kind + "'", row.id().value());
    }

    private Reconciler reconciler(FakeEngine engine, String tenant, boolean severalReplicas) {
        return severalReplicas ? multiReplicaReconciler(engine, tenant, Optional.empty(), Clock.systemUTC())
                : reconciler(engine, tenant, 3);
    }

    /** A cancelled workflow that the engine never started again: it holds it back, or it could not restore it. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aCancelledWorkflowThatWasNotStartedAgainIsEnded(boolean held) {
        String tenant = newTenant(), engineId = "not-started-" + held + "-" + RUN;
        FakeEngine engine = new FakeEngine();
        if (held) {
            engine.report(engineId, EngineStatus.PENDING);
        }
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        row = move(row, InstanceStatus.CANCEL_REQUESTED, engineId, null);

        reconciler(engine, tenant, 3).reconcileOnce();

        assertEquals(List.of(engineId), engine.ends);
        assertEquals(0, engine.restarts.get());
        assertEquals("reissued", repairs(row, "cancel"));
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status(), "the engine's report completes it");
        sync.observe(engineId, EngineStatus.CANCELLED, "observed");
        assertEquals(InstanceStatus.CANCELLED, reload(tenant, row).status());
    }

    /** Nobody can tell how a workflow of an earlier version ended, and another replica can run what this one does not. */
    @ParameterizedTest
    @CsvSource({"UNKNOWN,false,false", "UNKNOWN,false,true", ",false,true", ",true,true"})
    void aCancelledWorkflowThatMayHaveEndedOrRunElsewhereWaitsForItsReport(EngineEnd end, boolean held,
            boolean severalReplicas) {
        String tenant = newTenant(), engineId = "elsewhere-" + end + held + severalReplicas + "-" + RUN;
        FakeEngine engine = new FakeEngine();
        if (held) {
            engine.report(engineId, EngineStatus.PENDING);
        }
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        row = move(row, InstanceStatus.CANCEL_REQUESTED, engineId, null);
        if (end != null) {
            recordEnd(row, end);
        }
        Reconciler reconciler = reconciler(engine, tenant, severalReplicas);

        assertTrue(reconciler.reconcileOnce().count("cancel.examined") >= 1);
        reconciler.reconcileOnce();

        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());
        assertEquals(List.of(), engine.ends);
        assertEquals(0, engine.cancels.get());
        assertEquals(held ? "refused" : "awaiting-engine-report", repairs(row, held ? "cancel" : "cancel.unconfirmed"),
                "told once, not with every pass");
    }

    /** The engine holds this workflow, so it has not ended, even if an earlier version started it. */
    @Test
    void aHeldWorkflowOfAnEarlierVersionIsEnded() {
        String tenant = newTenant(), engineId = "earlier-version-" + RUN;
        FakeEngine engine = new FakeEngine();
        engine.report(engineId, EngineStatus.PENDING);
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        recordEnd(row, EngineEnd.UNKNOWN);
        move(row, InstanceStatus.CANCEL_REQUESTED, engineId, null);

        reconciler(engine, tenant, 3).reconcileOnce();

        assertEquals(List.of(engineId), engine.ends);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aCancelledWorkflowWithoutItsDefinitionEndsUnlessAnotherReplicaCanRunIt(boolean severalReplicas) {
        String tenant = newTenant(), engineId = "undeployed-" + severalReplicas + "-" + RUN;
        FakeEngine engine = new FakeEngine();
        InstanceRecord row = move(newRow(tenant, new DefinitionRef("agentic/retired", "1.0.0")), InstanceStatus.RUNNING,
                engineId, null);
        row = move(row, InstanceStatus.CANCEL_REQUESTED, engineId, null);

        reconciler(engine, tenant, severalReplicas).reconcileOnce();

        assertEquals(severalReplicas ? InstanceStatus.CANCEL_REQUESTED : InstanceStatus.CANCELLED,
                reload(tenant, row).status());
        assertEquals(severalReplicas ? "" : "ended", repairs(row, "cancel"));
    }

    /** The process stopped, or the registry could not be written, when the engine reported these ends. */
    @ParameterizedTest
    @CsvSource({"STARTING,COMPLETED,COMPLETED", "STARTING,FAULTED,FAILED", "RUNNING,COMPLETED,COMPLETED",
            "RUNNING,FAULTED,FAILED", "WAITING,COMPLETED,COMPLETED", "WAITING,CANCELLED,CANCELLED",
            "CANCEL_REQUESTED,CANCELLED,CANCELLED", "CANCEL_REQUESTED,COMPLETED,COMPLETED",
            "CANCEL_REQUESTED,FAULTED,FAILED"})
    void aWorkflowGetsTheEndThatTheEngineRecorded(InstanceStatus before, EngineEnd end, InstanceStatus after) {
        for (boolean severalReplicas : new boolean[] {false, true}) {
            for (boolean held : new boolean[] {false, true}) {
                String tenant = newTenant(), engineId = "ended-" + before + end + severalReplicas + held + "-" + RUN;
                FakeEngine engine = new FakeEngine();
                if (held) { // Another replica went on with it and ended it.
                    engine.report(engineId, EngineStatus.PENDING);
                }
                InstanceRecord row = move(newRow(tenant), InstanceStatus.STARTING, engineId, null);
                if (before != InstanceStatus.STARTING) {
                    row = move(row, InstanceStatus.RUNNING, engineId, null);
                }
                if (before == InstanceStatus.WAITING || before == InstanceStatus.CANCEL_REQUESTED) {
                    // The end counts, not the deadline that passed since then.
                    row = move(row, before, engineId, before == InstanceStatus.WAITING ? Instant.now() : null);
                }
                recordEnd(row, end);
                Reconciler reconciler = reconciler(engine, tenant, severalReplicas);

                reconciler.reconcileOnce();
                reconciler.reconcileOnce();

                String where = before + ", held " + held + ", several replicas " + severalReplicas;
                assertEquals(after, reload(tenant, row).status(), where);
                assertEquals("engine.recorded." + end, scalar(dataSource, "select reason from task.instance_event "
                        + "where instance_id = ? order by version desc limit 1", row.id().value()), where);
                assertEquals(end.name().toLowerCase(Locale.ROOT), repairs(row, "end"), where);
                assertEquals(0, engine.cancels.get() + engine.restarts.get() + engine.prepares.get(), where);
            }
        }
    }

    /** The end counts, not the lifetime that passed since then. */
    @ParameterizedTest
    @EnumSource(value = InstanceStatus.class, names = {"STARTING", "RUNNING"})
    void aWorkflowThatHasEndedIsNotCancelledForItsLifetime(InstanceStatus before) {
        String tenant = newTenant(), engineId = "ended-in-its-lifetime-" + before + "-" + RUN;
        FakeEngine engine = new FakeEngine();
        InstanceRecord row = move(newRow(tenant), InstanceStatus.STARTING, engineId, null);
        if (before == InstanceStatus.RUNNING) {
            row = move(row, InstanceStatus.RUNNING, engineId, null);
        }
        recordEnd(row, EngineEnd.COMPLETED);
        var bounded = new LifecycleSettings(true, Duration.ofSeconds(30), Duration.ofSeconds(120), TINY, 3,
                TINY, TINY, Duration.ofHours(24), 100, Optional.empty(), Optional.of(Duration.ofMinutes(10)), true);

        new Reconciler(store, engine, sync, scan, repairs, bounded, dataSource,
                Clock.offset(Clock.systemUTC(), Duration.ofMinutes(11)), tenant::equals).reconcileOnce();

        assertEquals(InstanceStatus.COMPLETED, reload(tenant, row).status());
        assertEquals("completed", repairs(row, "end"));
        assertEquals(0, count(dataSource, "select count(*) from task.instance_event where instance_id = ? "
                + "and to_status = 'CANCEL_REQUESTED'", row.id().value()));
    }

    /** The process stopped after the registry was told and before the engine deleted its own records. */
    @ParameterizedTest
    @EnumSource(value = InstanceStatus.class, names = {"COMPLETED", "FAILED", "CANCELLED"})
    void aWorkflowThatHasEndedIsRemovedFromTheEngineThatBroughtItBack(InstanceStatus terminal) {
        String tenant = newTenant(), engineId = "leftover-" + terminal + "-" + RUN;
        FakeEngine engine = new FakeEngine();
        engine.report(engineId, EngineStatus.PENDING);
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        if (terminal == InstanceStatus.CANCELLED) {
            row = move(row, InstanceStatus.CANCEL_REQUESTED, engineId, null);
        }
        row = move(row, terminal, engineId, null);

        reconciler(engine, tenant, true).reconcileOnce();
        assertEquals(List.of(), engine.ends, "another replica may be removing it");

        engine.report(engineId, EngineStatus.RUNNING);
        reconciler(engine, tenant, false).reconcileOnce();
        assertEquals(List.of(), engine.ends, "the engine is about to remove it");

        engine.report(engineId, EngineStatus.PENDING);
        assertEquals(1, reconciler(engine, tenant, false).reconcileOnce().count("leftover.examined"));
        assertEquals(List.of(engineId), engine.ends);
        assertEquals(0, reconciler(engine, tenant, false).reconcileOnce().count("leftover.examined"));
        assertEquals("removed", repairs(row, "engine.leftover"));
        assertEquals(terminal, reload(tenant, row).status());
    }

    /** One workflow whose repair fails every time must not keep the others from being repaired. */
    @ParameterizedTest
    @EnumSource(value = InstanceStatus.class, names = {"STARTING", "RUNNING", "WAITING", "CANCEL_REQUESTED"})
    void aRepairThatFailsDoesNotStopTheOthers(InstanceStatus status) {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        InstanceRecord[] rows = new InstanceRecord[3];
        for (int i = 0; i < rows.length; i++) {
            String engineId = "one-fails-" + status + i + "-" + RUN;
            engine.report(engineId, EngineStatus.PENDING);
            rows[i] = move(newRow(tenant), InstanceStatus.STARTING, engineId, null);
            if (status != InstanceStatus.STARTING) {
                rows[i] = move(rows[i], InstanceStatus.RUNNING, engineId, null);
            }
            if (status == InstanceStatus.WAITING || status == InstanceStatus.CANCEL_REQUESTED) {
                rows[i] = move(rows[i], status, engineId, status == InstanceStatus.WAITING ? Instant.now() : null);
            }
        }
        engine.broken.add(rows[0].engineInstanceId());

        var report = reconciler(engine, tenant, 3).reconcileOnce();

        assertTrue(report.count("failed") >= 1, report.toString());
        assertEquals(status, reload(tenant, rows[0]).status());
        List<String> others = List.of(rows[1].engineInstanceId(), rows[2].engineInstanceId());
        if (status == InstanceStatus.STARTING || status == InstanceStatus.RUNNING) {
            assertEquals(2, engine.restarts.get());
        } else {
            assertEquals(others, engine.ends.stream().sorted().toList());
        }
        assertThrows(IllegalStateException.class, () -> reconciler(engine, tenant, 3).recover(tenant, rows[0].id().value()),
                "an operator who asks for this repair is told that it failed");
    }

    @Test
    void aPolledFaultDuringCancellationWaitsForTheCancellationReport() {
        String tenant = newTenant(), engineId = "cancel-fault-" + RUN;
        FakeEngine engine = new FakeEngine();
        engine.report(engineId, EngineStatus.FAULTED);
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        row = move(row, InstanceStatus.CANCEL_REQUESTED, engineId, null);

        reconciler(engine, tenant, 3).reconcileOnce();
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());
        assertEquals(EngineStatusSync.Result.UNCHANGED, sync.observe(engineId, EngineStatus.FAULTED, "polled"));
        assertEquals(EngineStatusSync.Result.UNCHANGED, sync.observe(engineId, EngineStatus.FAULTED, "adopted"));
        sync.observe(engineId, EngineStatus.CANCELLED, "observed");
        assertEquals(InstanceStatus.CANCELLED, reload(tenant, row).status());
    }

    @Test
    void anObservedGenuineFaultStillFailsARequestedCancellation() {
        String tenant = newTenant(), engineId = "cancel-real-fault-" + RUN;
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        row = move(row, InstanceStatus.CANCEL_REQUESTED, engineId, null);
        sync.observe(engineId, EngineStatus.FAULTED, "observed");
        assertEquals(InstanceStatus.FAILED, reload(tenant, row).status());
    }

    @Test
    void aPolledFaultStillFailsAWorkflowWithoutACancellationRequest() {
        String tenant = newTenant(), engineId = "uncancelled-fault-" + RUN;
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        sync.observe(engineId, EngineStatus.FAULTED, "polled");
        assertEquals(InstanceStatus.FAILED, reload(tenant, row).status());
    }

    @Test
    void aWaitPastItsDeadlineIsCancelledAndTheRequestIsRecordedFirst() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        String engineId = "deadline-" + RUN;
        engine.report(engineId, EngineStatus.WAITING);
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        row = move(row, InstanceStatus.WAITING, engineId, Instant.now().minus(Duration.ofMinutes(1)));

        reconciler(engine, tenant, 3).reconcileOnce();

        // The request is recorded before the engine is asked, so the engine's CANCELLED report finds CANCEL_REQUESTED.
        assertTrue(engine.cancels.get() >= 1);
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());
        sync.observe(engineId, EngineStatus.CANCELLED, "observed");
        assertEquals(InstanceStatus.CANCELLED, reload(tenant, row).status());
    }

    @Test
    void aRestoredWaitAtItsDeadlineIsNotResumed() {
        String tenant = newTenant(), engineId = "deadline-equality-" + RUN;
        FakeEngine engine = new FakeEngine();
        engine.report(engineId, EngineStatus.PENDING);
        Instant deadline = Instant.now().truncatedTo(ChronoUnit.MICROS).plusSeconds(30);
        var row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        row = move(row, InstanceStatus.WAITING, engineId, deadline);

        new Reconciler(store, engine, sync, scan, repairs, settings(3), dataSource,
                Clock.fixed(deadline, ZoneId.of("UTC")), tenant::equals).reconcileOnce();

        assertEquals(0, engine.restarts.get());
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());
    }

    @Test
    void aRestoredInstanceAtItsCurrentLifetimeLimitIsNotResumed() {
        String tenant = newTenant(), engineId = "lifetime-equality-" + RUN;
        FakeEngine engine = new FakeEngine();
        engine.report(engineId, EngineStatus.PENDING);
        var row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        Duration lifetime = Duration.ofMinutes(10);
        var bounded = new LifecycleSettings(true, Duration.ofSeconds(30), Duration.ofSeconds(120), TINY, 3,
                TINY, TINY, Duration.ofHours(24), 100, Optional.empty(), Optional.of(lifetime));

        new Reconciler(store, engine, sync, scan, repairs, bounded, dataSource,
                Clock.fixed(row.createdAt().plus(lifetime), ZoneId.of("UTC")), tenant::equals).reconcileOnce();

        assertEquals(0, engine.restarts.get());
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());
    }

    @Test
    void aRestoredInstanceAtItsPinnedLifetimeLimitIsNotResumed() throws Exception {
        String tenant = newTenant(), engineId = "pinned-lifetime-equality-" + RUN;
        FakeEngine engine = new FakeEngine();
        engine.report(engineId, EngineStatus.PENDING);
        var row = newRow(tenant);
        Instant deadline = row.createdAt().plus(Duration.ofMinutes(10));
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement(
                     "insert into task.instance_lifetime(instance_id, deadline) values (?, ?)")) {
            statement.setString(1, row.id().value());
            statement.setTimestamp(2, java.sql.Timestamp.from(deadline));
            statement.executeUpdate();
        }
        row = move(row, InstanceStatus.RUNNING, engineId, null);

        new Reconciler(store, engine, sync, scan, repairs, settings(3), dataSource,
                Clock.fixed(deadline, ZoneId.of("UTC")), tenant::equals).reconcileOnce();

        assertEquals(0, engine.restarts.get());
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());
    }

    @Test
    void restoredWaitsBeyondTheDeadlineBatchAreNotResumed() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        String firstId = "deadline-batch-first-" + RUN, secondId = "deadline-batch-second-" + RUN;
        engine.report(firstId, EngineStatus.PENDING); engine.report(secondId, EngineStatus.PENDING);
        var first = move(newRow(tenant), InstanceStatus.RUNNING, firstId, null);
        first = move(first, InstanceStatus.WAITING, firstId, Instant.now().minusSeconds(120));
        var second = move(newRow(tenant), InstanceStatus.RUNNING, secondId, null);
        second = move(second, InstanceStatus.WAITING, secondId, Instant.now().minusSeconds(60));
        var bounded = new LifecycleSettings(true, Duration.ofSeconds(30), Duration.ofSeconds(120), TINY, 3,
                TINY, TINY, Duration.ofHours(24), 1, Optional.empty());

        new Reconciler(store, engine, sync, scan, repairs, bounded, dataSource, Clock.systemUTC(), tenant::equals)
                .reconcileOnce();

        assertEquals(0, engine.restarts.get(), "a row outside the deadline batch must not restart");
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, first).status());
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, second).status());
    }

    @Test
    void restoredInstancesBeyondTheLifetimeBatchAreNotResumed() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        String firstId = "lifetime-batch-first-" + RUN, secondId = "lifetime-batch-second-" + RUN;
        engine.report(firstId, EngineStatus.PENDING); engine.report(secondId, EngineStatus.PENDING);
        var first = move(newRow(tenant), InstanceStatus.RUNNING, firstId, null);
        var second = move(newRow(tenant), InstanceStatus.RUNNING, secondId, null);
        var bounded = new LifecycleSettings(true, Duration.ofSeconds(30), Duration.ofSeconds(120), TINY, 3,
                TINY, TINY, Duration.ofHours(24), 1, Optional.empty(), Optional.of(Duration.ofMinutes(10)));

        new Reconciler(store, engine, sync, scan, repairs, bounded, dataSource,
                Clock.offset(Clock.systemUTC(), Duration.ofMinutes(11)), tenant::equals).reconcileOnce();

        assertEquals(0, engine.restarts.get(), "a row outside the lifetime batch must not restart");
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, first).status());
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, second).status());
    }

    @Test
    void waitExpiringDuringCheckpointRepairIsNotResumed() {
        String tenant = newTenant(), engineId = "deadline-during-checkpoint-" + RUN;
        FakeEngine engine = new FakeEngine();
        engine.report(engineId, EngineStatus.PENDING);
        var row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        Instant before = Instant.now().truncatedTo(ChronoUnit.MICROS);
        row = move(row, InstanceStatus.WAITING, engineId, before.plusSeconds(30));
        var now = new AtomicReference<>(before);
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };

        new Reconciler(store, engine, sync, scan, repairs, settings(3), dataSource, clock, tenant::equals,
                ResumeGate.ALLOW, ignored -> { now.set(before.plusSeconds(30)); return true; }).reconcileOnce();

        assertEquals(0, engine.restarts.get());
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());
    }

    @Test
    void waitExpiringDuringResumeEpochWriteIsNotResumed() {
        String tenant = newTenant(), engineId = "deadline-during-epoch-" + RUN;
        FakeEngine engine = new FakeEngine(); engine.report(engineId, EngineStatus.PENDING);
        var row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        Instant before = Instant.now().truncatedTo(ChronoUnit.MICROS), deadline = before.plusSeconds(30);
        row = move(row, InstanceStatus.WAITING, engineId, deadline);
        var now = new AtomicReference<>(before);
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        var delayed = new RepairStore(dataSource) {
            @Override public long incrementResumeEpoch(String id) {
                long epoch = super.incrementResumeEpoch(id); now.set(deadline); return epoch;
            }
        };
        new Reconciler(store, engine, sync, scan, delayed, settings(3), dataSource, clock, tenant::equals,
                ResumeGate.ALLOW, ignored -> true).reconcileOnce();
        assertEquals(0, engine.restarts.get());
        assertEquals(List.of(engineId), engine.ends, "the engine cancels only what was started");
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());
    }

    @Test
    void lifetimeExpiringDuringResumeEpochWriteIsNotResumed() {
        String tenant = newTenant(), engineId = "lifetime-during-epoch-" + RUN;
        FakeEngine engine = new FakeEngine(); engine.report(engineId, EngineStatus.PENDING);
        var row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        Instant lifetime = row.createdAt().plus(Duration.ofMinutes(10));
        var now = new AtomicReference<>(lifetime.minusSeconds(30));
        Clock clock = new Clock() {
            @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        var delayed = new RepairStore(dataSource) {
            @Override public long incrementResumeEpoch(String id) {
                long epoch = super.incrementResumeEpoch(id); now.set(lifetime); return epoch;
            }
        };
        var bounded = new LifecycleSettings(true, Duration.ofSeconds(30), Duration.ofSeconds(120), TINY, 3,
                TINY, TINY, Duration.ofHours(24), 100, Optional.empty(), Optional.of(Duration.ofMinutes(10)));
        new Reconciler(store, engine, sync, scan, delayed, bounded, dataSource, clock, tenant::equals,
                ResumeGate.ALLOW, ignored -> true).reconcileOnce();
        assertEquals(0, engine.restarts.get());
        assertEquals(List.of(engineId), engine.ends, "the engine cancels only what was started");
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());
    }

    @Test
    void authorityLostDuringResumeEpochWriteCannotStartTheInstance() {
        String tenant = newTenant(), engineId = "authority-during-epoch-" + RUN;
        FakeEngine engine = new FakeEngine(); engine.report(engineId, EngineStatus.PENDING);
        var row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        row = move(row, InstanceStatus.WAITING, engineId, Instant.now().plusSeconds(60));
        var available = new java.util.concurrent.atomic.AtomicBoolean(true);
        var delayed = new RepairStore(dataSource) {
            @Override public long incrementResumeEpoch(String id) {
                long epoch = super.incrementResumeEpoch(id); available.set(false); return epoch;
            }
        };
        ResumeGate gate = ignored -> available.get() ? ResumeGate.Decision.proceed()
                : new ResumeGate.Decision(ResumeGate.Outcome.UNAVAILABLE, "fixture.unavailable");
        new Reconciler(store, engine, sync, scan, delayed, settings(3), dataSource, Clock.systemUTC(), tenant::equals,
                gate, ignored -> true).reconcileOnce();
        assertEquals(0, engine.restarts.get());
        assertEquals(InstanceStatus.WAITING, reload(tenant, row).status());
    }

    @Test
    void cancellationDuringPostEpochAuthorityCheckCannotStartTheInstance() {
        String tenant = newTenant(), engineId = "cancel-during-post-epoch-gate-" + RUN;
        FakeEngine engine = new FakeEngine(); engine.report(engineId, EngineStatus.PENDING);
        var row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        row = move(row, InstanceStatus.WAITING, engineId, Instant.now().plusSeconds(60));
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        ResumeGate gate = current -> {
            if (checks.incrementAndGet() == 3) {
                store.replace(current.successor(Instant.now().truncatedTo(ChronoUnit.MICROS),
                        InstanceStatus.CANCEL_REQUESTED, engineId, current.startAttempts(), current.lastError(), null),
                        current.version(), "operator.cancel", InstanceService.RUNTIME_ACTOR);
            }
            return ResumeGate.Decision.proceed();
        };
        new Reconciler(store, engine, sync, scan, repairs, settings(3), dataSource, Clock.systemUTC(), tenant::equals,
                gate, ignored -> true).reconcileOnce();
        assertEquals(0, engine.restarts.get());
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());
    }

    @Test
    void aWaitPastItsDeadlineWithNoEngineInstanceFailsTheRow() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, "absent-" + RUN, null);
        row = move(row, InstanceStatus.WAITING, "absent-" + RUN, Instant.now().minus(Duration.ofMinutes(1)));

        reconciler(engine, tenant, 3).reconcileOnce();

        assertEquals(InstanceStatus.FAILED, reload(tenant, row).status());
        assertEquals(0, engine.cancels.get());
    }

    private Reconciler multiReplicaReconciler(FakeEngine engine, String tenant, Optional<Duration> lifetime, Clock clock) {
        var config = new LifecycleSettings(true, Duration.ofSeconds(30), Duration.ofSeconds(120), TINY, 3,
                TINY, TINY, Duration.ofHours(24), 100, Optional.empty(), lifetime, false, true);
        return new Reconciler(store, engine, sync, scan, repairs, config, dataSource, clock, tenant::equals);
    }

    /** While a new release replaces the old one, the replica that accepted the start can crash before it began the workflow. */
    @Test
    void aReplicaWithoutTheDefinitionLeavesAnInterruptedStartToAnother() {
        String tenant = newTenant();
        FakeEngine old = new FakeEngine();
        InstanceRecord row = newRow(tenant, new DefinitionRef(FakeEngine.PROBE.definitionId(), "of-the-next-release"));
        var reconciler = multiReplicaReconciler(old, tenant, Optional.empty(), Clock.systemUTC());

        for (int pass = 0; pass < 5; pass++) {
            reconciler.reconcileOnce();
        }

        InstanceRecord now = reload(tenant, row);
        assertEquals(InstanceStatus.STARTING, now.status());
        assertEquals(0, now.startAttempts());
        assertEquals("unconfirmed", repairs(row, "start"));
    }

    @Test
    void remotePreparedStartIsNotFailedByNonOwningReplicaAndOwnerCanAdoptIt() {
        String tenant = newTenant(), engineId = "remote-start-" + RUN;
        FakeEngine nonOwner = new FakeEngine(), owner = new FakeEngine();
        owner.report(engineId, EngineStatus.PENDING);
        var row = move(newRow(tenant), InstanceStatus.STARTING, engineId, null);
        var remote = multiReplicaReconciler(nonOwner, tenant, Optional.empty(), Clock.systemUTC());

        for (int i = 0; i < 5; i++) remote.reconcileOnce();
        var held = reload(tenant, row);
        assertEquals(InstanceStatus.STARTING, held.status());
        assertEquals(0, held.startAttempts());
        assertEquals(0, nonOwner.starts.get());
        multiReplicaReconciler(owner, tenant, Optional.empty(), Clock.systemUTC()).retry(tenant, row.id().value());
        assertEquals(1, owner.restarts.get());
        assertEquals(InstanceStatus.RUNNING, reload(tenant, row).status());
    }

    @Test
    void remoteOwnerReceivesAnOverdueWaitCancellationInsteadOfAFalseFailure() {
        String tenant = newTenant(), engineId = "remote-deadline-" + RUN;
        FakeEngine nonOwner = new FakeEngine(), owner = new FakeEngine();
        owner.report(engineId, EngineStatus.WAITING);
        var row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        row = move(row, InstanceStatus.WAITING, engineId, Instant.now().minusSeconds(60));

        multiReplicaReconciler(nonOwner, tenant, Optional.empty(), Clock.systemUTC()).reconcileOnce();
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());
        assertEquals(0, nonOwner.cancels.get());
        multiReplicaReconciler(owner, tenant, Optional.empty(), Clock.systemUTC()).recover(tenant, row.id().value());
        assertEquals(1, owner.cancels.get());
        sync.observe(engineId, EngineStatus.CANCELLED, "observed");
        assertEquals(InstanceStatus.CANCELLED, reload(tenant, row).status());
    }

    @Test
    void remoteOwnerReceivesAnExpiredLifetimeCancellationInsteadOfAFalseFailure() {
        String tenant = newTenant(), engineId = "remote-lifetime-" + RUN;
        FakeEngine nonOwner = new FakeEngine(), owner = new FakeEngine();
        owner.report(engineId, EngineStatus.RUNNING);
        var row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        var clock = Clock.offset(Clock.systemUTC(), Duration.ofMinutes(11));
        var lifetime = Optional.of(Duration.ofMinutes(10));

        multiReplicaReconciler(nonOwner, tenant, lifetime, clock).reconcileOnce();
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());
        multiReplicaReconciler(owner, tenant, lifetime, clock).recover(tenant, row.id().value());
        assertEquals(1, owner.cancels.get());
        sync.observe(engineId, EngineStatus.CANCELLED, "observed");
        assertEquals(InstanceStatus.CANCELLED, reload(tenant, row).status());
    }

    @Test
    void remoteCompletionCanWinAnUnconfirmedDeadlineCancellation() {
        String tenant = newTenant(), engineId = "remote-complete-" + RUN;
        FakeEngine nonOwner = new FakeEngine();
        var row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        row = move(row, InstanceStatus.WAITING, engineId, Instant.now().minusSeconds(60));

        multiReplicaReconciler(nonOwner, tenant, Optional.empty(), Clock.systemUTC()).reconcileOnce();
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());
        sync.observe(engineId, EngineStatus.COMPLETED, "observed");
        assertEquals(InstanceStatus.COMPLETED, reload(tenant, row).status());
    }

    /** A reconciler whose clock runs {@code ahead} of the real one and whose maximum lifetime is {@code lifetime}. */
    private Reconciler lifetimeReconciler(FakeEngine engine, String tenant, Duration lifetime, Duration ahead) {
        var withLifetime = new LifecycleSettings(true, Duration.ofSeconds(30), Duration.ofSeconds(120), TINY, 3,
                TINY, TINY, Duration.ofHours(24), 100, Optional.empty(), Optional.of(lifetime));
        return new Reconciler(store, engine, sync, scan, repairs, withLifetime, dataSource,
                Clock.offset(Clock.systemUTC(), ahead), tenant::equals);
    }

    @Test
    void aRunningInstanceOlderThanTheMaximumLifetimeIsCancelledAndTheRequestIsRecordedFirst() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        String engineId = "lifetime-run-" + RUN;
        engine.report(engineId, EngineStatus.RUNNING);
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);

        var report = lifetimeReconciler(engine, tenant, Duration.ofMinutes(10), Duration.ofMinutes(11)).reconcileOnce();

        assertTrue(report.count("lifetime.examined") >= 1);
        assertTrue(engine.cancels.get() >= 1);
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());
        assertTrue(count(dataSource, "select count(*) from task.repair_event where kind = 'lifetime' and subject = ?",
                row.id().value()) >= 1);
        sync.observe(engineId, EngineStatus.CANCELLED, "observed");
        assertEquals(InstanceStatus.CANCELLED, reload(tenant, row).status());
    }

    @Test
    void aWaitingInstanceOlderThanTheMaximumLifetimeIsCancelledEvenBeforeItsWaitDeadline() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        String engineId = "lifetime-wait-" + RUN;
        engine.report(engineId, EngineStatus.WAITING);
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        row = move(row, InstanceStatus.WAITING, engineId, Instant.now().plus(Duration.ofDays(30)));

        lifetimeReconciler(engine, tenant, Duration.ofMinutes(10), Duration.ofMinutes(11)).reconcileOnce();

        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());
    }

    @Test
    void anInstanceWithinTheMaximumLifetimeIsLeftAlone() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        String engineId = "lifetime-young-" + RUN;
        engine.report(engineId, EngineStatus.RUNNING);
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);

        lifetimeReconciler(engine, tenant, Duration.ofMinutes(10), Duration.ofMinutes(9)).reconcileOnce();

        assertEquals(0, engine.cancels.get());
        assertEquals(InstanceStatus.RUNNING, reload(tenant, row).status());
    }

    @Test
    void aTerminalInstanceIsNeverTouchedByTheLifetimeLimit() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, "lifetime-done-" + RUN, null);
        row = move(row, InstanceStatus.COMPLETED, "lifetime-done-" + RUN, null);

        lifetimeReconciler(engine, tenant, Duration.ofMinutes(10), Duration.ofDays(1)).reconcileOnce();

        assertEquals(InstanceStatus.COMPLETED, reload(tenant, row).status());
        assertEquals(0, engine.cancels.get());
    }

    @Test
    void anOverlongInstanceTheEngineNoLongerHoldsIsFailedNotCancelled() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, "lifetime-lost-" + RUN, null);

        lifetimeReconciler(engine, tenant, Duration.ofMinutes(10), Duration.ofMinutes(11)).reconcileOnce();

        assertEquals(InstanceStatus.FAILED, reload(tenant, row).status());
        assertEquals(0, engine.cancels.get());
    }

    @Test
    void withoutAConfiguredMaximumLifetimeNoInstanceIsEverCancelledForAge() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        String engineId = "lifetime-off-" + RUN;
        engine.report(engineId, EngineStatus.RUNNING);
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);

        new Reconciler(store, engine, sync, scan, repairs, settings(3), dataSource,
                Clock.offset(Clock.systemUTC(), Duration.ofDays(3650)), tenant::equals).reconcileOnce();

        assertEquals(0, engine.cancels.get());
        assertEquals(InstanceStatus.RUNNING, reload(tenant, row).status());
    }

    @Test
    void twoReconcilersNeverActOnTheSameRowAtOnce() throws Exception {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        InstanceRecord row = newRow(tenant);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        engine.startEntered = entered;
        engine.startRelease = release;

        Reconciler first = reconciler(engine, tenant, 3);
        Reconciler second = reconciler(engine, tenant, 3);
        Thread holder = new Thread(first::reconcileOnce, "holder");
        holder.start();
        try {
            assertTrue(entered.await(30, TimeUnit.SECONDS), "the first reconciler never reached the start");

            var report = second.reconcileOnce();

            assertTrue(report.count("busy") >= 1, "the second reconciler must skip the locked row");
            assertEquals(1, engine.prepares.get());
            assertEquals(1, engine.starts.get());
        } finally {
            release.countDown();
            holder.join(TimeUnit.SECONDS.toMillis(30));
        }
        assertFalse(holder.isAlive());
        assertEquals(InstanceStatus.RUNNING, reload(tenant, row).status());
        assertEquals(1, engine.prepares.get(), "one engine instance for one row");
        OptionalLong epoch = scan.resumeEpoch(row.id().value());
        assertEquals(0L, epoch.orElseThrow());
    }

    @Test
    void theEngineStatusIsWrittenToTheRowThroughTheObserverPath() {
        String tenant = newTenant();
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, "observed-" + RUN, null);

        assertEquals(EngineStatusSync.Result.CHANGED, sync.observe("observed-" + RUN, EngineStatus.WAITING, "observed"));
        assertEquals(InstanceStatus.WAITING, reload(tenant, row).status());
        assertNotNull(reload(tenant, row).waitDeadline());
        assertEquals(EngineStatusSync.Result.UNCHANGED, sync.observe("observed-" + RUN, EngineStatus.WAITING, "observed"));
        assertEquals(EngineStatusSync.Result.NO_ROW, sync.observe("nobody-1", EngineStatus.WAITING, "observed"));
    }

    @Test
    void theOperatorEntryPointsRepairOneRowWithoutTheStalenessChecks() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        // Staleness and backoff of one hour: a pass would leave these rows alone, an operator's call must not.
        Reconciler patient = patient(engine, tenant, Duration.ofHours(1));

        InstanceRecord starting = move(newRow(tenant), InstanceStatus.STARTING, "retry-" + RUN, null);
        patient.retry(tenant, starting.id().value());
        assertEquals(1, reload(tenant, starting).startAttempts(), "retry counts the failed attempt at once");

        String engineId = "recover-" + RUN;
        engine.report(engineId, EngineStatus.WAITING);
        InstanceRecord waiting = move(move(newRow(tenant), InstanceStatus.RUNNING, engineId, null),
                InstanceStatus.WAITING, engineId, Instant.now().minus(Duration.ofMinutes(1)));
        patient.recover(tenant, waiting.id().value());
        assertEquals(1, engine.cancels.get(), "recover cancels a wait past its deadline");
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, waiting).status());
    }

    @Test
    void everyRepairThatChangesARowWritesItsOutboxRowInTheSameTransaction() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();

        // (a) The resume epoch change: a row version with a history row and an outbox row, both with the reason.
        String resumedEngine = "outbox-resume-" + RUN;
        engine.report(resumedEngine, EngineStatus.PENDING);
        InstanceRecord resumed = move(newRow(tenant), InstanceStatus.RUNNING, resumedEngine, null);
        reconciler(engine, tenant, 3).reconcileOnce();
        InstanceRecord afterResume = reload(tenant, resumed);
        assertEquals(resumed.version() + 1, afterResume.version(), "the resume is one change of the row");
        long version = afterResume.version();
        assertEquals(1L, count(dataSource, "select count(*) from task.instance_event where instance_id = ? and version = ?"
                + " and reason = 'reconciler.resume'", resumed.id().value(), version), "history row of the resume");
        assertEquals(1L, count(dataSource, "select count(*) from task.outbox where aggregate_type = 'INSTANCE'"
                + " and aggregate_id = ? and aggregate_version = ? and event_type = 'instance.updated'"
                + " and payload->>'reason' = 'reconciler.resume' and payload->>'resumeEpoch' = '1'",
                resumed.id().value(), version), "outbox row of the resume, same version");

        // (b) A repair made through the store: a WAITING row past its deadline that the engine does not hold is FAILED.
        String lostEngine = "outbox-deadline-" + RUN;
        InstanceRecord failed = move(move(newRow(tenant), InstanceStatus.RUNNING, lostEngine, null),
                InstanceStatus.WAITING, lostEngine, Instant.now().minus(Duration.ofMinutes(1)));
        reconciler(engine, tenant, 3).reconcileOnce();
        InstanceRecord failedAfter = reload(tenant, failed);
        assertEquals(InstanceStatus.FAILED, failedAfter.status());
        assertEquals(1L, count(dataSource, "select count(*) from task.outbox where aggregate_id = ?"
                + " and aggregate_version = ? and event_type = 'instance.status_changed'"
                + " and payload->>'status' = 'FAILED' and payload->>'reason' = 'reconciler.deadline.no-engine-instance'",
                failed.id().value(), failedAfter.version()), "outbox row of the failure, same version");
    }

    // ---- duplicate delivery of a due timer is harmless (WP-109, T12) -------------------------------------------

    private long events(String instanceId, String reason) {
        return count(dataSource, "select count(*) from task.instance_event where instance_id = ? and reason = ?",
                instanceId, reason);
    }

    @Test
    void aDueDeadlineDeliveredTwiceCancelsOnceAndWritesOneHistoryRow() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        String engineId = "dup-deadline-" + RUN;
        engine.report(engineId, EngineStatus.WAITING);
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        row = move(row, InstanceStatus.WAITING, engineId, Instant.now().minus(Duration.ofMinutes(1)));
        var reconciler = reconciler(engine, tenant, 3);

        reconciler.reconcileOnce();
        long versionAfterFirst = reload(tenant, row).version();
        reconciler.reconcileOnce(); // the same due timer delivered again, as after a replica restart

        assertEquals(1L, events(row.id().value(), "reconciler.deadline.passed"), "one deadline transition, not two");
        InstanceRecord after = reload(tenant, row);
        assertEquals(InstanceStatus.CANCEL_REQUESTED, after.status());
        assertEquals(versionAfterFirst, after.version(), "the duplicate changed nothing");
    }

    @Test
    void aDueLifetimeDeliveredTwiceCancelsOnceAndWritesOneHistoryRow() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        String engineId = "dup-lifetime-" + RUN;
        engine.report(engineId, EngineStatus.RUNNING);
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        var reconciler = lifetimeReconciler(engine, tenant, Duration.ofMinutes(10), Duration.ofMinutes(11));

        reconciler.reconcileOnce();
        long versionAfterFirst = reload(tenant, row).version();
        reconciler.reconcileOnce();

        assertEquals(1L, events(row.id().value(), "reconciler.lifetime.exceeded"));
        assertEquals(versionAfterFirst, reload(tenant, row).version(), "the duplicate changed nothing");
    }

    @Test
    void aDeadlineDeliveredAfterTheEngineConfirmedTheCancelChangesNothing() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        String engineId = "dup-after-cancel-" + RUN;
        engine.report(engineId, EngineStatus.WAITING);
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        row = move(row, InstanceStatus.WAITING, engineId, Instant.now().minus(Duration.ofMinutes(1)));
        var reconciler = reconciler(engine, tenant, 3);
        reconciler.reconcileOnce();
        sync.observe(engineId, EngineStatus.CANCELLED, "observed");
        InstanceRecord cancelled = reload(tenant, row);
        assertEquals(InstanceStatus.CANCELLED, cancelled.status());

        reconciler.reconcileOnce(); // a late duplicate of the same due timer

        InstanceRecord after = reload(tenant, row);
        assertEquals(InstanceStatus.CANCELLED, after.status());
        assertEquals(cancelled.version(), after.version(), "a terminal row never changes");
        assertEquals(1L, events(row.id().value(), "reconciler.deadline.passed"));
    }

    @Test
    void twoReconcilersDeliveringTheSameDueDeadlineAtOnceCancelOnce() throws Exception {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        String engineId = "dup-concurrent-" + RUN;
        engine.report(engineId, EngineStatus.WAITING);
        InstanceRecord row = move(newRow(tenant), InstanceStatus.RUNNING, engineId, null);
        row = move(row, InstanceStatus.WAITING, engineId, Instant.now().minus(Duration.ofMinutes(1)));
        var first = reconciler(engine, tenant, 3);
        var second = reconciler(engine, tenant, 3);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(first::reconcileOnce);
            var b = pool.submit(second::reconcileOnce);
            a.get(30, java.util.concurrent.TimeUnit.SECONDS);
            b.get(30, java.util.concurrent.TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1L, events(row.id().value(), "reconciler.deadline.passed"), "optimistic versioning admits one");
        assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());
    }

    /** Many workflows can reach their time limit in the same moment, for example after an outage. */
    @Test
    void onePassEndsAllOverdueWorkflowsHoweverManyThereAre() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        List<InstanceRecord> rows = overdue(engine, tenant, 7);

        inBatchesOfTwo(engine, tenant, Duration.ofMinutes(5)).reconcileOnce();

        for (InstanceRecord row : rows) {
            assertEquals(InstanceStatus.CANCEL_REQUESTED, reload(tenant, row).status());
        }
    }

    /** The other repairs must also get their turn. What is left comes first in the next pass. */
    @Test
    void aPassWithoutTimeLeavesTheRestToTheNextOne() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        List<InstanceRecord> rows = overdue(engine, tenant, 5);
        var reconciler = inBatchesOfTwo(engine, tenant, Duration.ofNanos(1));

        for (int ended : new int[] {2, 4, 5}) {
            reconciler.reconcileOnce();
            assertEquals(ended, rows.stream().filter(row -> reload(tenant, row).status() == InstanceStatus.CANCEL_REQUESTED).count());
        }
    }

    /** A process that has just started knows nothing about the passes before it. */
    @Test
    void cancellationsThatNobodyCanConfirmDoNotHideLaterOnesAfterARestart() {
        String tenant = newTenant();
        FakeEngine engine = new FakeEngine();
        for (int i = 0; i < 5; i++) {
            String gone = "gone-" + i + "-" + RUN;
            move(move(newRow(tenant), InstanceStatus.RUNNING, gone, null), InstanceStatus.CANCEL_REQUESTED, gone, null);
        }
        String engineId = "behind-them-" + RUN;
        engine.report(engineId, EngineStatus.RUNNING);
        move(move(newRow(tenant), InstanceStatus.RUNNING, engineId, null), InstanceStatus.CANCEL_REQUESTED, engineId, null);

        var settings = new LifecycleSettings(true, Duration.ofMinutes(5), Duration.ofSeconds(120), TINY, 3,
                TINY, TINY, Duration.ofHours(24), 2, Optional.empty(), Optional.empty(), false, true);
        new Reconciler(store, engine, sync, scan, repairs, settings, dataSource, Clock.systemUTC(), tenant::equals).reconcileOnce();

        assertEquals(1, engine.cancels.get());
    }

    private List<InstanceRecord> overdue(FakeEngine engine, String tenant, int count) {
        List<InstanceRecord> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String engineId = "overdue-" + i + "-" + tenant;
            engine.report(engineId, EngineStatus.WAITING);
            rows.add(move(move(newRow(tenant), InstanceStatus.RUNNING, engineId, null), InstanceStatus.WAITING, engineId,
                    Instant.now().minusSeconds(60)));
        }
        return rows;
    }

    private Reconciler inBatchesOfTwo(FakeEngine engine, String tenant, Duration interval) {
        var settings = new LifecycleSettings(true, interval, Duration.ofSeconds(120), TINY, 3,
                Duration.ofHours(1), Duration.ofHours(1), Duration.ofHours(24), 2, Optional.empty());
        return new Reconciler(store, engine, sync, scan, repairs, settings, dataSource, Clock.systemUTC(), tenant::equals);
    }

    /** Nothing ends these runs yet, so they are there in every pass. */
    @Test
    void agentRunsWithoutAProcessAreAllReportedHoweverManyThereAre() {
        String tenant = LifecycleSupport.newTenant();
        List<String> runs = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            runs.add(JdbcTaskStoreTest.running(tasks, tenant, newRow(tenant).id()).taskId().value());
        }
        var ofTwo = new LifecycleSettings(true, Duration.ofSeconds(30), Duration.ofSeconds(120), TINY, 3,
                TINY, TINY, Duration.ofHours(24), 2, Optional.empty());
        var reconciler = new Reconciler(store, new FakeEngine(), sync, scan, repairs, ofTwo, dataSource, Clock.systemUTC(), tenant::equals);
        long all = LifecycleSupport.count(dataSource, "select count(*) from task.agent_task where status in ('RUNNING', 'RESUMING')");
        for (int pass = 0; pass <= all / 2; pass++) {
            reconciler.reconcileOnce();
        }
        for (String run : runs) {
            assertEquals(1L, LifecycleSupport.count(dataSource,
                    "select count(*) from task.repair_event where kind = 'agent.run' and subject = ?", run));
        }
    }
}
