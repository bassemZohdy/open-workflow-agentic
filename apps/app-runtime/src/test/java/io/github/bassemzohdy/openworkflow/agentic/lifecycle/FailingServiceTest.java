package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.newKey;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.newTenant;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.OperationsSupport.scalar;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.net.URL;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** One service that fails must not keep workflows from calling other services (WP-110). */
@QuarkusTest
@TestProfile(TrustedCallerProfile.class)
class FailingServiceTest {

    @TestHTTPResource("/dev/lifecycle/effects")
    URL effects;

    @Inject DataSource dataSource;

    @Test
    void manyFailuresOfOneServiceDoNotStopTheCallsToAnother() throws Exception {
        String id = LifecycleSupport.post(newTenant(), LifecycleSupport.body("lifecycle-test/failing-service", "1.0.0", newKey(),
                Map.of("effectUrl", effects.toString()))).statusCode(202).extract().path("id");
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        String status = OperationsSupport.status(dataSource, id);
        while (Set.of("STARTING", "RUNNING").contains(status)) {
            assertTrue(System.nanoTime() < limit, "timed out: " + status);
            TimeUnit.MILLISECONDS.sleep(20);
            status = OperationsSupport.status(dataSource, id);
        }
        String engine = scalar(dataSource, "select engine_instance_id from task.instance where id = ?", id);
        List<Object> calls = given().get(effects).then().extract().<List<Map<String, Object>>>path("$").stream()
                .filter(call -> engine.equals(call.get("instanceId"))).map(call -> call.get("mode")).toList();
        assertEquals(30, Collections.frequency(calls, "fail"), "each call reaches the service: " + calls);
        assertEquals("other", calls.getLast());
        assertEquals("COMPLETED", status);
    }
}
