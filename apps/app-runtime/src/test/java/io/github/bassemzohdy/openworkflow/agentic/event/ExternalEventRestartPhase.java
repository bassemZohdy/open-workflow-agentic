package io.github.bassemzohdy.openworkflow.agentic.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.StructuredEvent;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/**
 * The two lives of the application for {@link ExternalEventRestartTest}, each in its own process on the same database. The
 * first one ends in a crash.
 */
@QuarkusTest
@TestProfile(ExternalEventRestartPhase.Profile.class)
@QuarkusTestResource(value = RestartRun.Idp.class, restrictToAnnotatedClass = true)
class ExternalEventRestartPhase extends WorkflowApiSupport {

    static final int CROWD = 24;
    /** So many workflows are started by events while the application crashes. */
    private static final int CREATED = 16;
    private static final String TENANT = "event-restart";
    private static final String ORDER = "event-test/order";
    private static final String PARCELS = "event-test/parcels";
    private static final String CONTRACT = "event-test/contract";
    private static final String CHECKS = "event-test/checks";
    private static final String READINGS = "event-test/readings";
    private static final String PEAK = "event-test/peak";
    private static final String SINGLE = "event-test/single";
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Where the database stops what the platform does with an event. */
    private enum Point {
        /** The event is in the inbox, and no step has it. */
        RECEIVED("signal", "insert", "true", false),
        /** Its step has taken it. */
        TAKEN("task_claim", "insert", "true", false),
        /** This process owns the step. */
        OWNED("delivery", "update", "new.state = 'DISPATCHED'", false),
        /** The engine has the event, and records the completed step. */
        HANDED_OVER("checkpoint_receipt", "insert", "true", true),
        /** The step is recorded. The workflow goes on only after the confirmation. */
        RECORDED("delivery", "update", "new.state = 'ACKNOWLEDGED'", true);

        private final String table;
        private final String change;
        private final String condition;
        /** Whether the platform gets no answer. A failure here would stop all workflows. */
        private final boolean silent;

