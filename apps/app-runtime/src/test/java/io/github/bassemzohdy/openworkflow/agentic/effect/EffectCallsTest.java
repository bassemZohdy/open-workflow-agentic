package io.github.bassemzohdy.openworkflow.agentic.effect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectKey;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectState;
import io.github.bassemzohdy.openworkflow.agentic.effect.RememberingService.Behavior;
import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.EffectAuditProducer;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.JdbcEffectLedger;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import jakarta.transaction.TransactionManager;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Workflows whose services lose answers, reject calls, are slow or do not run at all. */
@QuarkusTest
@TestProfile(EffectCallsTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class EffectCallsTest extends EffectSupport {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return approvals();
        }
    }

    @Inject TransactionManager transactions;
    @Inject PersistenceCommitGate checkpoints;
    @Inject MeterRegistry metrics;

    private final String order = id();

    @AfterEach
    void noThreadWaits() {
        RememberingService.answerNow(order);
        assertTrue(checkpoints.status().healthy(), checkpoints.status().toString());
    }

    @Test
    void aLostAnswerRepeatsTheCallWithTheSameKey() throws Exception {
        RememberingService.plan(order, "charge", Behavior.LOSE_ANSWER, Behavior.LOSE_ANSWER, Behavior.ANSWER);
        String instance = order("order", order);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        List<String> requests = requests(order, "charge");
        assertEquals(3, requests.size());
        assertEquals(1, new HashSet<>(requests).size(), "always the same key: " + requests);
        assertEquals(1, done(order, "charge"));
        assertEquals(List.of("CONFIRMED"), effectStates(instance, "charge"));
        // The answers are deleted with the workflow's records.
        until("no answer is left", () -> list("select r.node_id from effect.reply r join effect.audit_scope a "
                + "using (thread_name, node_id, idempotency_key) where a.registry_instance_id = ?", instance).isEmpty());
        // The service was never called before the audit trail knew of it.
        assertEquals(List.of(), list("""
                select what from service_test.request where order_id = ? and key is not null and facts <> 1""", order));
        assertEquals(List.of("effect.intent", "effect.dispatch", "effect.unknown", "effect.unknown", "effect.outcome"), list("""
                select e.event_type from audit.event e join effect.ledger l on e.attributes ->> 'effect.key' =
                    effect.audit_fingerprint('oa.effect.audit-key.v1', l.thread_name, l.node_id, l.idempotency_key)
                where l.idempotency_key = ? order by e.seq""", requests.getFirst()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void anOperatorSeesWhereTheWorkflowIs() throws Exception {
        RememberingService.plan(order, "ship", Behavior.ANSWER_LATER);
        String instance = order("order", order);
        until("the second step", () -> requests(order, "ship").size() == 1);
        Map<String, Object> progress = progress(TENANT, instance);
        assertEquals(1, progress.get("finished"), progress.toString());
        Map<String, Object> charge = ((List<Map<String, Object>>) progress.get("latestSteps")).getFirst();
        assertEquals(List.of("do/0/order/try/0/charge", 1, "do/0/order/try/1/ship"),
                List.of(charge.get("step"), charge.get("run"), charge.get("next")));
        Map<String, Object> ship = ((List<Map<String, Object>>) progress.get("open")).getFirst();
        assertEquals(List.of("service call", "do/0/order/try/1/ship"), List.of(ship.get("kind"), ship.get("step")));
        assertNull(ship.get("unknownSince"), "nobody has to look for the outcome yet");
        assertTrue(!progress.toString().contains("receipt") && !progress.toString().contains(order), progress.toString());
        RememberingService.answerNow(order);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        until("no progress after the end", () -> progress(TENANT, instance) == null);
    }

    @Test
    void theNextAttemptDoesNotRepeatWhatTheLastOneDid() throws Exception {
        RememberingService.plan(order, "ship", Behavior.REJECT, Behavior.REJECT, Behavior.ANSWER);
        String instance = order("order", order);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        assertEquals(1, requests(order, "charge").size(), "the second attempt has the answer of the first one");
        // A rejected call was not made, so the next one is another call.
        assertEquals(3, new HashSet<>(requests(order, "ship")).size());
        assertEquals(List.of("FAILED", "FAILED", "CONFIRMED"), effectStates(instance, "ship"));
        // Each pass of a loop makes its own call.
        assertEquals(2, new HashSet<>(requests(order, "gift")).size());
        assertEquals(2, done(order, "gift"));
    }

    @Test
    void anAnswerWithoutContentIsAnAnswer() throws Exception {
        RememberingService.plan(order, "charge", Behavior.ANSWER_NOTHING);
        RememberingService.plan(order, "ship", Behavior.REJECT, Behavior.ANSWER);
        String instance = order("order", order);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        assertEquals(1, requests(order, "charge").size(), "the second attempt knows that there was an answer");
        assertEquals(List.of("CONFIRMED"), effectStates(instance, "charge"));
    }

    @Test
    void theNextAttemptFindsTheCallsInsideAGroupAndALoop() throws Exception {
        RememberingService.plan(order, "ship", Behavior.REJECT, Behavior.REJECT, Behavior.ANSWER);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, order("bundle", order)));
        assertEquals(2, requests(order, "gift").size());
        assertEquals(2, done(order, "gift"));
        assertEquals(3, requests(order, "ship").size());
    }

    @Test
    void anAttemptOfTheOuterRetryDoesNotRepeatWhatTheInnerOneDid() throws Exception {
        RememberingService.plan(order, "ship", Behavior.REJECT, Behavior.REJECT, Behavior.REJECT, Behavior.REJECT, Behavior.ANSWER);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, order("nested", order)));
        assertEquals(1, requests(order, "charge").size());
        assertEquals(5, new HashSet<>(requests(order, "ship")).size());
    }

    @Test
    void anotherRequestDoesNotGetTheAnswerOfTheFirstOne() throws Exception {
        RememberingService.plan(order, "ship", Behavior.REJECT, Behavior.ANSWER);
        String instance = start(TENANT, "effect-test/order", Map.of("service", service(order), "changing", true));
        assertEquals(InstanceStatus.FAILED, end(TENANT, instance));
        assertEquals(1, requests(order, "charge").size());
        assertEquals(1, requests(order, "ship").size(), "no attempt came that far again");
    }

    @Test
    void aServiceThatDoesNotRunWasNotCalled() throws Exception {
        int port = freePort();
        String instance = start(TENANT, "effect-test/patient", Map.of("service", "http://localhost:" + port + "/"));
        until("the first attempts", () -> effectStates(instance, "charge").size() > 2);
        Map<String, Object> next = until("a pause between two attempts", () -> open(TENANT, instance).stream()
                .filter(item -> "next attempt".equals(item.get("kind"))).findAny().orElse(null));
        assertEquals("do/0/order/try", next.get("step"));
        assertNotNull(next.get("until"));
        HttpServer service = service(port, 200, new CopyOnWriteArrayList<>());
        try {
            assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        } finally {
            service.stop(0);
        }
        List<String> effects = effectStates(instance, "charge");
        assertEquals("CONFIRMED", effects.getLast());
        assertEquals(1, effects.stream().filter("CONFIRMED"::equals).count());
        assertTrue(effects.stream().noneMatch("INTENDED"::equals), effects.toString());
    }

    /** The first request can have reached it, so the refused ones after that say nothing. */
    @Test
    void aServiceThatStopsAfterALostAnswerGetsTheSameKeyAgain() throws Exception {
        int port = freePort();
        List<String> keys = new CopyOnWriteArrayList<>();
        HttpServer first = service(port, 503, keys);
        String instance = start(TENANT, "effect-test/order",
                Map.of("service", "http://localhost:" + port + "/", "changing", false));
        until("the first request", () -> !keys.isEmpty());
        first.stop(0);
        until("a refused request", () -> unknownOutcomes(instance) > keys.size());
        List<String> later = new CopyOnWriteArrayList<>();
        HttpServer second = service(port, 200, later);
        try {
            assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        } finally {
            second.stop(0);
        }
        assertEquals(keys.getFirst(), later.getFirst());
        assertEquals(List.of("CONFIRMED"), effectStates(instance, "charge"));
    }

    @Test
    void aStepThatTheWorkflowComesBackToMakesAnotherCall() throws Exception {
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, order("remind", order)));
        assertEquals(3, requests(order, "remind").size());
        assertEquals(3, done(order, "remind"));
    }

    @Test
    void anAnswerAfterTheTimeLimitOfTheCallStillCounts() throws Exception {
        RememberingService.plan(order, "charge", Behavior.ANSWER_LATER);
        String instance = order("pay", order);
        unresolved(instance, order);
        RememberingService.answerNow(order);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        assertEquals(1, requests(order, "charge").size());
        assertEquals(List.of(), caught(order));
        assertEquals(List.of("CONFIRMED"), effectStates(instance, "charge"));
    }

    /** Without a guarantee of the service only somebody who has looked can say what happened. */
    @ParameterizedTest
    @CsvSource({"CONFIRMED, effect-without-answer", "FAILED, effect-not-done"})
    void withoutAGuaranteeTheStepWaitsForSomebody(EffectState outcome, String error) throws Exception {
        RememberingService.plan(order, "charge", Behavior.LOSE_ANSWER);
        String instance = order("pay", order);
        EffectKey key = unresolved(instance, order);
        TimeUnit.MILLISECONDS.sleep(1_500);
        assertEquals(InstanceStatus.RUNNING, row(TENANT, instance).status());
        assertEquals(1, requests(order, "charge").size());
        assertEquals(1, unknownOutcomes(instance), "waiting adds nothing to the audit trail");
        assertNotNull(open(TENANT, instance).getFirst().get("unknownSince"), "an operator sees that somebody has to look");
        new JdbcEffectLedger(dataSource, transactions, new EffectAuditProducer()).recordOutcome(key, outcome, "looked it up");
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        assertEquals(1, requests(order, "charge").size());
        assertEquals(List.of(error), caught(order));
    }

    @Test
    void aCancelledWorkflowSendsNothingMore() throws Exception {
        RememberingService.plan(order, "charge", Behavior.LOSE_ANSWER);
        String instance = order("order", order);
        until("the second request", () -> requests(order, "charge").size() == 2);
        cancelWorkflow(TENANT, instance).statusCode(202);
        assertEquals(InstanceStatus.CANCELLED, end(TENANT, instance));
        int sent = requests(order, "charge").size();
        TimeUnit.SECONDS.sleep(5); // The next pauses are 2 and 4 seconds long.
        assertEquals(sent, requests(order, "charge").size());
        assertEquals(List.of("INTENDED"), effectStates(instance, "charge"), "the outcome is still open");
    }

    @Test
    void aStepSendsNothingAfterItsTimeLimit() throws Exception {
        RememberingService.plan(order, "charge", Behavior.LOSE_ANSWER);
        String instance = order("timed", order);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        assertEquals(3, requests(order, "charge").size(), "at once, after one second and after three, but not after seven");
        assertEquals(List.of("timeout"), caught(order));
    }

    @Test
    void aSlowServiceDoesNotHoldUpTheCallsToOthers() throws Exception {
        RememberingService.plan(order, "charge", Behavior.ANSWER_LATER);
        String slow = order("order", order);
        until("the slow call", () -> requests(order, "charge").size() == 1);
        assertEquals(0, metrics.get("agentic.calls.running").gauge().value(), "it has a limit of its own");
        String other = id();
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, order("bundle", other)));
        assertNotEquals(InstanceStatus.COMPLETED, row(TENANT, slow).status());
        RememberingService.answerNow(order);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, slow));
        assertEquals(1, requests(order, "charge").size());
    }
}
