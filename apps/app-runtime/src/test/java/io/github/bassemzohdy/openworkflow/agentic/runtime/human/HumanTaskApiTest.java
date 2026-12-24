package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.event.HumanDecisionWake;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.JdbcInboxDispatch;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.DelegationGrants;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.testkit.acceptance.Acceptance;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * Human tasks over HTTP, with everything that decides being what ships: tokens are verified, bob starts real instances
 * through the instance API under a real delegation grant, the shipped policy answers, and PostgreSQL and the audit trail
 * keep the result. The issuer is a test double, and the test registers the workflow wait and opens its task, because no
 * listener does that yet (docs/human-tasks.md).
 */
@QuarkusTest
@TestProfile(HumanTaskApiTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class HumanTaskApiTest {

    /** Three tenants of this run, each with its own approved step for the same workflow. */
    public static class Profile implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {
            String run = UUID.randomUUID().toString();
            Map<String, String> settings = new HashMap<>(Map.of("agentic.human.sweep-cron", "off"));
            Map.of("held", Map.of("risk-tier", "HIGH", "assignee", "alice", "escalation-path", "bob,carol"),
                    "open", Map.of("risk-tier", "HIGH"),
                    "routine", Map.of("risk-tier", "LOW", "separation", "NONE", "assignee", "bob")).forEach((name, own) -> {
                        Map<String, String> step = new HashMap<>(Map.of("tenant", "human-" + name + "-" + run,
                                "definition", "agentic/lifecycle-probe", "definition-version", "0.1.0",
                                "position", "do/1/awaitDecision", "title", "Approve the report",
                                "instructions", "Read the private report first.", "policy-id", "risk-policy",
                                "policy-version", "7"));
                        step.putAll(own);
                        step.forEach((key, value) -> settings.put("agentic.human.steps." + name + "." + key, value));
                    });
            return settings;
        }
    }

    private static final Subject BOB = new Subject(SubjectKind.USER, "bob");
    private static final Subject AGENT = new Subject(SubjectKind.AGENT, "research-agent");
    private static final String DECIDE = "human-task:decide";
    private static final String ROUTE = "human-task:route";
    private static final String CANCEL = "human-task:cancel";
    private static final String EVERYTHING = DECIDE + " " + ROUTE + " " + CANCEL;

    @Inject
    HumanTaskSettings settings;

    @Inject
    HumanTaskLifecycle lifecycle;

    @Inject
    InstanceStore instances;

    @Inject
    JdbcInboxDispatch waits;

    @Inject
    DelegationGrants grants;

    @Inject
    DataSource dataSource;

    // ---- callers ---------------------------------------------------------------------------------------------------

    private static String token(String subject, String tenant, String scopes, Map<String, Object> more) throws Exception {
        Map<String, Object> claims = FakeIdpResource.idp().baseClaims(subject, FakeIdpResource.AUDIENCE,
                Duration.ofMinutes(5));
        claims.put("tenant", tenant);
        claims.put("scope", scopes);
        claims.putAll(more);
        return FakeIdpResource.idp().signClaims(claims);
    }

    private static String token(String subject, String tenant, String scopes) throws Exception {
        return token(subject, tenant, scopes, Map.of());
    }

    private static RequestSpecification as(String token) {
        return given().auth().oauth2(token).contentType("application/json");
    }

    private static String id() {
        return UlidGenerator.shared().next().value();
    }

    private static ValidatableResponse decide(RequestSpecification caller, String task, String id, long version,
                                              String outcome) {
        return caller.body(Map.of("decisionId", id, "expectedVersion", version, "outcome", outcome, "comment",
                "a private comment")).post("/human-tasks/" + task + "/decision").then();
    }

    private static ValidatableResponse act(RequestSpecification caller, String task, String id, long version, String action,
                                           String assignee) {
        Map<String, Object> body = new HashMap<>(Map.of("requestId", id, "expectedVersion", version, "action", action));
        if (assignee != null) {
            body.put("assignee", assignee);
        }
        return caller.body(body).post("/human-tasks/" + task + "/actions").then();
    }

    // ---- work that needs a person ----------------------------------------------------------------------------------

    private String tenant(String step) {
        return settings.steps().get(step).tenant();
    }

    /** Bob starts the workflow of this step's tenant for his agent. It waits, and its approved human task is opened. */
    private RetainedHumanTask waiting(String step) throws Exception {
        String tenant = tenant(step);
        String grant = grants.grant(tenant, BOB, BOB, AGENT, Set.of("cases:read"), Instant.now().plusSeconds(3_600), null)
                .id().value();
        String instance = as(token("bob", tenant, "oa.operate")).body(Map.of("definitionId", "agentic/lifecycle-probe",
                "definitionVersion", "0.1.0", "idempotencyKey", id(), "delegationGrantId", grant, "input",
                Map.of("effectUrl", "http://localhost:" + RestAssured.port + "/dev/lifecycle/effects", "mode", "ok")))
                .post("/instances").then().statusCode(202).extract().path("id");
        InstanceRecord started = instances.find(tenant, Ulid.parse(instance)).orElseThrow();
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (started.status() != InstanceStatus.WAITING) {
            assertTrue(System.nanoTime() < limit, "the workflow did not reach its wait: " + started.status());
            Thread.sleep(50);
            started = instances.find(tenant, started.id()).orElseThrow();
        }
        InboxWait wait = new InboxWait(tenant, started.id(), "human-api-test", started.engineInstanceId(), "agentic",
                "lifecycle-probe", "0.1.0", "do/1/awaitDecision", 1,
                HumanDecisionWake.route(UlidGenerator.shared().next()), HumanDecisionWake.TYPE, "0".repeat(64),
                Duration.ofHours(1));
        waits.register(wait);
        return lifecycle.open(wait);
    }

    private long count(String sql, String value) throws Exception {
        try (var connection = dataSource.getConnection(); var select = connection.prepareStatement(
                "select count(*) from " + sql)) {
            select.setString(1, value);
            try (var row = select.executeQuery()) {
                row.next();
                return row.getLong(1);
            }
        }
    }

    /** Refused requests leave the task as it was opened: no decision, no wake-up and nobody else holding it. */
    private void assertUntouched(RetainedHumanTask task) throws Exception {
        assertEquals(1, count("human.transition where task_id = ?", task.id().value()));
        assertEquals(1, count("human.task where version = 0 and task_id = ?", task.id().value()));
        assertEquals(0, count("human.decision where task_id = ?", task.id().value()));
        assertEquals(0, count("inbox.signal where instance_id = ?", task.instanceId().value()));
    }

    private long denials(RetainedHumanTask task) throws Exception {
        return count("audit.event where event_type = 'policy.decision' and attributes ->> 'policy.outcome' = 'DENY' "
                + "and resource_id like 'human-task:' || ? || ':%'", task.id().value());
    }

    // ---- T02 -------------------------------------------------------------------------------------------------------

    /**
     * Bob started the work and his agent did it. With every scope there is, neither can approve it, take it or be given
     * it, however they present themselves. Alice, who holds the task, can.
     */
    @Test
    @Acceptance(value = "T02", requirements = {"M05", "M11"})
    void whoeverStartedTheWorkOrDidItCannotApproveIt() throws Exception {
        RetainedHumanTask held = waiting("held");
        RetainedHumanTask open = waiting("open");
        assertEquals(BOB, held.initiator(), "from the verified start request");
        assertEquals(AGENT, held.agent(), "from the grant the instance runs under");

        for (RetainedHumanTask task : List.of(held, open)) {
            String tenant = task.tenant();
            String id = task.id().value();
            List<String> forbidden = List.of(
                    token("bob", tenant, EVERYTHING),
                    token(AGENT.id(), tenant, EVERYTHING, Map.of("sub_kind", "AGENT")),
                    token(AGENT.id(), tenant, EVERYTHING));
            for (String caller : forbidden) {
                decide(as(caller), id, id(), 0, "APPROVE").statusCode(403).contentType("application/problem+json");
                decide(as(caller).header("X-Subject", "alice").header("X-Tenant", tenant), id, id(), 0, "APPROVE")
                        .statusCode(403);
                act(as(caller), id, id(), 0, task == open ? "CLAIM" : "ESCALATE", null).statusCode(403);
                act(as(caller), id, id(), 0, task == open ? "ASSIGN" : "REASSIGN", "alice").statusCode(403);
            }
            // The user's authority in the agent's hands is still the agent.
            decide(as(token("bob", tenant, EVERYTHING, Map.of("act", Map.of("sub", AGENT.id())))), id, id(), 0, "APPROVE")
                    .statusCode(401);
            decide(as(token("alice", tenant, EVERYTHING, Map.of("act", Map.of("sub", AGENT.id())))), id, id(), 0, "APPROVE")
                    .statusCode(401);
            // Nor does a colleague get the task to them.
            for (String target : List.of("bob", AGENT.id())) {
                act(as(token("carol", tenant, EVERYTHING)), id, id(), 0, task == open ? "ASSIGN" : "REASSIGN", target)
                        .statusCode(403);
                if (task == held) {
                    act(as(token("alice", tenant, EVERYTHING)), id, id(), 0, "DELEGATE", target).statusCode(403);
                }
            }
            assertUntouched(task);
            assertTrue(denials(task) >= 9, "refusals by the enforcement point are audited: " + denials(task));
        }

        String decision = id();
        String alice = token("alice", held.tenant(), DECIDE);
        decide(as(alice), held.id().value(), decision, 0, "APPROVE").statusCode(200)
                .body("result", equalTo("APPROVED")).body("status", equalTo("COMPLETED")).body("version", equalTo(1))
                .body("assignee", equalTo("alice")).body("replayed", equalTo(false));
        decide(as(alice), held.id().value(), decision, 0, "APPROVE").statusCode(200).body("replayed", equalTo(true));
        decide(as(alice), held.id().value(), decision, 0, "REJECT").statusCode(409);
        assertEquals(1, count("human.decision where actor_id = 'alice' and task_id = ?", held.id().value()));
        assertEquals(1, count("human.pending where wake_state = 'BLOCKED' and decision_id = ?", decision));
        assertEquals(1, count("audit.event where event_type = 'human.decision.recorded' and actor_id = 'alice' "
                + "and event_id = ?", decision));
    }

    /** Assignment, delegation, reassignment, escalation, rejection and withdrawal, each one durable and audited. */
    @Test
    @Acceptance(value = "T02", requirements = {"M05"})
    void everyStepOfATaskIsAuthorizedRecordedAndAudited() throws Exception {
        RetainedHumanTask task = waiting("held");
        String id = task.id().value();
        String router = token("dave", task.tenant(), ROUTE);
        String repeated = id();
        act(as(router), id, repeated, 0, "REASSIGN", "erin").statusCode(200).body("status", equalTo("IN_PROGRESS"))
                .body("result", equalTo("REASSIGNED")).body("assignee", equalTo("erin")).body("version", equalTo(1));
        act(as(router), id, repeated, 0, "REASSIGN", "erin").statusCode(200).body("replayed", equalTo(true));
        act(as(router), id, id(), 0, "REASSIGN", "alice").statusCode(409);
        act(as(router), id, id(), 1, "DELEGATE", "alice").statusCode(403);
        act(as(token("erin", task.tenant(), ROUTE)), id, id(), 1, "DELEGATE", "alice").statusCode(200);
        // Bob is first on the approved path, but it is his work, so the task goes to carol.
        act(as(router), id, id(), 2, "ESCALATE", null).statusCode(200).body("assignee", equalTo("carol"));
        decide(as(token("alice", task.tenant(), DECIDE)), id, id(), 3, "APPROVE").statusCode(403);
        decide(as(token("carol", task.tenant(), DECIDE)), id, id(), 3, "REJECT").statusCode(200)
                .body("result", equalTo("REJECTED"));

        List<Map<String, Object>> history = as(router).get("/human-tasks/" + id + "/history").then().statusCode(200)
                .body("nextCursor", nullValue()).extract().path("items");
        List<String> kinds = new ArrayList<>();
        for (Map<String, Object> entry : history) {
            kinds.add((String) entry.get("kind"));
            String actor = (String) ((Map<?, ?>) entry.get("actor")).get("id");
            assertEquals(1, count("audit.event where resource_type = 'human-task' and actor_id = '" + actor
                    + "' and resource_id = '" + id + "' and event_id = ?", (String) entry.get("auditEventId")));
        }
        assertEquals(List.of("OPENED", "REASSIGNED", "DELEGATED", "ESCALATED", "REJECTED"), kinds);
        assertEquals(Map.of("id", "human-tasks.act", "version", "2026-12-24.1"), history.getLast().get("policy"));

        RetainedHumanTask withdrawn = waiting("open");
        act(as(token("carol", withdrawn.tenant(), ROUTE)), withdrawn.id().value(), id(), 0, "CLAIM", null).statusCode(200)
                .body("assignee", equalTo("carol"));
        // The initiator may not decide, but withdraws their own request.
        act(as(token("bob", withdrawn.tenant(), CANCEL)), withdrawn.id().value(), id(), 1, "CANCEL", null).statusCode(200)
                .body("status", equalTo("CANCELLED"));
        decide(as(token("carol", withdrawn.tenant(), DECIDE)), withdrawn.id().value(), id(), 2, "APPROVE").statusCode(409);
    }

    /** Separation comes from the approved step. Where it asks for none, whoever started the work may decide. */
    @Test
    void anApprovedStepWithoutSeparationLetsTheInitiatorDecide() throws Exception {
        RetainedHumanTask task = waiting("routine");
        decide(as(token("bob", task.tenant(), DECIDE)), task.id().value(), id(), 0, "APPROVE").statusCode(200);
        assertEquals(1, count("human.decision where actor_id = 'bob' and task_id = ?", task.id().value()));
    }

    // ---- reading ---------------------------------------------------------------------------------------------------

    @Test
    void peopleReadWhatTheyHoldAndNobodyElseLearnsOfIt() throws Exception {
        RetainedHumanTask task = waiting("held");
        String path = "/human-tasks/" + task.id().value();
        String alice = token("alice", task.tenant(), DECIDE);
        as(alice).get(path).then().statusCode(200).body("task.id", equalTo(task.id().value()))
                .body("task.initiator.id", equalTo("bob")).body("task.agent.kind", equalTo("AGENT"))
                .body("task.dueAt", notNullValue()).body("instructions", equalTo("Read the private report first."))
                .body("riskPolicy.version", equalTo("7")).body("escalationPath", equalTo(List.of("bob", "carol")))
                .body("decision", nullValue());
        as(alice).get("/human-tasks?mine=true&status=IN_PROGRESS&limit=200").then().statusCode(200)
                .body("items.id", hasItem(task.id().value())).body("items.instructions", equalTo(nulls(alice)));

        for (String stranger : List.of(token("erin", task.tenant(), DECIDE), token("bob", task.tenant(), DECIDE),
                token("alice", tenant("open"), EVERYTHING))) {
            as(stranger).get(path).then().statusCode(404).body("detail", equalTo("no such human task"));
            as(stranger).get(path + "/history").then().statusCode(404);
            as(stranger).get("/human-tasks").then().statusCode(200).body("items.id", not(hasItem(task.id().value())));
        }
        as(token("alice", task.tenant(), "oa.operate")).get(path).then().statusCode(403);
        as(token(AGENT.id(), task.tenant(), EVERYTHING, Map.of("sub_kind", "AGENT"))).get(path).then().statusCode(403);
        given().header("X-Subject", "alice").header("X-Tenant", task.tenant()).header("X-Scopes", EVERYTHING).get(path)
                .then().statusCode(401);
        as(alice).get("/human-tasks/not-an-id").then().statusCode(404);
    }

    /** One null for each listed item: a list never shows instructions. */
    private static List<Object> nulls(String token) {
        int size = as(token).get("/human-tasks?mine=true&status=IN_PROGRESS&limit=200").then().extract()
                .path("items.size()");
        return java.util.Collections.nCopies(size, null);
    }

    @Test
    void listsArePaged() throws Exception {
        String tenant = tenant("open");
        List<String> opened = List.of(waiting("open").id().value(), waiting("open").id().value(),
                waiting("open").id().value());
        String router = token("carol", tenant, ROUTE);
        List<String> seen = new ArrayList<>();
        String cursor = null;
        do {
            var request = as(router).queryParam("limit", 2);
            if (cursor != null) {
                request.queryParam("cursor", cursor);
            }
            var page = request.get("/human-tasks").then().statusCode(200).body("items", not(empty())).extract();
            seen.addAll(page.path("items.id"));
            cursor = page.path("nextCursor");
        } while (cursor != null);
        assertEquals(seen.stream().distinct().sorted().toList(), seen);
        assertTrue(seen.containsAll(opened));
    }

    // ---- requests that are not valid -------------------------------------------------------------------------------

    @Test
    void requestsThatAreNotValidAreExplainedAndChangeNothing() throws Exception {
        RetainedHumanTask task = waiting("held");
        String path = "/human-tasks/" + task.id().value();
        String alice = token("alice", task.tenant(), EVERYTHING);
        String good = "\"decisionId\":\"" + id() + "\",\"expectedVersion\":0,\"outcome\":\"APPROVE\"";
        for (String body : List.of("{}", "{", "[]", "null",
                "{\"expectedVersion\":0,\"outcome\":\"APPROVE\"}",
                "{\"decisionId\":\"nonsense\",\"expectedVersion\":0,\"outcome\":\"APPROVE\"}",
                "{\"decisionId\":\"" + id() + "\",\"outcome\":\"APPROVE\"}",
                "{\"decisionId\":\"" + id() + "\",\"expectedVersion\":-1,\"outcome\":\"APPROVE\"}",
                "{\"decisionId\":\"" + id() + "\",\"expectedVersion\":0,\"outcome\":\"MAYBE\"}",
                "{" + good + ",\"comment\":\"" + "x".repeat(16_385) + "\"}",
                "{" + good + ",\"comment\":\"a\\u0000b\"}")) {
            as(alice).body(body).post(path + "/decision").then().statusCode(400);
        }
        for (String body : List.of("{}",
                "{\"requestId\":\"" + id() + "\",\"expectedVersion\":0,\"action\":\"APPROVE\"}",
                "{\"requestId\":\"" + id() + "\",\"expectedVersion\":0,\"action\":\"REASSIGN\"}",
                "{\"requestId\":\"" + id() + "\",\"expectedVersion\":0,\"action\":\"ESCALATE\",\"assignee\":\"erin\"}")) {
            as(alice).body(body).post(path + "/actions").then().statusCode(400);
        }
        for (String query : List.of("limit=0", "limit=x", "cursor=%20", "cursor=bm90LWFuLWlk", "status=WAITING")) {
            int status = as(alice).get("/human-tasks?" + query).statusCode();
            assertTrue(status == 400 || query.equals("limit=x") && status == 404, query + " -> " + status);
        }
        decide(as(alice), id(), id(), 0, "APPROVE").statusCode(404);
        decide(as(alice), "nonsense", id(), 0, "APPROVE").statusCode(404);
        assertUntouched(task);
    }

    // ---- the workflow around it ------------------------------------------------------------------------------------

    /** Cancelling the instance ends its human task: at once for people, and in the records with the next sweep. */
    @Test
    void aCancelledWorkflowTakesItsTaskWithIt() throws Exception {
        RetainedHumanTask task = waiting("held");
        given().auth().oauth2(token("ops", task.tenant(), "oa.operate")).contentType("application/json")
                .header("Idempotency-Key", id()).body("{}")
                .post("/operations/instances/" + task.instanceId().value() + "/cancel").then().statusCode(202);
        decide(as(token("alice", task.tenant(), DECIDE)), task.id().value(), id(), 0, "APPROVE").statusCode(409);
        assertTrue(lifecycle.closeEnded() >= 1);
        as(token("dave", task.tenant(), ROUTE)).get("/human-tasks/" + task.id().value() + "/history").then().statusCode(200)
                .body("items.kind", equalTo(List.of("OPENED", "CANCELLED")))
                .body("items[1].actor.kind", equalTo("SERVICE")).body("items[1].policy", nullValue());
        assertEquals(0, count("human.decision where task_id = ?", task.id().value()));
    }
}
