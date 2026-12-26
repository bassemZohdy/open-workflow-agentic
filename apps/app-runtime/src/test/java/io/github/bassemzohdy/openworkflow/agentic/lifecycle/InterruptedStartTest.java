package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.DEFINITION_ID;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.DEFINITION_VERSION;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.count;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.newKey;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.newTenant;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.OperationsSupport.scalar;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.InstanceAuthorities;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DefinitionRef;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceService;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.JdbcInstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.Reconciler;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartRequest;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowEngine;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.serverlessworkflow.impl.WorkflowApplication;
import jakarta.inject.Inject;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A crash can interrupt the start of a workflow after its engine id was recorded (WP-109). The registry then shows whether
 * the engine had begun it. Here with the real engine: {@code LifecycleRecoveryIT} has the crash itself, and
 * {@code ReconcilerRepairTest} the rules.
 */
@QuarkusTest
@TestProfile(TrustedCallerProfile.class)
class InterruptedStartTest {

    @TestHTTPResource("/dev/lifecycle/effects")
    URL effects;

    @Inject JdbcInstanceStore store;
    @Inject InstanceAuthorities authorities;
    @Inject Reconciler reconciler;
    @Inject WorkflowEngine engine;
    @Inject WorkflowApplication application;
    @Inject PersistenceCommitGate checkpoints;
    @Inject DataSource dataSource;

    private static final DefinitionRef PROBE = new DefinitionRef(DEFINITION_ID, DEFINITION_VERSION);

    private final String tenant = newTenant();

    /** The row that the crash leaves behind. The engine of this process has never heard of the workflow. */
    private InstanceRecord interrupted(InstanceStatus status) {
        return prepared("interrupted-" + newKey(), status);
    }

