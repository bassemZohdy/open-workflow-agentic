package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.Holders.Claim;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceService;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.JdbcInstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.LifecycleSettings;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.RuntimeProcess;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StaleVersionException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartRequest;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowHolders;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.CheckpointLock;
import io.quarkus.test.junit.QuarkusTest;
import io.serverlessworkflow.impl.WorkflowApplication;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/** Which of several processes may go on with a workflow (WP-109, ADR 0042). Real processes: {@code LifecycleRecoveryIT}. */
@QuarkusTest
class WorkflowHoldersTest {

    private static final Duration STALE = Duration.ofMinutes(5);
    private static final Duration LEASE = Duration.ofMinutes(5);

    @Inject
    DataSource dataSource;

    @Inject
    JdbcInstanceStore store;

    @Inject
    WorkflowApplication application;

    @Inject
    WorkflowHolders own;

    private final List<WorkflowHolders> processes = new ArrayList<>();
    private volatile boolean canRecord = true;

    @AfterEach
    void endProcesses() {
        processes.forEach(WorkflowHolders::end);
    }

    @Test
    void onlyOneOfManyProcessesGetsAWorkflow() throws Exception {
        List<Callable<Claim>> claims = new ArrayList<>();
        String workflow = workflow(null, true);
        for (int i = 0; i < 8; i++) {
            WorkflowHolders process = replica();
            claims.add(() -> process.claim(workflow));
        }
        List<Claim> answers = new ArrayList<>();
        try (var threads = Executors.newFixedThreadPool(8)) {
            for (var answer : threads.invokeAll(claims)) answers.add(answer.get());
        }
        assertEquals(1, answers.stream().filter(Claim.TAKEN::equals).count(), answers.toString());
        assertEquals(7, answers.stream().filter(Claim.ELSEWHERE::equals).count(), answers.toString());
    }

    @Test
    void aWorkflowStaysWithItsProcessUntilThatOneEndsOrItsLeaseExpires() throws Exception {
        WorkflowHolders first = replica(), second = replica(), third = replica();
        String workflow = workflow(first, false);

        assertEquals(Claim.HELD, first.claim(workflow));
        assertEquals(Claim.ELSEWHERE, second.claim(workflow));
        assertEquals(Set.of(workflow), second.runElsewhere(List.of(workflow)));
        assertEquals(Set.of(), first.runElsewhere(List.of(workflow)));

        expire(first);
        assertEquals(Set.of(), second.runElsewhere(List.of(workflow)));
        assertEquals(Claim.TAKEN, second.claim(workflow));
        assertEquals(Claim.HELD, second.claim(workflow));
        first.renew();
        assertEquals(Claim.ELSEWHERE, first.claim(workflow), "a renewed lease does not bring back what is lost");

        second.end();
        assertEquals(Claim.TAKEN, third.claim(workflow), "a process that has stopped needs no lease to expire");
    }

    @Test
    void aProcessWhoseLeaseExpiredKeepsWhatNobodyTookButTakesNothing() throws Exception {
        WorkflowHolders first = replica();
        String held = workflow(first, false), free = workflow(null, true);
        expire(first);
        assertEquals(Claim.HELD, first.claim(held));
        assertEquals(Claim.ELSEWHERE, first.claim(free));
        first.renew();
        assertEquals(Claim.TAKEN, first.claim(free));
        assertFalse(first.isReplaced());
    }

    /** Nobody could renew a lease while the database was away. */
    @Test
    void afterAnOutageTheProcessesLeaveEachOtherTheTimeToComeBack() throws Exception {
        WorkflowHolders first = replica(), second = replica();
        String workflow = workflow(first, false), left = workflow(first, false);
        expire(first);
        expire(second);
        second.renew();
        assertEquals(Claim.ELSEWHERE, second.claim(workflow));
        assertEquals(Set.of(workflow), second.runElsewhere(List.of(workflow)));
        first.renew();
        assertEquals(Claim.HELD, first.claim(workflow));

        expire(first, LEASE.plusMinutes(1));
        assertEquals(Claim.TAKEN, second.claim(workflow), "it did not come back in time");
        first.renew();
        assertEquals(Claim.HELD, first.claim(left));
        update("update task.runtime_process set ended_at = clock_timestamp() where id = ?", first.id());
        assertEquals(Claim.TAKEN, second.claim(left), "it will not come back");
    }

    @Test
    void aProcessThatCannotRecordStepsLeavesItsWorkflowsToOthers() throws Exception {
        WorkflowHolders process = replica();
        String held = workflow(process, false), free = workflow(null, true);
        canRecord = false;
        assertEquals(Claim.HELD, process.claim(held));
        assertEquals(Claim.ELSEWHERE, process.claim(free));
        expire(process);
        process.renew();
        canRecord = true;
        assertEquals(Claim.TAKEN, replica().claim(held), "the lease was not renewed");
    }

