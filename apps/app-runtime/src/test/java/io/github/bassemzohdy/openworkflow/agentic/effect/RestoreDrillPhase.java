package io.github.bassemzohdy.openworkflow.agentic.effect;

import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanWorkflowSupport.decide;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanWorkflowSupport.step;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanWorkflowSupport.task;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.bassemzohdy.openworkflow.agentic.contracts.common.ThreadId;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectKey;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectState;
import io.github.bassemzohdy.openworkflow.agentic.effect.RememberingService.Behavior;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.ChainReport;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.ChainVerifier;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.EffectAuditProducer;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.JdbcEffectLedger;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.StructuredEvent;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import jakarta.transaction.TransactionManager;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** The application before the loss of its database, and after the restore, for {@link RestoreDrillTest}. */
@QuarkusTest
@TestProfile(RestoreDrillPhase.Profile.class)
@QuarkusTestResource(value = RestartRun.Idp.class, restrictToAnnotatedClass = true)
class RestoreDrillPhase extends EffectSupport {

    private static final ObjectMapper JSON = new ObjectMapper();

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = RestartRun.settings();
            settings.putAll(orderApprovals());
            settings.putAll(purchaseApprovals());
            settings.putAll(payoutApprovals());
            settings.putAll(step("drill", TENANT, "human-test/approval", "do/0/approval", "alice"));
            Map.of("tenant", TENANT, "kind", "USER", "subject", "shop", "source", "urn:test:shop", "types", "order.confirmed",
                    "definitions", "effect-test/purchase,effect-test/payout", "correlations", "confirmation")
                    .forEach((key, value) -> settings.put("agentic.events.producers.shop." + key, value));
            settings.putAll(Map.of("agentic.reconciler.enabled", "true", "agentic.reconciler.interval", "PT1S"));
            return settings;
        }
    }

    @Inject TransactionManager transactions;

    private static ValidatableResponse confirm(String instance, String event) throws Exception {
        return as("shop", TENANT, "oa.events.receive").contentType(StructuredEvent.CONTENT_TYPE)
                .body(JSON.writeValueAsString(Map.of("specversion", "1.0", "source", "urn:test:shop", "id", event,
                        "type", "order.confirmed", "data", Map.of("by", "shop"))))
                .post("/instances/" + instance + "/events/confirmation").then();
    }

    private String history(String instance) {
        return instances.history(row(TENANT, instance).id()).toString();
    }

    private void waiting(String instance) throws Exception {
        until("the wait of " + instance, () -> row(TENANT, instance).status() == InstanceStatus.WAITING);
    }

    /** Works, is backed up while it works, goes on, and is lost. */
    @Test
    void workAndLoseTheDatabase() throws Exception {
        RememberingService.prepare(dataSource);
        Properties known = new Properties();
        known.setProperty("finished", order("order", "finished"));
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, known.getProperty("finished")));
        known.setProperty("history", history(known.getProperty("finished")));
        for (String kind : List.of("purchase", "payout")) {
            for (String order : List.of(kind, kind + "-idle")) {
                known.setProperty(order, order(kind, order));
                waiting(known.getProperty(order));
            }
        }
        known.setProperty("approval", start(TENANT, "human-test/approval", Map.of()));
        String task = task("alice", TENANT, known.getProperty("approval"));
        RememberingService.plan("asked", "charge", Behavior.ANSWER_LATER);
        known.setProperty("asked", order("order", "asked"));
        until("the request during the backup", () -> done("asked", "charge") == 1);

        known.setProperty("lost-from", Instant.now().toString());
        known.setProperty("backup", RestoreDrillTest.backUp(RestartRun.settings().get("quarkus.datasource.jdbc.url")).toString());

        // Everything from here on is lost.
        RememberingService.answerNow("asked");
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, known.getProperty("asked")));
        for (String kind : List.of("purchase", "payout")) {
            confirm(known.getProperty(kind), "confirmation-" + kind).statusCode(202);
            assertEquals(InstanceStatus.COMPLETED, end(TENANT, known.getProperty(kind)));
        }
        decide("alice", TENANT, task, "APPROVE").statusCode(200);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, known.getProperty("approval")));
        known.setProperty("late", order("order", "late"));
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, known.getProperty("late")));
        known.setProperty("lost-until", Instant.now().toString());
        RestartRun.crash(known);
    }

    @Test
    void goOnAfterTheRestore() throws Exception {
        Properties known = RestartRun.known();
        assertTrue(new ChainVerifier(dataSource).verifyAll().stream().allMatch(chain -> chain.intact() && chain.eventCount() > 0));
        assertEquals(InstanceStatus.COMPLETED, row(TENANT, known.getProperty("finished")).status());
        assertEquals(known.getProperty("history"), history(known.getProperty("finished")));
        as("operator", TENANT, "oa.inspect").get("/operations/instances/" + known.getProperty("late")).then().statusCode(404);

        // It repeats the call of that moment, and those after it, and the service recognizes them.
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, known.getProperty("asked")));

        // The shop has to send its lost event again, and the person has to decide again.
        for (String order : List.of("purchase", "purchase-idle")) {
            String instance = known.getProperty(order);
            assertEquals(InstanceStatus.WAITING, row(TENANT, instance).status());
            confirm(instance, "confirmation-" + order).statusCode(202);
            assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        }
        String approval = known.getProperty("approval");
        decide("alice", TENANT, task("alice", TENANT, approval), "APPROVE").statusCode(200);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, approval));

        // This service does not recognize a repeated call, so nobody makes it, whether it was made before or not.
        for (String order : List.of("payout", "payout-idle")) {
            String instance = known.getProperty(order);
            confirm(instance, "confirmation-" + order).statusCode(202);
            until("the unknown outcome", () -> open(instance).equals(List.of("effect.outcome.unknown")));
            assertEquals(InstanceStatus.RUNNING, row(TENANT, instance).status());
        }
        new JdbcEffectLedger(dataSource, transactions, new EffectAuditProducer()).recordOutcome(
                call(known.getProperty("payout")), EffectState.CONFIRMED, "it was paid");
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, known.getProperty("payout")));
        assertEquals(List.of("effect-without-answer"), caught("payout"));

        // A workflow that began after the restore has lost nothing.
        String fresh = order("payout", "fresh");
        waiting(fresh);
        confirm(fresh, id()).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, fresh));
        assertEquals(1, done("fresh", "pay"));
        assertTrue(new ChainVerifier(dataSource).verifyAll().stream().allMatch(ChainReport::intact));
    }

    /** The call of {@code flow/effect-payout.yaml}. */
    private EffectKey call(String instance) throws Exception {
        List<String> key = list("""
                select unnest(array[l.thread_name, l.node_id, l.idempotency_key]) from effect.ledger l
                  join effect.audit_scope using (thread_name, node_id, idempotency_key) where registry_instance_id = ?""", instance);
        assertEquals(3, key.size());
        return new EffectKey(ThreadId.parse(key.get(0)), key.get(1), key.get(2));
    }

    /** Why the workflow waits for somebody. */
    private List<String> open(String instance) throws Exception {
        return list("select reason from effect.manual_resolution join effect.audit_scope using (thread_name, node_id, idempotency_key) "
                + "where registry_instance_id = ? and closed_at is null", instance);
    }
}
