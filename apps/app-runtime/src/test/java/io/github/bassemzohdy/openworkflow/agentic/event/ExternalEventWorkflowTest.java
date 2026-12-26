package io.github.bassemzohdy.openworkflow.agentic.event;

import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanWorkflowSupport.decide;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanWorkflowSupport.step;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanWorkflowSupport.task;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.EventIngressSettings;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.StructuredEvent;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * Real workflows that wait for events, which an approved producer sends over HTTP. Nothing in the test connects an event with
 * its workflow. The regular look at the inbox comes only once a minute here, so everything has to happen at once and by
 * itself.
 */
@QuarkusTest
@TestProfile(ExternalEventWorkflowTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class ExternalEventWorkflowTest extends WorkflowApiSupport {

    private static final String ORDER = "event-test/order";
    private static final String PARCELS = "event-test/parcels";
    private static final String CONTRACT = "event-test/contract";
    private static final String OFFER = "event-test/offer";
    private static final String CHECKS = "event-test/checks";
    private static final String FUNCTION = "event-test/function";
    private static final String READINGS = "event-test/readings";
    private static final String PEAK = "event-test/peak";
    private static final String SINGLE = "event-test/single";
    private static final ObjectMapper JSON = new ObjectMapper();

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            String tenant = "events-" + UUID.randomUUID();
            Map<String, String> settings = new HashMap<>(Map.of("agentic.events.delivery-interval", "PT1M",
                    "agentic.human.sweep-cron", "off", "agentic.human.wake-interval", "PT1M",
                    "agentic.persistence.commit-timeout", "PT3S"));
            Map.of("tenant", tenant, "kind", "USER", "subject", "shop", "source", "urn:test:shop",
                    "types", "order.paid,order.delivered,parcel.arrived,contract.signed,contract.paid,offer.sent,"
                            + "offer.accepted,offer.refused,document.checked,goods.received,"
                            + "meter.read,meter.corrected,day.opened,day.closed",
                    "definitions", String.join(",", ORDER, PARCELS, CONTRACT, OFFER, CHECKS, FUNCTION, READINGS,
                            PEAK, SINGLE),
                    "correlations", "payment,delivery,parcel,contract,offer,answer,legalCheck,financeCheck,goods,moreGoods,"
                            + "opening,readings")
                    .forEach((key, value) -> settings.put("agentic.events.producers.shop." + key, value));
            settings.putAll(step("checks", tenant, CHECKS, "do/0/together/branch/2/person/do/0/ask", "alice"));
            return settings;
        }
    }

    @Inject EventIngressSettings settings;
    @Inject PersistenceCommitGate gate;

    private String tenant() {
        return settings.producers().get("shop").tenant();
    }

    /** Sends an event to a step, as the approved producer does. */
    private ValidatableResponse send(String instance, String step, String type, Object data) throws Exception {
        return send(instance, step, type, id(), data);
    }

    private ValidatableResponse send(String instance, String step, String type, String id, Object data) throws Exception {
        Map<String, Object> event = event(type, id);
        event.put("data", data);
        return send(instance, step, event);
    }

    private static Map<String, Object> event(String type, String id) {
        return new HashMap<>(Map.of("specversion", "1.0", "source", "urn:test:shop", "id", id, "type", type));
    }

    /** An event with data that is not JSON. */
    private static Map<String, Object> scan(String type) {
        Map<String, Object> event = event(type, id());
        event.putAll(Map.of("datacontenttype", "application/octet-stream", "data_base64", "3q2+7w=="));
        return event;
    }

    private ValidatableResponse send(String instance, String step, Map<String, Object> event) throws Exception {
        return as("shop", tenant(), "oa.events.receive").contentType(StructuredEvent.CONTENT_TYPE)
                .body(JSON.writeValueAsString(event)).post("/instances/" + instance + "/events/" + step).then();
    }

    private void waiting(String instance) throws Exception {
        until("the wait of " + instance, () -> row(tenant(), instance).status() == InstanceStatus.WAITING);
    }

    /** How many waits of the workflow are in this state. */
    private long waits(String instance, String state) throws Exception {
        return count("inbox.delivery where instance_id = ? and state = ?", instance, state);
    }

    @Test
    void anEventLetsTheWorkflowGoOnOnce() throws Exception {
        String instance = start(tenant(), ORDER, Map.of("order", "7"));
        waiting(instance);
        String foreign = id();
        String tooLittle = id();
        send(instance, "payment", "order.paid", foreign, Map.of("order", "8", "amount", 80)).statusCode(202);
        send(instance, "payment", "order.paid", tooLittle, Map.of("order", "7", "amount", 5)).statusCode(202);
        // Whoever can publish events inside the platform cannot answer for the producer.
        given().contentType("application/json").body(Map.of("type", "order.paid")).post("/dev/lifecycle/events").then()
                .statusCode(202);
        String payment = id();
        send(instance, "payment", "order.paid", payment, Map.of("order", "7", "amount", 50)).statusCode(202);
        until("the effect", () -> effects(tenant(), instance).equals(List.of("paid 50")));
        send(instance, "payment", "order.paid", payment, Map.of("order", "7", "amount", 50)).statusCode(200);
        waiting(instance);
        String seen = as("operator", tenant(), "oa.inspect").get("/operations/instances/" + instance).then().statusCode(200)
                .body("events.received", equalTo(3)).body("events.unused", equalTo(2))
                .body("events.latestUnused.step", equalTo(List.of("payment", "payment")))
                .body("events.latestUnused.type", equalTo(List.of("order.paid", "order.paid")))
                .body("events.latestUnused.id", equalTo(List.of(foreign, tooLittle))).extract().path("events").toString();
        assertTrue(!seen.contains("amount") && !seen.contains(payment), seen);

        send(instance, "delivery", "order.delivered", Map.of("carrier", "bike")).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(List.of("paid 50", "delivered by bike"), effects(tenant(), instance));
        assertEquals(2, waits(instance, "ACKNOWLEDGED"));
        assertEquals(2, count("inbox.delivery where instance_id = ?", instance));
        assertEquals(2, count("inbox.signal where instance_id = ?", instance), "the others stay in the inbox");
        assertEquals(4, count("inbox.message where instance_id = ?", instance));

        send(instance, "delivery", "order.delivered", Map.of("carrier", "van")).statusCode(410);
        send(instance, "payment", "order.paid", payment, Map.of("order", "7", "amount", 50)).statusCode(200);
        send(instance, "payment", "order.paid", payment, Map.of("order", "7", "amount", 60)).statusCode(409);
        assertEquals(4, count("inbox.message where instance_id = ?", instance));
    }

    @Test
    void anEventCanComeBeforeItsStep() throws Exception {
        String instance = start(tenant(), ORDER, Map.of("order", "7"));
        send(instance, "delivery", "order.delivered", Map.of("carrier", "bike")).statusCode(202);
        send(instance, "payment", "order.paid", Map.of("order", "7", "amount", 50)).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(List.of("paid 50", "delivered by bike"), effects(tenant(), instance));
    }

    @Test
    void eachRunOfAStepTakesTheNextEvent() throws Exception {
        List<String> items = List.of("a", "b", "c", "d", "e");
        String instance = start(tenant(), PARCELS, Map.of("items", items, "later", "PT5M", "first",
                Map.of("a", "PT5M", "b", "PT5M", "c", "PT5M", "d", "PT5M", "e", "PT5M")));
        for (int i = 1; i <= items.size(); i++) {
            send(instance, "parcel", "parcel.arrived", Map.of("parcel", "" + i)).statusCode(202);
        }
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(List.of("a 1", "b 2", "c 3", "d 4", "e 5"), effects(tenant(), instance));
    }

    /** What foreach would do for a listen, with the next event only after the steps for this one. */
    @Test
    void aLoopHandlesEachEventUntilTheLastOneComes() throws Exception {
        String instance = start(tenant(), SINGLE, Map.of());
        read(instance, "m1", 1).statusCode(202);
        until("the first effect", () -> effects(tenant(), instance).equals(List.of("1")));
        waiting(instance);
        List<String> expected = new ArrayList<>(List.of("1"));
        for (int value = 2; value <= 12; value++) {
            read(instance, "m1", value).statusCode(202);
            expected.add("" + value);
        }
        send(instance, "readings", "day.closed", Map.of()).statusCode(202);
        expected.add("closed");
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(expected, effects(tenant(), instance));
        assertEquals(13, waits(instance, "ACKNOWLEDGED"));
    }

    @Test
    void aStepThatGaveUpWaitsAgain() throws Exception {
        String instance = start(tenant(), PARCELS, Map.of("items", List.of("a", "b"), "later", "PT5M", "first",
                Map.of("a", "PT2S", "b", "PT5M")));
        TimeUnit.SECONDS.sleep(3); // The first wait is over.
        send(instance, "parcel", "parcel.arrived", Map.of("parcel", "late")).statusCode(202);
        send(instance, "parcel", "parcel.arrived", Map.of("parcel", "next")).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(List.of("a late", "b next"), effects(tenant(), instance));
        assertEquals(2, count("inbox.delivery where instance_id = ?", instance), "a wait without an event leaves no record");
    }

    @Test
    void aStepCanWaitForSeveralEvents() throws Exception {
        String instance = start(tenant(), CONTRACT, Map.of("first", "PT5M", "later", "PT5M"));
        send(instance, "contract", "contract.paid", Map.of("by", "bob")).statusCode(202);
        send(instance, "contract", "contract.paid", Map.of("by", "mallory")).statusCode(202);
        send(instance, "contract", "contract.signed", Map.of("by", "alice")).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(List.of("bob and alice"), effects(tenant(), instance), "in the order of receipt");
        assertEquals(2, waits(instance, "ACKNOWLEDGED"));
        assertEquals(2, count("inbox.signal where instance_id = ?", instance));
    }

    /** The first run of the step gets one of the two events. It ends without an effect, and the next run takes over. */
    @Test
    void anEventIsNotLostWithTheRunThatTookIt() throws Exception {
        String instance = start(tenant(), CONTRACT, Map.of("first", "PT3S", "later", "PT5M"));
        send(instance, "contract", "contract.signed", Map.of("by", "alice")).statusCode(202);
        until("the first event", () -> waits(instance, "REGISTERED") == 1);
        until("the next run", () -> waits(instance, "EXPIRED") == 1 && waits(instance, "REGISTERED") == 1);
        send(instance, "contract", "contract.paid", Map.of("by", "bob")).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(List.of("alice and bob"), effects(tenant(), instance));
        assertEquals(2, waits(instance, "ACKNOWLEDGED"));
        assertEquals(1, waits(instance, "EXPIRED"));
    }

    /** The first wait may take events for 2 of its 3 seconds, but the database is too slow to record that in time. */
    @Test
    void anEventWhoseCheckpointComesTooLateIsTakenByTheNextRun() throws Exception {
        String instance = start(tenant(), PARCELS, Map.of("items", List.of("a"), "later", "PT5M", "first",
                Map.of("a", "PT3S")));
        waiting(instance);
        String trigger = "slow_" + instance.toLowerCase();
        execute("""
                create function inbox.%1$s() returns trigger language plpgsql as $$ begin
                  if new.instance_id = '%2$s' and new.iteration = 1 then perform pg_sleep(2.6); end if;
                  return new;
                end $$;
                create trigger %1$s before insert on inbox.checkpoint_receipt for each row execute function inbox.%1$s()
                """.formatted(trigger, instance));
        try {
            send(instance, "parcel", "parcel.arrived", Map.of("parcel", "only")).statusCode(202);
            assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        } finally {
            execute("drop trigger %1$s on inbox.checkpoint_receipt; drop function inbox.%1$s()".formatted(trigger));
        }
        assertEquals(List.of("a only"), effects(tenant(), instance));
        assertEquals(1, waits(instance, "EXPIRED"));
        assertEquals(1, waits(instance, "ACKNOWLEDGED"));
        assertEquals(1, count("inbox.checkpoint_receipt where iteration = 2 and instance_id = ?", instance));
        assertTrue(gate.status().healthy(), gate.status().toString());
    }

    private void execute(String statements) throws SQLException {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute(statements);
        }
    }

    @Test
    void oneOfSeveralEventsIsEnough() throws Exception {
        String instance = start(tenant(), OFFER, Map.of());
        for (int i = 0; i < 40; i++) { // More than the step looks at in one go. It must not take a later event meanwhile.
            send(instance, "answer", "offer.refused", Map.of("comment", "without a reason")).statusCode(202);
        }
        send(instance, "answer", "offer.refused", Map.of("why", "price")).statusCode(202);
        send(instance, "answer", "offer.accepted", Map.of()).statusCode(202);
        send(instance, "offer", "offer.sent", Map.of()).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(List.of("offer.refused {\"why\":\"price\"}"), effects(tenant(), instance), "the first one counts");
        assertEquals(2, count("inbox.signal where instance_id = ?", instance));
    }

    private static Map<String, Object> readings(String first) {
        return Map.of("meter", "m1", "first", first, "later", "PT5M");
    }

    private ValidatableResponse read(String instance, String meter, int value) throws Exception {
        return send(instance, "readings", "meter.read", Map.of("meter", meter, "value", value));
    }

    @Test
    void aStepCollectsEventsUntilAnotherOneComes() throws Exception {
        String instance = start(tenant(), READINGS, readings("PT5M"));
        read(instance, "m1", 1).statusCode(202);
        waiting(instance);
        read(instance, "m2", 2).statusCode(202);
        send(instance, "readings", "meter.corrected", Map.of("value", 300)).statusCode(202); // Two filters accept it.
        String third = id();
        for (int status : List.of(202, 200)) {
            send(instance, "readings", "meter.read", third, Map.of("meter", "m1", "value", 3)).statusCode(status);
        }
        until("the collection", () -> waits(instance, "REGISTERED") == 3);
        assertEquals(List.of(), effects(tenant(), instance));
        as("operator", tenant(), "oa.inspect").get("/operations/instances/" + instance).then().statusCode(200)
                .body("events.received", equalTo(4)).body("events.unused", equalTo(1));

        send(instance, "readings", "day.closed", Map.of("value", 9)).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(List.of("[1,300,3]"), effects(tenant(), instance), "in the order of receipt, without the last event");
        assertEquals(4, waits(instance, "ACKNOWLEDGED"));
        assertEquals(4, count("inbox.checkpoint_receipt where instance_id = ?", instance));
        read(instance, "m1", 4).statusCode(410);
    }

    /** The filter that ends the collection has looked already when it comes, and another one accepts it, too. */
    @Test
    void theLastEventEndsTheCollectionAlsoIfItComesWhileOthersAreTaken() throws Exception {
        List<Integer> before = IntStream.rangeClosed(1, 12).boxed().toList();
        List<String> all = startAll(60, READINGS, readings("PT5M"));
        List<Future<?>> sent = new ArrayList<>();
        try (var producers = Executors.newFixedThreadPool(6)) {
            for (String instance : all) {
                sent.add(producers.submit(() -> {
                    for (int value : before) {
                        read(instance, "m1", value).statusCode(202);
                    }
                    return send(instance, "readings", "meter.read", Map.of("meter", "m1", "value", 0, "last", true)).statusCode(202);
                }));
            }
        }
        for (Future<?> one : sent) {
            one.get();
        }
        for (String instance : all) {
            assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
            assertEquals(List.of(before.toString().replace(" ", "")), effects(tenant(), instance));
        }
    }

    @Test
    void whatComesAfterTheLastEventIsNotCollected() throws Exception {
        // More of them than the step looks at in one pass, before it begins to wait.
        String full = start(tenant(), READINGS, Map.of("meter", "m1", "first", "PT5M", "later", "PT5M", "opening", true));
        List<Integer> before = IntStream.rangeClosed(1, 40).boxed().toList();
        for (int value : before) {
            read(full, "m1", value).statusCode(202);
        }
        for (int i = 0; i < 40; i++) { // The step has to look past them to see the end.
            read(full, "m2", 0).statusCode(202);
        }
        send(full, "readings", "meter.read", Map.of("meter", "m1", "value", 0, "last", true)).statusCode(202);
        read(full, "m1", 41).statusCode(202);
        send(full, "readings", "meter.corrected", Map.of("value", 42)).statusCode(202);
        send(full, "opening", "day.opened", Map.of()).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), full));
        assertEquals(List.of(before.toString().replace(" ", "")), effects(tenant(), full));
        assertEquals(42, waits(full, "ACKNOWLEDGED"));
        assertEquals(42, count("inbox.signal where instance_id = ?", full));

        // The step begins to wait while they come.
        for (String instance : startAll(20, READINGS, readings("PT5M"))) {
            read(instance, "m1", 1).statusCode(202);
            read(instance, "m1", 2).statusCode(202);
            send(instance, "readings", "meter.read", Map.of("meter", "m1", "value", 3, "last", true)).statusCode(202);
            int late = read(instance, "m1", 4).extract().statusCode();
            assertTrue(late == 202 || late == 410, "answered with " + late);
            assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
            assertEquals(List.of("[1,2]"), effects(tenant(), instance));
            assertEquals(3, count("inbox.signal where instance_id = ?", instance));
        }
        String nothing = start(tenant(), READINGS, readings("PT5M"));
        send(nothing, "readings", "day.closed", Map.of()).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), nothing));
        assertEquals(List.of("[]"), effects(tenant(), nothing));
    }

    @Test
    void aStepCollectsEventsUntilItsConditionHolds() throws Exception {
        String falling = start(tenant(), PEAK, Map.of("most", 10));
        read(falling, "m1", 1).statusCode(202);
        waiting(falling);
        send(falling, "readings", "meter.corrected", Map.of("value", 5)).statusCode(202);
        until("the collection", () -> waits(falling, "REGISTERED") == 2);
        assertEquals(List.of(), effects(tenant(), falling));
        read(falling, "m1", 4).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), falling));
        assertEquals(List.of("[1,5,4]"), effects(tenant(), falling), "with the event that ends it");
        assertEquals(3, count("inbox.checkpoint_receipt where instance_id = ?", falling));

        // All of them, and more than belong to it, are there before the step begins to wait.
        String full = start(tenant(), PEAK, Map.of("most", 40, "opening", true));
        List<Integer> expected = IntStream.rangeClosed(1, 40).boxed().toList();
        for (int value : expected) {
            read(full, "m1", value).statusCode(202);
        }
        send(full, "readings", "meter.corrected", Map.of("value", 0)).statusCode(202);
        send(full, "opening", "day.opened", Map.of()).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), full));
        assertEquals(List.of(expected.toString().replace(" ", "")), effects(tenant(), full));
        assertEquals(41, count("inbox.signal where instance_id = ?", full), "40 readings and the opening");
    }

    @Test
    void aStepWhoseConditionFailsDoesNotGoOn() throws Exception {
        String instance = start(tenant(), PEAK, Map.of("most", 10));
        read(instance, "m1", 1).statusCode(202);
        send(instance, "readings", "meter.read", "a secret text without a value").statusCode(202);
        until("both events", () -> waits(instance, "REGISTERED") == 2);
        read(instance, "m1", 0).statusCode(202);
        assertEquals(InstanceStatus.WAITING, row(tenant(), instance).status());
        assertEquals(List.of(), effects(tenant(), instance));
        cancelInAnyCase(instance);
        assertEquals(InstanceStatus.CANCELLED, end(tenant(), instance));
    }

    @Test
    void theNextRunOfAStepGoesOnWithTheCollection() throws Exception {
        String instance = start(tenant(), READINGS, readings("PT3S"));
        read(instance, "m1", 1).statusCode(202);
        read(instance, "m1", 2).statusCode(202);
        until("the next run", () -> waits(instance, "EXPIRED") == 2 && waits(instance, "REGISTERED") == 2);
        read(instance, "m1", 3).statusCode(202);
        send(instance, "readings", "day.closed", Map.of()).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(List.of("[1,2,3]"), effects(tenant(), instance));
    }

    @Test
    void aStepCollectsOnlySoManyEvents() throws Exception {
        String most = start(tenant(), READINGS, readings("PT5M"));
        String tooMany = start(tenant(), READINGS, readings("PT5M"));
        for (int i = 1; i <= 128; i++) {
            read(most, "m1", i).statusCode(202);
            read(tooMany, "m1", i).statusCode(202);
        }
        read(tooMany, "m1", 129).statusCode(202);
        send(tooMany, "readings", "day.closed", Map.of()).statusCode(202);
        send(most, "readings", "day.closed", Map.of()).statusCode(202);
        long begin = System.nanoTime();
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), most));
        System.out.printf("delivered 128 collected events in %d ms%n", (System.nanoTime() - begin) / 1_000_000);
        assertEquals(List.of(IntStream.rangeClosed(1, 128).boxed().toList().toString().replace(" ", "")),
                effects(tenant(), most));
        assertEquals(InstanceStatus.WAITING, row(tenant(), tooMany).status());
        assertEquals(List.of(), effects(tenant(), tooMany));
        cancelInAnyCase(tooMany);
        assertEquals(InstanceStatus.CANCELLED, end(tenant(), tooMany));
    }

    @Test
    void aStepThatReadsTheWholeEventCanTakeAnyData() throws Exception {
        String withoutData = start(tenant(), OFFER, Map.of());
        send(withoutData, "offer", "offer.sent", Map.of()).statusCode(202);
        send(withoutData, "answer", event("offer.accepted", id())).statusCode(202);
        String binary = start(tenant(), OFFER, Map.of());
        send(binary, "offer", "offer.sent", Map.of()).statusCode(202);
        send(binary, "answer", scan("offer.accepted")).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), withoutData));
        assertEquals(List.of("offer.accepted without data"), effects(tenant(), withoutData));
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), binary));
        assertTrue(effects(tenant(), binary).getFirst().contains("3q2+7w=="));
    }

    @Test
    void anEventThatTheStepCannotReadStaysInTheInbox() throws Exception {
        String instance = start(tenant(), PARCELS, Map.of("items", List.of("a"), "later", "PT5M", "first",
                Map.of("a", "PT5M")));
        send(instance, "parcel", scan("parcel.arrived")).statusCode(202);
        send(instance, "parcel", "parcel.arrived", Map.of("parcel", "readable")).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(List.of("a readable"), effects(tenant(), instance));
        assertEquals(1, count("inbox.signal where instance_id = ?", instance));
    }

    @Test
    void parallelStepsGetTheEventsThatAreMeantForThem() throws Exception {
        String instance = start(tenant(), CHECKS, Map.of());
        String question = task("alice", tenant(), instance);
        send(instance, "financeCheck", "document.checked", Map.of("result", "fine")).statusCode(202);
        until("the first effect", () -> effects(tenant(), instance).equals(List.of("finance fine")));
        decide("alice", tenant(), question, "APPROVE").statusCode(200);
        until("the second effect", () -> effects(tenant(), instance).equals(List.of("finance fine", "person APPROVE")));
        send(instance, "legalCheck", "document.checked", Map.of("result", "strict")).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(List.of("finance fine", "person APPROVE", "legal strict"), effects(tenant(), instance));
    }

    @Test
    void aFunctionCanWaitForAnEvent() throws Exception {
        String instance = start(tenant(), FUNCTION, Map.of());
        send(instance, "moreGoods", "goods.received", Map.of("name", "bolts")).statusCode(202);
        send(instance, "goods", "goods.received", Map.of("name", "nuts")).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(List.of("bolts"), effects(tenant(), instance));
        assertEquals(2, waits(instance, "ACKNOWLEDGED"));
    }

    /** The answer of a producer does not replace the authority that a workflow runs under. */
    @Test
    void anEventWaitsUntilTheAuthorityOfItsWorkflowIsRenewed() throws Exception {
        Ulid withdrawn = grant(tenant());
        String instance = start(tenant(), ORDER, Map.of("order", "7"), withdrawn);
        waiting(instance);
        grants.revoke(withdrawn, BOB, "withdrawn", null);
        send(instance, "payment", "order.paid", Map.of("order", "7", "amount", 50)).statusCode(202);
        TimeUnit.SECONDS.sleep(1);
        assertEquals(List.of(), effects(tenant(), instance));
        assertEquals(InstanceStatus.WAITING, row(tenant(), instance).status());

        long renewed = System.nanoTime();
        reauthorize(tenant(), instance, grant(tenant()));
        until("the effect", () -> effects(tenant(), instance).equals(List.of("paid 50")));
        assertTrue(System.nanoTime() - renewed < TimeUnit.SECONDS.toNanos(10), "it does not wait for the regular look");
        send(instance, "delivery", "order.delivered", Map.of("carrier", "bike")).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(List.of("paid 50", "delivered by bike"), effects(tenant(), instance));
    }

    @Test
    void aCancelledWorkflowDoesNotGoOn() throws Exception {
        String instance = start(tenant(), ORDER, Map.of("order", "7"));
        waiting(instance);
        cancelWorkflow(tenant(), instance).statusCode(202);
        assertEquals(InstanceStatus.CANCELLED, end(tenant(), instance));
        send(instance, "payment", "order.paid", Map.of("order", "7", "amount", 50)).statusCode(410);
        assertEquals(List.of(), effects(tenant(), instance));
        assertEquals(0, count("inbox.delivery where instance_id = ?", instance));
    }

    /** Whichever comes first: the workflow ends, and the event has its effect once or not at all. */
    @Test
    void aCancellationCanComeAtTheSameTimeAsTheEvent() throws Exception {
        List<String> orders = startAll(40, ORDER, Map.of("order", "7"));
        for (String order : orders) {
            waiting(order);
        }
        atTheSameTime(orders, 80, order -> send(order, "payment", "order.paid", Map.of("order", "7", "amount", 50)),
                this::cancelInAnyCase);
        for (String order : orders) {
            assertEquals(InstanceStatus.CANCELLED, end(tenant(), order));
            List<String> effects = effects(tenant(), order);
            assertTrue(effects.isEmpty() || effects.equals(List.of("paid 50")), effects.toString());
            assertTrue(count("inbox.checkpoint_receipt where instance_id = ?", order) >= effects.size());
        }
        assertTrue(gate.status().healthy(), gate.status().toString());
    }

    /** The request is refused if the workflow changes just then, and whoever made it has to decide again. */
    private void cancelInAnyCase(String instance) throws Exception {
        for (int attempt = 1; ; attempt++) {
            int status = cancelWorkflow(tenant(), instance).extract().statusCode();
            if (status == 202) {
                return;
            }
            assertEquals(409, status);
            assertTrue(attempt < 10, "the workflow does not change that often");
        }
    }

    /** It can come before the step gives up, meanwhile, or when the step waits again. */
    @Test
    void anEventAtTheTimeLimitIsCarriedOutOnce() throws Exception {
        List<String> parcels = startAll(40, PARCELS, Map.of("items", List.of("a"), "later", "PT5M", "first",
                Map.of("a", "PT3S")));
        TimeUnit.MILLISECONDS.sleep(1_500);
        atTheSameTime(parcels, 2_000, instance -> send(instance, "parcel", "parcel.arrived", Map.of("parcel", "only"))
                .statusCode(202));
        for (String instance : parcels) {
            assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
            assertEquals(List.of("a only"), effects(tenant(), instance));
            assertEquals(1, count("inbox.checkpoint_receipt where instance_id = ?", instance));
        }
        assertTrue(gate.status().healthy(), gate.status().toString());
    }

    @FunctionalInterface
    private interface Call {
        void on(String instance) throws Exception;
    }

    private List<String> startAll(int number, String definition, Map<String, Object> input) throws Exception {
        List<String> instances = new ArrayList<>();
        for (int i = 0; i < number; i++) {
            instances.add(start(tenant(), definition, input));
        }
        return instances;
    }

    /**
     * Makes all these calls for each instance, each at some time within so many milliseconds. A cancellation reaches the
     * engine at once only if not more than four come at the same time, and nobody repeats the others here.
     */
    private static void atTheSameTime(List<String> instances, int within, Call... calls) throws Exception {
        try (ScheduledExecutorService callers = Executors.newScheduledThreadPool(4)) {
            List<Future<?>> made = new ArrayList<>();
            for (String instance : instances) {
                for (Call call : calls) {
                    made.add(callers.schedule(() -> {
                        call.on(instance);
                        return null;
                    }, ThreadLocalRandom.current().nextInt(within), TimeUnit.MILLISECONDS));
                }
            }
            for (Future<?> one : made) {
                one.get();
            }
        }
    }

    private ValidatableResponse setAside(String tenant, String scope, String instance, String event, String key, String reason)
            throws Exception {
        return as("operator", tenant, scope).header("Idempotency-Key", key)
                .body(Map.of("source", "urn:test:shop", "id", event, "reason", reason))
                .post("/operations/instances/" + instance + "/events/set-aside").then();
    }

    @Test
    void noStepUsesAnEventThatAnOperatorHasSetAside() throws Exception {
        String instance = start(tenant(), ORDER, Map.of("order", "7"));
        waiting(instance);
        String wrong = id();
        send(instance, "delivery", "order.delivered", wrong, Map.of("carrier", "mistake")).statusCode(202);

        String key = id();
        String why = "The shop sent it for another order";
        setAside(tenant(), "oa.operate oa.inspect", instance, wrong, key, why).statusCode(403);
        setAside(tenant(), "oa.recover", instance, wrong, key, " ").statusCode(400);
        setAside(tenant(), "oa.recover", instance, wrong, key, "x".repeat(501)).statusCode(400);
        setAside(tenant(), "oa.recover", instance, wrong, "not a key", why).statusCode(400);
        as("operator", tenant(), "oa.recover").header("Idempotency-Key", key)
                .post("/operations/instances/" + instance + "/events/set-aside").then().statusCode(400);
        setAside("another-tenant", "oa.recover", instance, wrong, key, why).statusCode(404);
        setAside(tenant(), "oa.recover", instance, id(), key, why).statusCode(404);
        assertEquals(0, count("inbox.set_aside where event_id = ?", wrong));

        setAside(tenant(), "oa.recover", instance, wrong, key, why).statusCode(200).body("outcome", equalTo("event-set-aside"));
        setAside(tenant(), "oa.recover", instance, wrong, key, why).statusCode(200).body("outcome", equalTo("event-set-aside"));
        setAside(tenant(), "oa.recover", instance, wrong, key, "Another reason").statusCode(409);
        setAside(tenant(), "oa.recover", instance, wrong, id(), "Another reason").statusCode(200)
                .body("outcome", equalTo("already-set-aside"));
        as("operator", tenant(), "oa.inspect").get("/operations/instances/" + instance).then().statusCode(200)
                .body("events.received", equalTo(1)).body("events.unused", equalTo(0)).body("events.setAside", equalTo(1))
                .body("events.latestUnused", equalTo(List.of())).body("events.latestSetAside.id", equalTo(List.of(wrong)))
                .body("events.latestSetAside.setAsideBy", equalTo(List.of("operator")))
                .body("events.latestSetAside.reason", equalTo(List.of(why)));
        assertEquals(1, count("audit.event where instance_id = ? and event_type = 'operation.result' and attributes ->> 'event.id' = ?"
                + " and attributes ->> 'oa.outcome' = 'event-set-aside'", instance, wrong));

        send(instance, "delivery", "order.delivered", wrong, Map.of("carrier", "mistake")).statusCode(200);
        String payment = id();
        send(instance, "payment", "order.paid", payment, Map.of("order", "7", "amount", 50)).statusCode(202);
        until("the effect", () -> effects(tenant(), instance).equals(List.of("paid 50")));
        waiting(instance);
        setAside(tenant(), "oa.recover", instance, payment, id(), why).statusCode(409);
        send(instance, "delivery", "order.delivered", Map.of("carrier", "bike")).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(List.of("paid 50", "delivered by bike"), effects(tenant(), instance));
    }

    /** Whichever comes first: the step takes the event, or the operator sets it aside. */
    @Test
    void anEventIsSetAsideOrUsedButNotBoth() throws Exception {
        List<String> orders = startAll(40, ORDER, Map.of("order", "7"));
        Map<String, String> deliveries = new HashMap<>();
        for (String order : orders) {
            waiting(order);
            deliveries.put(order, id());
            send(order, "delivery", "order.delivered", deliveries.get(order), Map.of("carrier", "bike")).statusCode(202);
        }
        Map<String, Integer> answers = new ConcurrentHashMap<>();
        // The step for the delivery begins to wait after the payment.
        atTheSameTime(orders, 80, order -> send(order, "payment", "order.paid", Map.of("order", "7", "amount", 50)),
                order -> {
                    TimeUnit.MILLISECONDS.sleep(ThreadLocalRandom.current().nextInt(60));
                    answers.put(order, setAside(tenant(), "oa.recover", order, deliveries.get(order), id(), "A test").extract()
                            .statusCode());
                });
        for (String order : orders) {
            if (answers.get(order) == 409) {
                assertEquals(InstanceStatus.COMPLETED, end(tenant(), order));
                assertEquals(List.of("paid 50", "delivered by bike"), effects(tenant(), order));
            } else {
                assertEquals(200, answers.get(order));
                until("the payment", () -> effects(tenant(), order).equals(List.of("paid 50")));
                waiting(order);
                cancelInAnyCase(order);
                assertEquals(InstanceStatus.CANCELLED, end(tenant(), order));
                assertEquals(List.of("paid 50"), effects(tenant(), order));
            }
        }
    }

    @Test
    void nothingAnswersInATenantWithoutAnApprovedProducer() throws Exception {
        String other = "without-producer-" + UUID.randomUUID();
        String instance = start(other, PARCELS, Map.of("items", List.of("a"), "later", "PT5M", "first",
                Map.of("a", "PT5M")));
        until("the wait", () -> row(other, instance).status() == InstanceStatus.WAITING);
        as("shop", other, "oa.events.receive").contentType(StructuredEvent.CONTENT_TYPE)
                .body(JSON.writeValueAsString(event("parcel.arrived", id()))).post("/instances/" + instance + "/events/parcel")
                .then().statusCode(403);
        given().contentType("application/json").body(Map.of("type", "parcel.arrived")).post("/dev/lifecycle/events").then()
                .statusCode(202);
        aStepCanWaitForSeveralEvents(); // Time for an effect, which must not come.
        assertEquals(InstanceStatus.WAITING, row(other, instance).status());
        assertEquals(List.of(), effects(other, instance));
        cancelWorkflow(other, instance).statusCode(202);
        assertEquals(InstanceStatus.CANCELLED, end(other, instance));
    }
}
