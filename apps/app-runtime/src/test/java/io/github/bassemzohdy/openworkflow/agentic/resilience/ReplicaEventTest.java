package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * Many workflows on two replicas wait for events. The producer does not know which replica runs a workflow, and sends each event
 * again until one of them has confirmed it. Meanwhile a replica is lost, or its connection to the database.
 */
class ReplicaEventTest extends ReplicaSupport {

    /** Of each replica. */
    private static final int WORKFLOWS = 100;
    /** So many calls one process makes at a time. Only those without a recorded answer are repeated. */
    private static final int CALLS = 20;

    /** The workflows by what the service calls them. */
    private final Map<String, String> orders = new HashMap<>();
    private List<Replica> both;

    private void twoWithWaitingWorkflows() throws Exception {
        both = List.of(new Replica("one", "load-test/two-events", WORKFLOWS), new Replica("two", "load-test/two-events", WORKFLOWS));
        Files.createFile(notes.resolve("begin"));
        until("all workflows wait", () -> count("task.instance where status = 'WAITING'") == 2 * WORKFLOWS);
        try (var statement = database().createStatement();
             var row = statement.executeQuery("select idempotency_key, id from task.instance")) {
            while (row.next()) {
                orders.put(row.getString(1), row.getString(2));
            }
        }
    }

    /** Sends the event to one replica after the other, until one confirms it. */
    private void send(String order, int first, String step) throws Exception {
        String event = """
                {"specversion": "1.0", "source": "urn:test:shop", "id": "%s-%s", "type": "order.%s", "data": {"number": "%s"}}"""
                .formatted(step, order, step, order);
        for (int i = 0; i < 100; i++) {
            Replica to = both.get((first + i) % 2);
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + to.port + "/instances/" + orders.get(order)
                            + "/events/" + step)).header("Content-Type", "application/cloudevents+json")
                    .header("Authorization", "Bearer " + Files.readString(notes.resolve(to.name + "-shop")))
                    .timeout(Duration.ofSeconds(2)).POST(HttpRequest.BodyPublishers.ofString(event)).build();
            try {
                var answer = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
                if (answer.statusCode() / 100 == 2) {
                    return;
                }
                assertTrue(answer.statusCode() >= 500 || answer.statusCode() == 429, answer.statusCode() + answer.body());
            } catch (IOException silent) {
                // It is lost, or cannot reach its database.
            }
            Thread.sleep(100);
        }
        throw failure("nobody confirms " + event);
    }

    /** Both events of all workflows, also of those that do not wait for the second one yet. */
    private List<Future<?>> sendAll(ExecutorService producers) {
        List<Future<?>> sent = new ArrayList<>();
        int number = 0;
        for (String step : List.of("paid", "delivered")) {
            for (String order : orders.keySet()) {
                int first = number++;
                sent.add(producers.submit(() -> {
                    send(order, first, step);
                    return null;
                }));
            }
        }
        return sent;
    }

    private void allEndWithEachEventUsedOnce(int repeatedAtMost) throws Exception {
        until("the end of all", () -> count("task.instance where status = 'COMPLETED'") == 2 * WORKFLOWS);
        var expected = new TreeSet<String>();
        orders.keySet().forEach(order -> List.of("paid", "delivered").forEach(step -> expected.add(order + "/" + step + "-" + order)));
        List<String> requests = service.requests();
        assertEquals(expected, new TreeSet<>(requests), "each workflow got its own events");
        int repeated = requests.size() - expected.size();
        assertTrue(repeated <= repeatedAtMost, () -> "repeated: " + requests.stream().filter(
                request -> Collections.frequency(requests, request) > 1).sorted().toList());
        assertEquals(4 * WORKFLOWS, count("inbox.message"));
        assertEquals(4 * WORKFLOWS, count("inbox.checkpoint_receipt"), "each event was used once");
        until("the removal of the records", () -> count("public.workflowinstanceentity") == 0);
    }

    @Test
    void eventsReachWorkflowsWhicheverReplicaReceivesThem() throws Exception {
        twoWithWaitingWorkflows();
        try (var producers = Executors.newFixedThreadPool(16)) {
            for (Future<?> sent : sendAll(producers)) {
                sent.get();
            }
        }
        allEndWithEachEventUsedOnce(0);
    }

    @Test
    void theOtherReplicaGoesOnWithTheEventsOfTheOneThatIsLost() throws Exception {
        twoWithWaitingWorkflows();
        try (var producers = Executors.newFixedThreadPool(16)) {
            List<Future<?>> all = sendAll(producers);
            until("some events were used", () -> count("inbox.checkpoint_receipt") > WORKFLOWS / 2);
            both.get(0).kill();
            for (Future<?> sent : all) {
                sent.get();
            }
        }
        allEndWithEachEventUsedOnce(CALLS);
        assertEquals(200, both.get(1).health("ready"));
    }

    /** It goes on delivering what it has read, and cannot record that. */
    @Test
    void aReplicaWithoutDatabaseUsesNoEventASecondTime() throws Exception {
        twoWithWaitingWorkflows();
        try (var producers = Executors.newFixedThreadPool(16)) {
            List<Future<?>> all = sendAll(producers);
            until("some events were used", () -> count("inbox.checkpoint_receipt") > WORKFLOWS / 2);
            // It asks for a new process if it cannot record an answer, so one of its calls has to be open.
            service.stopAnswering();
            int before = service.requests().size();
            until("an open call", () -> {
                List<String> requests = service.requests();
                return requests.subList(before, requests.size()).stream().anyMatch(request -> request.startsWith("one-"));
            });
            both.get(0).cable.block();
            service.answer();
            for (Future<?> sent : all) {
                sent.get();
            }
        }
        until("the end of all", () -> count("task.instance where status = 'COMPLETED'") == 2 * WORKFLOWS);
        both.get(0).cable.repair();
        allEndWithEachEventUsedOnce(CALLS);
        assertEquals(200, both.get(1).health("ready"));
        until("the request for a new process", () -> both.get(0).health("live") == 503);
    }

    /** The reconciler of the other replica waits for that lock itself, and has begun to do so while the lease was still valid. */
    @Test
    void aLockOfALostReplicaIsReleasedAlsoWhenTheReconcilerWaitsForIt() throws Exception {
        twoWithWaitingWorkflows();
        String holder;
        try (var statement = database().createStatement(); var row = statement.executeQuery(
                "select holder from task.instance where idempotency_key = 'one-0'")) {
            row.next();
            holder = row.getString(1);
        }
        try (var lost = sessionOf("open-workflow " + holder); var statement = lost.createStatement()) {
            lost.setAutoCommit(false);
            // The other replica must end this workflow, because its wait is over.
            statement.execute("update task.instance set wait_deadline = now() - interval '1 minute' where idempotency_key = 'two-0'");
            lost.commit();
            statement.execute("select 1 from task.instance where idempotency_key = 'two-0' for update");
            until("the reconciler waits", () -> count("pg_stat_activity where wait_event_type = 'Lock'") > 0);
            both.get(0).kill();
            until("the takeover", () -> count("task.instance where status = 'WAITING' and holder <> '" + holder + "'") == 2 * WORKFLOWS - 1);
        }
    }
}