        Point(String table, String change, String condition, boolean silent) {
            this.table = table;
            this.change = change;
            this.condition = condition;
            this.silent = silent;
        }
    }

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = RestartRun.settings();
            settings.putAll(Map.of("agentic.reconciler.enabled", "true", "agentic.reconciler.interval", "PT1S",
                    "agentic.human.sweep-cron", "off"));
            Map.of("tenant", TENANT, "kind", "USER", "subject", "shop", "source", source("shop"), "type", "order.created",
                    "definition", ORDER, "version", "1.0.0", "owner", "order-intake")
                    .forEach((key, value) -> settings.put("agentic.events.starts.order." + key, value));
            settings.put("agentic.reconciler.start-stale-after", "PT1S");
            for (String shop : RestartRun.isFirstLife() ? List.of("shop", "former") : List.of("shop")) {
                Map.of("tenant", TENANT, "kind", "USER", "subject", shop, "source", source(shop),
                        "types", "order.paid,order.delivered,parcel.arrived,contract.signed,contract.paid,document.checked,"
                                + "meter.read,meter.corrected,day.opened,day.closed",
                        "definitions", String.join(",", ORDER, PARCELS, CONTRACT, CHECKS, READINGS, PEAK, SINGLE),
                        "correlations", "payment,delivery,parcel,contract,legalCheck,financeCheck,readings")
                        .forEach((key, value) -> settings.put("agentic.events.producers." + shop + "." + key, value));
            }
            return settings;
        }
    }

    private static String source(String shop) {
        return "urn:test:" + shop;
    }

    private static ValidatableResponse send(String shop, String instance, String step, String type,
                                             Map<String, ?> data) throws Exception {
        // A producer that got no answer sends the same event again, with the same id. Each process orders a map its own way.
        String event = JSON.writeValueAsString(Map.of("specversion", "1.0", "source", source(shop), "id",
                instance + " " + type + " " + new TreeMap<>(data), "type", type, "data", data));
        return as(shop, TENANT, "oa.events.receive").contentType(StructuredEvent.CONTENT_TYPE).body(event)
                .post("/instances/" + instance + "/events/" + step).then();
    }

    private static ValidatableResponse create(int number) throws Exception {
        String event = JSON.writeValueAsString(Map.of("specversion", "1.0", "source", source("shop"), "id", "created " + number,
                "type", "order.created", "data", Map.of("order", "7", "number", number,
                        "effectUrl", "http://localhost:" + RestAssured.port + "/dev/lifecycle/effects")));
        return as("shop", TENANT, "oa.events.start").contentType(StructuredEvent.CONTENT_TYPE).body(event).post("/events")
                .then();
    }

    private static String order() throws Exception {
        return start(TENANT, ORDER, Map.of("order", "7"));
    }

    private static ValidatableResponse pay(String shop, String order, int amount) throws Exception {
        return send(shop, order, "payment", "order.paid", Map.of("order", "7", "amount", amount));
    }

    private static ValidatableResponse deliver(String order) throws Exception {
        return send("shop", order, "delivery", "order.delivered", Map.of("carrier", "bike"));
    }

    private static ValidatableResponse parcel(String parcels, int number) throws Exception {
        return send("shop", parcels, "parcel", "parcel.arrived", Map.of("parcel", "" + number));
    }

    private static ValidatableResponse check(String checks, String step, String result) throws Exception {
        return send("shop", checks, step, "document.checked", Map.of("result", result));
    }

    private static ValidatableResponse read(String shop, String readings, int value) throws Exception {
        return send(shop, readings, "readings", "meter.read", Map.of("meter", "m1", "value", value));
    }

    private static ValidatableResponse close(String readings) throws Exception {
        return send("shop", readings, "readings", "day.closed", Map.of());
    }

    /** A step that has collected these events, and waits for more. */
    private String collected(String... shops) throws Exception {
        return collect(start(TENANT, READINGS, Map.of("meter", "m1", "first", "PT5M", "later", "PT5M")), shops);
    }

    private String collect(String readings, String... shops) throws Exception {
        for (int i = 0; i < shops.length; i++) {
            read(shops[i], readings, i + 1).statusCode(202);
        }
        until("the collection", () -> count("inbox.delivery where state = 'REGISTERED' and instance_id = ?", readings)
                == shops.length);
        return readings;
    }

    private void execute(String statement) throws SQLException {
        try (var connection = dataSource.getConnection(); var execution = connection.createStatement()) {
            execution.execute(statement);
        }
    }

    private void prepareStops() throws SQLException {
        execute("""
                create table inbox.test_stops (instance_id text, point text, reached text);
                create function inbox.test_stop() returns trigger language plpgsql as $$
                declare stop inbox.test_stops;
                begin
                  select * into stop from inbox.test_stops s where s.instance_id = new.instance_id and s.point = tg_argv[0];
                  if found then
                    perform nextval(stop.reached);
                    if tg_argv[1] = 'true' then perform pg_sleep(120); end if;
                    raise exception 'stopped by the test';
                  end if;
                  return new;
                end $$""");
        for (Point point : Point.values()) {
            execute("""
                    create trigger test_%1$s before %2$s on inbox.%3$s for each row when (%4$s)
                      execute function inbox.test_stop('%1$s', '%5$s')""".formatted(point, point.change, point.table,
                    point.condition, point.silent));
        }
    }

    /** Sends an event that gets to this point and no further. Each of these workflows is stopped once. */
    private void stop(Point point, String instance, Callable<ValidatableResponse> event) throws Exception {
        String reached = "inbox.test_" + instance.toLowerCase(Locale.ROOT);
        execute("create sequence " + reached);
        execute("insert into inbox.test_stops values ('%s', '%s', '%s')".formatted(instance, point, reached));
        event.call().statusCode(202);
        until(point + " of " + instance, () -> count(reached + " where is_called") == 1);
    }

    @Test
    void receiveAndCrash() throws Exception {
        Properties known = new Properties();
        // Of three parcels only the first one has arrived.
        String parcels = start(TENANT, PARCELS, Map.of("items", List.of("a", "b", "c"), "later", "PT5M", "first",
                Map.of("a", "PT5M", "b", "PT5M", "c", "PT5M")));
        parcel(parcels, 1).statusCode(202);
        until("the first parcel", () -> effects(TENANT, parcels).equals(List.of("a 1")));
        known.put("parcels", parcels);
        // The event for a later step is already there.
        String early = order();
        deliver(early).statusCode(202);
        known.put("early", early);
        // A run of the step took the first of two events and gave up. The next one has it now.
        String half = start(TENANT, CONTRACT, Map.of("first", "PT3S", "later", "PT5M"));
        send("shop", half, "contract", "contract.signed", Map.of("by", "alice")).statusCode(202);
        until("the next run", () -> count("inbox.delivery where state = 'EXPIRED' and instance_id = ?", half) == 1
                && count("inbox.delivery where state = 'REGISTERED' and instance_id = ?", half) == 1);
        known.put("half", half);

        known.put("collecting", collected("shop", "former", "shop"));
        // The inbox got the first one back, like that of a producer that was not approved for a while.
        String peak = collect(start(TENANT, PEAK, Map.of("most", 10)), "shop", "shop");
        execute("delete from inbox.signal where instance_id = '" + peak + "' and event_id like '%value=1}'");
        assertEquals(1, count("inbox.signal where instance_id = ?", peak));
        known.put("peak", peak);
        // Of two parallel steps one has carried out its event.
        String checks = start(TENANT, CHECKS, Map.of());
        check(checks, "legalCheck", "fine").statusCode(202);
        until("the first check", () -> effects(TENANT, checks).equals(List.of("legal fine")));
        known.put("checks", checks);

        // A loop has handled two events. The crash comes with the third one.
        for (Point point : List.of(Point.OWNED, Point.HANDED_OVER)) {
            String single = start(TENANT, SINGLE, Map.of());
            read("shop", single, 1).statusCode(202);
            read("shop", single, 2).statusCode(202);
            until("the second event", () -> effects(TENANT, single).equals(List.of("1", "2")));
            until("the next round", () -> row(TENANT, single).status() == InstanceStatus.WAITING);
            known.put("single " + point, single);
        }

        prepareStops();
        for (Point point : List.of(Point.OWNED, Point.HANDED_OVER)) {
            String single = known.getProperty("single " + point);
            stop(point, single, () -> read("shop", single, 3));
        }
        stop(Point.TAKEN, checks, () -> check(checks, "financeCheck", "paid"));
        String withdrawn = order();
        stop(Point.OWNED, withdrawn, () -> pay("former", withdrawn, 60));
        known.put("withdrawn", withdrawn);
        for (Point point : List.of(Point.OWNED, Point.HANDED_OVER)) {
            String readings = collected("shop", "shop");
            stop(point, readings, () -> close(readings));
            known.put("collected " + point, readings);
        }
        for (Point point : Point.values()) {
            String stopped = order();
            stop(point, stopped, () -> pay("shop", stopped, 50));
            known.put(point.name(), stopped);
        }

        List<String> crowd = new ArrayList<>();
        for (int i = 0; i < CROWD; i++) {
            crowd.add(order());
        }
        known.put("crowd", String.join(",", crowd));
        RestartRun.tell(known);
        // In the middle of many events: some have their effect, some are on their way, some have not been received.
        try (ExecutorService shop = Executors.newFixedThreadPool(4)) {
            for (int i = 0; i < CROWD; i++) {
                String instance = crowd.get(i);
                int number = i;
                shop.submit(() -> pay("shop", instance, 50));
                if (number < CREATED) {
                    shop.submit(() -> create(number));
                }
            }
            until("the first ones", () -> count("inbox.checkpoint_receipt where instance_id = any (?)",
                    (Object) crowd.toArray(String[]::new)) >= 3
                    && count("inbox.message where correlation_key = '(start)'") >= 2);
            RestartRun.crash(known);
        }
        fail("the process must have ended");
    }

    @Test
    void continueAfterTheCrash() throws Exception {
        Properties known = RestartRun.known();
        List<String> orders = new ArrayList<>();
        for (Point point : Point.values()) {
            String stopped = known.getProperty(point.name());
            until("the effect of the event that was " + point, () -> effects(TENANT, stopped).equals(List.of("paid 50")));
            orders.add(stopped);
        }
        // The shop got no answer for some of its events, so it sends all of them again.
        for (String instance : known.getProperty("crowd").split(",")) {
            int status = pay("shop", instance, 50).extract().statusCode();
            assertTrue(status == 202 || status == 200, instance + " " + status);
            orders.add(instance);
        }
        for (String instance : orders) {
            deliver(instance).statusCode(202);
        }
        assertTrue(count("inbox.message where correlation_key = '(start)'") >= 2, "the crash came in the middle of the starts");
        List<String> created = new ArrayList<>();
        for (int number = 0; number < CREATED; number++) {
            ValidatableResponse answer = create(number);
            int status = answer.extract().statusCode();
            assertTrue(status == 202 || status == 200, "start " + number + " " + status);
            created.add(answer.extract().path("instanceId"));
        }
        for (String instance : created) {
            pay("shop", instance, 50).statusCode(202);
            deliver(instance).statusCode(202);
        }
        for (String instance : created) {
            assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
            assertEquals(List.of("paid 50", "delivered by bike"), effects(TENANT, instance));
        }
        assertEquals(CREATED, created.stream().distinct().count());
        assertEquals(CREATED, count("inbox.message where correlation_key = '(start)'"));
        assertEquals(CREATED, count("task.instance where owner_id = 'order-intake'"), "every event has one workflow");

        String early = known.getProperty("early");
        pay("shop", early, 50).statusCode(202);
        orders.add(early);
        for (String instance : orders) {
            assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
            assertEquals(2, count("inbox.message where instance_id = ?", instance));
            assertEquals(2, count("inbox.checkpoint_receipt where instance_id = ?", instance));
        }
        assertEquals(List.of("paid 50", "delivered by bike"), effects(TENANT, early));

        String parcels = known.getProperty("parcels");
        parcel(parcels, 1).statusCode(200);
        parcel(parcels, 2).statusCode(202);
        parcel(parcels, 3).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, parcels));
        assertEquals(List.of("b 2", "c 3"), effects(TENANT, parcels), "the first one was carried out before the crash");

        String checks = known.getProperty("checks");
        until("the other check", () -> effects(TENANT, checks).equals(List.of("finance paid")));

        String half = known.getProperty("half");
        send("shop", half, "contract", "contract.paid", Map.of("by", "bob")).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, half));
        assertEquals(List.of("alice and bob"), effects(TENANT, half));

        for (Point point : List.of(Point.OWNED, Point.HANDED_OVER)) {
            String readings = known.getProperty("collected " + point);
            assertEquals(InstanceStatus.COMPLETED, end(TENANT, readings));
            assertEquals(List.of("[1,2]"), effects(TENANT, readings));
        }
        for (Point point : List.of(Point.OWNED, Point.HANDED_OVER)) {
            String single = known.getProperty("single " + point);
            read("shop", single, 4).statusCode(202);
            close(single).statusCode(202);
            assertEquals(InstanceStatus.COMPLETED, end(TENANT, single));
            assertEquals(List.of("3", "4", "closed"), effects(TENANT, single), "the others were carried out before the crash");
        }
        // What the former producer sent is no part of the collection any more.
        String collecting = known.getProperty("collecting");
        read("shop", collecting, 4).statusCode(202);
        close(collecting).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, collecting));
        assertEquals(List.of("[1,3,4]"), effects(TENANT, collecting));

        // The condition has to see the events in the order of their receipt, although the step took the second one first.
        String peak = known.getProperty("peak");
        until("both events", () -> count("inbox.signal where instance_id = ?", peak) == 2);
        assertEquals(List.of(), effects(TENANT, peak));
        read("shop", peak, 0).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, peak));
        assertEquals(List.of("[1,2,0]"), effects(TENANT, peak));

        // The former producer is no longer approved, so its event must not have an effect any more.
        String withdrawn = known.getProperty("withdrawn");
        pay("shop", withdrawn, 70).statusCode(202);
        deliver(withdrawn).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, withdrawn));
        assertEquals(List.of("paid 70", "delivered by bike"), effects(TENANT, withdrawn));
        assertEquals(1, count("inbox.message m where instance_id = ? and not exists (select 1 from inbox.signal s "
                + "where (s.tenant, s.source, s.event_id) = (m.tenant, m.source, m.event_id))", withdrawn));

        // The wait for the collected event of the former producer stays, but nothing belongs to it.
        until("the last confirmation", () -> count("inbox.delivery d join inbox.signal s using (tenant, instance_id, wait_key) "
                + "where d.state in ('REGISTERED', 'DISPATCHED')") == 0);
        assertEquals(1, count("inbox.delivery where state in ('REGISTERED', 'DISPATCHED')"));
    }
}
