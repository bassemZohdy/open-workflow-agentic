package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.event.HumanDecisionWake;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxMessage;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.ActionKind;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.AuditEvent;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.AuthorizationRequest;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.Decision;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.DecisionOutcome;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.PolicyRef;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerAuthority;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerContext;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditKeys;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.DelegationGrantStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.DelegationGrants;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.IdentityAudit;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.InstanceAuthorities;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.InstanceAuthorityStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.VerifiedToken;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DefinitionNotFoundException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DefinitionRef;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.IdempotencyKeyReusedException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceService;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.LifecycleFaults;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartCapacityException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartRequest;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartResult;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowEngine;
import io.github.bassemzohdy.openworkflow.agentic.runtime.policy.Pep;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.ws.rs.WebApplicationException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** Which events start a workflow, what they start, and in which order that is checked, recorded and done. */
class EventStartsTest {

    private static final Subject SHOP = new Subject(SubjectKind.SERVICE, "shop");
    private static final Start ORDER = new Start("acme", SubjectKind.SERVICE, "shop", "urn:shop", "order.created", "test/orders",
            "1.0.0", "order-intake");

    record Start(String tenant, SubjectKind kind, String subject, String source, String type, String definition, String version,
                 String owner) implements EventIngressSettings.Start {
    }

    static EventIngressSettings starts(Map<String, EventIngressSettings.Start> starts) {
        return new EventIngressSettings() {
            @Override
            public Duration retention() {
                return Duration.ofHours(1);
            }

            @Override
            public Duration deliveryInterval() {
                return Duration.ofSeconds(2);
            }

            @Override
            public String policyFolder() {
                throw new AssertionError("the settings must be checked without the policy engine");
            }

            @Override
            public Map<String, Producer> producers() {
                return Map.of();
            }

            @Override
            public Map<String, EventIngressSettings.Start> starts() {
                return starts;
            }
        };
    }

