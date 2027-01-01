package io.github.bassemzohdy.openworkflow.agentic.effect;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.bassemzohdy.openworkflow.agentic.effect.RememberingService.Behavior;
import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.EffectCalls;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.StructuredEvent;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.github.bassemzohdy.openworkflow.agentic.testkit.acceptance.Acceptance;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** A workflow that charges, waits for an event, ships, and pays the money back if that fails. */
@QuarkusTest
@TestProfile(PurchaseTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class PurchaseTest extends EffectSupport {

    private static final int RACES = 20;
    private static final ObjectMapper JSON = new ObjectMapper();

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = purchaseApprovals();
            Map.of("tenant", TENANT, "kind", "USER", "subject", "shop", "source", "urn:test:shop", "types", "order.confirmed",
                    "definitions", "effect-test/purchase", "correlations", "confirmation")
                    .forEach((key, value) -> settings.put("agentic.events.producers.shop." + key, value));
            return settings;
        }
    }

    @Inject PersistenceCommitGate checkpoints;
    @Inject EffectCalls calls;

    private static ValidatableResponse confirm(String instance, String event) throws Exception {
        return as("shop", TENANT, "oa.events.receive").contentType(StructuredEvent.CONTENT_TYPE)
                .body(JSON.writeValueAsString(Map.of("specversion", "1.0", "source", "urn:test:shop", "id", event,
                        "type", "order.confirmed", "data", Map.of("by", "shop"))))
                .post("/instances/" + instance + "/events/confirmation").then();
    }

    private void waiting(String instance) throws Exception {
        until("the wait of " + instance, () -> row(TENANT, instance).status() == InstanceStatus.WAITING);
    }

    private List<Integer> done(String order) throws Exception {
        return List.of(done(order, "charge"), done(order, "ship"), done(order, "refund"));
    }

    @Test
    @Acceptance(value = "T13", requirements = {"M04", "M06"})
    void eventsThatComeTwiceOrLateCancellationsAndARefusedRefundLeaveNoFalseRecord() throws Exception {
        // The same event ten times, half of them at the same time: the workflow goes on once.
        String order = id();
        RememberingService.plan(order, "ship", Behavior.REJECT);
        RememberingService.plan(order, "refund", Behavior.REJECT);
        String instance = order("purchase", order);
        waiting(instance);
        String confirmation = id();
        try (var senders = Executors.newFixedThreadPool(5)) {
            var answers = senders.invokeAll(Collections.<Callable<Integer>>nCopies(10,
                    () -> confirm(instance, confirmation).extract().statusCode()));
            List<Integer> statuses = new ArrayList<>();
            for (var answer : answers) {
                statuses.add(answer.get());
            }
            assertEquals(1, statuses.stream().filter(status -> status == 202).count(), statuses.toString());
            assertTrue(statuses.stream().allMatch(status -> status == 200 || status == 202), statuses.toString());
        }

        // Shipping fails, and the service refuses to pay the money back. Nothing says that it was paid back.
        assertEquals(InstanceStatus.FAILED, end(TENANT, instance));
        assertEquals(List.of(1, 0, 0), done(order));
        assertEquals(1, requests(order, "ship").size());
        assertEquals(1, requests(order, "refund").size());
        assertEquals(List.of("CONFIRMED"), effectStates(instance, "charge"));
        assertEquals(List.of("FAILED"), effectStates(instance, "refund"));
        as("operator", TENANT, "oa.inspect").get("/operations/instances/" + instance).then().statusCode(200)
                .body("unresolvedCalls.step", equalTo(List.of("do/0/order/try/0/charge")))
                .body("unresolvedCalls.problem", equalTo(List.of("not undone")))
                .body("unresolvedCalls.undoneBy", equalTo(List.of("do/0/order/catch/do/0/refund")));

        // Another event is too late, and the first one is still known. Neither changes anything.
        confirm(instance, id()).statusCode(410);
        confirm(instance, confirmation).statusCode(200);
        assertEquals(InstanceStatus.FAILED, row(TENANT, instance).status());
        assertEquals(List.of(1, 0, 0), done(order));

        races();
        assertTrue(checkpoints.status().healthy(), checkpoints.status().toString());
    }

    /** The platform records a call before it makes it. A cancellation that comes in between must still stop the call. */
    @Test
    void aCallThatIsNotSentYetWhenTheWorkflowIsCancelledIsNeverSent() throws Exception {
        String order = id();
        String instance;
        try (var blocker = dataSource.getConnection(); var statement = blocker.createStatement()) {
            // The attempt is the last thing that is recorded. It has to wait here for the test.
            statement.execute("""
                    create function service_test_hold() returns trigger language plpgsql as
                        $$ begin perform pg_advisory_xact_lock_shared(4711); return new; end $$;
                    create trigger service_test_hold before insert on effect.event
                        for each row when (new.reason = 'effect.dispatch') execute function service_test_hold();
                    select pg_advisory_lock(4711)""");
            try {
                instance = order("purchase", order);
                until("the call is about to be made", () -> !list("select pid from pg_locks where not granted "
                        + "and locktype = 'advisory' and objid = 4711").isEmpty());
                cancelWorkflow(TENANT, instance).statusCode(202);
                assertEquals(InstanceStatus.CANCELLED, end(TENANT, instance));
            } finally {
                statement.execute("select pg_advisory_unlock(4711)");
                statement.execute("drop function service_test_hold cascade");
            }
        }
        until("the call is settled", () -> !effectStates(instance, "charge").equals(List.of("INTENDED")));
        assertEquals(List.of(), requests(order, "charge"));
        assertEquals(List.of("FAILED"), effectStates(instance, "charge"));
        assertEquals(List.of(0, 0, 0), done(order));
        assertEquals(InstanceStatus.CANCELLED, row(TENANT, instance).status());
    }

    /** The event and a cancellation at the same time. Each workflow ends in one way, and does nothing after that. */
    private void races() throws Exception {
        List<String> orders = new ArrayList<>();
        List<String> instances = new ArrayList<>();
        for (int i = 0; i < RACES; i++) {
            orders.add(id());
            instances.add(order("purchase", orders.get(i)));
        }
        List<InstanceStatus> ends = new ArrayList<>();
        try (var threads = Executors.newFixedThreadPool(2)) {
            for (int i = 0; i < RACES; i++) {
                String instance = instances.get(i);
                waiting(instance);
                int lead = i - RACES / 2; // Milliseconds. The event wins if the cancellation is late enough.
                var together = new CyclicBarrier(2);
                var event = threads.submit(() -> {
                    together.await();
                    TimeUnit.MILLISECONDS.sleep(Math.max(0, -lead) * 15L);
                    return confirm(instance, id()).extract().statusCode();
                });
                var cancellation = threads.submit(() -> {
                    together.await();
                    TimeUnit.MILLISECONDS.sleep(Math.max(0, lead) * 15L);
                    return cancelWorkflow(TENANT, instance).extract().statusCode();
                });
                int answer = event.get();
                assertTrue(answer == 202 || answer == 409 || answer == 410, "event: " + answer);
                cancellation.get();
                ends.add(end(TENANT, instance));
            }
        }
        // A call that was on its way when its workflow was cancelled still arrives.
        until("no call is on its way", () -> calls.running() == 0);
        List<List<Integer>> results = new ArrayList<>();
        for (String order : orders) {
            results.add(done(order));
        }
        for (int i = 0; i < RACES; i++) {
            int shipped = results.get(i).get(1);
            assertEquals(List.of(1, shipped, 0), results.get(i), "charged once, and nothing was paid back");
            if (ends.get(i) == InstanceStatus.COMPLETED) {
                assertEquals(1, shipped);
            } else {
                assertEquals(InstanceStatus.CANCELLED, ends.get(i));
                assertTrue(shipped <= 1);
            }
        }
        TimeUnit.SECONDS.sleep(2);
        for (int i = 0; i < RACES; i++) {
            assertEquals(results.get(i), done(orders.get(i)), "nothing happens after the end");
            assertEquals(ends.get(i), row(TENANT, instances.get(i)).status());
        }
    }
}
