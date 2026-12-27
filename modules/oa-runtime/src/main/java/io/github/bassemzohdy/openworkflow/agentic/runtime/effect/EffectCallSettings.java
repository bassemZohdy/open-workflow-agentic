package io.github.bassemzohdy.openworkflow.agentic.runtime.effect;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import io.smallrye.config.WithParentName;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The workflow steps that call an outside service through the effect ledger. By default there are none. */
@ConfigMapping(prefix = "agentic.effects.calls")
public interface EffectCallSettings {

    /** Approved steps by name. */
    @WithParentName
    Map<String, Call> calls();

    /** One {@code call: http} step, and what its service promises. */
    interface Call {

        /** {@code namespace/name} of the definition. */
        String definition();

        String definitionVersion();

        /** Where the step is, for example {@code do/1/charge}. */
        String position();

        /**
         * The name of another approved step of this definition. This step takes back what that one did, and is left out if it
         * did nothing (ADR 0040).
         */
        Optional<String> undoes();

        /** The header in which the service expects the key that is the same for each repetition of the call. */
        @WithDefault("Idempotency-Key")
        String keyHeader();

        /**
         * How long the service recognizes a key and does nothing twice. During this time a call without a known outcome is
         * repeated. With zero, the default, it is never repeated, and somebody has to find out what happened.
         */
        @WithDefault("PT0S")
        Duration replayWindow();

        /**
         * The answers that mean that the service has not done, and will not do, what this call asked for. After any other
         * error the outcome is not known.
         */
        Optional<List<Integer>> rejectedStatuses();

        /** How long one call may take before its outcome counts as not known. */
        @WithDefault("PT1M")
        Duration timeLimit();

        /** The most calls at the same time in this process. Each needs a thread and a database connection. */
        @WithDefault("2")
        int maxConcurrent();
    }
}
