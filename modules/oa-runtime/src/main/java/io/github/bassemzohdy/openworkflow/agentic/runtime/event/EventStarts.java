package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.cloudevents.jackson.JsonCloudEventData;
import io.github.bassemzohdy.openworkflow.agentic.contracts.common.CanonicalEncoder;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxMessage;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.ActionKind;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.AuthorizationRequest;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.DecisionOutcome;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.PolicyContext;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerAuthority;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerContext;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.correlation.CorrelationIdFilter;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.problem.ProblemException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditDraft;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditKeys;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditSink;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditTrail;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.InstanceAuthorities;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DefinitionNotFoundException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.IdempotencyKeyReusedException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceService;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartCapacityException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartRequest;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartResult;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.policy.Pep;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.io.IOException;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jboss.logging.Logger;
import org.jboss.logging.MDC;

/**
 * Lets an approved event start a workflow (docs/lifecycle.md, section 12). One event starts one workflow, however often and to
 * whichever process it is sent. It is stored in the transaction that creates the instance, so there is never one without the
 * other. If the process stops before the workflow runs, the reconciler starts it.
 */
@ApplicationScoped
public class EventStarts {

    /** The name under which the inbox keeps these events. No producer can address a step by it. */
    static final String CORRELATION = "(start)";

    static final String REASON = "start.event";

    private static final Set<String> SCOPE = Set.of("oa.events.start");
    private static final String NOTHING = "nothing was started";
    private static final Logger LOG = Logger.getLogger(EventStarts.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String METRIC = "agentic.events.starts";
    private static final List<String> OUTCOMES = List.of("started", "duplicate", "denied", "unavailable");
    private final StartRoutes routes;
    private final EventIngressSettings settings;
    private final InstanceService instances;
    private final InstanceAuthorities authorities;
    private final JdbcEventInbox inbox;
    private final Pep pep;
    private final AuditSink audit;
    private final MeterRegistry metrics;
    private final Clock clock;

    /** @param created false if the event had started the instance before */
    public record Started(Ulid instance, boolean created) {
    }

    @Inject
    public EventStarts(EventIngressSettings settings, InstanceService instances, InstanceAuthorities authorities,
                       JdbcEventInbox inbox, @EventPolicy Pep pep, AuditTrail audit, MeterRegistry metrics) {
        this(settings, instances, authorities, inbox, pep, audit, metrics, Clock.systemUTC());
    }

    EventStarts(EventIngressSettings settings, InstanceService instances, InstanceAuthorities authorities,
                JdbcEventInbox inbox, Pep pep, AuditSink audit, MeterRegistry metrics, Clock clock) {
        this.routes = new StartRoutes(settings);
        this.settings = settings;
        this.instances = instances;
        this.authorities = authorities;
        this.inbox = inbox;
        this.pep = pep;
        this.audit = audit;
        this.metrics = metrics;
        this.clock = clock;
    }

    /** @throws ProblemException the event starts nothing; with 503 it can be sent again */
    public Started start(CallerAuthority authority, StructuredEvent event) {
        CallerContext caller = EventIngress.verified(authority);
        EventIngress.current(authority, Set.of(), NOTHING);
        if (ProducerBindings.reserved(event.source(), Set.of(event.type()))) {
            throw new ProblemException(403, "event source or type is reserved for internal use");
        }
        Request request = new Request(authority, caller, event, key(caller.tenant(), event));
        authorize(request);
        StartRoutes.Route route = routes.of(caller.tenant(), caller.subject(), event.source(), event.type()).orElse(null);
        if (route == null) {
            record(request, "event.start.denied", null);
            throw refused(request, "denied", new ProblemException(403, "the event producer may not start a workflow with it"));
        }
        // A repeat gets the answer of the first time, also if this event starts another workflow by now.
        Started started = earlier(request).orElse(null);
        if (started == null) {
            StartRequest start = start(request, route);
            record(request, "event.start.attempt", null);
            started = start(request, start);
        }
        record(request, started.created() ? "event.started" : "event.start.duplicate", started.instance());
        EventIngress.current(authority, SCOPE, "the workflow may have been started");
        count(started.created() ? "started" : "duplicate");
        return started;
    }

    private record Request(CallerAuthority authority, CallerContext caller, StructuredEvent event, String key) {

        InboxMessage message(Ulid instance) {
            return new InboxMessage(caller.tenant(), event.source(), event.id(), event.type(), instance, CORRELATION,
                    event.canonicalEnvelope());
        }
    }

    /** The same for the same event, whoever sends it and whatever it starts. */
    private static String key(String tenant, StructuredEvent event) {
        try {
            new InboxMessage(tenant, event.source(), event.id(), event.type(), UlidGenerator.shared().next(), CORRELATION, "{}");
        } catch (IllegalArgumentException invalid) {
            throw new ProblemException(400, "invalid event identity");
        }
        return "event-" + CanonicalEncoder.sha256Hex(new CanonicalEncoder("oa.event.start.key.v1")
                .text(tenant).text(event.source()).text(event.id()).toBytes());
    }

    private void authorize(Request request) {
        CallerContext caller = request.caller();
        PolicyContext context;
        try {
            context = new PolicyContext(caller.scopes(), null, null, null, null, null);
        } catch (IllegalArgumentException invalid) {
            throw new ProblemException(403, "event caller scopes are not acceptable");
        }
        String route = CanonicalEncoder.sha256Hex(new CanonicalEncoder("oa.event.start.route.v1").text(caller.tenant())
                .text(request.event().source()).text(request.event().type()).toBytes());
        var decision = pep.decide(new AuthorizationRequest(caller.subject(), ActionKind.OPERATION, "event:start:" + route,
                null, context));
        if (!decision.allows()) {
            boolean unavailable = decision.outcome() == DecisionOutcome.ERROR;
            throw refused(request, unavailable ? "unavailable" : "denied",
                    new ProblemException(unavailable ? 503 : 403, "the start by an event is not authorized"));
        }
    }

    /** What this event started before. */
    private Optional<Started> earlier(Request request) {
        StructuredEvent event = request.event();
        Optional<JdbcEventInbox.Receipt> receipt;
        try {
            receipt = inbox.receipt(request.caller().tenant(), event.source(), event.id());
        } catch (StoreUnavailableException unavailable) {
            throw refused(request, "unavailable", new ProblemException(503, "the events cannot be read; send the same event again"));
        }
        if (receipt.isEmpty()) {
            return Optional.empty();
        }
        Ulid instance = receipt.get().instance();
        if (!receipt.get().fingerprint().equals(request.message(instance).fingerprint())) {
            throw used(request);
        }
        return Optional.of(new Started(instance, false));
    }

    private ProblemException used(Request request) {
        return refused(request, "denied", new ProblemException(409, "event source/id is bound to different content or routing"));
    }

    private StartRequest start(Request request, StartRoutes.Route route) {
        try {
            return new StartRequest(request.caller().tenant(), route.owner(), route.definition(), input(request.event()),
                    request.key());
        } catch (IllegalArgumentException invalid) {
            throw new ProblemException(400, "the data of the event cannot be the input of a workflow: " + invalid.getMessage());
        }
    }

    /** The data of the event, so that a definition does not see whether an event or a caller of the API started it. */
    private static Map<String, Object> input(StructuredEvent event) {
        var data = event.event().getData();
        if (data == null) {
            return Map.of();
        }
        JsonNode node = data instanceof JsonCloudEventData json ? json.getNode() : null;
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("it is not a JSON object");
        }
        try { // As text, so that it has the same types of numbers as when it is read from the registry.
            return JSON.readValue(JSON.writeValueAsBytes(node), new TypeReference<>() { });
        } catch (IOException invalid) {
            throw new IllegalArgumentException("it is not a JSON object", invalid);
        }
    }

