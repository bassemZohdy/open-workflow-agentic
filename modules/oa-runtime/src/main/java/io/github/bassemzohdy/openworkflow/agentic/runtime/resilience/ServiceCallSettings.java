package io.github.bassemzohdy.openworkflow.agentic.runtime.resilience;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import java.net.URI;
import java.util.List;
import java.util.Optional;

/** How many calls to outside services one process makes at the same time (docs/lifecycle.md, 9.19). */
@ConfigMapping(prefix = "agentic.calls")
public interface ServiceCallSettings {

    /** To one service, which is a scheme, a host and a port. */
    @WithDefault("20")
    int maxConcurrentPerService();

    /** To all services together. Each of them occupies a thread of the application until the service has answered. */
    @WithDefault("100")
    int maxConcurrent();

    /** With so many calls waiting for their turn, no new workflow is started. */
    @WithDefault("1000")
    int maxWaiting();

    /**
     * Services, for example {@code https://agents.example.com}, that get the header {@code traceparent}, so that their traces
     * continue the one of the workflow. It holds two random numbers. No other service gets it.
     */
    Optional<List<URI>> sendTraceparentTo();
}
