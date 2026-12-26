package io.github.bassemzohdy.openworkflow.agentic.effect;

import static io.github.bassemzohdy.openworkflow.agentic.effect.EffectRestartTest.calls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.RestoredDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * The restore drill (docs/backup-and-restore.md): back up the database of a working application, lose it, restore the backup and
 * go on. No service does anything twice. What the services did is outside of the backup, as in reality.
 */
class RestoreDrillTest {

    private static final String USER = System.getenv().getOrDefault("DB_USER", "postgres");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "postgres");

    @Test
    void aRestoredBackupGoesOnWithoutRepeatingAnything() throws Exception {
        RestartRun.of(RestoreDrillPhase.class, "workAndLoseTheDatabase", RestoreDrillTest::restore,
                "goOnAfterTheRestore", (database, known) -> {
            // The first number counts the requests, the second one the keys, and the third one what the service did.
            assertEquals("1 1 1", calls(database, "finished", "charge"));
            assertEquals("2 1 1", calls(database, "asked", "charge"), "the call during the backup");
            assertEquals("2 1 1", calls(database, "asked", "ship"), "a call that the backup does not know");
            assertEquals("1 1 1", calls(database, "purchase", "charge"));
            assertEquals("2 1 1", calls(database, "purchase", "ship"));
            assertEquals("1 1 1", calls(database, "purchase-idle", "ship"));
            assertEquals("1 1 1", calls(database, "payout", "pay"), "the service would pay twice");
            assertEquals("none", calls(database, "payout-idle", "pay"), "nobody can know that it was not paid");
            assertEquals("1 1 1", calls(database, "late", "charge"));
            try (var statement = database.createStatement(); var unaudited = statement.executeQuery(
                    "select count(*) from service_test.request where key is not null and facts <> 1")) {
                unaudited.next();
                assertEquals(0, unaudited.getInt(1), "each call is in the audit trail before it is made, also a repeated one");
            }
        });
    }

    /** Replaces the database by its backup, as the operator does it. */
    private static void restore(Connection database, Properties known) throws Exception {
        String url = database.getMetaData().getURL();
        String name = database.getCatalog();
        String lost = name + "_lost";
        Path backup = Path.of(known.getProperty("backup"));
        Path services = Files.createTempFile("services-", ".dump");
        database.close();
        long begin = System.nanoTime();
        try (Connection server = DriverManager.getConnection(url.replace(name, "postgres"), USER, PASSWORD);
             var statement = server.createStatement()) {
            statement.execute("alter database " + name + " rename to " + lost);
            try {
                statement.execute("create database " + name);
                load(backup, url);
                Duration restored = Duration.ofNanos(System.nanoTime() - begin);
                postgres("pg_dump", url.replace(name, lost), "-Fc", "-n", "service_test", "-f", services.toString());
                load(services, url);
                System.out.printf("restored %d KB in %d ms%n", Files.size(backup) / 1024, restored.toMillis());
            } finally {
                statement.execute("drop database if exists " + lost + " with (force)");
            }
        } finally {
            Files.deleteIfExists(backup);
            Files.deleteIfExists(services);
        }

        var restored = new PGSimpleDataSource();
        restored.setUrl(url);
        restored.setUser(USER);
        restored.setPassword(PASSWORD);
        var refused = assertThrows(IllegalStateException.class, () -> new RestoredDatabase(restored).check());
        assertTrue(refused.getMessage().contains("restore_point"), refused.getMessage());
        try (var now = restored.getConnection();
             var insert = now.prepareStatement("insert into task.restore_point (lost_from, lost_until, note) values (?, ?, 'drill')")) {
            insert.setObject(1, OffsetDateTime.parse(known.getProperty("lost-from")));
            insert.setObject(2, OffsetDateTime.parse(known.getProperty("lost-until")));
            insert.executeUpdate();
        }
    }

    /** Makes a backup of this database while it is used. What the services remember is not in it. */
    static Path backUp(String url) throws Exception {
        Path backup = Files.createTempFile("drill-", ".dump");
        postgres("pg_dump", url, "-Fc", "-N", "service_test", "-f", backup.toString());
        return backup;
    }

    /** Tools that are newer than the server write a setting that it does not know. With tools of its version pg_restore is enough. */
    private static void load(Path backup, String url) throws Exception {
        Path script = Files.createTempFile("drill-", ".sql");
        try {
            run("pg_restore", "-f", script.toString(), backup.toString());
            List<String> lines = Files.readAllLines(script);
            lines.removeIf("SET transaction_timeout = 0;"::equals);
            Files.write(script, lines);
            postgres("psql", url, "-X", "-q", "-v", "ON_ERROR_STOP=1", "-f", script.toString());
        } finally {
            Files.deleteIfExists(script);
        }
    }

    private static void postgres(String program, String jdbc, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of(program, "-d", jdbc.substring("jdbc:".length())));
        command.addAll(List.of(arguments));
        run(command.toArray(String[]::new));
    }

    private static void run(String... command) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("PGUSER", USER);
        builder.environment().put("PGPASSWORD", PASSWORD);
        Process process = builder.start();
        String printed = new String(process.getInputStream().readAllBytes());
        assertTrue(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0, command[0] + ": " + printed);
    }
}
