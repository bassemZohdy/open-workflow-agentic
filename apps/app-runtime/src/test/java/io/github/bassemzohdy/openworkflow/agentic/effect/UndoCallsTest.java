package io.github.bassemzohdy.openworkflow.agentic.effect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.common.ThreadId;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectKey;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectScope;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectState;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.port.EffectTarget;
import io.github.bassemzohdy.openworkflow.agentic.effect.RememberingService.Behavior;
import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditAppendOnce;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.DurableEffects;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.EffectAuditDelivery;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.EffectAuditHistory;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.EffectAuditProducer;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.JdbcEffectLedger;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.github.bassemzohdy.openworkflow.agentic.runtime.operations.InstanceInspection;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import jakarta.transaction.TransactionManager;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Workflows with a step that takes back what an earlier call did, and services that refuse that or lose the answer. */
@QuarkusTest
@TestProfile(EffectCallsTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class UndoCallsTest extends EffectSupport {

    @Inject TransactionManager transactions;
    @Inject PersistenceCommitGate checkpoints;
    @Inject InstanceInspection inspection;
    @Inject MeterRegistry metrics;

    private final String order = id();

    @AfterEach
    void noThreadWaits() {
        RememberingService.answerNow(order);
        assertTrue(checkpoints.status().healthy(), checkpoints.status().toString());
    }

    @Test
    void aStepTakesBackWhatAnEarlierOneDid() throws Exception {
        RememberingService.plan(order, "ship", Behavior.REJECT);
        String instance = order("refund", order);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        assertEquals(List.of(1, 1), List.of(done(order, "charge"), done(order, "refund")));
        assertEquals(List.of("COMPENSATED"), effectStates(instance, "charge"));
        assertEquals(List.of("CONFIRMED"), effectStates(instance, "refund"));
        assertEquals(List.of(), unresolved(instance));
        assertEquals(List.of(), list("select what from service_test.request where order_id = ? and facts <> 1", order),
                "the audit trail knew of each call before the service did");
    }

    @Test
    void nothingIsUndoneThatWasNotDone() throws Exception {
        RememberingService.plan(order, "charge", Behavior.REJECT);
        String instance = order("refund", order);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        assertEquals(List.of(), requests(order, "refund"));
        assertEquals(List.of(), effectStates(instance, "refund"));
    }

    @Test
    void aLostAnswerRepeatsTheUndoWithTheSameKey() throws Exception {
        RememberingService.plan(order, "ship", Behavior.REJECT);
        RememberingService.plan(order, "refund", Behavior.LOSE_ANSWER, Behavior.LOSE_ANSWER, Behavior.ANSWER);
        String instance = order("refund", order);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        assertEquals(3, requests(order, "refund").size());
        assertEquals(1, new HashSet<>(requests(order, "refund")).size());
        assertEquals(1, done(order, "refund"));
        assertEquals(List.of("COMPENSATED"), effectStates(instance, "charge"));
    }

    @Test
    void whatTheServiceRefusesToUndoIsLeftToSomebody() throws Exception {
        double before = notUndone();
        RememberingService.plan(order, "ship", Behavior.REJECT);
        RememberingService.plan(order, "refund", Behavior.REJECT);
        String instance = order("refund", order);
        assertEquals(InstanceStatus.FAILED, end(TENANT, instance));
        assertEquals(1, requests(order, "refund").size());
        assertEquals(List.of("CONFIRMED"), effectStates(instance, "charge"), "it is not shown as undone");
        assertEquals(List.of("do/0/order/try/0/charge not undone by do/0/order/catch/do/0/refund"), unresolved(instance));
        assertEquals(1, notUndone() - before);
        // Somebody pays the money back in another way.
        record(instance, "charge", EffectState.COMPENSATED);
        assertEquals(List.of(), unresolved(instance));
    }

    @Test
    void withoutAGuaranteeTheUndoWaitsForSomebody() throws Exception {
        RememberingService.plan(order, "fly", Behavior.REJECT);
        RememberingService.plan(order, "unbook", Behavior.LOSE_ANSWER);
        String instance = order("trip", order);
        until("the unknown outcome", () -> !unresolved(instance).isEmpty());
        TimeUnit.MILLISECONDS.sleep(1_500);
        assertEquals(List.of("do/1/flight/catch/do/0/unbook outcome unknown"), unresolved(instance));
        assertEquals(1, requests(order, "unbook").size());
        assertEquals(InstanceStatus.RUNNING, row(TENANT, instance).status());
        assertEquals(List.of("CONFIRMED"), effectStates(instance, "book"), "nobody knows yet whether it was undone");
        record(instance, "unbook", EffectState.CONFIRMED);
        end(TENANT, instance);
        assertEquals(1, requests(order, "unbook").size());
        assertEquals(List.of("COMPENSATED"), effectStates(instance, "book"));
        assertEquals(List.of(), unresolved(instance));
    }

    /** The step is over when its time is over, but the service can still do what it was asked for. */
    @Test
    void theUndoWaitsUntilTheOutcomeOfTheCallIsKnown() throws Exception {
        RememberingService.plan(order, "charge", Behavior.ANSWER_LATER);
        String instance = order("refund", order);
        until("the undo has begun", () -> open(TENANT, instance).toString().contains("charge")
                && row(TENANT, instance).status() == InstanceStatus.RUNNING && !requests(order, "charge").isEmpty());
        TimeUnit.SECONDS.sleep(4); // The step has 2.5 seconds.
        assertEquals(List.of(), requests(order, "refund"));
        assertEquals(List.of(), requests(order, "ship"));
        RememberingService.answerNow(order);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        assertEquals(1, done(order, "refund"));
        assertEquals(List.of("COMPENSATED"), effectStates(instance, "charge"));
    }

    @Test
    void theNextAttemptRepeatsACallThatWasUndone() throws Exception {
        RememberingService.plan(order, "ship", Behavior.REJECT, Behavior.REJECT, Behavior.ANSWER);
        String instance = order("again", order);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        assertEquals(3, new HashSet<>(requests(order, "charge")).size());
        assertEquals(2, new HashSet<>(requests(order, "refund")).size());
        assertEquals(List.of(3, 2), List.of(done(order, "charge"), done(order, "refund")));
        assertEquals(List.of("COMPENSATED", "COMPENSATED", "CONFIRMED"), effectStates(instance, "charge"));
    }

    @Test
    void eachPassOfALoopUndoesItsOwnCall() throws Exception {
        RememberingService.plan(order, "borrow", Behavior.ANSWER);
        String instance = order("loan", order);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        assertEquals(List.of(2, 2), List.of(done(order, "borrow"), done(order, "return")));
        assertEquals(List.of("COMPENSATED", "COMPENSATED"), effectStates(instance, "borrow"));
    }

    @Test
    void aCancelledWorkflowDoesNotGoOnUndoing() throws Exception {
        RememberingService.plan(order, "ship", Behavior.REJECT);
        RememberingService.plan(order, "refund", Behavior.LOSE_ANSWER);
        String instance = order("refund", order);
        until("the second request", () -> requests(order, "refund").size() == 2);
        cancelWorkflow(TENANT, instance).statusCode(202);
        assertEquals(InstanceStatus.CANCELLED, end(TENANT, instance));
        int sent = requests(order, "refund").size();
        TimeUnit.SECONDS.sleep(5); // The next pauses are 2 and 4 seconds long.
        assertEquals(sent, requests(order, "refund").size());
        assertEquals(List.of("CONFIRMED"), effectStates(instance, "charge"));
        assertEquals(List.of("do/0/order/catch/do/0/refund outcome unknown"), unresolved(instance), "somebody still sees it");
    }

    /** Between the look at the registry and the request, the workflow can be cancelled. */
    @Test
    void nothingIsUndoneForAWorkflowThatHasEnded() throws Exception {
        String instance = order("refund", order);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
        var producer = new EffectAuditProducer();
        var ledger = new JdbcEffectLedger(dataSource, transactions, producer);
        var history = new EffectAuditHistory(dataSource, transactions, producer,
                new EffectAuditDelivery(dataSource, transactions, producer, new AuditAppendOnce(dataSource)::appendOnce));
        var scope = new EffectScope(TENANT, Ulid.parse(instance), row(TENANT, instance).owner());
        var called = new AtomicBoolean();
        var service = new EffectTarget() {
            @Override
            public String target() {
                return "refunds";
            }

            @Override
            public Duration replayWindow() {
                return Duration.ZERO;
            }

            @Override
            public Reply lookup(String key) {
                return new Reply(Outcome.UNKNOWN, null);
            }

            @Override
            public Reply execute(String key) {
                called.set(true);
                return new Reply(Outcome.CONFIRMED, null);
            }
        };
        assertThrows(IllegalStateException.class, () -> new DurableEffects(ledger).compensateScoped(scope, key(instance, "charge"),
                scope.command("refund", "1", "refunds", "{}"), service, history));
        assertFalse(called.get());
        assertEquals(List.of("CONFIRMED"), effectStates(instance, "charge"));
        assertEquals(List.of(), effectStates(instance, "refund"));
    }

    private double notUndone() {
        return metrics.get("agentic.effects.outcomes").tag("outcome", "not_undone").counter().count();
    }

    private List<String> unresolved(String instance) {
        return inspection.unresolvedCalls(TENANT, instance).stream().map(call -> call.get("step") + " " + call.get("problem")
                + (call.get("undoneBy") == null ? "" : " by " + call.get("undoneBy"))).toList();
    }

    private void record(String instance, String step, EffectState outcome) throws Exception {
        new JdbcEffectLedger(dataSource, transactions, new EffectAuditProducer())
                .recordOutcome(key(instance, step), outcome, "looked it up");
    }

    private EffectKey key(String instance, String step) throws Exception {
        String key = list("""
                select l.thread_name || ' ' || l.node_id || ' ' || l.idempotency_key from effect.ledger l
                  join effect.audit_scope a using (thread_name, node_id, idempotency_key)
                 where a.registry_instance_id = ? and l.node_id like ?""", instance, "%/" + step).getFirst();
        String[] parts = key.split(" ");
        return new EffectKey(ThreadId.parse(parts[0]), parts[1], parts[2]);
    }
}
