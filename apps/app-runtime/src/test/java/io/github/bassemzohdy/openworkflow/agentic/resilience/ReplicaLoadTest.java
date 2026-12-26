package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanQuarkusProcessRunner;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Two replicas carry many workflows, whose service does not answer for a while. Then one replica is lost, or its connection to the
 * database, or both connections. Each replica is a process of its own ({@link ReplicaLoadPhase}); the service and the connections
 * belong to this one, which can cut them.
 */
class ReplicaLoadTest {

    /** Of each replica. */
    private static final int WORKFLOWS = 100;
    /** So many calls one process makes at a time: 20 usual ones and 20 approved ones. Only those without an answer are repeated. */
    private static final int CALLS = 40;

    private final class Replica implements AutoCloseable {
        final String name;
        final Cable cable;
        final int port = freePort();
        final Path args = Files.createTempFile("replica-", ".args");
        final Path output = Files.createTempFile("replica-", ".log");
        final Process process;

        Replica(String name, int workflows) throws Exception {
            this.name = name;
            cable = new Cable(url);
            process = HumanQuarkusProcessRunner.start(ReplicaLoadPhase.class.getName() + "#run", Map.of(
                    ReplicaLoadPhase.NAME, name, ReplicaLoadPhase.DATABASE, cable.url(),
                    ReplicaLoadPhase.PORT, Integer.toString(port), ReplicaLoadPhase.IDP_PORT, Integer.toString(freePort()),
                    ReplicaLoadPhase.SERVICE, service.address("x").replace("x/", ""),
                    ReplicaLoadPhase.WORKFLOWS, Integer.toString(workflows),
                    ReplicaLoadPhase.NOTES, notes.toString()), args, output);
            replicas.add(this);
            until(name + " is ready", () -> Files.exists(notes.resolve(name + "-ready")));
        }

        /** Lets it find out that it cannot record an answer. */
        void loseACheckpoint() throws Exception {
            // All places are taken, and so the last one of these calls still waits for its answer.
            service.answer(service.requests().stream().filter(request -> request.startsWith(name + "-")
                    && !request.endsWith("/two")).reduce((earlier, later) -> later).orElseThrow());
            until("the lost checkpoint of " + name, () -> {
                try {
                    return HTTP.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/q/health/ready"))
                            .timeout(Duration.ofSeconds(20)).build(), HttpResponse.BodyHandlers.ofString()).body().contains("errorClass");
                } catch (IOException silent) {
                    return false;
                }
            });
        }

        /** The status, or 0 if there is no answer within the time that a platform waits. */
        int health(String what) throws InterruptedException {
            try {
                return HTTP.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/q/health/" + what))
                        .timeout(Duration.ofSeconds(1)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            } catch (IOException silent) {
                return 0;
            }
        }

        void kill() throws InterruptedException {
            process.destroyForcibly().waitFor();
        }

        @Override
        public void close() throws Exception {
            kill();
            cable.close();
            Files.delete(args);
            Files.delete(output);
        }
    }

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private final List<Replica> replicas = new ArrayList<>();
    private Path notes;
    private String name;
    private String url;
    private Connection admin;
    private Connection database;
    private SlowService service;