    /** Otherwise it and its successor would ask the services for the same things. */
    @Test
    void aProcessCallsNoServiceWhileAnotherOneMayHaveItsWorkflows() throws Exception {
        WorkflowHolders process = replica(Duration.ofSeconds(1));
        assertTrue(process.mayCall());
        Thread.sleep(1_100);
        assertFalse(process.mayCall(), "it knows by itself that its lease is over");
        process.renew();
        assertFalse(process.mayCall(), "what it lost still runs here");
        process.lostAreStopped(process.returns() - 1);
        assertFalse(process.mayCall(), "these are the ones that it lost before");
        process.lostAreStopped(process.returns());
        assertTrue(process.mayCall());
        canRecord = false;
        assertFalse(process.mayCall(), "nobody would know the answer");
    }

    @Test
    void sessionsOfALostProcessEndIfTheyHoldALock() throws Exception {
        WorkflowHolders lost = replica(), present = replica(), other = replica();
        try (Connection locked = session(lost, true); Connection open = session(lost, false); Connection idle = session(lost, false);
                Connection healthy = session(present, true)) {
            open.setAutoCommit(false);
            assertTrue(works(open));
            other.endLostSessions();
            assertTrue(works(locked), "its lease is valid");
            expire(lost);
            lost.endLostSessions();
            assertTrue(works(locked), "a process does not end its own sessions");
            other.endLostSessions();
            assertFalse(works(locked));
            assertFalse(works(open), "a transaction can hold locks, too");
            assertTrue(works(idle));
            assertTrue(works(healthy));
        }
    }

