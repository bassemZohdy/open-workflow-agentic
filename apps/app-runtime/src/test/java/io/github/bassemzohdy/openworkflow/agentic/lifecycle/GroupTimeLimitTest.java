package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.newKey;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.newTenant;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.OperationsSupport.scalar;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.TimeLimitGuard;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.TimerThreadGuard;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.serverlessworkflow.impl.WorkflowApplication;
import jakarta.inject.Inject;
import java.net.URL;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** The time limit of a group in the whole application (WP-109). TimeLimitGuardTest has the single cases. */
@QuarkusTest
@TestProfile(TrustedCallerProfile.class)
class GroupTimeLimitTest {

    @TestHTTPResource("/dev/lifecycle/effects")
    URL effects;

    @Inject WorkflowApplication application;
    @Inject DataSource dataSource;

    @Test
    void theGuardsComeBeforeAllOtherListeners() {
        var first = application.listeners().stream().filter(listener -> listener.priority() <= 0).toList();
        assertEquals(2, first.size(), first.toString());
        assertTrue(first.stream().anyMatch(TimeLimitGuard.class::isInstance));
        assertTrue(first.stream().anyMatch(TimerThreadGuard.class::isInstance));
    }

    @Test
    void aStepOfAGroupThatIsOutOfTimeHasNoEffect() throws Exception {
        String id = LifecycleSupport.post(newTenant(), LifecycleSupport.body("lifecycle-test/hurried", "1.0.0", newKey(),
                Map.of("effectUrl", effects.toString()))).statusCode(202).extract().path("id");
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!"COMPLETED".equals(OperationsSupport.status(dataSource, id))) {
            assertTrue(System.nanoTime() < limit, "timed out: " + OperationsSupport.status(dataSource, id));
            TimeUnit.MILLISECONDS.sleep(20);
        }
        String engine = scalar(dataSource, "select engine_instance_id from task.instance where id = ?", id);
        assertEquals(List.of("instead", "last"), given().get(effects).then().extract().<List<Map<String, Object>>>path("$")
                .stream().filter(call -> engine.equals(call.get("instanceId"))).map(call -> call.get("mode")).toList());
    }
}
