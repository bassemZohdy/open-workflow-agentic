package io.github.bassemzohdy.openworkflow.agentic.runtime.resilience;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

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
}
