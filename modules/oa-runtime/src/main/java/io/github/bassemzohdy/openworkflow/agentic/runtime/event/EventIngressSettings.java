package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

/** Deployment-approved producer routes. An empty map denies all ingress; event extensions cannot configure it. */
@ConfigMapping(prefix = "agentic.events")
public interface EventIngressSettings {
    @WithDefault("PT24H") Duration retention();
    @WithDefault("policy/events") String policyFolder();
    /** How often waiting steps look for events that another replica received, 100 milliseconds to 1 minute. */
    @WithDefault("PT2S") Duration deliveryInterval();
    Map<String, Producer> producers();
    /** Events that start a workflow. An empty map means that no event does. */
    Map<String, Start> starts();
    interface Producer {
        String tenant();
        SubjectKind kind();
        String subject();
        String source();
        Set<String> types();
        Set<String> definitions();
        Set<String> correlations();
    }

    /** One type of event from one producer, and the workflow that it starts. */
    interface Start {
        String tenant();
        SubjectKind kind();
        String subject();
        String source();
        String type();
        /** {@code namespace/name} of the definition. */
        String definition();
        /** The version that runs. An event that comes again after a change does not start the new version as well. */
        String version();
        /** The service in whose name the workflow runs. It has none of the rights that a user can delegate. */
        String owner();
    }
}
