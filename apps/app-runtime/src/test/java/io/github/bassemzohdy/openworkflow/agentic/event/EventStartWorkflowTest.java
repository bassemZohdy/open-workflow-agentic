package io.github.bassemzohdy.openworkflow.agentic.event;

import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanWorkflowSupport.decide;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanWorkflowSupport.step;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanWorkflowSupport.task;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.EventIngressSettings;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.JdbcEventInbox;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.StructuredEvent;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.HistoryEntry;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.Reconciler;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/** An approved producer sends events over HTTP, and real workflows start with them. */
@QuarkusTest
@TestProfile(EventStartWorkflowTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class EventStartWorkflowTest extends WorkflowApiSupport {

    private static final String ORDER = "event-test/order";
    private static final String CHECKS = "event-test/checks";
    private static final Subject INTAKE = new Subject(SubjectKind.SERVICE, "order-intake");
    private static final ObjectMapper JSON = new ObjectMapper();

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            String tenant = "event-starts-" + UUID.randomUUID();
            Map<String, String> settings = new HashMap<>(Map.of("agentic.events.delivery-interval", "PT1M",
                    "agentic.human.sweep-cron", "off", "agentic.human.wake-interval", "PT1M",
                    "agentic.reconciler.start-stale-after", "PT0.001S"));
            Map.of("tenant", tenant, "kind", "USER", "subject", "shop", "source", "urn:test:shop",
                    "types", "order.created,order.paid,order.delivered,document.checked", "definitions", ORDER + "," + CHECKS,
                    "correlations", "payment,delivery,legalCheck,financeCheck")
                    .forEach((key, value) -> settings.put("agentic.events.producers.shop." + key, value));
            start(settings, "order", tenant, "order.created", ORDER);
            start(settings, "order-elsewhere", tenant + "-elsewhere", "order.created", ORDER);
            start(settings, "document", tenant, "document.created", CHECKS);
            start(settings, "removed", tenant, "order.archived", "event-test/removed");
            settings.putAll(step("checks", tenant, CHECKS, "do/0/together/branch/2/person/do/0/ask", "alice"));
            return settings;
        }

        private static void start(Map<String, String> settings, String name, String tenant, String type, String definition) {
            Map.of("tenant", tenant, "kind", "USER", "subject", "shop", "source", "urn:test:shop", "type", type, "definition",
                    definition, "version", "1.0.0", "owner", INTAKE.id())
                    .forEach((key, value) -> settings.put("agentic.events.starts." + name + "." + key, value));
        }
    }

    @Inject EventIngressSettings settings;
    @Inject Reconciler reconciler;
    @Inject JdbcEventInbox inbox;

    private String tenant() {
        return settings.starts().get("order").tenant();
    }

    private static String event(String type, String id, Object data) throws Exception {
        return JSON.writeValueAsString(Map.of("specversion", "1.0", "source", "urn:test:shop", "id", id, "type", type,
                "data", data));
    }

    /** The data of an event that starts a workflow, whose effects go to this application. */
    private static Map<String, Object> order(String number) {
        return Map.of("order", number, "effectUrl", "http://localhost:" + RestAssured.port + "/dev/lifecycle/effects");
    }

    private ValidatableResponse create(String type, String id, Object data) throws Exception {
        return as("shop", tenant(), "oa.events.start").contentType(StructuredEvent.CONTENT_TYPE).body(event(type, id, data))
                .post("/events").then();
    }

    private String created(String type, String id, Object data) throws Exception {
        return create(type, id, data).statusCode(202).extract().path("instanceId");
    }

    private ValidatableResponse send(String instance, String step, String type, String id, Object data) throws Exception {
        return as("shop", tenant(), "oa.events.receive").contentType(StructuredEvent.CONTENT_TYPE).body(event(type, id, data))
                .post("/instances/" + instance + "/events/" + step).then();
    }

    private long instancesInTenant() throws SQLException {
        return count("task.instance where tenant = ?", tenant());
    }

    private void execute(String statements) throws SQLException {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute(statements);
        }
    }

    @Test
    void anEventStartsAWorkflowThatOtherEventsLetGoOn() throws Exception {
        String id = id();
        ValidatableResponse answer = create("order.created", id, order("7")).statusCode(202).body("id", equalTo(id))
                .body("outcome", equalTo("started"));
        String instance = answer.extract().path("instanceId");
        answer.header("Location", endsWith("/instances/" + instance));

        InstanceRecord row = row(tenant(), instance);
        assertEquals(INTAKE, row.owner());
        assertEquals(ORDER, row.definition().definitionId());
        assertEquals("7", row.input().get("order"));
        HistoryEntry first = instances.history(row.id()).getFirst();
        assertEquals("start.event", first.reason());
        assertEquals(new Subject(SubjectKind.USER, "shop"), first.actor());
        assertEquals(1, count("inbox.message where instance_id = ? and correlation_key = '(start)' and event_id = ?", instance, id));
        assertEquals(1, count("audit.event where instance_id = ? and event_type = 'event.started'", instance));

        send(instance, "payment", "order.paid", id(), Map.of("order", "7", "amount", 50)).statusCode(202);
        send(instance, "delivery", "order.delivered", id(), Map.of("carrier", "bike")).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(List.of("paid 50", "delivered by bike"), effects(tenant(), instance));

        create("order.created", id, order("7")).statusCode(200).body("instanceId", equalTo(instance));
        create("order.created", id, order("8")).statusCode(409);
        assertNotEquals(instance, created("order.created", id(), order("7")), "another event is another order");
    }

    @Test
    void anEventThatComesOftenStartsOneWorkflow() throws Exception {
        String id = id();
        int senders = 12;
        CyclicBarrier together = new CyclicBarrier(senders);
        List<Future<ValidatableResponse>> answers = new ArrayList<>();
        try (ExecutorService shop = Executors.newFixedThreadPool(senders)) {
            for (int i = 0; i < senders; i++) {
                answers.add(shop.submit(() -> {
                    together.await();
                    return create("order.created", id, order("7"));
                }));
            }
        }
        List<Integer> status = new ArrayList<>();
        List<String> started = new ArrayList<>();
        for (Future<ValidatableResponse> answer : answers) {
            status.add(answer.get().extract().statusCode());
            started.add(answer.get().extract().path("instanceId"));
        }
        assertEquals(1, status.stream().filter(code -> code == 202).count(), status.toString());
        assertEquals(senders - 1, status.stream().filter(code -> code == 200).count(), status.toString());
        assertEquals(1, started.stream().distinct().count(), started.toString());
        assertEquals(1, count("inbox.message where event_id = ?", id));
        assertEquals(1, instances.history(Ulid.parse(started.getFirst())).stream()
                .filter(entry -> entry.reason().equals("start.event")).count());
    }

    /** No person asked for this workflow, so nobody has to stay away from its questions. */
    @Test
    void aPersonCanDecideInAWorkflowThatAnEventStarted() throws Exception {
        String instance = created("document.created", id(), order("7"));
        decide("alice", tenant(), task("alice", tenant(), instance), "APPROVE").statusCode(200);
        send(instance, "legalCheck", "document.checked", id(), Map.of("result", "fine")).statusCode(202);
        send(instance, "financeCheck", "document.checked", id(), Map.of("result", "paid")).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(List.of("finance paid", "legal fine", "person APPROVE"),
                effects(tenant(), instance).stream().sorted().toList());
    }

    @Test
    void theEventAndItsWorkflowAreStoredTogetherOrNotAtAll() throws Exception {
        String id = id();
        long before = instancesInTenant();
        execute("""
                create function inbox.no_start() returns trigger language plpgsql as $$ begin
                  raise exception 'stopped by the test';
                end $$;
                create trigger no_start before insert on inbox.message for each row when (new.event_id = '%s')
                  execute function inbox.no_start()""".formatted(id));
        try {
            create("order.created", id, order("7")).statusCode(503);
        } finally {
            execute("drop function inbox.no_start() cascade");
        }
        assertEquals(before, instancesInTenant());
        create("order.created", id, order("7")).statusCode(202);
        assertEquals(before + 1, instancesInTenant());
    }

    /** As after a crash right after both were stored: the workflow exists, and nobody has started it. */
    @Test
    void anInterruptedStartIsFinishedAndTheEventFindsItsWorkflow() throws Exception {
        String id = id();
        execute("""
                create function task.no_launch() returns trigger language plpgsql as $$ begin
                  if new.idempotency_key = (select i.idempotency_key from task.instance i join inbox.message m
                      on m.instance_id = i.id where m.event_id = '%s') then raise exception 'stopped by the test'; end if;
                  return new;
                end $$;
                create trigger no_launch before update on task.instance for each row execute function task.no_launch()
                """.formatted(id));
        try {
            create("order.created", id, order("7")).statusCode(503);
        } finally {
            execute("drop function task.no_launch() cascade");
        }
        String instance = create("order.created", id, order("7")).statusCode(200).extract().path("instanceId");
        assertEquals(InstanceStatus.STARTING, row(tenant(), instance).status(), "a repeat only finds it");

        reconciler.reconcileOnce();
        send(instance, "payment", "order.paid", id(), Map.of("order", "7", "amount", 50)).statusCode(202);
        send(instance, "delivery", "order.delivered", id(), Map.of("carrier", "bike")).statusCode(202);
        assertEquals(InstanceStatus.COMPLETED, end(tenant(), instance));
        assertEquals(List.of("paid 50", "delivered by bike"), effects(tenant(), instance));
        create("order.created", id, order("7")).statusCode(200).body("instanceId", equalTo(instance));
    }

    @Test
    void anEventHasOneUse() throws Exception {
        String start = id();
        String instance = created("order.created", start, order("7"));
        send(instance, "payment", "order.created", start, order("7")).statusCode(409);

        String answer = id();
        send(instance, "payment", "order.created", answer, order("7")).statusCode(202);
        long before = instancesInTenant();
        create("order.created", answer, order("7")).statusCode(409);
        assertEquals(before, instancesInTenant());
    }

    @Test
    void theSameEventOfAnotherTenantIsAnotherEvent() throws Exception {
        String id = id();
        String instance = created("order.created", id, order("7"));
        String elsewhere = settings.starts().get("order-elsewhere").tenant();
        for (int status : List.of(202, 200)) {
            String other = as("shop", elsewhere, "oa.events.start").contentType(StructuredEvent.CONTENT_TYPE)
                    .body(event("order.created", id, order("7"))).post("/events").then().statusCode(status).extract()
                    .path("instanceId");
            assertNotEquals(instance, other);
        }
        assertEquals(1, count("task.instance where tenant = ?", elsewhere));
    }

    @Test
    void anEventIsKnownLongAfterItsContentIsGone() throws Exception {
        String id = id();
        String instance = created("order.created", id, order("7"));
        execute("update inbox.message set retain_until = clock_timestamp() - interval '1 hour' where event_id = '" + id + "'");
        inbox.redactExpired(Duration.ZERO, 10_000);
        assertEquals(1, count("inbox.message where event_id = ? and data_json = 'null'", id));
        create("order.created", id, order("7")).statusCode(200).body("instanceId", equalTo(instance));
        create("order.created", id, order("8")).statusCode(409);

        inbox.purgeExpired(Duration.ZERO, 10_000);
        assertEquals(0, count("inbox.message where event_id = ?", id));
        create("order.created", id, order("7")).statusCode(200).body("instanceId", equalTo(instance));
        create("order.created", id, order("8")).statusCode(409);
    }

    @Test
    void nothingElseStartsAWorkflow() throws Exception {
        long before = instancesInTenant();
        String body = event("order.created", id(), order("7"));
        given().header("X-Tenant", tenant()).header("X-Subject", "shop").header("X-Scopes", "oa.events.start")
                .contentType(StructuredEvent.CONTENT_TYPE).body(body).post("/events").then().statusCode(401);
        as("shop", tenant(), "oa.events.receive oa.operate").contentType(StructuredEvent.CONTENT_TYPE).body(body)
                .post("/events").then().statusCode(403);
        as("mallory", tenant(), "oa.events.start").contentType(StructuredEvent.CONTENT_TYPE).body(body).post("/events").then()
                .statusCode(403);
        as("shop", "another-tenant", "oa.events.start").contentType(StructuredEvent.CONTENT_TYPE).body(body).post("/events")
                .then().statusCode(403);
        as("shop", tenant(), "oa.events.start").body(body).post("/events").then().statusCode(415);
        create("order.paid", id(), order("7")).statusCode(403);
        create("order.created", id(), List.of(order("7"))).statusCode(400);
        assertEquals(before, instancesInTenant());
        assertEquals(0, count("task.instance where tenant = 'another-tenant'"));

        String id = id();
        create("order.archived", id, order("7")).statusCode(503);
        assertEquals(0, count("inbox.message where event_id = ?", id), "the event can be sent again after the deployment");
        assertEquals(before, instancesInTenant());
        assertTrue(count("audit.event where event_type = 'event.start.denied' and tenant_id = ?", tenant()) >= 2);
    }
}
