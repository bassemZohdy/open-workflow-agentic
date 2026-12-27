package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.bassemzohdy.openworkflow.agentic.testkit.process.ManagedProcess;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Process-level acceptance of the run lifecycle (WP-105c, scope item 6). The application runs as child JVMs on the
 * fresh database created on the server named by {@code DB_URL} (dropped at the end); each run is killed with SIGKILL ({@link ManagedProcess#kill()}), and the next run
 * starts on the same database.
 *
 * <p>Scenario A: a kill during the effect call. Without the reconciler the restored instance stays idle; with it the
 * instance resumes, the effect runs again with a higher resume epoch, and the instance completes when the event
 * arrives. Scenario B: a kill at each point of a start before the engine has begun the workflow (dev fault points); the
 * reconciler starts it. Both end with one registry row per request key. The other scenarios: a wait whose
 * deadline passes while the application is stopped or after it went on, and a cancellation whose report is lost.
 *
 * <p>Run by failsafe after {@code package}. The jar is {@code target/quarkus-app/quarkus-run.jar}.
 */
class LifecycleRecoveryIT {

    private static final Path JAR = Path.of("target/quarkus-app/quarkus-run.jar");
    private static final Path LOGS = Path.of("target/process-logs");
    private static final String RUN = UUID.randomUUID().toString();
    /** The server to administer; each class run creates its own database on it. */
    private static final String SERVER_URL = System.getenv().getOrDefault("DB_URL",
            "jdbc:postgresql://localhost:5432/agentic");
    private static final String DB_USER = System.getenv().getOrDefault("DB_USER", "postgres");
    private static final String DB_PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "postgres");
    private static String databaseName;
    /** The fresh database of this run. The child reconciler must see only this test's rows (see createDatabase). */
    private static String dbUrl;
    private static final String DEFINITION = "agentic/lifecycle-probe";
    private static final String EVENT = "org.openworkflow.agentic.lifecycle.probe";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    private final java.util.List<ManagedProcess> started = new java.util.ArrayList<>();

    /**
     * Creates a fresh database for this run. A shared database holds rows of other tests, and the child reconciler
     * repairs every row it finds: stale rows of a definition that calls a port nobody listens on open Flow's HTTP
     * circuit breaker for localhost, and the probe's own call is then refused (found in a full verify run).
     */
    @BeforeAll
    static void createDatabase() throws Exception {
        databaseName = "lifecycle_it_" + UUID.randomUUID().toString().replace("-", "");
        String prefix = SERVER_URL.substring(0, SERVER_URL.lastIndexOf('/') + 1);
        try (Connection admin = DriverManager.getConnection(SERVER_URL, DB_USER, DB_PASSWORD);
                java.sql.Statement statement = admin.createStatement()) {
            statement.execute("create database " + databaseName);
        }
        dbUrl = prefix + databaseName;
    }

    @AfterAll
    static void dropDatabase() throws Exception {
        if (databaseName == null) {
            return;
        }
        try (Connection admin = DriverManager.getConnection(SERVER_URL, DB_USER, DB_PASSWORD);
                java.sql.Statement statement = admin.createStatement()) {
            statement.execute("drop database if exists " + databaseName + " with (force)");
        }
    }

    @AfterEach
    void stopEverything() throws InterruptedException {
        for (ManagedProcess process : started) {
            process.kill();
        }
        started.clear();
    }

    /** Starts a child JVM on a fixed port with the test switches plus the given overrides. */
    private ManagedProcess app(String label, int port, boolean reconciler, Map<String, String> extra)
            throws IOException, InterruptedException {
        Files.createDirectories(LOGS);
        ManagedProcess.Builder builder = ManagedProcess.jar(JAR)
                .httpPort(port)
                .logFile(LOGS.resolve(RUN + "-" + label + ".log"))
                .property("quarkus.datasource.jdbc.url", dbUrl)
                .property("agentic.dev.trust-caller-headers", "true")
                // The packaged jar runs in the production profile, which refuses the header seam (WP-102).
                .property("quarkus.profile", "itest")
                .property("agentic.dev.header-seam-profiles", "itest")
                .property("agentic.dev.lifecycle-probes", "true")
                .property("agentic.reconciler.enabled", String.valueOf(reconciler))
                .property("agentic.reconciler.interval", "PT2S")
                .property("agentic.reconciler.start-stale-after", "PT2S")
                .property("agentic.reconciler.start-backoff", "PT1S")
                .property("agentic.reconciler.cancel-reissue-after", "PT2S");
        extra.forEach(builder::property);
        ManagedProcess process = builder.build();
        process.start();
        started.add(process);
        awaitReady(process, label, reconciler);
        return process;
    }

    /** Ready = Flow warmed up (its log line), the health endpoint answers, and the reconciler's pass ran if enabled. */
    private void awaitReady(ManagedProcess process, String label, boolean reconciler) throws InterruptedException {
        Path log = process.logFile();
        await(label + " ready", Duration.ofSeconds(150), () -> process.isAlive()
                && read(log).contains("Workflow definitions warmup complete")
                && (!reconciler || read(log).contains("lifecycle reconciler: startup pass complete"))
                && process.httpStatus("/q/health/ready") == 200);
    }

    private static String read(Path log) {
        try {
            return Files.exists(log) ? Files.readString(log) : "";
        } catch (IOException e) {
            return "";
        }
    }

    private static void await(String what, Duration timeout, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(200);
        }
        fail("timed out waiting for " + what);
    }

    private static JsonNode post(ManagedProcess process, String path, String tenant, String body) throws Exception {
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(process.baseUrl() + path))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header("X-Tenant", tenant)
                .header("X-Subject", "alice")
                .header("X-Scopes", "oa.operate")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        assertTrue(response.statusCode() == 202 || response.statusCode() == 200,
                "POST " + path + " answered " + response.statusCode() + ": " + response.body());
        return JSON.readTree(response.body());
    }

    private static JsonNode get(ManagedProcess process, String id, String tenant) throws Exception {
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(process.baseUrl() + "/instances/" + id))
                .timeout(Duration.ofSeconds(10))
                .header("X-Tenant", tenant)
                .header("X-Subject", "alice").header("X-Scopes", "oa.inspect").GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    private static String status(ManagedProcess process, String id, String tenant) throws Exception {
        return get(process, id, tenant).get("status").asText();
    }

    private static String startInstance(ManagedProcess process, String tenant, String key, String mode)
            throws Exception {
        return startInstance(process, tenant, key, mode, process.baseUrl() + "/dev/lifecycle/effects");
    }

    private static String startInstance(ManagedProcess process, String tenant, String key, String mode, String effectUrl)
            throws Exception {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("effectUrl", effectUrl);
        input.put("mode", mode);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("definitionId", DEFINITION);
        body.put("definitionVersion", "0.1.0");
        body.put("input", input);
        body.put("idempotencyKey", key);
        return post(process, "/instances", tenant, JSON.writeValueAsString(body)).get("id").asText();
    }

    /** Publishes the decision event until the instance completes: the listen may not be registered yet (WP-003, Q02). */
    private static void decideUntilCompleted(ManagedProcess process, String id, String tenant) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            if ("COMPLETED".equals(status(process, id, tenant))) {
                return;
            }
            post(process, "/dev/lifecycle/events", tenant, "{\"type\":\"" + EVENT + "\"}");
            Thread.sleep(500);
        }
        fail("instance " + id + " did not complete after the event; status " + status(process, id, tenant));
    }

    private static long count(String sql, Object... params) throws Exception {
        try (Connection connection = DriverManager.getConnection(dbUrl, DB_USER, DB_PASSWORD);
                PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                statement.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private static String registryId(String tenant, String key) throws Exception {
        return registry("id", tenant, key);
    }

    private static String engineId(String tenant, String key) throws Exception {
        return registry("engine_instance_id", tenant, key);
    }

    private static String registry(String column, String tenant, String key) throws Exception {
        try (Connection connection = DriverManager.getConnection(dbUrl, DB_USER, DB_PASSWORD);
                PreparedStatement statement = connection.prepareStatement(
                        "select " + column + " from task.instance where tenant = ? and idempotency_key = ?")) {
            statement.setString(1, tenant);
            statement.setString(2, key);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static String newTenant() {
        return "it-" + UUID.randomUUID();
    }

    @Test
    void aKillDuringTheEffectResumesWithAnHigherEpochOnlyWhenTheReconcilerRuns() throws Exception {
        String tenant = newTenant();
        String key = "a-" + UUID.randomUUID();
        int port = ManagedProcess.freePort();

        ManagedProcess first = app("a-run1", port, true, Map.of());
        String id = startInstance(first, tenant, key, "hold");
        String engineId = await(first, id, tenant, "RUNNING");
        await("effect in flight", Duration.ofSeconds(60), () -> read(first.logFile())
                .contains("probe-effect received instance=" + engineId + " epoch=0 mode=hold"));
        first.kill();

        // Without the reconciler, the restored instance is registered as active but never started (WP-003, Q02).
        ManagedProcess idle = app("a-run2-no-reconciler", port, false, Map.of());
        Thread.sleep(6_000);
        assertEquals("RUNNING", status(idle, id, tenant), "without the reconciler the instance must stay idle");
        assertFalse(read(idle.logFile()).contains("epoch=1"), "nothing may run again without the reconciler");
        idle.kill();

        ManagedProcess resumed = app("a-run3-reconciler", port, true, Map.of());
        await("effect runs again with epoch 1", Duration.ofSeconds(60), () -> read(resumed.logFile())
                .contains("probe-effect received instance=" + engineId + " epoch=1 mode=hold"));
        await(resumed, id, tenant, "WAITING");
        decideUntilCompleted(resumed, id, tenant);

        assertEquals("COMPLETED", status(resumed, id, tenant));
        assertEquals(1L, count("select count(*) from task.instance where tenant = ? and idempotency_key = ?",
                tenant, key), "one registry row for the key");
        assertEquals(1L, count("select count(*) from task.repair_event where kind = 'resume' and subject = ?",
                registryId(tenant, key)), "one resume repair");
        assertNotNull(engineId);
    }

    /**
     * As in each release. One service answers while the process stops, and that counts. The other one does not, and its call is
     * cut. That is no failure of the workflow: the next process makes the call again.
     */
    @Test
    void aNormalStopFailsNoWorkflow() throws Exception {
        String tenant = newTenant();
        int port = ManagedProcess.freePort();
        Map<String, Integer> requests = new java.util.concurrent.ConcurrentHashMap<>();
        var stops = new java.util.concurrent.CountDownLatch(1);
        var service = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("localhost", 0), 0);
        try (var threads = java.util.concurrent.Executors.newCachedThreadPool()) {
            service.setExecutor(threads);
            service.createContext("/", exchange -> {
                try (exchange) {
                    exchange.getRequestBody().readAllBytes();
                    String path = exchange.getRequestURI().getPath();
                    if (requests.merge(path, 1, Integer::sum) == 1) {
                        stops.await();
                        Thread.sleep(path.equals("/late") ? 1_500 : 15_000);
                    }
                    byte[] answer = "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, answer.length);
                    exchange.getResponseBody().write(answer);
                } catch (InterruptedException ending) {
                    Thread.currentThread().interrupt();
                }
            });
            service.start();
            String address = "http://localhost:" + service.getAddress().getPort();
            ManagedProcess first = app("stop-run1", port, true, Map.of("agentic.lifecycle.stop-patience", "PT5S"));
            String late = startInstance(first, tenant, "late-" + UUID.randomUUID(), "ok", address + "/late");
            String never = startInstance(first, tenant, "never-" + UUID.randomUUID(), "ok", address + "/never");
            await("both calls", Duration.ofSeconds(30), () -> requests.size() == 2);
            stops.countDown();
            assertTrue(first.terminate(Duration.ofSeconds(14)), "the process ends by itself, before the second answer");
            assertEquals(2L, count("select count(*) from task.instance where tenant = ? and status in ('RUNNING', 'WAITING')",
                    tenant), read(first.logFile()));
            assertTrue(read(first.logFile()).contains("without the answers to 1 calls"), read(first.logFile()));
            assertFalse(read(first.logFile()).contains("has failed"), read(first.logFile()));

            ManagedProcess second = app("stop-run2", port, true, Map.of());
            await(second, never, tenant, "WAITING");
            await(second, late, tenant, "WAITING");
            decideUntilCompleted(second, late, tenant);
            decideUntilCompleted(second, never, tenant);
            assertEquals(Map.of("/late", 1, "/never", 2), requests);
        } finally {
            service.stop(0);
        }
    }

    /**
     * The process stops at each point of a start after which none of the workflow's steps has run. The engine reports RUNNING
     * before it stores its first record, so the registry can be ahead of it.
     */
    @ParameterizedTest
    @CsvSource({"after-insert,STARTING,", "after-prepare,STARTING,PREPARED", "before-first-record,RUNNING,PREPARED"})
    void aKillBeforeTheEngineHasBegunTheWorkflowIsRepairedByTheReconciler(String point, String before, String engineStart)
            throws Exception {
        String tenant = newTenant();
        String key = "b-" + UUID.randomUUID();
        int port = ManagedProcess.freePort();

        ManagedProcess crashing = app("b-" + point + "-run1-crash", port, true, Map.of("agentic.dev.fault.crash-at", point));
        try {
            startInstance(crashing, tenant, key, "ok");
        } catch (IOException connectionLost) {
            // The process halted with the request in flight. The engine starts a workflow in a thread of its own, so
            // the answer can also come first.
        }
        await("the crashed process to exit", Duration.ofSeconds(30), () -> !crashing.isAlive());
        assertTrue(read(crashing.logFile()).contains("dev fault point " + point + " reached"),
                "the process must halt at the fault point, not fail elsewhere");
        assertEquals(1L, count("select count(*) from task.instance where tenant = ? and idempotency_key = ? and status = ?"
                + " and engine_start is not distinct from ? and (engine_instance_id is null) = (engine_start is null)",
                tenant, key, before, engineStart), "the registry row exists before any engine work");
        assertEquals(0L, count("select count(*) from public.workflowinstanceentity w join task.instance i"
                + " on i.engine_instance_id = w.instanceid where i.tenant = ?", tenant), "the engine stored nothing");
        assertFalse(read(crashing.logFile()).contains("probe-effect received"), "no step has run");
        String prepared = engineId(tenant, key);

        ManagedProcess repaired = app("b-" + point + "-run2-reconciler", port, true, Map.of());
        String id = registryId(tenant, key);
        assertNotNull(id);
        String engineId = await(repaired, id, tenant, "WAITING");
        assertEquals(prepared == null ? engineId : prepared, engineId, "a workflow keeps the id that was recorded");
        decideUntilCompleted(repaired, id, tenant);

        assertEquals(1L, count("select count(*) from task.instance where tenant = ? and idempotency_key = ?",
                tenant, key), "still one registry row for the key");
        assertTrue(count("select count(*) from task.repair_event where kind = 'start' and subject = ?"
                + " and outcome = 'started'", id) >= 1, "the reconciler's start is audited");
        assertEquals(1, read(repaired.logFile()).split("probe-effect received instance=" + engineId + " epoch=0 ", -1).length
                - 1, "each step has run once");
    }

    @Test
    void aWaitWhoseDeadlinePassesWhileStoppedIsCancelledBeforeItCanResume() throws Exception {
        String tenant = newTenant(), key = "deadline-" + UUID.randomUUID();
        int port = ManagedProcess.freePort();
        var deadlineSetting = Map.of("agentic.reconciler.wait-deadline", "PT45S");
        ManagedProcess first = app("deadline-run1", port, true, deadlineSetting);
        String id = startInstance(first, tenant, key, "ok");
        String engineId = await(first, id, tenant, "WAITING");
        await("the pre-wait checkpoint to be stored", Duration.ofSeconds(20), () -> {
            try {
                return count("select count(*) from public.taskinfoentity where workflowinstanceid = ? "
                        + "and jsonpointer = 'do/0/effect'", engineId) > 0;
            } catch (Exception e) { return false; }
        });
        first.kill();
        await("the original deadline to pass while the process is down", Duration.ofSeconds(60), () -> {
            try {
                return count("select count(*) from task.instance where id = ? and status = 'WAITING' "
                        + "and wait_deadline < clock_timestamp()", id) == 1;
            } catch (Exception e) { return false; }
        });

        ManagedProcess restarted = app("deadline-run2", port, true, deadlineSetting);
        await(restarted, id, tenant, "CANCELLED");
        assertEquals(1L, count("select count(*) from task.instance_event where instance_id = ? "
                + "and reason = 'reconciler.deadline.passed'", id));
        assertEquals(0L, count("select resume_epoch from task.instance where id = ?", id),
                "expired restored work must not be started");
        awaitRemovalFromTheEngine(engineId);
        assertFalse(read(restarted.logFile()).contains("probe-effect received instance=" + engineId),
                "the expired workflow must not invoke the effect after restart");
        assertEquals(1L, count("select count(*) from task.instance where tenant = ? and idempotency_key = ?",
                tenant, key));
    }

    @Test
    void aResumedWaitIsCancelledWhenItsDeadlineLaterPasses() throws Exception {
        String tenant = newTenant(), key = "resumed-deadline-" + UUID.randomUUID();
        int port = ManagedProcess.freePort();
        ManagedProcess first = app("resumed-deadline-run1", port, true,
                Map.of("agentic.reconciler.wait-deadline", "PT45S"));
        String id = startInstance(first, tenant, key, "ok");
        String engineId = await(first, id, tenant, "WAITING");
        await("the pre-wait checkpoint to be stored", Duration.ofSeconds(20), () -> {
            try { return count("select count(*) from public.taskinfoentity where workflowinstanceid = ? "
                    + "and jsonpointer = 'do/0/effect'", engineId) > 0; }
            catch (Exception e) { return false; }
        });
        first.kill();
        ManagedProcess restarted = app("resumed-deadline-run2", port, true,
                Map.of("agentic.reconciler.wait-deadline", "PT45S"));
        await("the waiting instance to resume", Duration.ofSeconds(30), () -> {
            try { return count("select resume_epoch from task.instance where id = ?", id) == 1
                    && "WAITING".equals(status(restarted, id, tenant)); }
            catch (Exception e) { return false; }
        });
        await(restarted, id, tenant, "CANCELLED");
        assertEquals(1L, count("select resume_epoch from task.instance where id = ?", id));
    }

    @Test
    void aCancellationThatOnlyTheEngineKnowsSurvivesProcessLoss() throws Exception {
        String tenant = newTenant(), key = "recorded-end-" + UUID.randomUUID();
        int port = ManagedProcess.freePort();
        var settings = Map.of("agentic.reconciler.wait-deadline", "PT45S");
        ManagedProcess first = app("recorded-end-run1", port, true, settings);
        String id = startInstance(first, tenant, key, "ok");
        String engineId = await(first, id, tenant, "WAITING");
        await("the pre-wait checkpoint to be stored", Duration.ofSeconds(20), () -> {
            try { return count("select count(*) from public.taskinfoentity where workflowinstanceid = ? "
                    + "and jsonpointer = 'do/0/effect'", engineId) > 0; }
            catch (Exception e) { return false; }
        });
        first.kill();
        await("the deadline to pass while stopped", Duration.ofSeconds(60), () -> {
            try { return count("select count(*) from task.instance where id = ? and status = 'WAITING' "
                    + "and wait_deadline < clock_timestamp()", id) == 1; }
            catch (Exception e) { return false; }
        });
        try (var connection = DriverManager.getConnection(dbUrl, DB_USER, DB_PASSWORD);
             var statement = connection.createStatement()) {
            statement.execute("create function task.reject_recorded_end_report() returns trigger language plpgsql as $$ "
                    + "begin if new.id = '" + id + "' and new.status = 'CANCELLED' then "
                    + "raise exception 'injected report failure'; end if; return new; end $$");
            statement.execute("create trigger reject_recorded_end_report before update on task.instance "
                    + "for each row execute function task.reject_recorded_end_report()");
        }
        ManagedProcess second = app("recorded-end-run2", port, true, settings);
        await("the engine to record the end before process loss", Duration.ofSeconds(30), () -> {
            try { return count("select count(*) from task.instance where id = ? and engine_end = 'CANCELLED' "
                    + "and status = 'CANCEL_REQUESTED'", id) == 1; }
            catch (Exception e) { return false; }
        });
        second.kill();
        assertEquals(0L, count("select count(*) from public.workflowinstanceentity where instanceid = ?", engineId));
        try (var connection = DriverManager.getConnection(dbUrl, DB_USER, DB_PASSWORD);
             var statement = connection.createStatement()) {
            statement.execute("drop trigger reject_recorded_end_report on task.instance");
            statement.execute("drop function task.reject_recorded_end_report()");
        }
        ManagedProcess third = app("recorded-end-run3", port, true, settings);
        await(third, id, tenant, "CANCELLED");
        assertEquals(1L, count("select count(*) from task.instance_event where instance_id = ? "
                + "and reason = 'engine.recorded.CANCELLED'", id));
        assertEquals(0L, count("select resume_epoch from task.instance where id = ?", id));
        assertFalse(read(third.logFile()).contains("probe-effect received instance=" + engineId));
    }

    @Test
    void cancellationReportIsRecoveredAfterTheRegistryIsUnavailable() throws Exception {
        String tenant = newTenant(), key = "lost-cancellation-" + UUID.randomUUID();
        int port = ManagedProcess.freePort();
        var settings = Map.of("agentic.reconciler.wait-deadline", "PT45S");
        ManagedProcess first = app("lost-cancellation-run1", port, true, settings);
        String id = startInstance(first, tenant, key, "ok");
        String engineId = await(first, id, tenant, "WAITING");
        await("the pre-wait checkpoint to be stored", Duration.ofSeconds(20), () -> {
            try { return count("select count(*) from public.taskinfoentity where workflowinstanceid = ? "
                    + "and jsonpointer = 'do/0/effect'", engineId) > 0; }
            catch (Exception e) { return false; }
        });
        first.kill();
        ManagedProcess restarted = app("lost-cancellation-run2", port, true, settings);
        await("the waiting instance to resume", Duration.ofSeconds(30), () -> {
            try { return count("select resume_epoch from task.instance where id = ?", id) == 1
                    && "WAITING".equals(status(restarted, id, tenant)); }
            catch (Exception e) { return false; }
        });
        try (var connection = DriverManager.getConnection(dbUrl, DB_USER, DB_PASSWORD);
             var statement = connection.createStatement()) {
            statement.execute("create function task.reject_test_cancellation() returns trigger language plpgsql as $$ "
                    + "begin if new.id = '" + id + "' and new.status = 'CANCELLED' then "
                    + "raise exception 'injected cancellation report failure'; end if; return new; end $$");
            statement.execute("create trigger reject_test_cancellation before update on task.instance "
                    + "for each row execute function task.reject_test_cancellation()");
        }
        await("the cancellation pass to finish after the injected failure", Duration.ofSeconds(60), () -> {
            String log = read(restarted.logFile());
            return log.contains("injected cancellation report failure") && log.contains("deadline.examined=1");
        });
        try (var connection = DriverManager.getConnection(dbUrl, DB_USER, DB_PASSWORD);
             var statement = connection.createStatement()) {
            statement.execute("drop trigger reject_test_cancellation on task.instance");
            statement.execute("drop function task.reject_test_cancellation()");
        }
        await(restarted, id, tenant, "CANCELLED");
    }

    private static final Map<String, String> REPLICA = Map.of("agentic.reconciler.multi-replica", "true",
            "agentic.replicas.lease", "PT5S");

    /** T12: of two replicas only one runs the workflow. When it is lost, the other one goes on with it. */
    @Test
    void anotherReplicaGoesOnWithAWaitingWorkflowOnlyAfterItsProcessIsLost() throws Exception {
        String tenant = newTenant(), key = "failover-" + UUID.randomUUID();
        ManagedProcess first = app("failover-first", ManagedProcess.freePort(), true, REPLICA);
        ManagedProcess second = app("failover-second", ManagedProcess.freePort(), true, REPLICA);
        String id = startInstance(first, tenant, key, "ok");
        String engineId = await(first, id, tenant, "WAITING");
        awaitCheckpointBeforeTheWait(engineId);
        String holder = registry("holder", tenant, key);
        assertNotNull(holder);

        Thread.sleep(12_000); // More than two leases, and several passes of the reconciler.
        assertEquals(holder, registry("holder", tenant, key), "the process that renews its lease keeps the workflow");
        first.kill();
        await("the other replica to go on", Duration.ofSeconds(60), () -> isResumedOnce(id));
        assertFalse(holder.equals(registry("holder", tenant, key)));
        decideUntilCompleted(second, id, tenant);

        assertEquals(1, effects(engineId, first) + effects(engineId, second), "the step before the wait ran once");
        assertEndedOnce(id);
        awaitRemovalFromTheEngine(engineId);
    }

    /** T12: a process that was only paused comes back after another one has taken its workflow. */
    @Test
    void aReplicaThatWasPausedChangesNothingInAWorkflowThatAnotherOneHasTaken() throws Exception {
        String tenant = newTenant(), key = "paused-" + UUID.randomUUID();
        ManagedProcess first = app("paused-first", ManagedProcess.freePort(), true, REPLICA);
        ManagedProcess second = app("paused-second", ManagedProcess.freePort(), true, REPLICA);
        String id = startInstance(first, tenant, key, "ok");
        String engineId = await(first, id, tenant, "WAITING");
        awaitCheckpointBeforeTheWait(engineId);
        signal("STOP", first);
        await("the other replica to go on", Duration.ofSeconds(60), () -> isResumedOnce(id));
        String holder = registry("holder", tenant, key);
        signal("CONT", first);
        // The event reaches the workflow in the process that was paused, before that one knows that it lost it, or not at all.
        post(first, "/dev/lifecycle/events", tenant, "{\"type\":\"" + EVENT + "\"}");
        await("the first process to end the workflow", Duration.ofSeconds(30), () -> read(first.logFile())
                .contains("another process goes on with the workflow with the engine id " + engineId));
        Thread.sleep(3_000);
        assertEquals("WAITING", status(second, id, tenant), "only the process that holds the workflow can go on with it");
        assertEquals(holder, registry("holder", tenant, key));
        assertEquals(1L, count("select count(*) from public.workflowinstanceentity where instanceid = ?", engineId));
        assertEquals(200, first.httpStatus("/q/health/live"), "the process that lost it goes on with other workflows");
        String other = startInstance(first, tenant, "other-" + UUID.randomUUID(), "ok");
        await(first, other, tenant, "WAITING");
        decideUntilCompleted(first, other, tenant);

        decideUntilCompleted(second, id, tenant);
        assertEquals(1, effects(engineId, first) + effects(engineId, second), "the step before the wait ran once");
        assertEndedOnce(id);
    }

    /** With one replica a new process does not wait for the lease of the old one, even if that one still runs. */
    @Test
    void aNewProcessReplacesTheOldOneAtOnceWithOneReplica() throws Exception {
        String tenant = newTenant(), key = "replaced-" + UUID.randomUUID();
        var longLease = Map.of("agentic.replicas.lease", "PT10M");
        ManagedProcess old = app("replaced-old", ManagedProcess.freePort(), true, longLease);
        String id = startInstance(old, tenant, key, "ok");
        String engineId = await(old, id, tenant, "WAITING");
        awaitCheckpointBeforeTheWait(engineId);
        ManagedProcess current = app("replaced-new", ManagedProcess.freePort(), true, longLease);
        await("the new process to go on", Duration.ofSeconds(30), () -> isResumedOnce(id));
        post(old, "/dev/lifecycle/events", tenant, "{\"type\":\"" + EVENT + "\"}");
        Thread.sleep(3_000);
        assertEquals("WAITING", status(current, id, tenant));
        decideUntilCompleted(current, id, tenant);
        assertEquals(1, effects(engineId, old) + effects(engineId, current), "the step before the wait ran once");
        assertEndedOnce(id);
    }

    private static void awaitCheckpointBeforeTheWait(String engineId) throws InterruptedException {
        await("the pre-wait checkpoint to be stored", Duration.ofSeconds(20), () -> {
            try { return count("select count(*) from public.taskinfoentity where workflowinstanceid = ? "
                    + "and jsonpointer = 'do/0/effect'", engineId) > 0; }
            catch (Exception e) { return false; }
        });
    }

    private static boolean isResumedOnce(String id) {
        try { return count("select count(*) from task.instance where id = ? and resume_epoch = 1 and status = 'WAITING'", id) == 1; }
        catch (Exception e) { return false; }
    }

    private static int effects(String engineId, ManagedProcess process) {
        return read(process.logFile()).split("probe-effect received instance=" + engineId + " ", -1).length - 1;
    }

    private static void assertEndedOnce(String id) throws Exception {
        assertEquals(1L, count("select count(*) from task.instance_event where instance_id = ? and from_status <> to_status "
                + "and to_status in ('COMPLETED', 'FAILED', 'CANCELLED', 'CANCEL_REQUESTED')", id));
        assertEquals(1L, count("select count(*) from task.instance where id = ? and status = 'COMPLETED'", id));
    }

    private static void signal(String name, ManagedProcess process) throws Exception {
        assertEquals(0, new ProcessBuilder("kill", "-" + name, String.valueOf(process.pid())).start().waitFor());
    }

    /** The registry is told first. */
    private static void awaitRemovalFromTheEngine(String engineId) throws InterruptedException {
        await("the engine to delete its records", Duration.ofSeconds(20), () -> {
            try { return count("select count(*) from public.workflowinstanceentity where instanceid = ?", engineId) == 0; }
            catch (Exception e) { return false; }
        });
    }

    /** Waits until the registry shows one of the statuses, using the instance's own process. */
    private static String await(ManagedProcess process, String id, String tenant, String expected)
            throws Exception {
        await("status " + expected, Duration.ofSeconds(60), () -> {
            try {
                return expected.equals(status(process, id, tenant));
            } catch (Exception e) {
                return false;
            }
        });
        return get(process, id, tenant).path("engineInstanceId").asText();
    }
}
