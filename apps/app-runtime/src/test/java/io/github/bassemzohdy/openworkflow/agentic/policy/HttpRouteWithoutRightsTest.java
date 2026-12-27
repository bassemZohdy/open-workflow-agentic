package io.github.bassemzohdy.openworkflow.agentic.policy;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * WP-103: whoever only has a valid token may do nothing. Each route of the product gets a request that is correct in all
 * other respects, so that a route which forgets to ask for a decision does not hide behind an answer about the request.
 */
@QuarkusTest
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class HttpRouteWithoutRightsTest {

    private static final String ID = "01ARZ3NDEKTSV4RRFFQ69G5FAV"; // What the route test puts in for each parameter.
    private static final String EVENT = """
            {"specversion":"1.0","id":"e1","source":"urn:test","type":"com.example.paid","time":"2026-01-01T00:00:00Z",
             "datacontenttype":"application/json","data":{}}""";

    /** A new route fails this test until it has a request here. */
    private static final Map<String, String> REQUESTS = new TreeMap<>(Map.ofEntries(
            Map.entry("GET /audit/events", ""),
            Map.entry("GET /audit/events/" + ID, ""),
            Map.entry("POST /audit/verify", ""),
            Map.entry("POST /agents/research", "{\"topic\":\"tides\"}"),
            Map.entry("POST /events", EVENT),
            Map.entry("GET /human-tasks", ""),
            Map.entry("GET /human-tasks/" + ID, ""),
            Map.entry("GET /human-tasks/" + ID + "/history", ""),
            Map.entry("POST /human-tasks/" + ID + "/decision",
                    "{\"decisionId\":\"" + ID + "\",\"expectedVersion\":0,\"outcome\":\"APPROVE\"}"),
            Map.entry("POST /human-tasks/" + ID + "/actions",
                    "{\"requestId\":\"" + ID + "\",\"expectedVersion\":0,\"action\":\"CLAIM\"}"),
            Map.entry("POST /instances", "{\"definition\":{\"id\":\"agentic/test\",\"version\":\"1.0.0\"},\"input\":{}}"),
            Map.entry("GET /instances/" + ID, ""),
            Map.entry("POST /instances/" + ID + "/reauthorize", "{\"delegationGrantId\":\"" + ID + "\"}"),
            Map.entry("POST /instances/" + ID + "/events/" + ID, EVENT),
            Map.entry("GET /operations/instances/" + ID, ""),
            Map.entry("POST /operations/instances/" + ID + "/cancel", ""),
            Map.entry("POST /operations/instances/" + ID + "/pause", ""),
            Map.entry("POST /operations/instances/" + ID + "/recover", ""),
            Map.entry("POST /operations/instances/" + ID + "/retry", ""),
            Map.entry("POST /operations/instances/" + ID + "/events/set-aside",
                    "{\"source\":\"urn:test\",\"id\":\"e1\",\"reason\":\"not needed\"}"),
            Map.entry("POST /operations/instances/" + ID + "/calls/settle",
                    "{\"key\":\"k1\",\"outcome\":\"done\",\"reason\":\"looked up\"}")));

    @Test
    void aCallerWithoutRightsMayDoNothing() throws Exception {
        Map<String, Object> claims = FakeIdpResource.idp().baseClaims("nobody", null, Duration.ofMinutes(5));
        claims.put("aud", FakeIdpResource.AUDIENCE);
        claims.put("tenant", "t1");
        String token = FakeIdpResource.idp().signClaims(claims);
        TreeSet<String> routes = new TreeSet<>();
        List<String> failures = new ArrayList<>();
        for (String route : HttpRouteDefaultDenyTest.routes(HttpRouteDefaultDenyTest.classes())) {
            String[] parts = route.split(" ", 3);
            String name = parts[0] + " " + parts[1];
            if (parts[1].startsWith("/dev/lifecycle/")) {
                continue;
            }
            routes.add(name);
            var answer = given().header("Authorization", "Bearer " + token).header("Idempotency-Key", ID)
                    .contentType(parts[2]).body(REQUESTS.getOrDefault(name, "")).when().request(parts[0], parts[1]);
            // Who may change a human task depends on the task, and this caller does not learn whether there is one.
            int refused = name.startsWith("POST /human-tasks/") ? 404 : 403;
            if (answer.statusCode() != refused) {
                failures.add(name + " -> " + answer.statusCode() + " " + answer.body().asString());
            }
        }
        assertEquals(REQUESTS.keySet(), routes);
        assertEquals(List.of(), failures);
    }
}
