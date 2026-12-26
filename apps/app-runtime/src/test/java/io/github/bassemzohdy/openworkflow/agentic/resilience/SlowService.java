package io.github.bassemzohdy.openworkflow.agentic.resilience;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** An outside service that remembers what it was asked, and answers when the test says so. Each order has its own address. */
final class SlowService implements AutoCloseable {

    /** @param type null for no content type */
    record Answer(int status, String type, String body) {
    }

    private final HttpServer server;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, Answer> answers = new ConcurrentHashMap<>();
    private final Map<String, String> pauses = new ConcurrentHashMap<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> keys = new CopyOnWriteArrayList<>();
    private final Map<String, String> bodies = new ConcurrentHashMap<>();
    private final Map<String, String> traces = new ConcurrentHashMap<>();
    private final Map<String, CountDownLatch> gates = new ConcurrentHashMap<>();
    private final Set<String> released = ConcurrentHashMap.newKeySet();
    private volatile CountDownLatch gate = new CountDownLatch(0);

    SlowService() throws IOException {
        this(0);
    }

    SlowService(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 1_000);
        server.setExecutor(threads);
        server.createContext("/", exchange -> {
            try (exchange) {
                String request = exchange.getRequestURI().getPath().substring(1);
                bodies.put(request, new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                requests.add(request);
                Optional.ofNullable(exchange.getRequestHeaders().getFirst("Idempotency-Key")).ifPresent(keys::add);
                Optional.ofNullable(exchange.getRequestHeaders().getFirst("traceparent")).ifPresent(
                        trace -> traces.put(request, trace));
                CountDownLatch closed = gates.getOrDefault(request, gate);
                for (int i = 0; i < 6_000 && !released.contains(request) && !closed.await(20, TimeUnit.MILLISECONDS); i++) {
                    // Nobody has opened it yet.
                }
                Answer answer = answers.getOrDefault(request, new Answer(200, "application/json", "{}"));
                if (answer.type() != null) {
                    exchange.getResponseHeaders().add("Content-Type", answer.type());
                }
                Optional.ofNullable(pauses.get(request)).ifPresent(
                        pause -> exchange.getResponseHeaders().add("Retry-After", pause));
                byte[] body = answer.body().getBytes(
                        String.valueOf(answer.type()).contains("ISO-8859-1") ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(answer.status(), body.length == 0 ? -1 : body.length);
                if (body.length > 0) {
                    exchange.getResponseBody().write(body);
                }
            } catch (InterruptedException stopping) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
    }

    String address(String order) {
        return "http://localhost:" + server.getAddress().getPort() + "/" + order + "/";
    }

    int port() {
        return server.getAddress().getPort();
    }

    void plan(String request, Answer answer) {
        answers.put(request, answer);
    }

    /** The answer to this request says how long the service wants to be left alone. */
    void planPause(String request, String retryAfter) {
        pauses.put(request, retryAfter);
    }

    /** From now on nobody gets an answer. */
    void stopAnswering() {
        gate = new CountDownLatch(1);
    }

    /** This request gets no answer. */
    void stopAnswering(String request) {
        gates.put(request, new CountDownLatch(1));
    }

    /** Answers this request, although the others still wait. */
    void answer(String request) {
        released.add(request);
    }

    /** Answers all who wait, and all others at once. */
    void answer() {
        gate.countDown();
        gates.values().forEach(CountDownLatch::countDown);
    }

    /** In the order in which they came, as order/what. */
    List<String> requests() {
        return List.copyOf(requests);
    }

    /** Those of the requests that had one. */
    List<String> keys() {
        return List.copyOf(keys);
    }

    /** Null if the request had none. */
    String traceparent(String request) {
        return traces.get(request);
    }

    String body(String request) {
        return bodies.get(request);
    }

    @Override
    public void close() {
        answer();
        server.stop(0);
        threads.shutdownNow();
    }
}
