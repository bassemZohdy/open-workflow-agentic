package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import io.github.bassemzohdy.openworkflow.agentic.contracts.common.CanonicalEncoder;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxMessage;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.ActionKind;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.AuthorizationRequest;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.DecisionOutcome;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.PolicyContext;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerContext;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerAuthority;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.problem.ProblemException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.AuthorityLostException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditDraft;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditKeys;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditSink;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditTrail;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.policy.Pep;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Authorize a deployment-bound producer, audit intent, then commit receipt. {@link EventWaits} delivers the event afterwards;
 * the answer to the producer does not wait for that.
 */
@ApplicationScoped
public class EventIngress {
    private static final String METRIC = "agentic.events.receipts";
    private static final List<String> OUTCOMES = List.of("received", "duplicate", "late", "denied", "unavailable");
    private final JdbcEventInbox inbox;
    private final InstanceStore instances;
    private final Pep pep;
    private final AuditSink audit;
    private final ProducerBindings producers;
    private final Clock clock;
    private final Consumer<Ulid> stored;
    @Inject io.micrometer.core.instrument.MeterRegistry metrics;

    @Inject
    public EventIngress(JdbcEventInbox inbox, InstanceStore instances, @EventPolicy Pep pep, AuditTrail audit,
                         EventIngressSettings settings, EventWaits waits) {
        this(inbox, instances, pep, audit, settings, Clock.systemUTC(), waits::received);
    }
    /** @param stored gets the instance of every new event once it is stored; it must return at once and not fail */
    public EventIngress(JdbcEventInbox inbox, InstanceStore instances, Pep pep, AuditSink audit,
                         EventIngressSettings settings, Clock clock, Consumer<Ulid> stored) {
        this.inbox = Objects.requireNonNull(inbox); this.instances = Objects.requireNonNull(instances);
        this.pep = Objects.requireNonNull(pep); this.audit = Objects.requireNonNull(audit);
        this.clock = Objects.requireNonNull(clock); this.stored = Objects.requireNonNull(stored);
        this.producers = new ProducerBindings(settings);
    }

    public JdbcEventInbox.Received receive(CallerAuthority authority, Ulid instance, String correlation, StructuredEvent event) {
        CallerContext caller = verified(authority);
        current(authority, Set.of(), "nothing was received");
        if (event != null && ProducerBindings.reserved(event.source(), Set.of(event.type()))) {
            throw new ProblemException(403, "event source or type is reserved for internal use");
        }
        InboxMessage message;
        try { message = new InboxMessage(caller.tenant(), event.source(), event.id(), event.type(), instance,
                correlation, event.canonicalEnvelope()); }
        catch (IllegalArgumentException | NullPointerException invalid) { throw new ProblemException(400, "invalid event routing or envelope"); }
        String route = CanonicalEncoder.sha256Hex(new CanonicalEncoder("oa.event.route.v1")
                .text(caller.tenant()).text(event.source()).text(event.type()).text(correlation).toBytes());
        PolicyContext context;
        try { context = new PolicyContext(caller.scopes(), null, null, null, null, null); }
        catch (IllegalArgumentException invalid) { throw new ProblemException(403, "event caller scopes are not acceptable"); }
        var decision = pep.decide(new AuthorizationRequest(caller.subject(), ActionKind.DATA_ACCESS,
                "event:receive:" + route, instance, context));
        current(authority, Set.of(), "nothing was received");
        if (!decision.allows()) {
            count(decision.outcome() == DecisionOutcome.ERROR ? "unavailable" : "denied");
            throw new ProblemException(decision.outcome() == DecisionOutcome.ERROR ? 503 : 403, "event ingress is not authorized");
        }
        var routes = producers.of(caller.tenant(), caller.subject(), event.source(), event.type(), correlation);
        if (routes.isEmpty()) {
            record(caller, message, "event.receive.denied", route);
            current(authority, Set.of(), "nothing was received");
            count("denied");
            throw new ProblemException(403, "event producer is not bound to this source and target route");
        }
        // Unbound producers learn nothing about instance existence. Definition-denied targets look absent too.
        java.util.Optional<InstanceRecord> found;
        try { found = instances.find(caller.tenant(), instance); }
        catch (StoreUnavailableException unavailable) { count("unavailable"); throw new ProblemException(503, "event target lookup is unavailable"); }
        current(authority, Set.of(), "nothing was received");
        InstanceRecord target = found.orElseThrow(() -> new ProblemException(404, "no such instance"));
        if (routes.stream().noneMatch(p -> p.definitions().contains(target.definition().definitionId()))) {
            record(caller, message, "event.receive.denied", route); count("denied");
            current(authority, Set.of(), "nothing was received");
            throw new ProblemException(404, "no such instance");
        }
        record(caller, message, "event.receive.attempt", route); // Audit failure refuses before persistence.
        JdbcEventInbox.Received received;
        try {
            current(authority, Set.of("oa.events.receive"), "nothing was received");
            received = inbox.receive(message, clock.instant().plus(producers.retention()),
                    () -> current(authority, Set.of("oa.events.receive"), "nothing was received"));
        }
        catch (NoSuchElementException missing) {
            current(authority, Set.of(), "nothing was received");
            throw new ProblemException(404, "no such instance");
        }
        catch (JdbcEventInbox.LateEventException late) {
            record(caller, message, "event.receive.late", route);
            current(authority, Set.of(), "nothing was received");
            count("late");
            throw new ProblemException(410, "the workflow has ended or is about to end; nothing was received");
        }
        catch (StoreUnavailableException unavailable) { count("unavailable"); throw new ProblemException(503, "event receipt is unavailable; retry the same event id"); }
        catch (IllegalStateException conflict) {
            current(authority, Set.of(), "nothing was received");
            throw new ProblemException(409, "event source/id is bound to different content or routing");
        }
        if (received.created()) stored.accept(instance);
        // A failed result audit returns 503. The committed receipt remains idempotently retryable.
        record(caller, message, received.created() ? "event.received" : "event.receive.duplicate", route);
        current(authority, Set.of("oa.events.receive"), "the receipt may already have been committed");
        count(received.created() ? "received" : "duplicate");
        return received;
    }