    private InstanceRecord prepared(String engineId, InstanceStatus... then) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        Subject alice = new Subject(SubjectKind.USER, "alice");
        InstanceRecord row = store.insertIfAbsent(InstanceRecord.starting(UlidGenerator.shared().next(),
                new StartRequest(tenant, alice, PROBE, input(), newKey()), now), "test.insert",
                authorities.bindAtStart(tenant, alice, null, null)).record();
        row = store.replace(row.successor(now, InstanceStatus.STARTING, engineId, 0, null, null), row.version(),
                "test.prepared", InstanceService.RUNTIME_ACTOR);
        for (InstanceStatus status : then) {
            row = store.replace(row.successor(now, status, engineId, 0, null, null), row.version(), "test.reported",
                    InstanceService.RUNTIME_ACTOR);
        }
        return row;
    }

    private Map<String, Object> input() {
        return Map.of("effectUrl", effects.toString(), "mode", "ok");
    }

    private String status(String instance) {
        return OperationsSupport.status(dataSource, instance);
    }

    private void until(String expected, String instance) throws InterruptedException {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!expected.equals(status(instance))) {
            assertTrue(System.nanoTime() < limit, "timed out: " + status(instance));
            TimeUnit.MILLISECONDS.sleep(20);
        }
    }

    private String engineStart(String instance) {
        return scalar(dataSource, "select engine_start from task.instance where id = ?", instance);
    }

    /** The resume epoch of each call that the first step of this workflow made. */
    private List<Integer> steps(String engineId) {
        return given().get("/dev/lifecycle/effects").then().statusCode(200).extract()
                .path("findAll { it.instanceId == '" + engineId + "' }.epoch");
    }

    @ParameterizedTest
    @EnumSource(value = InstanceStatus.class, names = {"STARTING", "RUNNING"})
    void theWorkflowRunsOnceFromTheBeginning(InstanceStatus before) throws Exception {
        InstanceRecord row = interrupted(before);
        String instance = row.id().value();
        assertEquals("PREPARED", engineStart(instance));

        reconciler.recover(tenant, instance);
        until("WAITING", instance);
        reconciler.recover(tenant, instance);

        InstanceRecord waiting = store.find(tenant, row.id()).orElseThrow();
        assertEquals(row.engineInstanceId(), waiting.engineInstanceId());
        assertEquals(1, waiting.startAttempts());
        assertEquals("STARTED", engineStart(instance));
        assertEquals(1L, count(dataSource, "select count(*) from public.workflowinstanceentity where instanceid = ?",
                row.engineInstanceId()), "it is stored like any other, so it survives the next restart");
        given().contentType("application/json").body(Map.of("type", "org.openworkflow.agentic.lifecycle.probe"))
                .post("/dev/lifecycle/events").then().statusCode(202);
        until("COMPLETED", instance);
        assertEquals(List.of(0), steps(row.engineInstanceId()));
    }

    /** The engine's records are gone, but it had begun the workflow. Nobody can tell which steps ran. */
    @Test
    void aWorkflowThatTheEngineHadBegunIsNotRepeated() throws Exception {
        InstanceRecord row = interrupted(InstanceStatus.RUNNING);
        String instance = row.id().value();
        execute("update task.instance set engine_start = 'STARTED' where id = '" + instance + "'");

        reconciler.recover(tenant, instance);

        assertEquals("RUNNING", status(instance));
        assertEquals(0, store.find(tenant, row.id()).orElseThrow().startAttempts());
        assertEquals("unknown-outcome", scalar(dataSource, "select string_agg(outcome, ' ') from task.repair_event "
                + "where subject = ?", instance));
        assertEquals(List.of(), steps(row.engineInstanceId()));
    }

    /** This process was paused before the first record. Another one has started the workflow again or ended it since. */
    @ParameterizedTest
    @ValueSource(strings = {"engine_start = 'STARTED'", "engine_end = 'CANCELLED'", "status = 'CANCELLED'"})
    void aWorkflowThatHasBegunOrEndedElsewhereDoesNotBeginHere(String since) throws Exception {
        var paused = engine.prepare(PROBE, input());
        String instance = prepared(paused.engineInstanceId()).id().value();
        execute("update task.instance set " + since + " where id = '" + instance + "'");
        long held = checkpoints.status().heldCalls();

        paused.start();

        assertRefused(paused.engineInstanceId(), held);
    }

    /** The registry changes in the moment in which the engine begins the workflow. */
    @Test
    void aWorkflowThatEndsInThisMomentDoesNotBegin() throws Exception {
        var launch = engine.prepare(PROBE, input());
        String instance = prepared(launch.engineInstanceId()).id().value();
        long held = checkpoints.status().heldCalls();
        try (var records = dataSource.getConnection(); var stop = records.createStatement();
                var registry = dataSource.getConnection(); var end = registry.createStatement()) {
            // The engine takes this lock at the beginning of the transaction, before it looks at the registry.
            String app = application.id(), id = launch.engineInstanceId();
            String key = 0x4f414350 + ", " + ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(
                    (app.length() + ":" + app + id.length() + ":" + id).getBytes(StandardCharsets.UTF_8))).getInt();
            stop.execute("select pg_advisory_lock(" + key + ")");
            var start = CompletableFuture.runAsync(launch::start);
            untilOneWaits("query like '%pg_advisory_xact_lock%'");
            registry.setAutoCommit(false);
            end.executeUpdate("update task.instance set status = 'CANCELLED' where id = '" + instance + "'");
            stop.execute("select pg_advisory_unlock(" + key + ")");
            untilOneWaits("query like '%engine_start%'");
            registry.commit();
            registry.setAutoCommit(true);
            start.get(30, TimeUnit.SECONDS);
        }
        assertRefused(launch.engineInstanceId(), held);
        assertEquals("PREPARED", engineStart(instance));
    }

    private void untilOneWaits(String statement) throws InterruptedException {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (count(dataSource, "select count(*) from pg_stat_activity where wait_event_type = 'Lock' and " + statement) == 0) {
            assertTrue(System.nanoTime() < limit, "nobody waits: " + statement);
            TimeUnit.MILLISECONDS.sleep(10);
        }
    }

    private void assertRefused(String engineId, long heldBefore) throws InterruptedException {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (checkpoints.status().heldCalls() == heldBefore) {
            assertTrue(System.nanoTime() < limit, "the first record was not refused");
            TimeUnit.MILLISECONDS.sleep(20);
        }
        assertTrue(checkpoints.status().healthy(), "the other workflows go on");
        assertEquals(0L, count(dataSource, "select count(*) from public.workflowinstanceentity where instanceid = ?", engineId));
        assertEquals(List.of(), steps(engineId));
    }

    /** The mark and the engine's first record are one transaction. The registry says RUNNING earlier. */
    @Test
    void theRegistryLearnsOfTheBeginningTogetherWithTheFirstRecord() throws Exception {
        execute("create table task.test_start (engine_id text, change text, transaction bigint)",
                "create function task.test_note_start() returns trigger language plpgsql as $$ begin "
                        + "insert into task.test_start values (new.engine_instance_id, old.status || ' ' || old.engine_start "
                        + "|| ' > ' || new.engine_start, txid_current()); return null; end $$",
                "create trigger test_note_start after update on task.instance for each row "
                        + "when (old.engine_start is distinct from new.engine_start and old.engine_start is not null) "
                        + "execute function task.test_note_start()",
                "create function task.test_note_record() returns trigger language plpgsql as $$ begin "
                        + "insert into task.test_start values (new.instanceid, 'first record', txid_current()); "
                        + "return null; end $$",
                "create trigger test_note_record after insert on public.workflowinstanceentity for each row "
                        + "execute function task.test_note_record()");
        try {
            String instance = LifecycleSupport.post(tenant, LifecycleSupport.body(DEFINITION_ID, DEFINITION_VERSION, newKey(),
                    input())).statusCode(202).extract().path("id");
            until("WAITING", instance);
            assertEquals("1: RUNNING PREPARED > STARTED, first record", scalar(dataSource, "select count(distinct transaction) "
                    + "|| ': ' || string_agg(change, ', ' order by length(change) desc) from task.test_start "
                    + "where engine_id = (select engine_instance_id from task.instance where id = ?)", instance));
        } finally {
            execute("drop trigger test_note_record on public.workflowinstanceentity", "drop function task.test_note_record()",
                    "drop trigger test_note_start on task.instance", "drop function task.test_note_start()",
                    "drop table task.test_start");
        }
    }

    private void execute(String... statements) throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }
}
