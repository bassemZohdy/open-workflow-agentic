package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** One caller, or one tenant, sends more requests than their share. The shares here fill up so slowly that it does not matter. */
@QuarkusTest
@TestProfile(RequestLimitsApiTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class RequestLimitsApiTest extends WorkflowApiSupport {

    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("agentic.requests.per-caller", "1", "agentic.requests.per-tenant", "2",
                    "agentic.requests.burst-seconds", "60");
        }
    }

    private static final String NOTHING = "/instances/01ARZ3NDEKTSV4RRFFQ69G5FAV";

    @Inject MeterRegistry metrics;

    private final String tenant = "limits-" + id();

    private Response start(String caller, String tenant, String key, SlowService service) throws Exception {
        return as(caller, tenant, "oa.operate").body(Map.of("definitionId", "load-test/three-calls", "definitionVersion", "1.0.0",
                "idempotencyKey", key, "input", Map.of("service", service.address(key)))).post("/instances");
    }

    /** Sends requests until one is refused, and returns how many were not. */
    private int exhaust(String caller, String tenant) throws Exception {
        for (int taken = 0;; taken++) {
            if (as(caller, tenant, "oa.inspect").get(NOTHING).statusCode() == 429) {
                return taken;
            }
        }
    }

    @Test
    void whoSendsTooManyRequestsIsToldWhenToComeBackAndNothingIsStarted() throws Exception {
        try (var service = new SlowService()) {
            int taken = exhaust("ann", tenant);
            assertTrue(taken >= 60 && taken < 75, "a share and what filled up meanwhile: " + taken);
            // Within a second one more request is taken. The one directly after it is refused.
            until("the next share", () -> start("ann", tenant, "early", service).statusCode() == 202);
            Response refused = start("ann", tenant, "late", service);
            refused.then().statusCode(429).header("Retry-After", "1").contentType("application/problem+json")
                    .body("title", equalTo("Too Many Requests"))
                    .body("detail", equalTo("too many requests; send this one again later"))
                    .body("correlationId", notNullValue());
            assertEquals(0, count("task.instance where tenant = ? and idempotency_key = 'late'", tenant));
            assertTrue(metrics.get("agentic.requests.refused").tag("limit", "caller").counter().count() >= 2);

            String other = start("bob", tenant, "bob", service).then().statusCode(202).extract().path("id");
            assertEquals(InstanceStatus.COMPLETED, end(tenant, other));
            Thread.sleep(1_100); // As the header said.
            start("ann", tenant, "late", service).then().statusCode(202);
        }
    }

    @Test
    void theCallersOfATenantTogetherHaveALimitAndOtherTenantsDoNotFeelIt() throws Exception {
        assertTrue(exhaust("ann", tenant) >= 60);
        assertTrue(exhaust("bob", tenant) >= 50);
        int taken = exhaust("cem", tenant);
        assertTrue(taken < 30, "not a whole share is left for Cem: " + taken);
        assertTrue(metrics.get("agentic.requests.refused").tag("limit", "tenant").counter().count() >= 1);
        as("cem", tenant + "-other", "oa.inspect").get(NOTHING).then().statusCode(404);
    }

    @Test
    void whoCannotProveWhoTheyAreUsesUpNobodysShare() throws Exception {
        for (int i = 0; i < 70; i++) {
            given().header("X-Tenant", tenant).header("X-Subject", "ann").header("Authorization", "Bearer x")
                    .get(NOTHING).then().statusCode(401);
        }
        as("ann", tenant, "oa.inspect").get(NOTHING).then().statusCode(404);
    }

    @Test
    void healthChecksHaveNoLimit() {
        for (int i = 0; i < 130; i++) {
            given().get("/q/health/live").then().statusCode(200);
        }
    }
}