    /** Who sends the event. Only the producer itself can, not somebody it delegated to. */
    static CallerContext verified(CallerAuthority authority) {
        CallerContext caller = authority == null ? null : authority.caller();
        if (caller == null || (!caller.verified() && !authority.trustedDevelopment()) || caller.subject() == null) {
            throw new ProblemException(403, "verified event caller required");
        }
        if (authority.delegated()) throw new ProblemException(403, "delegated event callers are not supported");
        return caller;
    }

    static void current(CallerAuthority authority, Set<String> scopes, String consequence) {
        if (authority.trustedDevelopment()) return;
        try { authority.requireCurrent(scopes); }
        catch (AuthorityLostException gone) {
            if (gone.reason() == AuthorityLostException.Reason.UNAVAILABLE)
                throw new ProblemException(503, "event authority is unavailable; " + consequence);
            if (gone.reason() == AuthorityLostException.Reason.SCOPE)
                throw new ProblemException(403, "event caller scope is no longer valid; " + consequence);
            throw new WebApplicationException("event authority is no longer valid; " + consequence,
                    Response.status(Response.Status.UNAUTHORIZED)
                            .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer error=\"invalid_token\"").build());
        }
    }

    private void record(CallerContext caller, InboxMessage message, String action, String route) {
        try {
            audit.record(AuditDraft.of(UlidGenerator.shared().next(), clock.instant(), caller.subject(), action,
                    "event", message.fingerprint(), Map.of(AuditKeys.TENANT, caller.tenant(),
                            AuditKeys.INSTANCE, message.instanceId().value(), "event.route", route, "event.bindings.sha256", producers.hash())));
        } catch (RuntimeException failure) { count("unavailable"); throw new ProblemException(503, "event audit unavailable; retry the same event id"); }
    }
    private void count(String outcome) { if (metrics != null) metrics.counter(METRIC, "outcome", outcome).increment(); }

    /** Counts from zero. Of a counter that only appears with its first event, a monitoring system does not see that event. */
    static void countFromStart(@Observes StartupEvent start, MeterRegistry metrics) {
        OUTCOMES.forEach(outcome -> metrics.counter(METRIC, "outcome", outcome));
    }
}
