package io.github.bassemzohdy.openworkflow.agentic.effect;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectKey;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectScope;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.effect.RememberingService.Behavior;
import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.EffectAuditProducer;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.JdbcEffectLedger;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import jakarta.transaction.TransactionManager;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Operators record what became of calls whose outcome nobody knows, while the workflow waits for that and after its end. */
@QuarkusTest
@TestProfile(EffectCallsTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class SettleCallsTest extends EffectSupport {
    private static final String WHY = "The support of the service has looked it up";

    @Inject TransactionManager transactions;
    @Inject PersistenceCommitGate checkpoints;
    @Inject MeterRegistry metrics;

    private final String order = id();

    @AfterEach
    void noThreadWaits() {
        RememberingService.answerNow(order);
        assertTrue(checkpoints.status().healthy(), checkpoints.status().toString());
    }

    static ValidatableResponse settle(String tenant, String scope, String instance, String request, String key, String outcome,
                                      String reason) throws Exception {
        return as("operator", tenant, scope).header("Idempotency-Key", request)
                .body(Map.of("key", key, "outcome", outcome, "reason", reason))
                .post("/operations/instances/" + instance + "/calls/settle").then();
    }

    private static ValidatableResponse settle(String instance, String key, String outcome) throws Exception {
        return settle(TENANT, "oa.recover", instance, id(), key, outcome, WHY);
    }

    /** The calls that wait for somebody, by step, as the operator sees them. */
    private static List<String> unresolved(String instance) throws Exception {
        List<Map<String, String>> calls = as("operator", TENANT, "oa.inspect").get("/operations/instances/" + instance).then()
                .statusCode(200).extract().path("unresolvedCalls");
        return calls.stream().map(call -> call.get("step").replaceAll(".*/", "") + " " + call.get("problem")).sorted().toList();
    }

    private static String key(String instance, String step) throws Exception {
        List<Map<String, String>> calls = as("operator", TENANT, "oa.inspect").get("/operations/instances/" + instance).then()
                .statusCode(200).extract().path("unresolvedCalls");
        return calls.stream().filter(call -> call.get("step").endsWith("/" + step)).findAny().orElseThrow().get("key");
    }

    private void everythingIsAudited(String instance) throws Exception {
        assertEquals(List.of(), list("""
                select e.reason || ' ' || e.to_state from effect.event e
                  join effect.audit_scope a using (thread_name, node_id, idempotency_key)
                  left join effect.audit_delivery d on d.source_event_id = e.id
                 where a.registry_instance_id = ? and d.acked_at is null""", instance));
    }

    private double counted(String outcome) {
        return metrics.get("agentic.effects.outcomes").tag("outcome", outcome).counter().count();
    }

    @ParameterizedTest
    @CsvSource({"done, CONFIRMED, effect-without-answer, FAILED", "not-done, FAILED, effect-not-done, CONFIRMED"})
    void aWorkflowGoesOnWhenSomebodyHasLookedItUp(String outcome, String state, String error, String other) throws Exception {
        RememberingService.plan(order, "charge", Behavior.LOSE_ANSWER);
        String instance = order("pay", order);
        until("the unknown outcome", () -> unresolved(instance).equals(List.of("charge outcome unknown")));
        String key = key(instance, "charge");
        assertEquals(requests(order, "charge").getFirst(), key, "the service can be asked about it");

        String request = id();
        settle(TENANT, "oa.operate oa.inspect", instance, request, key, outcome, WHY).statusCode(403);
        settle("another-tenant", "oa.recover", instance, request, key, outcome, WHY).statusCode(404);
        settle(TENANT, "oa.recover", instance, request, id(), outcome, WHY).statusCode(404);
        settle(TENANT, "oa.recover", instance, request, key, "perhaps", WHY).statusCode(400);
        settle(TENANT, "oa.recover", instance, request, key, outcome, " ").statusCode(400);
        settle(TENANT, "oa.recover", instance, "not a key", key, outcome, WHY).statusCode(400);
        settle(TENANT, "oa.recover", instance, request, key, "undone", WHY).statusCode(409);
        as("operator", TENANT, "oa.recover").header("Idempotency-Key", request)
                .post("/operations/instances/" + instance + "/calls/settle").then().statusCode(400);
        given().contentType(ContentType.JSON).body(Map.of("key", key, "outcome", outcome, "reason", WHY))
                .post("/operations/instances/" + instance + "/calls/settle").then().statusCode(401);
        assertEquals(List.of("INTENDED"), effectStates(instance, "charge"));
        assertEquals(List.of(), list("select desired_state from effect.manual_decision where registry_instance_id = ?", instance));

        settle(TENANT, "oa.recover", instance, request, key, outcome, WHY).statusCode(200)
                .body("operation", equalTo("resolve-effect")).body("outcome", equalTo("call-settled"));
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        assertEquals(List.of(error), caught(order).stream().map(type -> type.replaceAll(".*:", "")).toList());
        assertEquals(1, requests(order, "charge").size());
        assertEquals(List.of(state), effectStates(instance, "charge"));
        assertEquals(List.of(), unresolved(instance));

        settle(TENANT, "oa.recover", instance, request, key, outcome, WHY).statusCode(200).body("outcome", equalTo("call-settled"));
        settle(TENANT, "oa.recover", instance, request, key, outcome, "Another reason").statusCode(409);
        settle(instance, key, outcome).statusCode(200).body("outcome", equalTo("already-settled"));
        settle(instance, key, outcome.equals("done") ? "not-done" : "done").statusCode(409)
                .body("detail", containsString("the outcome is known already: the call was " + outcome.replace('-', ' ')));
        everythingIsAudited(instance);
        assertEquals(List.of("operator " + state + " " + WHY), list("""
                select d.actor_id || ' ' || a.resulting_state || ' ' || d.note from effect.manual_decision d
                  join effect.manual_decision_applied a using (decision_id) where d.registry_instance_id = ?""", instance));
        assertEquals(List.of("operator " + state), list("""
                select actor_id || ' ' || (attributes ->> 'effect.to') from audit.event
                 where event_type = 'effect.manual-resolution-requested' and attributes ->> 'oa.instance' = ?""", instance));
        assertEquals(List.of("call-settled"), list("""
                select attributes ->> 'oa.outcome' from audit.event where event_type = 'operation.result' and instance_id = ?
                   and attributes ->> 'call.key' = ? and attributes ->> 'call.outcome' = ?
                   and attributes ->> 'oa.outcome' = 'call-settled'""", instance, key, outcome));
        assertEquals(List.of(), list("select event_type from audit.event where attributes::text like ?", "%" + WHY + "%"));
    }

    /** The service recognizes the key for an hour, so the step asks again after 1, 2, 4, 8 and 16 seconds. */
    @Test
    void theStepDoesNotSleepThroughTheDecision() throws Exception {
        RememberingService.plan(order, "charge", Behavior.LOSE_ANSWER);
        String instance = order("order", order);
        until("the fifth request", () -> requests(order, "charge").size() == 5);
        String key = key(instance, "charge");
        until("the end of the fifth request", () -> settle(instance, key, "done").extract().statusCode() == 200);
        long settled = System.nanoTime();
        end(TENANT, instance);
        long seconds = Duration.ofNanos(System.nanoTime() - settled).toSeconds();
        assertTrue(seconds < 12, "the workflow has waited " + seconds + " s");
        assertEquals(5, requests(order, "charge").size());
    }

    @Test
    void aCallOfACancelledWorkflowIsSettled() throws Exception {
        RememberingService.plan(order, "charge", Behavior.LOSE_ANSWER);
        String instance = order("pay", order);
        until("the unknown outcome", () -> !unresolved(instance).isEmpty());
        cancelWorkflow(TENANT, instance).statusCode(202);
        assertEquals(InstanceStatus.CANCELLED, end(TENANT, instance));
        assertEquals(List.of("charge outcome unknown"), unresolved(instance));
        settle(instance, key(instance, "charge"), "done").statusCode(200).body("outcome", equalTo("call-settled"));
        assertEquals(List.of("CONFIRMED"), effectStates(instance, "charge"));
        assertEquals(List.of(), unresolved(instance));
        assertEquals(InstanceStatus.CANCELLED, row(TENANT, instance).status());
        everythingIsAudited(instance);
    }

    private String cancelledDuringTheUndo() throws Exception {
        RememberingService.plan(order, "ship", Behavior.REJECT);
        RememberingService.plan(order, "refund", Behavior.LOSE_ANSWER);
        String instance = order("refund", order);
        until("the second request", () -> requests(order, "refund").size() == 2);
        cancelWorkflow(TENANT, instance).statusCode(202);
        assertEquals(InstanceStatus.CANCELLED, end(TENANT, instance));
        assertEquals(List.of("refund outcome unknown"), unresolved(instance));
        return instance;
    }

    @Test
    void anUndoThatWasDoneAfterAllUndoesTheCall() throws Exception {
        double before = counted("compensated");
        String instance = cancelledDuringTheUndo();
        until("no request is under way", () -> settle(instance, key(instance, "refund"), "done").extract().statusCode() == 200);
        assertEquals(List.of("COMPENSATED"), effectStates(instance, "charge"));
        assertEquals(List.of("CONFIRMED"), effectStates(instance, "refund"));
        assertEquals(List.of(), unresolved(instance));
        assertEquals(1, counted("compensated") - before);
        everythingIsAudited(instance);
    }

    @Test
    void whatWasNotUndoneIsUndoneByHand() throws Exception {
        double before = counted("not_undone");
        String instance = cancelledDuringTheUndo();
        until("no request is under way", () -> settle(instance, key(instance, "refund"), "not-done").extract().statusCode() == 200);
        assertEquals(List.of("CONFIRMED"), effectStates(instance, "charge"));
        assertEquals(List.of("charge not undone"), unresolved(instance), "somebody still has to pay the money back");
        assertEquals(1, counted("not_undone") - before);

        String key = key(instance, "charge");
        settle(instance, key, "not-done").statusCode(409);
        settle(instance, key, "undone").statusCode(200).body("outcome", equalTo("call-settled"));
        settle(instance, key, "undone").statusCode(200).body("outcome", equalTo("already-settled"));
        settle(instance, key, "done").statusCode(409).body("detail", containsString("undone later"));
        assertEquals(List.of("COMPENSATED"), effectStates(instance, "charge"));
        assertEquals(List.of(), unresolved(instance));
        everythingIsAudited(instance);
    }

    /** The undo waits until somebody has found out whether the call was done. Then the service refuses it. */
    @Test
    void theSameCallCanNeedTwoDecisions() throws Exception {
        RememberingService.plan(order, "charge", Behavior.LOSE_ANSWER);
        RememberingService.plan(order, "refund", Behavior.REJECT);
        String instance = order("refund", order);
        TimeUnit.SECONDS.sleep(4); // The step has 2.5 seconds.
        assertEquals(List.of("charge outcome unknown"), unresolved(instance));
        assertEquals(List.of(), requests(order, "refund"));
        String key = key(instance, "charge");
        settle(instance, key, "done").statusCode(200);
        end(TENANT, instance);
        assertEquals(1, requests(order, "refund").size());
        assertEquals(List.of("charge not undone"), unresolved(instance));
        settle(instance, key, "undone").statusCode(200).body("outcome", equalTo("call-settled"));
        assertEquals(List.of("COMPENSATED"), effectStates(instance, "charge"));
        assertEquals(List.of("CONFIRMED", "COMPENSATED"), list("""
                select a.resulting_state from effect.manual_decision_applied a join effect.manual_decision d using (decision_id)
                 where d.registry_instance_id = ? order by decision_id""", instance));
        everythingIsAudited(instance);
    }

    @ParameterizedTest
    @CsvSource({"done, COMPENSATED, ''", "not-done, CONFIRMED, book not undone"})
    void aWaitingUndoGoesOn(String outcome, String booking, String left) throws Exception {
        RememberingService.plan(order, "fly", Behavior.REJECT);
        RememberingService.plan(order, "unbook", Behavior.LOSE_ANSWER);
        String instance = order("trip", order);
        until("the unknown outcome", () -> unresolved(instance).equals(List.of("unbook outcome unknown")));
        settle(instance, key(instance, "unbook"), outcome).statusCode(200);
        end(TENANT, instance);
        assertEquals(1, requests(order, "unbook").size());
        assertEquals(List.of(booking), effectStates(instance, "book"));
        assertEquals(left.isEmpty() ? List.of() : List.of(left), unresolved(instance));
        everythingIsAudited(instance);
    }

    @Test
    void whatIsBeingCalledNowIsNotSettled() throws Exception {
        RememberingService.plan(order, "charge", Behavior.ANSWER_LATER);
        String instance = order("order", order);
        until("the request", () -> requests(order, "charge").size() == 1);
        // A process stopped during a call of another branch. Nobody has noted that its outcome is not known.
        var scope = new EffectScope(TENANT, Ulid.parse(instance), row(TENANT, instance).owner());
        var command = scope.command("do/1/lost", "1", "service", "{}");
        var ledger = new JdbcEffectLedger(dataSource, transactions, new EffectAuditProducer());
        ledger.prepareScoped(scope, command, Duration.ZERO, Instant.now());
        EffectKey lost = command.key();
        settle(instance, lost.idempotencyKey(), "done").statusCode(409).body("detail", equalTo("the call was not made"));
        ledger.markAttempted(lost);
        assertEquals(List.of(), unresolved(instance), "the workflow may come back to it");
        cancelWorkflow(TENANT, instance).statusCode(202);
        assertEquals(InstanceStatus.CANCELLED, end(TENANT, instance));
        assertEquals(List.of("charge outcome unknown", "lost outcome unknown"), unresolved(instance));

        settle(instance, key(instance, "charge"), "not-done").statusCode(409)
                .body("detail", containsString("is being made at the moment"));
        settle(instance, lost.idempotencyKey(), "not-done").statusCode(200).body("outcome", equalTo("call-settled"));
        assertEquals(List.of("FAILED"), effectStates(instance, "lost"));
        RememberingService.answerNow(order);
        until("the answer", () -> unresolved(instance).isEmpty());
        assertEquals(List.of("CONFIRMED"), effectStates(instance, "charge"));
    }

    @Test
    void ofTwoOperatorsOneDecides() throws Exception {
        RememberingService.plan(order, "charge", Behavior.LOSE_ANSWER);
        String instance = order("pay", order);
        until("the unknown outcome", () -> !unresolved(instance).isEmpty());
        String key = key(instance, "charge");
        var together = new CyclicBarrier(4);
        List<Callable<Integer>> requests = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String outcome = i % 2 == 0 ? "done" : "not-done";
            requests.add(() -> {
                together.await();
                return settle(instance, key, outcome).extract().statusCode();
            });
        }
        List<Integer> answers = new ArrayList<>();
        try (var operators = Executors.newFixedThreadPool(4)) {
            for (var answer : operators.invokeAll(requests)) {
                answers.add(answer.get());
            }
        }
        assertTrue(answers.contains(200) && answers.contains(409) && answers.stream().allMatch(answer -> answer == 200
                || answer == 409), answers.toString());
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        assertEquals(1, list("select a.resulting_state from effect.manual_decision_applied a "
                + "join effect.manual_decision d using (decision_id) where d.registry_instance_id = ?", instance).size());
        assertEquals(1, requests(order, "charge").size());
        everythingIsAudited(instance);
    }
}
