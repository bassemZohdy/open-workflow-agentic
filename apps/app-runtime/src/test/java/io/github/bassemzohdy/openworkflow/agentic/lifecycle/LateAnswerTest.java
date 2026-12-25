package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.newKey;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.LifecycleSupport.newTenant;
import static io.github.bassemzohdy.openworkflow.agentic.lifecycle.OperationsSupport.scalar;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.TimeLimitGuard;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** A service answers after the time limit of the step that called it (WP-109). */
@QuarkusTest
@TestProfile(TrustedCallerProfile.class)
class LateAnswerTest {

    @TestHTTPResource("/dev/lifecycle/effects")
    URL effects;

    @Inject DataSource dataSource;
    @Inject PersistenceCommitGate checkpoints;

    private final CountDownLatch answer = new CountDownLatch(1);
    private final CountDownLatch gate = new CountDownLatch(1);
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private HttpServer service;

    private final Logger guard = Logger.getLogger(TimeLimitGuard.class.getName());
    private final List<String> messages = new CopyOnWriteArrayList<>();
    private final Handler log = new Handler() {
        @Override
        public void publish(LogRecord record) {
            messages.add(String.format(record.getMessage(), record.getParameters()));
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @BeforeEach
    void open() throws IOException {
        service = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        service.setExecutor(threads);
        answersAfter("/answer", answer);
        answersAfter("/gate", gate);
        service.start();
        guard.addHandler(log);
    }

    private void answersAfter(String path, CountDownLatch signal) {
        byte[] body = "{\"value\": \"late\"}".getBytes(StandardCharsets.UTF_8);
        service.createContext(path, exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                signal.await();
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
    }

    @AfterEach
    void close() {
        guard.removeHandler(log);
        service.stop(0);
        threads.shutdownNow();
    }

    /** Nothing of the workflow is left to which the answer could belong. */
    @ParameterizedTest
    @CsvSource({"false, FAILED", "true, COMPLETED"})
    void whenTheWorkflowHasEndedAllOthersGoOn(boolean goOn, String end) throws Exception {
        gate.countDown();
        String late = start("late-answer", goOn);
        until(late, end);
        answerIsIgnored(late);
        assertTrue(checkpoints.status().healthy(), "a late answer stops the whole process: " + checkpoints.status());
        assertEquals(end, OperationsSupport.status(dataSource, late));
        given().get("/q/health/ready").then().statusCode(200);
        until(start("failing-service", goOn), "COMPLETED");
    }

    @Test
    void whenTheWorkflowHasGoneOnItKeepsItsContext() throws Exception {
        String late = start("late-answer", true);
        String records = "select count(*) from taskinfoentity where workflowinstanceid = ? and jsonpointer like '%/without'";
        until(() -> "1".equals(scalar(dataSource, records, engine(late))), "the workflow goes on without the answer");
        answerIsIgnored(late);
        assertEquals("0", scalar(dataSource, records.replace("without", "slow"), engine(late)));
        gate.countDown();
        until(late, "COMPLETED");
        assertEquals(List.of("none"), given().get(effects).then().extract().<List<Map<String, Object>>>path("$").stream()
                .filter(call -> engine(late).equals(call.get("instanceId"))).map(call -> call.get("mode")).toList());
    }

    private void answerIsIgnored(String instance) throws InterruptedException {
        String message = "workflow " + engine(instance) + ": step do/0/ask/try/0/slow has ended, but its result does not count";
        answer.countDown();
        until(() -> messages.stream().anyMatch(line -> line.startsWith(message)), message + " in " + messages);
    }

    private String engine(String instance) {
        return scalar(dataSource, "select engine_instance_id from task.instance where id = ?", instance);
    }

    private String start(String definition, boolean goOn) {
        return LifecycleSupport.post(newTenant(), LifecycleSupport.body("lifecycle-test/" + definition, "1.0.0", newKey(),
                Map.of("goOn", goOn, "effectUrl", effects.toString(),
                        "service", "http://localhost:" + service.getAddress().getPort() + "/")))
                .statusCode(202).extract().path("id");
    }

    private void until(String instance, String status) throws InterruptedException {
        until(() -> status.equals(OperationsSupport.status(dataSource, instance)), instance + " is " + status);
    }

    private static void until(BooleanSupplier condition, String what) throws InterruptedException {
        for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30); !condition.getAsBoolean();) {
            assertTrue(System.nanoTime() < end, "timed out: " + what);
            TimeUnit.MILLISECONDS.sleep(20);
        }
    }
}