    /** The server finds the sessions of this process by the name that all of them have. */
    @Test
    void theSessionsOfTheApplicationHaveTheNameOfTheProcess() throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement();
                var row = statement.executeQuery("show application_name")) {
            row.next();
            assertEquals(RuntimeProcess.sessionName(own.id()), row.getString(1));
        }
    }

    @Test
    void aProcessThatWasReplacedCannotRenewItsLeaseOrTakeAnything() throws Exception {
        WorkflowHolders first = replica();
        String free = workflow(null, true);
        update("update task.runtime_process set ended_at = clock_timestamp() where id = ?", first.id());
        first.renew();
        assertTrue(first.isReplaced());
        assertEquals(Claim.ELSEWHERE, first.claim(free));
    }

    @Test
    void aWorkflowThatAnotherProcessCouldBeAboutToBeginIsLeftAlone() throws Exception {
        WorkflowHolders process = replica();
        String fresh = workflow(null, false);
        assertEquals(Claim.ELSEWHERE, process.claim(fresh));
        assertEquals(Set.of(fresh), process.runElsewhere(List.of(fresh)));
        assertEquals(Claim.TAKEN, process.claim(workflow(null, true)));
    }

    @Test
    void nobodyTakesAWorkflowWhileItsProcessStoresSomethingForIt() throws Exception {
        WorkflowHolders first = replica(), second = replica();
        String workflow = workflow(first, false);
        expire(first);
        try (var checkpoint = dataSource.getConnection()) {
            checkpoint.setAutoCommit(false);
            assertTrue(CheckpointLock.tryToTake(checkpoint, application.id(), engineId(workflow)));
            assertEquals(Claim.ELSEWHERE, second.claim(workflow));
            checkpoint.rollback();
            checkpoint.setAutoCommit(true);
        }
        assertEquals(Claim.TAKEN, second.claim(workflow));
    }

    @Test
    void aProcessLearnsWhatItLostAndCanGiveBackWhatItCannotRestore() throws Exception {
        WorkflowHolders first = replica(), second = replica();
        String lost = workflow(first, false), kept = workflow(first, false);
        expire(first);
        second.claim(lost);
        assertEquals(Set.of(engineId(lost)), first.lost(List.of(engineId(lost), engineId(kept), "unknown")));
        assertEquals(Set.of(), first.lost(List.of()));

        first.release(lost);
        assertEquals(Claim.HELD, second.claim(lost), "only the holder gives a workflow back");
        update("update task.instance set updated_at = clock_timestamp() - interval '1 hour' where id = ?", lost);
        second.release(lost);
        assertEquals(Set.of(), first.lost(List.of(engineId(lost))));
        first.renew();
        assertEquals(Claim.TAKEN, first.claim(lost));
    }

    @Test
    void atItsStartAReplicaRestoresOnlyWhatIsFree() throws Exception {
        WorkflowHolders first = replica(), second = replica();
        String held = workflow(first, false), free = workflow(null, true);
        assertFalse(second.mayRestore(application.id(), engineId(held)));
        assertTrue(second.mayRestore(application.id(), engineId(free)));
        assertFalse(second.mayRestore(application.id(), "not-registered"), "nobody knows who runs it");
        second.notRestored(engineId(free));
        assertEquals(Claim.TAKEN, first.claim(free), "another replica may have the definition that it needs");
    }

    @Test
    void theRegistryTakesReportsOfTheEngineOnlyFromTheHolder() throws Exception {
        WorkflowHolders first = replica(), second = replica();
        InstanceRecord row = row(workflow(first, false));
        InstanceRecord ended = row.successor(Instant.now().truncatedTo(ChronoUnit.MICROS), InstanceStatus.FAILED,
                row.engineInstanceId(), row.startAttempts(), null, null);
        assertThrows(StaleVersionException.class, () -> store.replace(ended, row.version(), "engine.observed.FAULTED",
                InstanceService.RUNTIME_ACTOR, second.id()));
        assertEquals(InstanceStatus.RUNNING, row(row.id().value()).status());
        store.replace(ended, row.version(), "engine.observed.FAULTED", InstanceService.RUNTIME_ACTOR, first.id());
        assertEquals(InstanceStatus.FAILED, row(row.id().value()).status());
    }

    private WorkflowHolders replica() {
        return replica(LEASE);
    }

    private WorkflowHolders replica(Duration lease) {
        var settings = new LifecycleSettings(true, Duration.ofSeconds(30), Duration.ofSeconds(120), STALE, 3, Duration.ofSeconds(5),
                Duration.ofSeconds(30), Duration.ofHours(24), 100, Optional.empty(), Optional.empty(), false, true);
        var process = new WorkflowHolders(dataSource, settings, lease, application::id, UUID.randomUUID(),
                () -> canRecord);
        process.begin();
        processes.add(process);
        return process;
    }

    private static final String TENANT = "holders-" + UUID.randomUUID();

    private String workflow(WorkflowHolders holder, boolean stale) throws SQLException {
        var request = new StartRequest(TENANT, new Subject(SubjectKind.USER, "alice"), FakeEngine.PROBE, Map.of(),
                UUID.randomUUID().toString());
        InstanceRecord row = store.insertIfAbsent(InstanceRecord.starting(UlidGenerator.shared().next(), request, now()),
                "test.insert").record();
        String engineId = "engine-" + UUID.randomUUID();
        row = store.replace(row.successor(now(), InstanceStatus.STARTING, engineId, 0, null, null), row.version(),
                "test.setup", InstanceService.RUNTIME_ACTOR);
        row = store.replace(row.successor(now(), InstanceStatus.RUNNING, engineId, 0, null, null), row.version(),
                "test.setup", InstanceService.RUNTIME_ACTOR);
        String id = row.id().value();
        update("update task.instance set holder = ? where id = ?", holder == null ? null : holder.id(), id);
        if (stale) {
            update("update task.instance set updated_at = clock_timestamp() - interval '1 hour' where id = ?", id);
        }
        return id;
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private InstanceRecord row(String id) {
        return store.find(TENANT, Ulid.parse(id)).orElseThrow();
    }

    private String engineId(String id) {
        return row(id).engineInstanceId();
    }

    private void expire(WorkflowHolders process) throws SQLException {
        expire(process, Duration.ofSeconds(1));
    }

    private void expire(WorkflowHolders process, Duration ago) throws SQLException {
        update("update task.runtime_process set expires_at = clock_timestamp() - ? * interval '1 second' where id = ?",
                ago.toSeconds(), process.id());
    }

    /** A session of this process with a lock, or only with its name. */
    private Connection session(WorkflowHolders process, boolean withLock) throws SQLException {
        var source = new PGSimpleDataSource();
        try (var connection = dataSource.getConnection()) {
            source.setUrl(connection.getMetaData().getURL());
        }
        source.setUser(System.getenv().getOrDefault("DB_USER", "postgres"));
        source.setPassword(System.getenv().getOrDefault("DB_PASSWORD", "postgres"));
        source.setApplicationName(RuntimeProcess.sessionName(process.id()));
        Connection session = source.getConnection();
        if (withLock) {
            session.createStatement().execute("select pg_advisory_lock(" + ThreadLocalRandom.current().nextLong() + ")");
        }
        return session;
    }

    private static boolean works(Connection session) {
        try (var statement = session.createStatement()) {
            return statement.execute("select 1");
        } catch (SQLException ended) {
            return false;
        }
    }

    private void update(String sql, Object... values) throws SQLException {
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                if (values[i] == null) statement.setNull(i + 1, java.sql.Types.OTHER);
                else statement.setObject(i + 1, values[i]);
            }
            assertEquals(1, statement.executeUpdate());
        }
    }
}
