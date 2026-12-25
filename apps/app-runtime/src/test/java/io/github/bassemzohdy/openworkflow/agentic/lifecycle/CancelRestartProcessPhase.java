package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.count;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.newKey;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.OperationsSupport.OPERATE;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.OperationsSupport.scalar;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DefinitionRef;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceService;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.JdbcInstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.Reconciler;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartRequest;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * The two lives of the application for {@link CancelRestartTest}, each in its own process on the same database. The first
 * one leaves workflows in every state in which a crash can interrupt their end.
 */
@QuarkusTest
@TestProfile(CancelRestartProcessPhase.Profile.class)
class CancelRestartProcessPhase {

    static final String DATABASE = "CANCEL_RESTART_DATABASE";
    static final String MANIFEST = "CANCEL_RESTART_MANIFEST";
    private static final String TENANT = "cancel-restart";

    public static class Profile extends TrustedCallerProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = new HashMap<>(super.getConfigOverrides());
            settings.put("quarkus.datasource.jdbc.url", System.getenv(DATABASE));
            settings.put("agentic.reconciler.cancel-reissue-after", "PT0.001S");
            return settings;
        }
    }

    @TestHTTPResource("/dev/lifecycle/effects")
    URL effects;

    @Inject JdbcInstanceStore store;
    @Inject Reconciler reconciler;
    @Inject DataSource dataSource;

    private void execute(String... statements) throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    private static void until(String what, BooleanSupplier reached) throws InterruptedException {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!reached.getAsBoolean()) {
            assertTrue(System.nanoTime() < limit, "timed out: " + what);
            TimeUnit.MILLISECONDS.sleep(20);
        }
    }

    private String status(String instance) {
        return OperationsSupport.status(dataSource, instance);
    }

    private String engineId(String instance) {
        return scalar(dataSource, "select engine_instance_id from task.instance where id = ?", instance);
    }

    /** What the engine has stored of this workflow. */
    private long stored(String instance) {
        return count(dataSource, "select count(*) from public.workflowinstanceentity where instanceid = ?",
                engineId(instance));
    }

    private String start(String mode) {
        return LifecycleSupport.post(TENANT, LifecycleSupport.body(LifecycleSupport.DEFINITION_ID,
                LifecycleSupport.DEFINITION_VERSION, newKey(), Map.of("effectUrl", effects.toString(), "mode", mode)))
                .statusCode(202).extract().path("id");
    }

    /** Starts a workflow and lets it do its one step before the wait. */
    private String waiting() throws Exception {
        String id = start("ok");
        until(id + " to wait", () -> "WAITING".equals(status(id)));
        return id;
    }

    /** Its time to wait is over. */
    private String overdue(int seconds) throws Exception {
        String id = waiting();
        execute("update task.instance set wait_deadline = clock_timestamp() - interval '" + seconds + " seconds' "
                + "where id = '" + id + "'");
        return id;
    }

    /** A workflow of which only the registry knows that it was handed to the engine. */
    private String neverStored(DefinitionRef definition) {
        InstanceRecord row = store.insertIfAbsent(InstanceRecord.starting(UlidGenerator.shared().next(),
                new StartRequest(TENANT, new Subject(SubjectKind.USER, "alice"), definition, Map.of(), newKey()),
                Instant.now().truncatedTo(ChronoUnit.MICROS)), "test.insert").record();
        store.replace(row.successor(Instant.now().truncatedTo(ChronoUnit.MICROS), InstanceStatus.STARTING,
                UlidGenerator.shared().next().value(), 0, null, null), row.version(), "test.move",
                InstanceService.RUNTIME_ACTOR);
        return row.id().value();
    }

    private void moveTo(String instance, InstanceStatus status) {
        OperationsSupport.moveTo(store, TENANT, instance, status);
    }

    private static void sendTheEventThatEveryoneWaitsFor() {
        given().contentType("application/json").body(Map.of("type", "org.openworkflow.agentic.lifecycle.probe"))
                .post("/dev/lifecycle/events").then().statusCode(202);
    }

    private void refuse(String instance, InstanceStatus status) throws Exception {
        execute("insert into task.test_refused values ('" + instance + "', '" + status + "')");
    }

    private static Path manifest() {
        return Path.of(System.getenv(MANIFEST));
    }

    @Test
    void leaveWorkflowsAtEveryPointAndCrash() throws Exception {
        execute("create table task.test_refused (id text, status text)",
                "create function task.test_refuse() returns trigger language plpgsql as $$ begin "
                        + "if exists (select 1 from task.test_refused r where r.id in (new.id, 'every') "
                        + "and r.status = new.status) then "
                        + "raise exception 'refused by the test'; end if; return new; end $$",
                "create trigger test_refuse before update on task.instance for each row "
                        + "execute function task.test_refuse()");
        Properties known = new Properties();

        // The engine has ended and removed these three, but the registry was not told.
        refuse("every", InstanceStatus.FAILED);
        String failed = start("fail");
        until("the engine to give up a workflow", () -> "FAULTED".equals(scalar(dataSource,
                "select engine_end from task.instance where id = ?", failed)));
        known.put("failed", failed);
        String finished = waiting();
        refuse(finished, InstanceStatus.COMPLETED);
        sendTheEventThatEveryoneWaitsFor();
        until("the engine to finish a workflow", () -> stored(finished) == 0);
        known.put("finished", finished);
        String removed = waiting();
        refuse(removed, InstanceStatus.CANCELLED);
        OperationsSupport.post(TENANT, OPERATE, newKey(), removed, "cancel").statusCode(202);
        until("the engine to remove a workflow", () -> stored(removed) == 0);
        assertEquals("CANCEL_REQUESTED", status(removed));
        known.put("removed", removed);

        // The request is recorded, but the engine was not asked. It cannot restore the second one, and it knows nothing of
        // the last two.
        String requested = waiting();
        String unreadable = waiting();
        execute("update task.step_place set around = '[42]' where workflow_id = '" + engineId(unreadable) + "'");
        String neverStored = neverStored(FakeEngine.PROBE);
        String undeployed = neverStored(new DefinitionRef("agentic/retired", "1.0.0"));
        for (String instance : List.of(requested, unreadable, neverStored, undeployed)) {
            moveTo(instance, InstanceStatus.CANCEL_REQUESTED);
        }
        known.put("requested", requested);
        known.put("unreadable", unreadable);
        known.put("neverStored", neverStored);
        known.put("undeployed", undeployed);

        // The registry was told, but the engine has not yet removed it.
        String left = waiting();
        moveTo(left, InstanceStatus.CANCEL_REQUESTED);
        moveTo(left, InstanceStatus.CANCELLED);
        known.put("left", left);

        // Nobody has asked for the end of these yet. The time of the first two is over.
        known.put("stubborn", overdue(5));
        known.put("overdue", overdue(1));
        known.put("held", waiting());
        known.put("untouched", waiting());

        try (var out = Files.newOutputStream(manifest())) {
            known.store(out, null);
        }
        Runtime.getRuntime().halt(137);
        fail("the process must have ended");
    }

    @Test
    void endThemAfterTheRestart() throws Exception {
        Properties known = new Properties();
        try (var in = Files.newInputStream(manifest())) {
            known.load(in);
        }
        execute("delete from task.test_refused");
        String stubborn = known.getProperty("stubborn");
        refuse(stubborn, InstanceStatus.CANCEL_REQUESTED);

        // A person cancels a workflow that has not gone on yet since the restart. This takes effect at once.
        String held = known.getProperty("held");
        OperationsSupport.post(TENANT, OPERATE, newKey(), held, "cancel").statusCode(202);
        String heldThen = status(held);

        // The first repair of this pass fails, and that is no reason to leave the others as they are.
        reconciler.reconcileOnce();
        assertAll(() -> assertEquals("CANCELLED", heldThen, "held, before the reconciler ran"),
                () -> assertEnds(known));
        execute("delete from task.test_refused");
        reconciler.reconcileOnce();
        assertEquals("CANCELLED", status(stubborn));

        // The only workflow that is left ends as usual, and nothing remains to be repaired.
        String untouched = known.getProperty("untouched");
        sendTheEventThatEveryoneWaitsFor();
        until("the end of the last one", () -> "COMPLETED".equals(status(untouched)) && stored(untouched) == 0);
        given().get("/dev/lifecycle/effects").then().extract().body().jsonPath().getList("$")
                .forEach(call -> fail("a step ran again: " + call));
        long repairs = count(dataSource, "select count(*) from task.repair_event");
        reconciler.reconcileOnce();
        assertEquals(repairs, count(dataSource, "select count(*) from task.repair_event"));
        for (String name : known.stringPropertyNames()) {
            given().queryParam("definition", LifecycleSupport.DEFINITION_ID)
                    .queryParam("version", LifecycleSupport.DEFINITION_VERSION)
                    .queryParam("instanceId", engineId(known.getProperty(name))).get("/dev/lifecycle/engine").then()
                    .statusCode(200).body("status", equalTo("ABSENT"));
        }
    }

    private void assertEnds(Properties known) {
        Map<String, String> others = Map.of("finished", "COMPLETED", "failed", "FAILED", "untouched", "WAITING",
                "stubborn", "WAITING");
        assertAll(known.stringPropertyNames().stream().sorted().map(name -> () -> {
            String instance = known.getProperty(name);
            String expected = others.getOrDefault(name, "CANCELLED");
            if (name.equals("untouched")) {
                until("it to wait again", () -> "WAITING".equals(status(instance)));
            }
            assertEquals(expected, status(instance), name);
            long rows = expected.equals("WAITING") ? 1 : 0;
            until("the engine's records of " + name, () -> stored(instance) == rows);
            assertEquals(name.equals("untouched") ? "1" : "0",
                    scalar(dataSource, "select resume_epoch from task.instance where id = ?", instance),
                    name + " must only go on if it was not ended");
        }));
    }
}
