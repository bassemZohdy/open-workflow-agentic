package io.github.bassemzohdy.openworkflow.agentic.effect;

import io.github.bassemzohdy.openworkflow.agentic.lifecycle.TrustedCallerProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** An application that must not start. Only {@link UndecidedCallsTest} runs it, in a process of its own. */
@QuarkusTest
@TestProfile(UndecidedCallsPhase.Refusing.class)
class UndecidedCallsPhase {

    static final String STARTED = "the application has started";

    public static class Refusing extends TrustedCallerProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = new HashMap<>(super.getConfigOverrides());
            settings.put("agentic.effects.refuse-unapproved", "true"); // As delivered. The other tests only get the warning.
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
