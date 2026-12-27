package io.github.bassemzohdy.openworkflow.agentic.effect;

import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanWorkflowSupport.decide;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanWorkflowSupport.step;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanWorkflowSupport.task;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.bassemzohdy.openworkflow.agentic.effect.RememberingService.Behavior;
import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestrictedDatabase;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.StructuredEvent;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DatabaseRole;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.eclipse.microprofile.config.ConfigProvider;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/** The application with the database role of deploy/runtime-role.md: enough for its work, and not for changing its records. */
@QuarkusTest
@TestProfile(RestrictedRoleTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
@QuarkusTestResource(value = RestrictedRoleTest.Database.class, restrictToAnnotatedClass = true)
class RestrictedRoleTest extends EffectSupport {

    private static final String REFUSED = "42501";

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = purchaseApprovals();
            Map.of("tenant", TENANT, "kind", "USER", "subject", "shop", "source", "urn:test:shop", "types", "order.confirmed",
                    "definitions", "effect-test/purchase", "correlations", "confirmation")
                    .forEach((key, value) -> settings.put("agentic.events.producers.shop." + key, value));
            settings.putAll(step("approval", TENANT, "human-test/approval", "do/0/approval", "alice"));
            settings.putAll(Map.of("agentic.reconciler.enabled", "true", "agentic.reconciler.interval", "PT1S"));
            return settings;
        }
    }

    public static class Database implements QuarkusTestResourceLifecycleManager {
        private RestrictedDatabase database;

        @Override
        public Map<String, String> start() {
            try {
                database = new RestrictedDatabase();
                try (var c = database.owner(); var s = c.createStatement()) {
                    var owner = new PGSimpleDataSource();
                    owner.setURL(database.url);
                    owner.setUser(System.getenv().getOrDefault("DB_USER", "postgres"));
                    owner.setPassword(System.getenv().getOrDefault("DB_PASSWORD", "postgres"));
                    RememberingService.prepare(owner);
                    s.execute("grant usage on schema service_test to public; grant all on all tables in schema service_test to public");
                }
                return database.settings();
            } catch (Exception failed) {
                stop();
                throw new IllegalStateException(failed);
            }
        }

        @Override
        public void stop() {
            try {
                if (database != null) {
                    database.close();
                }
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
        }
    }

    @Inject PersistenceCommitGate checkpoints;

    @Test
    void theApplicationDoesItsWork() throws Exception {
        String order = id();
        String purchase = order("purchase", order);
        until("the wait for the shop", () -> row(TENANT, purchase).status() == InstanceStatus.WAITING);
        as("shop", TENANT, "oa.events.receive").contentType(StructuredEvent.CONTENT_TYPE)
                .body(new ObjectMapper().writeValueAsString(Map.of("specversion", "1.0", "source", "urn:test:shop", "id", id(),
                        "type", "order.confirmed", "data", Map.of("by", "shop"))))
                .post("/instances/" + purchase + "/events/confirmation").then().statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, purchase));
        assertEquals(List.of("CONFIRMED"), effectStates(purchase, "ship"));

        String approved = start(TENANT, "human-test/approval", Map.of(), grant(TENANT));
        decide("alice", TENANT, task("alice", TENANT, approved), "APPROVE").statusCode(200);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, approved));

        String cancelled = start(TENANT, "human-test/approval", Map.of());
        task("alice", TENANT, cancelled);
        cancelWorkflow(TENANT, cancelled).statusCode(202);
        assertEquals(InstanceStatus.CANCELLED, end(TENANT, cancelled));

        String lost = id();
        RememberingService.plan(lost, "charge", Behavior.LOSE_ANSWER);
        String waiting = order("purchase", lost);
        until("the unknown outcome", () -> unknownOutcomes(waiting) > 0);
        cancelWorkflow(TENANT, waiting).statusCode(202);
        assertEquals(InstanceStatus.CANCELLED, end(TENANT, waiting));
        String key = requests(lost, "charge").getFirst();
        until("the decision", () -> SettleCallsTest.settle(TENANT, "oa.recover", waiting, id(), key, "done", "looked up")
                .extract().statusCode() == 200);
        assertEquals(List.of("CONFIRMED"), effectStates(waiting, "charge"));

        as("auditor", TENANT, "oa.audit.verify").post("/audit/verify").then().statusCode(200).body("intact", equalTo(true));
        assertTrue(checkpoints.status().healthy(), checkpoints.status().toString());
    }

    @Test
    void theApplicationCannotChangeItsRecords() throws Exception {
        for (String statement : List.of(
                "update audit.event set actor_id = 'nobody'", "delete from audit.event", "truncate audit.head_log",
                "alter table audit.event disable trigger all", "drop table audit.event",
                "delete from task.instance_event", "delete from task.instance", "update task.instance set tenant = 'other'",
                "update task.outbox set payload = null", "update human.decision set outcome = 'APPROVE'",
                "update effect.ledger set idempotency_key = 'other'", "delete from effect.ledger",
                "update effect.manual_decision set actor_id = 'nobody'", "delete from effect.manual_decision_applied",
                "update identity.delegation_grant set scopes = null", "delete from inbox.checkpoint_receipt",
                "insert into task.restore_point (lost_from, lost_until, note) values (now(), now(), 'nothing is lost')",
                "update public.flyway_schema_history set success = false",
                "create table public.other (id int)", "create table task.other (id int)")) {
            try (var c = dataSource.getConnection(); var s = c.createStatement()) {
                assertEquals(REFUSED, assertThrows(SQLException.class, () -> s.execute(statement), statement).getSQLState(), statement);
            }
        }
    }

    @Test
    void anApplicationWithMoreRightsIsNoticed() throws Exception {
        new DatabaseRole(dataSource, true).check();
        var owner = new PGSimpleDataSource();
        owner.setURL(ConfigProvider.getConfig().getValue("quarkus.datasource.jdbc.url", String.class));
        owner.setUser(System.getenv().getOrDefault("DB_USER", "postgres"));
        owner.setPassword(System.getenv().getOrDefault("DB_PASSWORD", "postgres"));
        assertTrue(assertThrows(IllegalStateException.class, () -> new DatabaseRole(owner, true).check()).getMessage()
                .contains("is a superuser"));
        new DatabaseRole(owner, false).check(); // Only a warning.

        String role = ConfigProvider.getConfig().getValue("quarkus.datasource.username", String.class);
        for (var right : Map.of("update (actor_id) on audit.event", "can change audit events",
                "trigger on audit.head_log", "can change audit events", "create on schema task", "can create tables").entrySet()) {
            try (var c = owner.getConnection(); var s = c.createStatement()) {
                s.execute("grant " + right.getKey() + " to " + role);
                try {
                    assertTrue(assertThrows(IllegalStateException.class, () -> new DatabaseRole(dataSource, true).check())
                            .getMessage().contains(right.getValue()), right.getKey());
                } finally {
                    s.execute("revoke " + right.getKey() + " from " + role);
                }
            }
        }
    }

    /** Whoever adds a table has to decide what the application may do with it. */
    @Test
    void theScriptKnowsEachTable() throws Exception {
        assertEquals(List.of("public.flyway_schema_history", "task.restore_point"), list("""
                select t from (select schemaname || '.' || tablename t from pg_tables
                                where schemaname in ('task', 'audit', 'human', 'inbox', 'identity', 'effect', 'public')) tables
                 where not has_table_privilege(t, 'insert') order by t"""), "what the application can only read");
        assertEquals(List.of("audit.payload_blob", "effect.reply", "identity.token_use", "inbox.message", "inbox.signal",
                "task.handled_failure", "task.operation_request", "task.pause", "task.running_definition", "task.runtime_process", "task.schedule",
                "task.step_place", "task.task_view", "task.time_limit"), list("""
                select t from (select schemaname || '.' || tablename t from pg_tables
                                where schemaname in ('task', 'audit', 'human', 'inbox', 'identity', 'effect')) tables
                 where has_table_privilege(t, 'delete') order by t"""), "from what it can delete");
    }
}