    private Started start(Request request, StartRequest start) {
        String tenant = request.caller().tenant();
        var authority = authorities.bindAtStart(tenant, start.owner(), null, correlation());
        var retainUntil = clock.instant().plus(settings.retention());
        // Everything above can take a while, so the right to start is judged again right before the start.
        EventIngress.current(request.authority(), SCOPE, NOTHING);
        try {
            StartResult result = instances.start(start, REASON, request.caller().subject(), (connection, instance) -> {
                authority.afterInsert(connection, instance);
                inbox.receiveInTransaction(connection, request.message(instance), retainUntil);
            });
            Started now = new Started(result.record().id(), result.created());
            return now.created() ? now : earlier(request).orElse(now);
        } catch (IdempotencyKeyReusedException | JdbcEventInbox.UsedEventException other) {
            // A process with other settings can have been faster, and then it is the same event.
            return earlier(request).orElseThrow(() -> used(request));
        } catch (DefinitionNotFoundException missing) {
            LOG.errorf("an approved event could not start a workflow: %s", missing.getMessage());
            throw refused(request, "unavailable", new ProblemException(503, "the workflow is not deployed; send the same event again"));
        } catch (StartCapacityException full) {
            throw refused(request, "unavailable", new ProblemException(503, "workflow start capacity is full; send the same event again"));
        } catch (StoreUnavailableException unavailable) {
            throw refused(request, "unavailable", new ProblemException(503, "the start is unavailable; send the same event again"));
        }
    }

    private static String correlation() {
        return MDC.get(CorrelationIdFilter.MDC_KEY) instanceof String text && !text.isBlank() ? text : null;
    }

    private void record(Request request, String action, Ulid instance) {
        Map<String, String> attributes = new HashMap<>(Map.of(AuditKeys.TENANT, request.caller().tenant(),
                "event.starts.sha256", routes.hash()));
        if (instance != null) {
            attributes.put(AuditKeys.INSTANCE, instance.value());
        }
        try {
            audit.record(AuditDraft.of(UlidGenerator.shared().next(), clock.instant(), request.caller().subject(), action, "event",
                    request.key(), attributes));
        } catch (RuntimeException failure) {
            throw refused(request, "unavailable", new ProblemException(503, "event audit unavailable; send the same event again"));
        }
    }

    /** Whoever lost the right to call learns nothing else. */
    private ProblemException refused(Request request, String outcome, ProblemException answer) {
        EventIngress.current(request.authority(), Set.of(), NOTHING);
        count(outcome);
        return answer;
    }

    private void count(String outcome) {
        metrics.counter(METRIC, "outcome", outcome).increment();
    }

    /** Counts from zero. Of a counter that only appears with its first event, a monitoring system does not see that event. */
    static void countFromStart(@Observes StartupEvent start, MeterRegistry metrics) {
        OUTCOMES.forEach(outcome -> metrics.counter(METRIC, "outcome", outcome));
    }
}