    private static int freePort() throws IOException {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static Connection connect(String url) throws Exception {
        return DriverManager.getConnection(url, System.getenv().getOrDefault("DB_USER", "postgres"),
                System.getenv().getOrDefault("DB_PASSWORD", "postgres"));
    }

    @BeforeEach
    void prepare() throws Exception {
        String server = System.getenv().getOrDefault("DB_URL", "jdbc:postgresql://localhost:5432/agentic");
        name = "owa_replicas_" + UUID.randomUUID().toString().replace("-", "");
        url = server.substring(0, server.lastIndexOf('/') + 1) + name;
        admin = connect(server);
        try (var statement = admin.createStatement()) {
            statement.execute("create database " + name);
        }
        database = connect(url);
        notes = Files.createTempDirectory("replicas-");
        service = new SlowService();
    }

    @AfterEach
    void clean() throws Exception {
        for (Replica replica : replicas) {
            replica.close();
        }
        service.close();
        database.close();
        try (var last = admin; var statement = last.createStatement()) {
            statement.execute("drop database " + name + " with (force)");
        }
        try (var files = Files.walk(notes)) {
            files.sorted(Comparator.reverseOrder()).forEach(file -> file.toFile().delete());
        }
    }

    private void until(String what, Callable<Boolean> check) throws Exception {
        long end = System.nanoTime() + Duration.ofMinutes(2).toNanos();
        while (!check.call()) {
            if (System.nanoTime() > end) {
                var printed = new StringBuilder("timed out: " + what + "\n" + registry() + "\n" + locks());
                for (Replica replica : replicas) {
                    printed.append("\n==== ").append(replica.name).append('\n').append(Files.readString(replica.output));
                }
                throw new AssertionError(printed);
            }
            Thread.sleep(100);
        }
    }

    private long count(String what) throws Exception {
        try (var statement = database.createStatement(); var row = statement.executeQuery("select count(*) from " + what)) {
            row.next();
            return row.getLong(1);
        }
    }

    private String registry() throws Exception {
        try (var statement = database.createStatement(); var row = statement.executeQuery(
                "select string_agg(line, ' | ') from (select concat_ws(' ', status, holder, resume_epoch, count(*)) line "
                + "from task.instance group by status, holder, resume_epoch) lines")) {
            row.next();
            return String.valueOf(row.getString(1));
        }
    }

    private String locks() throws Exception {
        try (var statement = database.createStatement(); var row = statement.executeQuery(
                "select string_agg(concat_ws(' ', locktype, classid, objid, l.pid, state, wait_event, left(query, 60)), ' | ') "
                + "from pg_locks l join pg_stat_activity using (pid) where locktype = 'advisory'")) {
            row.next();
            return String.valueOf(row.getString(1));
        }
    }

    /** The two replicas with all their workflows, most of which wait for the service. Some have done a step or two. */
    private List<Replica> twoWithWaitingWorkflows() throws Exception {
        var both = List.of(new Replica("one", WORKFLOWS), new Replica("two", WORKFLOWS)); // The first one creates the tables.
        Files.createFile(notes.resolve("begin"));
        until("some steps", () -> service.requests().size() > WORKFLOWS);
        service.stopAnswering();
        for (Replica replica : both) {
            until("the workflows of " + replica.name, () -> Files.exists(notes.resolve(replica.name + "-started")));
        }
        assertEquals(2 * WORKFLOWS, count("task.instance"));
        long left = count("task.instance where status = 'RUNNING'");
        assertTrue(left > WORKFLOWS, "waiting: " + left);
        assertEquals(2, count("(select distinct holder from task.instance where status = 'RUNNING') holders"));
        return both;
    }

    /** All workflows end, each step was done, and at most the calls without an answer were made twice. */
    private void allEndWithEachStepDone(int repeatedAtMost) throws Exception {
        until("the end of all", () -> count("task.instance where status = 'COMPLETED'") == 2 * WORKFLOWS);
        List<String> requests = service.requests();
        assertEquals(3 * 2 * WORKFLOWS, new TreeSet<>(requests).size(), "every step was done");
        int repeated = requests.size() - 3 * 2 * WORKFLOWS;
        assertTrue(repeated <= repeatedAtMost, () -> "repeated: " + requests.stream().filter(
                request -> Collections.frequency(requests, request) > 1).sorted().toList());
        assertEquals(2 * WORKFLOWS, new TreeSet<>(service.keys()).size(), "one key for each approved call");
        assertEquals(0, count("(select instance_id from task.instance_event where from_status <> to_status "
                + "and to_status = 'COMPLETED' group by instance_id having count(*) > 1) twice"));
        until("the removal of the records", () -> count("public.workflowinstanceentity") == 0);
    }

    private long heldByOthersThan(Replica survivor) throws Exception {
        return count("task.instance where status = 'RUNNING' and holder is distinct from "
                + "(select holder from task.instance where idempotency_key = '" + survivor.name + "-0')");
    }

    @Test
    void theOtherReplicaCarriesTheWorkflowsOfTheOneThatIsLost() throws Exception {
        var both = twoWithWaitingWorkflows();
        both.get(0).kill();
        until("the takeover of all", () -> heldByOthersThan(both.get(1)) == 0);
        assertEquals(200, both.get(1).health("ready"));
        service.answer();
        allEndWithEachStepDone(CALLS);
        assertEquals(200, both.get(1).health("ready"));
        assertEquals(200, both.get(1).health("live"));
    }

    /** Neither replica gets to know that the other one still runs. */
    @Test
    void aReplicaWithoutDatabaseLosesItsWorkflowsAndCannotDisturbThem() throws Exception {
        var both = twoWithWaitingWorkflows();
        both.get(0).cable.block();
        until("the takeover of all", () -> heldByOthersThan(both.get(1)) == 0);
        assertEquals(200, both.get(0).health("live"));
        service.answer(); // Also those who wait in the replica without a database. It cannot record these answers.
        until("the end of all", () -> count("task.instance where status = 'COMPLETED'") == 2 * WORKFLOWS);
        both.get(0).cable.repair();
        allEndWithEachStepDone(CALLS);
        assertEquals(200, both.get(1).health("ready"));
        assertEquals(200, both.get(1).health("live"));
        until("the request for a new process", () -> both.get(0).health("live") == 503);
    }

    @Test
    void newReplicasGoOnAfterBothHaveLostTheDatabase() throws Exception {
        var both = twoWithWaitingWorkflows();
        for (Replica replica : both) {
            replica.cable.cut();
        }
        for (Replica replica : both) {
            replica.loseACheckpoint();
        }
        service.answer(); // Nobody can record these answers, and nobody may ask for more of them.
        for (Replica replica : both) {
            until("the end of readiness", () -> replica.health("ready") != 200);
            assertEquals(200, replica.health("live"), "a new process could not work either");
        }
        for (Replica replica : both) {
            replica.cable.repair();
        }
        for (Replica replica : both) {
            until("the request for a new process", () -> replica.health("live") == 503);
        }
        // One after the other, as a platform does it.
        both.get(0).kill();
        var next = new Replica("three", 0);
        both.get(1).kill();
        allEndWithEachStepDone(2 * (CALLS + 1)); // The one answer let one more call begin in each.
        assertEquals(200, next.health("ready"));
    }
}
