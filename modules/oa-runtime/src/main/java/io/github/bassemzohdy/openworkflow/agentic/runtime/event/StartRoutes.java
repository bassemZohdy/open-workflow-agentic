package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import io.github.bassemzohdy.openworkflow.agentic.contracts.common.CanonicalEncoder;
import io.github.bassemzohdy.openworkflow.agentic.contracts.common.Checks;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DefinitionRef;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceService;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The events that the deployment lets start a workflow: from which producer and source, of which type, and which version of
 * which definition then runs in whose name. It is read once, so it holds for the life of the process, and no event can change it.
 */
final class StartRoutes {

    private static final int MOST = 256;

    /** One event has one route, or it would be open which workflow it starts. */
    private record Event(String tenant, Subject producer, String source, String type) {
    }

    /** @param owner the service in whose name the workflow runs */
    record Route(DefinitionRef definition, Subject owner) {
    }

    private final Map<Event, Route> routes = new HashMap<>();
    private final String hash;

    /** @throws IllegalArgumentException the configuration is not acceptable, which must prevent the start */
    StartRoutes(EventIngressSettings settings) {
        if (settings.starts().size() > MOST) {
            throw new IllegalArgumentException("too many events that start a workflow");
        }
        settings.starts().forEach((name, start) -> {
            Event event = new Event(Checks.requireText("start tenant", start.tenant(), 256),
                    new Subject(start.kind(), start.subject()),
                    Checks.requireText("start source", start.source(), 1024), Checks.requireText("start type", start.type(), 256));
            URI.create(event.source());
            if (ProducerBindings.reserved(event.source(), Set.of(event.type()))) {
                throw new IllegalArgumentException("a human decision cannot start a workflow: agentic.events.starts." + name);
            }
            Subject owner = new Subject(SubjectKind.SERVICE, start.owner());
            if (owner.equals(InstanceService.RUNTIME_ACTOR) || owner.id().startsWith("system:")) {
                throw new IllegalArgumentException("the platform itself owns no workflow: agentic.events.starts." + name);
            }
            if (routes.put(event, new Route(new DefinitionRef(start.definition(), start.version()), owner)) != null) {
                throw new IllegalArgumentException("another entry starts a workflow with the same event: agentic.events.starts."
                        + name);
            }
        });
        var encoder = new CanonicalEncoder("oa.event.starts.v1").number(routes.size());
        routes.entrySet().stream().map(StartRoutes::fingerprint).sorted().forEach(encoder::text);
        hash = CanonicalEncoder.sha256Hex(encoder.toBytes());
    }

    private static String fingerprint(Map.Entry<Event, Route> entry) {
        Event event = entry.getKey();
        Route route = entry.getValue();
        return CanonicalEncoder.sha256Hex(new CanonicalEncoder("oa.event.start.v1").text(event.tenant())
                .text(event.producer().kind().name()).text(event.producer().id()).text(event.source()).text(event.type())
                .text(route.definition().definitionId()).text(route.definition().version()).text(route.owner().id()).toBytes());
    }

    /** What this caller starts with such an event; empty if nothing is approved. */
    Optional<Route> of(String tenant, Subject caller, String source, String type) {
        return Optional.ofNullable(routes.get(new Event(tenant, caller, source, type)));
    }

    /** Identifies the whole configuration, for the audit trail. */
    String hash() {
        return hash;
    }
}
