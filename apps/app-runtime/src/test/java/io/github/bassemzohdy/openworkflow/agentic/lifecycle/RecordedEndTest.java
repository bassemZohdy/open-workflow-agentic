package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.count;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.newKey;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.newTenant;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.OperationsSupport.OPERATE;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.OperationsSupport.scalar;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.Reconciler;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.net.URL;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * The registry cannot be written at the moment at which the engine reports the end of a workflow (WP-109). The engine has
 * then deleted its own records, so only the end that it recorded with this deletion can complete the registry row.
 */
@QuarkusTest
@TestProfile(TrustedCallerProfile.class)
class RecordedEndTest {

    @TestHTTPResource("/dev/lifecycle/effects")
    URL effects;

    @Inject Reconciler reconciler;
    @Inject DataSource dataSource;

    private final String tenant = newTenant();

    private void execute(String... statements) throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    /** From now on the registry refuses this status for the workflows of this test, and every recorded end is noted. */
    private void refuse(String status) throws Exception {
        execute("create function task.test_refuse_end() returns trigger language plpgsql as $$ begin "
                        + "raise exception 'refused by the test'; end $$",
                "create trigger test_refuse_end before update on task.instance for each row when (new.tenant = '" + tenant
                        + "' and new.status = '" + status + "') execute function task.test_refuse_end()",
                "create table task.test_end (instance_id text, engine_end text)",
                "create function task.test_note_end() returns trigger language plpgsql as $$ begin "
                        + "insert into task.test_end values (new.id, new.engine_end); return null; end $$",
                "create trigger test_note_end after update on task.instance for each row "
                        + "when (new.engine_end is distinct from old.engine_end) execute function task.test_note_end()");
    }

    @AfterEach
    void acceptAgain() throws Exception {
        execute("drop trigger if exists test_refuse_end on task.instance",
                "drop function if exists task.test_refuse_end()",
                "drop trigger if exists test_note_end on task.instance",
                "drop function if exists task.test_note_end()",
                "drop table if exists task.test_end");
    }

    private static void until(String what, BooleanSupplier reached) throws InterruptedException {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!reached.getAsBoolean()) {
            Assertions.assertTrue(System.nanoTime() < limit, "timed out: " + what);
            TimeUnit.MILLISECONDS.sleep(20);
        }
    }

    private String start(String mode) {
        return LifecycleSupport.post(tenant, LifecycleSupport.body(LifecycleSupport.DEFINITION_ID,
                LifecycleSupport.DEFINITION_VERSION, newKey(), Map.of("effectUrl", effects.toString(), "mode", mode)))
                .statusCode(202).extract().path("id");
    }

    private String waiting() throws Exception {
        String id = start("ok");
        until(id + " to wait", () -> "WAITING".equals(status(id)));
        return id;
    }

    private String status(String instance) {
        return OperationsSupport.status(dataSource, instance);
    }

    private String recorded(String instance) {
        return scalar(dataSource, "select engine_end from task.instance where id = ?", instance);
    }

    private String engineView(String instance) {
        return given().queryParam("definition", LifecycleSupport.DEFINITION_ID)
                .queryParam("version", LifecycleSupport.DEFINITION_VERSION)
                .queryParam("instanceId", scalar(dataSource, "select engine_instance_id from task.instance where id = ?",
                        instance)).get("/dev/lifecycle/engine").then().statusCode(200).extract().path("status");
    }

    private void assertCompletedFromTheRecordedEnd(String instance, String before, String end, String after)
            throws Exception {
        until("the engine to forget it", () -> "ABSENT".equals(engineView(instance)));
        assertEquals(end, recorded(instance));
        assertEquals(end, scalar(dataSource, "select string_agg(engine_end, ',') from task.test_end where instance_id = ?",
                instance), "a crash can come after each of these");
        assertEquals(before, status(instance));
        assertEquals(0L, count(dataSource, "select count(*) from public.workflowinstanceentity w join task.instance i "
                + "on w.instanceid = i.engine_instance_id where i.id = ?", instance));
        acceptAgain();

        reconciler.recover(tenant, instance);
        reconciler.recover(tenant, instance);

        assertEquals(after, status(instance));
        assertEquals(1L, count(dataSource, "select count(*) from task.instance_event where instance_id = ? and reason = "
                + "'engine.recorded." + end + "'", instance));
        assertEquals(1L, count(dataSource, "select count(*) from task.repair_event where subject = ? and kind = 'end'",
                instance));
    }

    @Test
    void aWorkflowThatCompleted() throws Exception {
        String instance = waiting();
        refuse("COMPLETED");

        given().contentType("application/json").body(Map.of("type", "org.openworkflow.agentic.lifecycle.probe"))
                .post("/dev/lifecycle/events").then().statusCode(202);

        assertCompletedFromTheRecordedEnd(instance, "RUNNING", "COMPLETED", "COMPLETED");
    }

    @Test
    void aWorkflowThatFailed() throws Exception {
        refuse("FAILED");

        assertCompletedFromTheRecordedEnd(start("fail"), "RUNNING", "FAULTED", "FAILED");
    }

    /** The listen step of this workflow has a time limit. Its cancellation looks like a failure to the engine's store first. */
    @Test
    void aWorkflowThatWasCancelled() throws Exception {
        String instance = waiting();
        refuse("CANCELLED");

        OperationsSupport.post(tenant, OPERATE, newKey(), instance, "cancel").statusCode(202);

        assertCompletedFromTheRecordedEnd(instance, "CANCEL_REQUESTED", "CANCELLED", "CANCELLED");
    }

    @Test
    void nothingIsRecordedIfTheRegistryWasTold() throws Exception {
        String completed = waiting();
        given().contentType("application/json").body(Map.of("type", "org.openworkflow.agentic.lifecycle.probe"))
                .post("/dev/lifecycle/events").then().statusCode(202);
        String failed = start("fail");
        for (String instance : new String[] {completed, failed}) {
            until("the engine to forget it", () -> "ABSENT".equals(engineView(instance)));
            assertNull(recorded(instance));
        }
        assertEquals("COMPLETED", status(completed));
        assertEquals("FAILED", status(failed));
    }
}
