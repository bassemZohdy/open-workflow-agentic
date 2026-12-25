package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.event.HumanDecisionWake;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.EventStartsTest.Start;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DefinitionRef;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** What a deployment may approve. A mistake has to prevent the start of the application. */
class StartRoutesTest {

    private static final Start ORDER = order("order.created", "test/orders", "1.0.0", "order-intake");

    private static Start order(String type, String definition, String version, String owner) {
        return new Start("acme", SubjectKind.SERVICE, "shop", "urn:shop", type, definition, version, owner);
    }

    private static EventIngressSettings settings(EventIngressSettings.Start... starts) {
        Map<String, EventIngressSettings.Start> named = new LinkedHashMap<>();
        for (EventIngressSettings.Start start : starts) {
            named.put("start-" + named.size(), start);
        }
        return EventStartsTest.starts(named);
    }

    private static void refused(EventIngressSettings settings, String what) {
        var refused = assertThrows(IllegalArgumentException.class, () -> new EventPolicyProducer().validateBindings(null, settings),
                what);
        assertTrue(settings.starts().size() > 256 || refused.getMessage().startsWith("agentic.events.starts.start-"),
                refused.getMessage());
    }

    @Test
    void anEventHasOneWorkflow() {
        StartRoutes routes = new StartRoutes(settings(ORDER, order("order.changed", "test/changes", "2.1", "change-intake")));
        Subject shop = new Subject(SubjectKind.SERVICE, "shop");
        assertEquals(Optional.of(new StartRoutes.Route(new DefinitionRef("test/orders", "1.0.0"),
                new Subject(SubjectKind.SERVICE, "order-intake"))), routes.of("acme", shop, "urn:shop", "order.created"));
        assertEquals(new DefinitionRef("test/changes", "2.1"),
                routes.of("acme", shop, "urn:shop", "order.changed").orElseThrow().definition());
        assertEquals(Optional.empty(), routes.of("acme", shop, "urn:shop", "order.paid"));

        refused(settings(ORDER, order("order.created", "test/other", "1.0.0", "order-intake")), "another workflow");
        refused(settings(ORDER, ORDER), "the same entry twice");
        assertDoesNotThrow(() -> new EventPolicyProducer().validateBindings(null, settings()));
        assertDoesNotThrow(() -> new EventPolicyProducer().validateBindings(null, settings(ORDER)));
    }

    @Test
    void theWorkflowRunsInTheNameOfAServiceThatIsNotThePlatform() {
        refused(settings(order("order.created", "test/orders", "1.0.0", "agentic-runtime")), "the platform");
        refused(settings(order("order.created", "test/orders", "1.0.0", "system:event-recovery")), "a part of the platform");
        refused(settings(order("order.created", "test/orders", "1.0.0", " ")), "nobody");
        refused(settings(order("order.created", "test/orders", "1.0.0", "x".repeat(257))), "a name that cannot be stored");
    }

    @Test
    void theSettingsHaveToBeUsable() {
        refused(settings(order(HumanDecisionWake.TYPE, "test/orders", "1.0.0", "order-intake")), "the decision of a person");
        refused(settings(new Start("acme", SubjectKind.SERVICE, "shop", HumanDecisionWake.SOURCE, "order.created", "test/orders",
                "1.0.0", "order-intake")), "the source of such decisions");
        refused(settings(new Start(" ", SubjectKind.SERVICE, "shop", "urn:shop", "order.created", "test/orders", "1.0.0", "o")),
                "no tenant");
        refused(settings(new Start("acme", SubjectKind.SERVICE, "", "urn:shop", "order.created", "test/orders", "1.0.0", "o")),
                "no producer");
        refused(settings(new Start("acme", SubjectKind.SERVICE, "shop", "not a URI", "order.created", "test/orders", "1.0.0",
                "o")), "no source of an event");
        refused(settings(order(" ", "test/orders", "1.0.0", "o")), "no type");
        refused(settings(order("order.created", "orders", "1.0.0", "o")), "no namespace");
        refused(settings(order("order.created", "test/orders", "latest version", "o")), "no exact version");
        EventIngressSettings.Start[] many = new EventIngressSettings.Start[257];
        for (int i = 0; i < many.length; i++) {
            many[i] = order("order." + i, "test/orders", "1.0.0", "o");
        }
        refused(settings(many), "too many");
        assertDoesNotThrow(() -> new StartRoutes(settings(java.util.Arrays.copyOf(many, 256))));
    }

    @Test
    void noStepCanBeAddressedLikeAStart() {
        EventIngressSettings settings = GovernedListensFixture.producers(new GovernedListensFixture.Producer("acme", "urn:shop",
                Set.of("order.paid"), Set.of("test/orders"), Set.of("payment", EventStarts.CORRELATION)));
        assertThrows(IllegalArgumentException.class, () -> new ProducerBindings(settings));
    }

    @Test
    void theHashNamesTheApprovalsAndNothingElse() {
        Start other = order("order.changed", "test/changes", "2.1", "change-intake");
        String hash = new StartRoutes(settings(ORDER, other)).hash();
        Map<String, EventIngressSettings.Start> renamed = new HashMap<>(Map.of("a", other, "b", ORDER));
        assertEquals(hash, new StartRoutes(EventStartsTest.starts(renamed)).hash());
        for (List<EventIngressSettings.Start> changed : List.<List<EventIngressSettings.Start>>of(List.of(ORDER), List.of(other),
                List.of(order("order.created", "test/orders", "1.0.1", "order-intake"), other),
                List.of(order("order.created", "test/orders", "1.0.0", "someone"), other),
                List.of(new Start("acme", SubjectKind.USER, "shop", "urn:shop", "order.created", "test/orders", "1.0.0",
                        "order-intake"), other))) {
            assertNotEquals(hash, new StartRoutes(settings(changed.toArray(EventIngressSettings.Start[]::new))).hash());
        }
        assertEquals(Duration.ofHours(1), settings().retention());
    }
}
