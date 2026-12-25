package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkiverse.flow.providers.FaultToleranceProvider;
import io.quarkiverse.flow.providers.HttpClientProvider;
import io.quarkus.arc.Arc;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * What the engine needs for its calls exists before the first workflow. Otherwise the first calls create it, and when two do
 * so at the same time, one of them can fail.
 */
@QuarkusTest
@TestProfile(FirstCallTest.OwnApplication.class)
class FirstCallTest {

    /** Without the calls of other tests. */
    public static class OwnApplication implements QuarkusTestProfile {
    }

    @Test
    void theEngineIsReadyForCalls() {
        var existing = Arc.container().getActiveContext(ApplicationScoped.class).getState().getContextualInstances().keySet();
        for (Class<?> needed : List.of(HttpClientProvider.class, FaultToleranceProvider.class)) {
            assertTrue(existing.stream().anyMatch(bean -> bean.getBeanClass().equals(needed)), needed.getName());
        }
    }
}
