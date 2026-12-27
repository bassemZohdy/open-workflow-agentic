package io.github.bassemzohdy.openworkflow.agentic.effect;

import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.NoCallerGate;
import jakarta.inject.Inject;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Response;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

/**
 * A service as {@code agentic.effects.calls} expects it: it does nothing twice for the same key. What it did is in the
 * database, so it survives the crash of a test. A test can plan how it behaves.
 */
@NoCallerGate("for tests")
@Path("/test/service/{order}/{what}")
public class RememberingService {

    enum Behavior {
        /** Does it and answers. */
        ANSWER,
        /** Does it, and answers with 204. */
        ANSWER_NOTHING,
        /** Does it, but the answer is an error that says nothing. */
        LOSE_ANSWER,
        /** Does not do it, and says so. */
        REJECT,
        /** Does it, and answers when the test says so. */
        ANSWER_LATER,
        /** Does it, and then the computer stops. */
        CRASH
    }

    private static final Map<String, Deque<Behavior>> PLANS = new ConcurrentHashMap<>();
    private static final Map<String, CountDownLatch> LATER = new ConcurrentHashMap<>();
    private static boolean prepared;

    @Inject DataSource dataSource;

    /** The next requests get these behaviors, and all after them the last one. */
    static void plan(String order, String what, Behavior... behaviors) {
        PLANS.put(order + "/" + what, new ArrayDeque<>(List.of(behaviors)));
    }

    static void answerNow(String order) {
        LATER.computeIfAbsent(order, key -> new CountDownLatch(1)).countDown();
    }

    static synchronized void prepare(DataSource dataSource) throws SQLException {
        if (!prepared) {
            try (var c = dataSource.getConnection(); var s = c.createStatement()) {
                try (var there = s.executeQuery("select to_regclass('service_test.done')")) {
                    there.next();
                    prepared = there.getString(1) != null;
                }
                if (prepared) {
                    return;
                }
                s.execute("""
                        create schema if not exists service_test;
                        create table if not exists service_test.request (number bigint generated always as identity,
                            order_id text not null, what text not null, key text, facts bigint not null);
                        create table if not exists service_test.done (number bigint generated always as identity,
                            order_id text not null, what text not null, key text not null unique)""");
            }
            prepared = true;
        }
    }

    private static Behavior next(String plan) {
        Deque<Behavior> planned = PLANS.getOrDefault(plan, new ArrayDeque<>(List.of(Behavior.ANSWER)));
        synchronized (planned) {
            return planned.size() > 1 ? planned.poll() : planned.peek();
        }
    }

    @POST
    @Produces("application/json")
    public Response serve(@PathParam("order") String order, @PathParam("what") String what,
                          @HeaderParam("Idempotency-Key") String key) throws Exception {
        prepare(dataSource);
        Behavior behavior = next(order + "/" + what);
        try (var c = dataSource.getConnection()) {
            // The audit trail must know of the call before the service does.
            try (var s = c.prepareStatement("insert into service_test.request (order_id, what, key, facts) values (?, ?, ?, "
                    + "(select count(*) from effect.ledger l join audit.event e on e.event_type = 'effect.dispatch' "
                    + "and e.attributes ->> 'effect.request' = l.request_fingerprint and e.attributes ->> 'effect.key' = "
                    + "effect.audit_fingerprint('oa.effect.audit-key.v1', l.thread_name, l.node_id, l.idempotency_key) "
                    + "where l.idempotency_key = ? and l.state = 'INTENDED'))")) {
                s.setString(1, order);
                s.setString(2, what);
                s.setString(3, key);
                s.setString(4, key);
                s.executeUpdate();
            }
            if (behavior == Behavior.REJECT) {
                return Response.status(422).entity(Map.of("title", "no")).build();
            }
            String once = key == null ? UUID.randomUUID().toString() : key;
            try (var s = c.prepareStatement(
                    "insert into service_test.done (order_id, what, key) values (?, ?, ?) on conflict do nothing")) {
                s.setString(1, order);
                s.setString(2, what);
                s.setString(3, once);
                s.executeUpdate();
            }
            if (behavior == Behavior.CRASH) {
                Runtime.getRuntime().halt(137);
            }
            if (behavior == Behavior.ANSWER_NOTHING) {
                return Response.noContent().build();
            }
            if (behavior == Behavior.LOSE_ANSWER) {
                return Response.status(503).build();
            }
            try (var s = c.prepareStatement("select number from service_test.done where key = ?")) {
                s.setString(1, once);
                try (var r = s.executeQuery()) {
                    r.next();
                    long receipt = r.getLong(1);
                    if (behavior == Behavior.ANSWER_LATER) {
                        LATER.computeIfAbsent(order, same -> new CountDownLatch(1)).await(60, TimeUnit.SECONDS);
                    }
                    return Response.ok(Map.of("receipt", receipt)).build();
                }
            }
        }
    }
}
