package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import io.github.bassemzohdy.openworkflow.agentic.contracts.common.CanonicalEncoder;
import io.github.bassemzohdy.openworkflow.agentic.contracts.common.Checks;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.HumanDecisionWake;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import java.net.URI;
import java.time.Duration;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * The event producers that the deployment approved: who sends which types of events, from which source, to which steps of
 * which definitions. It is read once, so it holds for the life of the process, and no event can change it.
 */
final class ProducerBindings {

    private static final int MOST = 256;

    /** One approved producer. {@code correlations} are the names under which it reaches the waiting steps. */
    record Binding(String tenant, SubjectKind kind, String subject, String source, Set<String> types, Set<String> definitions,
                   Set<String> correlations) {

        private Binding(EventIngressSettings.Producer producer) {
            this(producer.tenant(), producer.kind(), producer.subject(), producer.source(), Set.copyOf(producer.types()),
                    Set.copyOf(producer.definitions()), Set.copyOf(producer.correlations()));
            Checks.requireText("producer tenant", tenant, 256);
            Objects.requireNonNull(kind);
            Checks.requireText("producer subject", subject, 256);
            Checks.requireText("producer source", source, 1024);
            URI.create(source);
            if (reserved(source, types)) {
                throw new IllegalArgumentException("the source and type of human decision events are reserved for internal use");
            }
            for (Set<String> values : List.of(types, definitions, correlations)) {
                if (values.isEmpty() || values.size() > 64) {
                    throw new IllegalArgumentException("producer route list must contain 1..64 entries");
                }
                values.forEach(value -> Checks.requireText("producer route", value, 256));
            }
            if (correlations.contains(EventStarts.CORRELATION)) {
                throw new IllegalArgumentException("no step can get the events that started a workflow");
            }
        }

        private boolean sends(String tenant, String source, String type, String correlation) {
            return this.tenant.equals(tenant) && this.source.equals(source) && types.contains(type)
                    && correlations.contains(correlation);
        }

        private String fingerprint(Set<String> selectedDefinitions) {
            var encoder = new CanonicalEncoder("oa.event.producer.v1").text(tenant).text(kind.name()).text(subject).text(source);
            for (Set<String> values : List.of(types, selectedDefinitions, correlations)) {
                encoder.number(values.size());
                values.stream().sorted().forEach(encoder::text);
            }
            return CanonicalEncoder.sha256Hex(encoder.toBytes());
        }
    }

    private final Duration retention;
    private final List<Binding> bindings;
    private final String hash;
    private final Map<String, Set<String>> typesByDefinition = new HashMap<>();
    private final Set<String> types = new HashSet<>();

    /** @throws IllegalArgumentException the configuration is not acceptable, which must prevent the start */
    ProducerBindings(EventIngressSettings settings) {
        retention = settings.retention();
        if (retention.isZero() || retention.isNegative() || retention.compareTo(Duration.ofDays(30)) > 0) {
            throw new IllegalArgumentException("event retention must be positive and at most 30 days");
        }
        if (settings.deliveryInterval().compareTo(Duration.ofMillis(100)) < 0
                || settings.deliveryInterval().compareTo(Duration.ofMinutes(1)) > 0) {
            throw new IllegalArgumentException("agentic.events.delivery-interval must be from 100 milliseconds to 1 minute");
        }
        if (settings.producers().size() > MOST) {
            throw new IllegalArgumentException("too many event producer bindings");
        }
        bindings = settings.producers().values().stream().map(Binding::new).toList();
        var encoder = new CanonicalEncoder("oa.event.producers.v1").number(bindings.size());
        bindings.stream().map(binding -> binding.fingerprint(binding.definitions())).sorted().forEach(encoder::text);
        hash = CanonicalEncoder.sha256Hex(encoder.toBytes());
        for (Binding binding : bindings) {
            types.addAll(binding.types());
            for (String definition : binding.definitions()) {
                typesByDefinition.computeIfAbsent(definition, name -> new HashSet<>()).addAll(binding.types());
            }
        }
    }

    /** Only the platform itself tells a workflow about a human decision. */
    static boolean reserved(String source, Collection<String> types) {
        return HumanDecisionWake.SOURCE.equals(source) || types.contains(HumanDecisionWake.TYPE);
    }

    Duration retention() {
        return retention;
    }

    /** Identifies the whole configuration, for the audit trail. */
    String hash() {
        return hash;
    }

    /** The bindings by which this caller may send the event, for whichever definition. */
    List<Binding> of(String tenant, Subject caller, String source, String type, String correlation) {
        return bindings.stream().filter(binding -> binding.kind() == caller.kind() && binding.subject().equals(caller.id())
                && binding.sends(tenant, source, type, correlation)).toList();
    }

    /** Whether an approved producer sends such an event to this step now. That can have changed since it was received. */
    boolean allow(String tenant, String definition, String source, String type, String correlation) {
        return bindings.stream().anyMatch(binding -> binding.definitions().contains(definition)
                && binding.sends(tenant, source, type, correlation));
    }

    /** Whether any producer could reach a step with this name that waits for this type. */
    boolean reaches(String tenant, String definition, String type, String correlation) {
        return bindings.stream().anyMatch(binding -> binding.tenant().equals(tenant)
                && binding.definitions().contains(definition) && binding.types().contains(type)
                && binding.correlations().contains(correlation));
    }

    /** Whether a producer sends events of this type to any definition of any tenant. */
    boolean sends(String type) {
        return types.contains(type);
    }

    /** Whether a producer sends events of this type to the definition, in whichever tenant. */
    boolean sends(String type, String definition) {
        return typesByDefinition.getOrDefault(definition, Set.of()).contains(type);
    }

    /**
     * What is approved for one definition in one tenant. This is metadata for the retained snapshot of a listen, never an
     * admission. The routes of other tenants and definitions are left out, so a change there is irrelevant here.
     */
    Map<String, Object> snapshot(String tenant, String definition) {
        Checks.requireText("snapshot tenant", tenant, 256);
        Checks.requireText("snapshot definition", definition, 257);
        var routes = bindings.stream().filter(binding -> binding.tenant().equals(tenant)
                        && binding.definitions().contains(definition))
                .sorted(Comparator.comparing(binding -> binding.fingerprint(Set.of(definition))))
                .map(binding -> Map.<String, Object>of("kind", binding.kind().name(), "subject", binding.subject(),
                        "source", binding.source(), "types", binding.types().stream().sorted().toList(),
                        "correlations", binding.correlations().stream().sorted().toList())).toList();
        return Map.of("tenant", tenant, "definition", definition, "retention", retention.toString(), "routes", routes);
    }
}
