package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * The application crashes while workflows wait for people, while decisions are on their way and while others are being made.
 * After the next start every workflow goes on as if nothing had happened, and nobody is asked twice for one answer.
 * {@link HumanRestartProcessPhase} is what the two processes do.
 */
class HumanTaskRestartTest {

    private static Connection connect(String database) throws Exception {
        return source(database).getConnection();
    }

    private static PGSimpleDataSource source(String database) {
        var source = new PGSimpleDataSource();
        source.setUrl(System.getenv().getOrDefault("DB_URL", "jdbc:postgresql://localhost:5432/agentic"));
        source.setDatabaseName(database);
        source.setUser(System.getenv().getOrDefault("DB_USER", "postgres"));
        source.setPassword(System.getenv().getOrDefault("DB_PASSWORD", "postgres"));
        return source;
    }

    private static Map<String, String> environment(String database, Path manifest) throws Exception {
        try (var http = new ServerSocket(0); var idp = new ServerSocket(0)) {
            return Map.of(HumanRestartProcessPhase.DATABASE, source(database).getURL(),
                    HumanRestartProcessPhase.MANIFEST, manifest.toAbsolutePath().toString(),
                    HumanRestartProcessPhase.PORT, Integer.toString(http.getLocalPort()),
                    HumanRestartProcessPhase.IDP_PORT, Integer.toString(idp.getLocalPort()));
        }
    }

    @Test
    void aCrashLosesNoQuestionAndNoAnswer() throws Exception {
        String database = "owa_hrestart_" + UUID.randomUUID().toString().replace("-", "");
        Path manifest = Files.createTempFile("human-restart-", ".properties");
        try (var admin = connect("postgres"); var statement = admin.createStatement()) {
            statement.execute("create database " + database);
            try {
                Map<String, String> environment = environment(database, manifest);
                String before = HumanQuarkusProcessRunner.run("HumanRestartProcessPhase#askAndCrash", environment, 137);
                Properties known = new Properties();
                try (var in = Files.newInputStream(manifest)) {
                    known.load(in);
                }
                betweenTheProcesses(database, known);
                String after = HumanQuarkusProcessRunner.run("HumanRestartProcessPhase#continueAfterTheCrash", environment,
                        0);
                everyApprovalWasCarriedOut(database, known, before + after);
            } finally {
                statement.execute("drop database " + database + " with (force)");
            }
        } finally {
            Files.deleteIfExists(manifest);
        }
    }

    /** The database works again, and the time of six questions runs out. */
    private static void betweenTheProcesses(String database, Properties known) throws Exception {
        try (var connection = connect(database); var statement = connection.createStatement()) {
            statement.execute("drop trigger test_refuse on human.wake_stage");
            statement.execute("drop trigger test_refuse on task.instance");
            statement.execute("drop trigger test_refuse_these on human.wake_stage");
            String days = "('" + String.join("', '", known.getProperty("day"), known.getProperty("dayYes"),
                    known.getProperty("dayNo")) + "')";
            statement.execute("set session_replication_role = replica"); // Without the triggers that protect these times.
            for (String time : List.of("inbox.delivery set registered_at = registered_at - interval '1 day', "
                            + "deadline = deadline - interval '1 day' where instance_id in " + days,
                    "human.task set created_at = created_at - interval '1 day', due_at = due_at - interval '1 day' where instance_id in " + days,
                    "task.time_limit set ends_at = ends_at - interval '1 day' where workflow_id in "
                            + "(select engine_instance_id from task.instance where id in " + days + ")")) {
                assertEquals(3, statement.executeUpdate("update " + time), time);
            }
            statement.execute("set session_replication_role = origin");
            boolean open = true;
            while (open) {
                TimeUnit.MILLISECONDS.sleep(100);
                try (var row = statement.executeQuery("select max(deadline) > clock_timestamp() from inbox.delivery "
                        + "where instance_id in ('" + String.join("', '", known.getProperty("late"),
                                known.getProperty("lateYes"), known.getProperty("lateNo")) + "')")) {
                    row.next();
                    open = row.getBoolean(1);
                }
            }
        }
    }

    /** Before the crash or after it. A call that was running at the crash can come twice, as with every restart. */
    private static void everyApprovalWasCarriedOut(String database, Properties known, String printed) throws Exception {
        try (var connection = connect(database); var select = connection.prepareStatement(
                "select engine_instance_id from task.instance where id = ?")) {
            for (String instance : known.getProperty("crowd").split(",")) {
                select.setString(1, instance);
                try (var row = select.executeQuery()) {
                    row.next();
                    String effect = "probe-effect instance=" + row.getString(1) + " ";
                    long calls = printed.lines().filter(line -> line.contains(effect)).count();
                    assertTrue(calls == 1 || calls == 2, calls + " calls of " + instance);
                }
            }
        }
    }
}
