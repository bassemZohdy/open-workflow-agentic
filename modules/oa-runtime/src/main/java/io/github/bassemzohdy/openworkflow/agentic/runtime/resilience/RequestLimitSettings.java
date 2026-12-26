package io.github.bassemzohdy.openworkflow.agentic.runtime.resilience;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

/** How many requests one process takes from each caller and each tenant (docs/lifecycle.md, 9.20). */
@ConfigMapping(prefix = "agentic.requests")
public interface RequestLimitSettings {

    /** A second, for one caller of a tenant. 0 for no limit. */
    @WithDefault("100")
    int perCaller();

    /** A second, for all callers of a tenant together. 0 for no limit. */
    @WithDefault("300")
    int perTenant();

    /** So many seconds' worth of requests can come at once after a quiet time. */
    @WithDefault("5")
    int burstSeconds();
}