    private static final class Time extends Clock {
        private Instant now = Instant.parse("2030-01-01T00:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static <T> T unused(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, arguments) -> {
            throw new AssertionError("not expected: " + method);
        }));
    }

    /** The database: what it has of events and instances. */
    private final Map<List<String>, InboxMessage> messages = new HashMap<>();
    private final Map<String, InstanceRecord> rows = new HashMap<>();
    private RuntimeException unreadable;
    private RuntimeException unstarted;

    private final Time clock = new Time();
    private final List<AuditEvent> audit = new ArrayList<>();
    private final List<AuthorizationRequest> asked = new ArrayList<>();
    private final List<String> causes = new ArrayList<>();
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private DecisionOutcome policy = DecisionOutcome.ALLOW;
    /** Runs when this action is recorded. */
    private final Map<String, Runnable> meanwhile = new HashMap<>();

    private final JdbcEventInbox inbox = new JdbcEventInbox(unused(DataSource.class), clock) {
        @Override
        Optional<Receipt> receipt(String tenant, String source, String eventId) {
            if (unreadable != null) {
                throw unreadable;
            }
            return Optional.ofNullable(messages.get(List.of(tenant, source, eventId)))
                    .map(message -> new Receipt(message.instanceId(), message.fingerprint()));
        }

        @Override
        Received receiveInTransaction(Connection connection, InboxMessage message, Instant retainUntil) {
            assertEquals(clock.now.plus(Duration.ofHours(1)), retainUntil);
            var known = messages.putIfAbsent(List.of(message.tenant(), message.source(), message.eventId()), message);
            if (known != null && !known.fingerprint().equals(message.fingerprint())) {
                throw new UsedEventException();
            }
            return new Received(message, retainUntil, known == null);
        }
    };

    private final InstanceService instances = new InstanceService(unused(InstanceStore.class), unused(WorkflowEngine.class),
            LifecycleFaults.none()) {
        @Override
        public StartResult start(StartRequest request, String reason, Subject cause, InstanceStore.InsertHook onCreate) {
            if (unstarted != null) {
                throw unstarted;
            }
            InstanceRecord known = rows.get(request.idempotencyKey());
            if (known != null) {
                if (!known.requestFingerprint().equals(request.fingerprint())) {
                    throw new IdempotencyKeyReusedException(known.id());
                }
                return new StartResult(known, false);
            }
            InstanceRecord row = InstanceRecord.starting(UlidGenerator.shared().next(), request, clock.now);
            try {
                onCreate.afterInsert(null, row.id());
            } catch (SQLException impossible) {
                throw new AssertionError(impossible);
            }
            causes.add(reason + " by " + cause);
            rows.put(request.idempotencyKey(), row);
            return new StartResult(row, true);
        }
    };

    private EventStarts starts(EventIngressSettings settings) {
        var ids = UlidGenerator.shared();
        var identities = new IdentityAudit(audit::add, clock, ids);
        var authorities = new InstanceAuthorities(new InstanceAuthorityStore(unused(DataSource.class)), new DelegationGrants(
                new DelegationGrantStore(unused(DataSource.class)), identities, clock, ids, Duration.ofDays(1)), identities, clock) {
            @Override
            public InstanceStore.InsertHook bindAtStart(String tenant, Subject owner, Ulid grant, String correlation) {
                assertEquals(null, grant, "nobody has delegated anything to an event");
                return (connection, instance) -> causes.add("authority of " + owner + " in " + tenant);
            }
        };
        Pep pep = new Pep(request -> {
            asked.add(request);
            return new Decision("test", policy, "test", PolicyRef.FAIL_CLOSED, clock.now);
        }, this::record, Duration.ofSeconds(3), clock);
        return new EventStarts(settings, instances, authorities, inbox, pep, this::record, metrics, clock);
    }

    private void record(AuditEvent event) {
        meanwhile.getOrDefault(event.action(), () -> { }).run();
        audit.add(event);
    }

    private final EventStarts starts = starts(starts(Map.of("order", ORDER)));

    private CallerAuthority caller(Subject subject, String tenant, String... scopes) {
        return CallerAuthority.ofUserToken(new VerifiedToken("issuer", subject, Set.of("api"), Set.of(scopes), tenant, clock.now,
                clock.now.plusSeconds(5), "id", List.of()), clock);
    }

    private CallerAuthority shop() {
        return caller(SHOP, "acme", "oa.events.start");
    }

    private static StructuredEvent event(String id, String source, String type, String rest) {
        return StructuredEventTest.parse("{\"specversion\":\"1.0\",\"id\":\"%s\",\"source\":\"%s\",\"type\":\"%s\"%s}"
                .formatted(id, source, type, rest));
    }

    private static StructuredEvent order(String id, String data) {
        return event(id, "urn:shop", "order.created", ",\"data\":" + data);
    }

    private static int refused(org.junit.jupiter.api.function.Executable call) {
        return assertThrows(WebApplicationException.class, call).getResponse().getStatus();
    }

    private List<String> actions() {
        return audit.stream().map(AuditEvent::action).toList();
    }

    private double counted(String outcome) {
        var counter = metrics.find("agentic.events.starts").tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void anApprovedEventStartsItsWorkflowInTheNameOfTheOwner() {
        var started = starts.start(shop(), order("1", "{\"b\":2,\"a\":[1.5,12345678901,\"x\",null,true]}"));

        assertTrue(started.created());
        InstanceRecord row = rows.values().iterator().next();
        assertEquals(started.instance(), row.id());
        assertEquals("acme", row.tenant());
        assertEquals(new Subject(SubjectKind.SERVICE, "order-intake"), row.owner());
        assertEquals(new DefinitionRef("test/orders", "1.0.0"), row.definition());
        assertEquals(java.util.Arrays.asList(1.5, 12345678901L, "x", null, true), row.input().get("a"));
        assertEquals(Set.of("a", "b"), row.input().keySet());
        assertEquals(List.of("authority of " + row.owner() + " in acme", "start.event by " + SHOP), causes);

        InboxMessage stored = messages.values().iterator().next();
        assertEquals(row.id(), stored.instanceId());
        assertEquals("(start)", stored.correlationKey());
        assertEquals(order("1", "{\"a\":[1.5,12345678901,\"x\",null,true],\"b\":2}").canonicalEnvelope(), stored.dataJson());

        AuthorizationRequest question = asked.getFirst();
        assertEquals(SHOP, question.subject());
        assertEquals(ActionKind.OPERATION, question.action());
        assertTrue(question.resource().matches("event:start:[0-9a-f]{64}"), question.resource());
        assertEquals(Set.of("oa.events.start"), question.context().scopes());
        assertEquals(1, asked.size());
        assertEquals(List.of("policy.decision", "event.start.attempt", "event.started"), actions());
        assertEquals(row.id().value(), audit.getLast().attributes().get(AuditKeys.INSTANCE));
        assertEquals(row.idempotencyKey(), audit.getLast().resourceId());
        assertEquals("acme", audit.getLast().attributes().get(AuditKeys.TENANT));
        assertEquals(1, counted("started"));
    }

    @Test
    void theSameEventNeverStartsASecondWorkflow() {
        var first = starts.start(shop(), order("1", "{\"a\":1}"));
        assertEquals(new EventStarts.Started(first.instance(), false), starts.start(shop(), order("1", "{\"a\":1}")));
        assertEquals("event.start.duplicate", actions().getLast());
        assertEquals(409, refused(() -> starts.start(shop(), order("1", "{\"a\":2}"))));

        var newVersion = starts(starts(Map.of("order", new Start("acme", SubjectKind.SERVICE, "shop", "urn:shop", "order.created",
                "test/orders", "2.0.0", "order-intake"))));
        assertEquals(new EventStarts.Started(first.instance(), false), newVersion.start(shop(), order("1", "{\"a\":1}")),
                "also when the event starts another version by now");
        assertEquals(1, rows.size());

        unstarted = new StartCapacityException();
        assertEquals(new EventStarts.Started(first.instance(), false), starts.start(shop(), order("1", "{\"a\":1}")),
                "a repeat needs no start");
        unstarted = null;

        messages.clear(); // The receipt has been deleted after its time.
        assertEquals(new EventStarts.Started(first.instance(), false), starts.start(shop(), order("1", "{\"a\":1}")));
        assertEquals(409, refused(() -> starts.start(shop(), order("1", "{\"a\":2}"))));
        assertEquals(1, rows.size());
        assertEquals(4, counted("duplicate"));

        assertNotEquals(first.instance(), starts.start(shop(), order("2", "{\"a\":1}")).instance());
        assertEquals(2, rows.size());
    }

    /** Another process had started the same event between the two looks at the database. */
    @Test
    void aProcessThatWasFasterDecides() {
        InstanceRecord other = InstanceRecord.starting(UlidGenerator.shared().next(), new StartRequest("acme", SHOP,
                new DefinitionRef("test/orders", "2.0.0"), Map.of(), "other"), clock.now);
        meanwhile.put("event.start.attempt", () -> {
            unstarted = new IdempotencyKeyReusedException(other.id());
            messages.put(List.of("acme", "urn:shop", "1"), new InboxMessage("acme", "urn:shop", "1", "order.created", other.id(),
                    "(start)", order("1", "{}").canonicalEnvelope()));
        });
        assertEquals(new EventStarts.Started(other.id(), false), starts.start(shop(), order("1", "{}")));
        messages.clear();
        assertEquals(409, refused(() -> starts.start(shop(), order("1", "{\"a\":1}"))), "it was another event");

        unstarted = null;
        meanwhile.put("event.start.attempt", () -> {
            meanwhile.clear();
            assertTrue(starts.start(shop(), event("2", "urn:shop", "order.created", ",\"subject\":\"7\",\"data\":{}")).created());
        });
        assertEquals(409, refused(() -> starts.start(shop(), order("2", "{}"))), "another event with the same data");
        assertEquals(1, rows.size());
    }

    @Test
    void theSameIdFromAnotherSourceIsAnotherEvent() {
        var both = starts(starts(Map.of("order", ORDER, "market", new Start("acme", SubjectKind.SERVICE, "shop", "urn:market",
                "order.created", "test/orders", "1.0.0", "order-intake"))));
        var first = both.start(shop(), order("1", "{}"));
        var second = both.start(shop(), event("1", "urn:market", "order.created", ",\"data\":{}"));
        assertTrue(second.created());
        assertNotEquals(first.instance(), second.instance());
        assertTrue(rows.containsKey("event-612b28dba616b92bc290ec9f1950f6e159698f946b26728f889768b89ddad7a5"),
                "every version has to come to the same key: " + rows.keySet());
    }

    @Test
    void anEventThatWasUsedForSomethingElseStartsNothing() {
        messages.put(List.of("acme", "urn:shop", "1"), new InboxMessage("acme", "urn:shop", "1", "order.created",
                UlidGenerator.shared().next(), "payment", order("1", "{}").canonicalEnvelope()));
        assertEquals(409, refused(() -> starts.start(shop(), order("1", "{}"))));
        assertEquals(0, rows.size());
        assertEquals(1, counted("denied"));
    }

    @Test
    void onlyTheApprovedProducerStartsSomething() {
        Subject person = new Subject(SubjectKind.USER, "shop");
        Subject other = new Subject(SubjectKind.SERVICE, "market");
        for (CallerAuthority caller : List.of(caller(person, "acme", "oa.events.start"), caller(other, "acme", "oa.events.start"),
                caller(SHOP, "umbrella", "oa.events.start"))) {
            assertEquals(403, refused(() -> starts.start(caller, order("1", "{}"))));
            assertEquals("event.start.denied", actions().getLast());
        }
        for (StructuredEvent event : List.of(event("1", "urn:shop", "order.paid", ""), event("1", "urn:shop:", "order.created", ""))) {
            assertEquals(403, refused(() -> starts.start(shop(), event)));
            assertEquals("event.start.denied", actions().getLast());
        }
        assertEquals(5, counted("denied"));
        assertEquals(0, rows.size());
        assertEquals(0, messages.size());
    }

    @Test
    void nobodyCanSendADecisionOfAPerson() {
        for (StructuredEvent forged : List.of(event("1", HumanDecisionWake.SOURCE, "order.created", ""),
                event("1", "urn:shop", HumanDecisionWake.TYPE, ""))) {
            assertEquals(403, refused(() -> starts.start(shop(), forged)));
        }
        assertEquals(0, asked.size());
    }

    @Test
    void whoeverIsNotVerifiedIsRefusedAtOnce() {
        for (var provenance : CallerContext.Provenance.values()) {
            var forged = CallerAuthority.unverified(new CallerContext("acme", SHOP, Set.of("oa.events.start"), provenance), clock);
            assertThrows(WebApplicationException.class, () -> starts.start(forged, order("1", "{}")), provenance.name());
        }
        // An agent that acts for somebody who could start the workflow.
        var agent = CallerAuthority.ofDelegatedToken(new VerifiedToken("issuer", SHOP, Set.of("api"), Set.of("oa.events.start"),
                "acme", clock.now, clock.now.plusSeconds(5), "id", List.of("agent")), clock, (required, now) -> { });
        assertEquals(403, refused(() -> starts.start(agent, order("1", "{}"))));
        assertEquals(403, refused(() -> starts.start(null, order("1", "{}"))));
        assertEquals(0, asked.size());
        assertEquals(0, audit.size());
    }

    @Test
    void withoutThePolicyNothingStarts() {
        policy = DecisionOutcome.DENY;
        assertEquals(403, refused(() -> starts.start(shop(), order("1", "{}"))));
        policy = DecisionOutcome.ERROR;
        assertEquals(503, refused(() -> starts.start(shop(), order("1", "{}"))));
        assertEquals(0, rows.size());
        assertEquals(1, counted("denied"));
        assertEquals(1, counted("unavailable"));
    }

    @Test
    void withoutTheAuditTrailNothingStarts() {
        meanwhile.put("event.start.attempt", () -> {
            throw new IllegalStateException("no audit");
        });
        assertEquals(503, refused(() -> starts.start(shop(), order("1", "{}"))));
        assertEquals(0, rows.size());

        meanwhile.clear();
        meanwhile.put("event.started", () -> {
            throw new IllegalStateException("no audit");
        });
        assertEquals(503, refused(() -> starts.start(shop(), order("1", "{}"))), "the producer has to ask again");
        meanwhile.clear();
        assertFalse(starts.start(shop(), order("1", "{}")).created());
        assertEquals(1, rows.size());
        assertEquals(2, counted("unavailable"));
    }

    @Test
    void theRightToStartIsJudgedAgainAfterEveryDelay() {
        for (String slow : List.of("policy.decision", "event.start.attempt")) {
            CallerAuthority caller = shop();
            meanwhile.put(slow, () -> clock.now = clock.now.plusSeconds(10));
            assertEquals(401, refused(() -> starts.start(caller, order("1", "{}"))), slow);
            assertEquals(0, rows.size(), slow);
            meanwhile.clear();
        }
        CallerAuthority caller = shop();
        meanwhile.put("event.started", () -> clock.now = clock.now.plusSeconds(10));
        assertEquals(401, refused(() -> starts.start(caller, order("1", "{}"))), "who asked must not get the answer any more");
        assertEquals(1, rows.size());
    }

    @Test
    void theDataIsTheInputSoItHasToBeAnObject() {
        assertDoesNotThrow(() -> starts.start(shop(), event("none", "urn:shop", "order.created", "")));
        assertEquals(Map.of(), rows.values().iterator().next().input());
        for (String unusable : List.of(",\"data\":null", ",\"data\":[]", ",\"data\":\"{}\"", ",\"data\":1",
                ",\"data\":{\"n\":1e999}", ",\"data\":{\"list\":[{\"n\":-1e999}]}",
                ",\"datacontenttype\":\"application/json\",\"data_base64\":\"e30=\"",
                ",\"datacontenttype\":\"text/plain\",\"data\":\"{}\"")) {
            assertEquals(400, refused(() -> starts.start(shop(), event("1", "urn:shop", "order.created", unusable))), unusable);
        }
        assertEquals(1, rows.size());
        assertEquals(400, refused(() -> starts.start(shop(), order("x".repeat(257), "{}"))), "no key can be stored for it");
    }

    @Test
    void whatCannotBeDoneNowCanBeTriedAgain() {
        for (RuntimeException failure : List.of(new DefinitionNotFoundException(new DefinitionRef("test/orders", "1.0.0")),
                new StartCapacityException(), new StoreUnavailableException("no database", null))) {
            unstarted = failure;
            assertEquals(503, refused(() -> starts.start(shop(), order("1", "{}"))), failure.toString());
        }
        unreadable = new StoreUnavailableException("no database", null);
        assertEquals(503, refused(() -> starts.start(shop(), order("1", "{}"))));
        assertEquals(4, counted("unavailable"));
        unstarted = null;
        unreadable = null;
        assertTrue(starts.start(shop(), order("1", "{}")).created());
    }
}
