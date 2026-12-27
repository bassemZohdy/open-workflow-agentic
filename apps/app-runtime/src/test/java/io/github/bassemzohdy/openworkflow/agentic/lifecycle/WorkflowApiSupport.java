package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.DelegationGrants;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStore;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

/** For tests with real workflows over HTTP: bob starts and cancels them, and the test looks at what they did. */
public abstract class WorkflowApiSupport {

    protected static final Subject BOB = new Subject(SubjectKind.USER, "bob");
    protected static final Subject AGENT = new Subject(SubjectKind.AGENT, "research-agent");
    private static final Duration PATIENCE = Duration.ofSeconds(40);

    @Inject protected InstanceStore instances;
    @Inject protected DelegationGrants grants;
    @Inject protected DataSource dataSource;

    protected static RequestSpecification as(String person, String tenant, String scopes) throws Exception {
        Map<String, Object> claims = FakeIdpResource.idp().baseClaims(person, FakeIdpResource.AUDIENCE,
                Duration.ofMinutes(5));
        claims.put("tenant", tenant);
        claims.put("scope", scopes);
        return given().auth().oauth2(FakeIdpResource.idp().signClaims(claims)).contentType("application/json");
    }

    protected static String id() {
        return UlidGenerator.shared().next().value();
    }

    protected static <T> T until(String what, Callable<T> look) throws Exception {
        return until(what, PATIENCE, look);
    }

    protected static <T> T until(String what, Duration patience, Callable<T> look) throws Exception {
        long limit = System.nanoTime() + patience.toNanos();
        for (T found = look.call();; found = look.call()) {
            if (found != null && !Boolean.FALSE.equals(found)) {
                return found;
            }
            assertTrue(System.nanoTime() < limit, "timed out: " + what);
            TimeUnit.MILLISECONDS.sleep(20);
        }
    }

    /** Starts a workflow whose effects go to this application. */
    protected static String start(String tenant, String definition, Map<String, Object> input) throws Exception {
        return start(tenant, definition, input, null);
    }

    /** A grant that lets the agent act for bob. */
    protected Ulid grant(String tenant) {
        return grants.grant(tenant, BOB, BOB, AGENT, Set.of("cases:read"), Instant.now().plusSeconds(3_600), null).id();
    }

    /** Starts it under a delegation grant. */
    protected static String start(String tenant, String definition, Map<String, Object> input, Ulid grant) throws Exception {
        Map<String, Object> all = new HashMap<>(input);
        all.put("effectUrl", "http://localhost:" + RestAssured.port + "/dev/lifecycle/effects");
        Map<String, Object> request = new HashMap<>(Map.of("definitionId", definition, "definitionVersion", "1.0.0",
                "idempotencyKey", id(), "input", all));
        if (grant != null) {
            request.put("delegationGrantId", grant.value());
        }
        return as("bob", tenant, "oa.operate").body(request).post("/instances").then().statusCode(202).extract().path("id");
    }

    /** Lets a workflow whose grant has ended go on under another one. */
    protected static void reauthorize(String tenant, String instance, Ulid grant) throws Exception {
        as("bob", tenant, "oa.operate").body(Map.of("delegationGrantId", grant.value()))
                .post("/instances/" + instance + "/reauthorize").then().statusCode(200);
    }

    protected static ValidatableResponse cancelWorkflow(String tenant, String instance) throws Exception {
        return as("bob", tenant, "oa.operate").header("Idempotency-Key", id()).body("{}")
                .post("/operations/instances/" + instance + "/cancel").then();
    }

    /** What an operator sees of the progress of the workflow. Null before it has begun and after its end. */
    protected static Map<String, Object> progress(String tenant, String instance) throws Exception {
        return as("operator", tenant, "oa.inspect").get("/operations/instances/" + instance).then().statusCode(200)
                .extract().path("progress");
    }

    /** What is open in it, for example a human task. */
    @SuppressWarnings("unchecked")
    protected static List<Map<String, Object>> open(String tenant, String instance) throws Exception {
        Map<String, Object> progress = progress(tenant, instance);
        return progress == null ? List.of() : (List<Map<String, Object>>) progress.get("open");
    }

    protected InstanceRecord row(String tenant, String instance) {
        return instances.find(tenant, Ulid.parse(instance)).orElseThrow();
    }

    /** How the workflow ended, once it did. */
    protected InstanceStatus end(String tenant, String instance) throws Exception {
        return until("the end of " + instance, () -> {
            InstanceStatus status = row(tenant, instance).status();
            return status.isTerminal() ? status : null;
        });
    }

    /** What the workflow did in this process, in order. */
    protected List<String> effects(String tenant, String instance) {
        String engine = row(tenant, instance).engineInstanceId();
        return given().get("/dev/lifecycle/effects").then().extract().<List<Map<String, Object>>>path("$").stream()
                .filter(call -> engine.equals(call.get("instanceId"))).map(call -> (String) call.get("mode")).toList();
    }

    protected long count(String fromWhere, Object... values) throws SQLException {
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
