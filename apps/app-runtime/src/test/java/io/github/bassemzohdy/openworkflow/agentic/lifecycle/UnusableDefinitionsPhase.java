package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** An application that must not start. Only {@link UnusableDefinitionsTest} runs it, in a process of its own. */
@QuarkusTest
@TestProfile(UnusableDefinitionsPhase.Definitions.class)
class UnusableDefinitionsPhase {

    static final String STARTED = "the application has started";

    public static class Definitions extends TrustedCallerProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = new HashMap<>(super.getConfigOverrides());
            settings.put("quarkus.flow.definitions.dir", "flow-unusable");
            // Should it start after all, the workflows of other tests in this database are none of its business.
            settings.put("quarkus.flow.persistence.auto-restore", "false");
            return settings;
        }
    }

    @Test
    void start() {
        System.out.println(STARTED);
    }
}
