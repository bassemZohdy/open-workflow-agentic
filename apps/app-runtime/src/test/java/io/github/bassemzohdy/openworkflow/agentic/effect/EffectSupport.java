package io.github.bassemzohdy.openworkflow.agentic.effect;

import com.sun.net.httpserver.HttpServer;
import io.github.bassemzohdy.openworkflow.agentic.contracts.common.ThreadId;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectKey;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.restassured.RestAssured;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** For tests with workflows that call {@link RememberingService} through the effect ledger. */
abstract class EffectSupport extends WorkflowApiSupport {

    static final String TENANT = "effects";

    /** Approves the calls of the other workflows in {@code flow/effect-*.yaml}. */
    static Map<String, String> approvals() {
        Map<String, String> settings = orderApprovals();
        approve(settings, "bundle-gift", "bundle", "do/0/bundle/try/0/group/do/0/gifts/do/0/gift", "PT1H");
        approve(settings, "bundle-ship", "bundle", "do/0/bundle/try/1/ship", "PT1H");
        approve(settings, "nested-charge", "nested", "do/0/outer/try/0/inner/try/0/charge", "PT1H");
        approve(settings, "nested-ship", "nested", "do/0/outer/try/0/inner/try/1/ship", "PT1H");
        approve(settings, "patient", "patient", "do/0/order/try/0/charge", "PT0S");
        approve(settings, "pay", "pay", "do/0/pay/try/0/charge", "PT0S");
        settings.put("agentic.effects.calls.pay.time-limit", "PT2S");
        approve(settings, "remind", "remind", "do/1/remind", "PT1H");
        approve(settings, "timed", "timed", "do/0/pay/try/0/charge", "PT1H");
        approve(settings, "refund-charge", "refund", "do/0/order/try/0/charge", "PT1H");
        approve(settings, "refund-ship", "refund", "do/0/order/try/1/ship", "PT1H");
        undo(settings, "refund", "refund", "do/0/order/catch/do/0/refund", "PT1H", "refund-charge");
        approve(settings, "again-charge", "again", "do/0/order/try/0/charge", "PT1H");
        undo(settings, "again-refund", "again", "do/0/order/catch/do/0/refund", "PT1H", "again-charge");
        approve(settings, "book", "trip", "do/0/hotel/try/0/book", "PT0S");
        undo(settings, "unbook", "trip", "do/1/flight/catch/do/0/unbook", "PT0S", "book");
        approve(settings, "borrow", "loan", "do/0/rounds/do/0/group/do/0/borrow", "PT1H");
        undo(settings, "return", "loan", "do/0/rounds/do/1/return", "PT1H", "borrow");
        return settings;
    }

    /** Approves only the calls of {@code flow/effect-order.yaml}. */
    static Map<String, String> orderApprovals() {
        Map<String, String> settings = new HashMap<>();
        approve(settings, "charge", "order", "do/0/order/try/0/charge", "PT1H");
        approve(settings, "ship", "order", "do/0/order/try/1/ship", "PT1H");
        approve(settings, "gift", "order", "do/1/gifts/do/0/gift", "PT1H");
        return settings;
    }

    /** Approves only the calls of {@code flow/effect-purchase.yaml}. */
    static Map<String, String> purchaseApprovals() {
        Map<String, String> settings = new HashMap<>();
        approve(settings, "purchase-charge", "purchase", "do/0/order/try/0/charge", "PT1H");
        approve(settings, "purchase-ship", "purchase", "do/0/order/try/2/ship", "PT1H");
        undo(settings, "purchase-refund", "purchase", "do/0/order/catch/do/0/refund", "PT1H", "purchase-charge");
        return settings;
    }

    /** Approves the call of {@code flow/effect-payout.yaml}. Its service does not promise to recognize a repeated one. */
    static Map<String, String> payoutApprovals() {
        Map<String, String> settings = new HashMap<>();
        approve(settings, "payout", "payout", "do/0/payout/try/1/pay", "PT0S");
        return settings;
    }

    private static void approve(Map<String, String> settings, String name, String definition, String position, String window) {
        Map.of("definition", "effect-test/" + definition, "definition-version", "1.0.0", "position", position,
                "replay-window", window, "rejected-statuses", "422", "max-concurrent", "1")
                .forEach((key, value) -> settings.put("agentic.effects.calls." + name + "." + key, value));
    }

    private static void undo(Map<String, String> settings, String name, String definition, String position, String window,
                             String original) {
        approve(settings, name, definition, position, window);
        settings.put("agentic.effects.calls." + name + ".undoes", original);
    }

    static String service(String order) {
        return "http://localhost:" + RestAssured.port + "/test/service/" + order + "/";
    }

    static String order(String definition, String order) throws Exception {
        return start(TENANT, "effect-test/" + definition, Map.of("service", service(order), "changing", false));
    }

    List<String> list(String select, Object... values) throws SQLException {
        RememberingService.prepare(dataSource);
        List<String> found = new ArrayList<>();
        try (var c = dataSource.getConnection(); var s = c.prepareStatement(select)) {
            for (int i = 0; i < values.length; i++) {
                s.setObject(i + 1, values[i]);
            }
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    found.add(r.getString(1));
                }
            }
        }
        return found;
    }

    /** The keys of the requests that the service got, in order. */
    List<String> requests(String order, String what) throws SQLException {
        return list("select key from service_test.request where order_id = ? and what = ? order by number", order, what);
    }

    int done(String order, String what) throws SQLException {
        return list("select key from service_test.done where order_id = ? and what = ?", order, what).size();
    }

    /** The states of the workflow's effects at this step, oldest first. */
    List<String> effectStates(String instance, String step) throws SQLException {
        return list("""
                select l.state from effect.ledger l join effect.audit_scope a using (thread_name, node_id, idempotency_key)
                where a.registry_instance_id = ? and l.node_id like ? order by l.created_at""", instance, "%/" + step);
    }

    /** The errors that the workflow handled. The call that tells them is not approved, so it has no key. */
    List<String> caught(String order) throws SQLException {
        return list("select substr(what, 8) from service_test.request where order_id = ? and what like 'caught-%' and key is null",
                order);
    }

    /** The call of {@code flow/effect-pay.yaml}, once its outcome is in the queue for somebody. */
    EffectKey unresolved(String instance, String order) throws Exception {
        until("the unknown outcome", () -> list("""
                select reason from effect.manual_resolution join effect.audit_scope using (thread_name, node_id, idempotency_key)
                where registry_instance_id = ? and closed_at is null""", instance).size() == 1);
        String key = requests(order, "charge").getLast();
        return new EffectKey(ThreadId.parse(list("select thread_name from effect.ledger where idempotency_key = ?", key)
                .getFirst()), "do/0/pay/try/0/charge", key);
    }

    /** Answers each request with this status and tells the keys. */
    static HttpServer service(int port, int status, List<String> keys) throws Exception {
        HttpServer service = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        service.createContext("/", exchange -> {
            try (exchange) {
                byte[] answer = "{\"receipt\": 1}".getBytes(StandardCharsets.UTF_8);
                exchange.getRequestBody().readAllBytes();
                keys.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, answer.length);
                exchange.getResponseBody().write(answer);
            }
        });
        service.start();
        return service;
    }

    static int freePort() throws Exception {
        try (var free = new ServerSocket(0)) {
            return free.getLocalPort();
        }
    }

    int unknownOutcomes(String instance) throws Exception {
        return list("select e.reason from effect.event e join effect.audit_scope using (thread_name, node_id, idempotency_key) "
                + "where registry_instance_id = ? and e.reason = 'effect.outcome.unknown'", instance).size();
    }
}
