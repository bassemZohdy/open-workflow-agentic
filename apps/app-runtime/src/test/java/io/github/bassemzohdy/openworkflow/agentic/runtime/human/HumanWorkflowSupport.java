package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStore;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

/** For tests with real workflows: bob starts one over HTTP, and other people find its tasks and act on them. */
abstract class HumanWorkflowSupport {

    static final String APPROVAL = "human-test/approval";
    static final String TWO_APPROVALS = "human-test/two-approvals";
    static final String QUESTIONS = "human-test/questions";
    private static final Duration PATIENCE = Duration.ofSeconds(40);

    @Inject InstanceStore instances;
    @Inject DataSource dataSource;

    /** The settings of an approved step of one of the test workflows. */
    static Map<String, String> step(String name, String tenant, String definition, String position, String assignee) {
        Map<String, String> settings = new HashMap<>();
        Map.of("tenant", tenant, "definition", definition, "definition-version", "1.0.0", "position", position, "title",
                "Approve the report", "instructions", "Read it first.", "risk-tier", "HIGH", "policy-id", "risk-policy",
                "policy-version", "7", "assignee", assignee)
                .forEach((key, value) -> settings.put("agentic.human.steps." + name + "." + key, value));
        return settings;
    }

    static RequestSpecification as(String person, String tenant, String scopes) throws Exception {
        Map<String, Object> claims = FakeIdpResource.idp().baseClaims(person, FakeIdpResource.AUDIENCE,
                Duration.ofMinutes(5));
        claims.put("tenant", tenant);
        claims.put("scope", scopes);
        return given().auth().oauth2(FakeIdpResource.idp().signClaims(claims)).contentType("application/json");
    }

    static String id() {
        return UlidGenerator.shared().next().value();
    }

    static <T> T until(String what, Callable<T> look) throws Exception {
        long limit = System.nanoTime() + PATIENCE.toNanos();
        for (T found = look.call();; found = look.call()) {
            if (found != null && !Boolean.FALSE.equals(found)) {
                return found;
            }
            assertTrue(System.nanoTime() < limit, "timed out: " + what);
            TimeUnit.MILLISECONDS.sleep(20);
        }
    }

    /** Starts a workflow whose effects go to this application. */
    static String start(String tenant, String definition, Map<String, Object> input) throws Exception {
        return start(tenant, definition, input, null);
    }

    /** Starts it under a delegation grant. */
    static String start(String tenant, String definition, Map<String, Object> input, Ulid grant) throws Exception {
        Map<String, Object> all = new HashMap<>(input);
        all.put("effectUrl", "http://localhost:" + RestAssured.port + "/dev/lifecycle/effects");
        Map<String, Object> request = new HashMap<>(Map.of("definitionId", definition, "definitionVersion", "1.0.0",
                "idempotencyKey", id(), "input", all));
        if (grant != null) {
            request.put("delegationGrantId", grant.value());
        }
        return as("bob", tenant, "oa.operate").body(request).post("/instances").then().statusCode(202).extract().path("id");
    }

    /** The task that a person holds for this workflow, once it is there. The ones that are known already do not count. */
    static String task(String person, String tenant, String instance, String... known) throws Exception {
        return until("a task of " + person + " for " + instance, () -> as(person, tenant, "human-task:decide")
                .get("/human-tasks?mine=true&status=IN_PROGRESS&limit=200").then().statusCode(200).extract()
                .<List<Map<String, Object>>>path("items").stream()
                .filter(item -> instance.equals(item.get("instanceId"))).map(item -> (String) item.get("id"))
                .filter(id -> !List.of(known).contains(id)).findFirst().orElse(null));
    }

    static ValidatableResponse decide(String person, String tenant, String task, String outcome) throws Exception {
        return decide(person, tenant, task, id(), outcome);
    }

    static ValidatableResponse decide(String person, String tenant, String task, String decision, String outcome)
            throws Exception {
        return as(person, tenant, "human-task:decide").body(Map.of("decisionId", decision, "expectedVersion", 0,
                "outcome", outcome)).post("/human-tasks/" + task + "/decision").then();
    }

    static ValidatableResponse cancelWorkflow(String tenant, String instance) throws Exception {
        return as("bob", tenant, "oa.operate").header("Idempotency-Key", id()).body("{}")
                .post("/operations/instances/" + instance + "/cancel").then();
    }

    InstanceRecord row(String tenant, String instance) {
        return instances.find(tenant, Ulid.parse(instance)).orElseThrow();
    }

    /** How the workflow ended, once it did. */
    InstanceStatus end(String tenant, String instance) throws Exception {
        return until("the end of " + instance, () -> {
            InstanceStatus status = row(tenant, instance).status();
            return status.isTerminal() ? status : null;
        });
    }

    /** What the workflow did in this process, in order. */
    List<String> effects(String tenant, String instance) {
        String engine = row(tenant, instance).engineInstanceId();
        return given().get("/dev/lifecycle/effects").then().extract().<List<Map<String, Object>>>path("$").stream()
                .filter(call -> engine.equals(call.get("instanceId"))).map(call -> (String) call.get("mode")).toList();
    }

    long count(String fromWhere, Object... values) throws SQLException {
        try (var connection = dataSource.getConnection(); var select = connection.prepareStatement(
                "select count(*) from " + fromWhere)) {
            for (int i = 0; i < values.length; i++) {
                select.setObject(i + 1, values[i]);
            }
            try (var row = select.executeQuery()) {
                row.next();
                return row.getLong(1);
            }
        }
    }
}
