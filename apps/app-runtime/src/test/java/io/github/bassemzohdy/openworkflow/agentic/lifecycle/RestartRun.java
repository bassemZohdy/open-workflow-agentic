package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanQuarkusProcessRunner;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/**
 * Two or more lives of the application, each in a process of its own, on the same new database. All but the last one end in a
 * crash. What they do are tests of one class, which gets its settings from {@link #settings()} and passes on what the next life
 * has to know with {@link #crash(Properties)} and {@link #known()}.
 */
public final class RestartRun {

    private static final String DATABASE = "RESTART_DATABASE";
    private static final String MANIFEST = "RESTART_MANIFEST";
    /** The same for both, because a workflow keeps the address of its effects. */
    private static final String PORT = "RESTART_PORT";
    private static final String IDP_PORT = "RESTART_IDP_PORT";
    private static final String LIFE = "RESTART_LIFE";
    private static final int KILLED = 137;

    /** Looks at the database, and changes it, while the application does not run. */
    @FunctionalInterface
    public interface Look {
        void at(Connection database, Properties known) throws Exception;
    }

    /** One test of the class, and a look at the database after it. */
    public record Life(String test, Look afterwards) {
    }

    /** The application of an earlier test class can still run in the process of the test, with its identity provider. */
    public static class Idp extends FakeIdpResource {
        @Override
        protected int port() {
            return Integer.parseInt(System.getenv(IDP_PORT));
        }
    }

    private RestartRun() {
    }

    private static String setting(String name, String otherwise) {
        return System.getenv().getOrDefault(name, otherwise);
    }

    private static Connection connect(String url) throws Exception {
        return DriverManager.getConnection(url, setting("DB_USER", "postgres"), setting("DB_PASSWORD", "postgres"));
    }

    /** Runs the two tests of this class, and returns what the two processes printed. */
    public static String of(Class<?> phases, String before, Look between, String after, Look afterwards) throws Exception {
        return String.join("", of(phases, new Life(before, between), new Life(after, afterwards)));
    }

    /** The same for any number of lives. Returns what each of them printed. */
    public static List<String> of(Class<?> phases, Life... lives) throws Exception {
        String name = "owa_restart_" + UUID.randomUUID().toString().replace("-", "");
        String server = setting("DB_URL", "jdbc:postgresql://localhost:5432/agentic");
        String url = server.substring(0, server.lastIndexOf('/') + 1);
        Path manifest = Files.createTempFile("restart-", ".properties");
        try (Connection admin = connect(url + "postgres"); var statement = admin.createStatement()) {
            statement.execute("create database " + name);
            try {
                Map<String, String> environment = new HashMap<>(environment(url + name, manifest));
                List<String> printed = new ArrayList<>();
                for (Life life : lives) {
                    boolean last = printed.size() == lives.length - 1;
                    environment.put(LIFE, Integer.toString(printed.size() + 1));
                    printed.add(HumanQuarkusProcessRunner.run(phases.getName() + "#" + life.test(), environment, last ? 0 : KILLED));
                    if (!last) {
                        // Its statements may go on in the database.
                        statement.execute("select pg_terminate_backend(pid) from pg_stat_activity where datname = '" + name + "'");
                    }
                    try (Connection database = connect(url + name)) {
                        life.afterwards().at(database, read(manifest));
                    }
                }
                return printed;
            } finally {
                statement.execute("drop database " + name + " with (force)");
            }
        } finally {
            Files.deleteIfExists(manifest);
        }
    }

    private static Map<String, String> environment(String url, Path manifest) throws Exception {
        try (var http = new ServerSocket(0); var idp = new ServerSocket(0)) {
            return Map.of(DATABASE, url, MANIFEST, manifest.toAbsolutePath().toString(),
                    PORT, Integer.toString(http.getLocalPort()), IDP_PORT, Integer.toString(idp.getLocalPort()));
        }
    }

    /** For the test profile of the two lives. */
    public static Map<String, String> settings() {
        return new HashMap<>(Map.of("quarkus.datasource.jdbc.url", System.getenv(DATABASE),
                "quarkus.http.test-port", System.getenv(PORT)));
    }

    /** 1 for the first process. */
    public static int life() {
        return Integer.parseInt(System.getenv(LIFE));
    }

    /** Whether this process is the one that will crash. */
    public static boolean isFirstLife() {
        try {
            return Files.size(Path.of(System.getenv(MANIFEST))) == 0;
        } catch (IOException lost) {
            throw new UncheckedIOException(lost);
        }
    }

    /** Ends the process at once. The next one gets to know this. */
    public static void crash(Properties known) throws Exception {
        tell(known);
        Runtime.getRuntime().halt(KILLED);
    }

    /** Writes down what the next process has to know, long before the crash. */
    public static void tell(Properties known) throws Exception {
        try (var out = Files.newOutputStream(Path.of(System.getenv(MANIFEST)))) {
            known.store(out, null);
        }
    }

    /** What the process before this one wrote down. */
    public static Properties known() throws Exception {
        return read(Path.of(System.getenv(MANIFEST)));
    }

    private static Properties read(Path manifest) throws Exception {
        Properties known = new Properties();
        try (var in = Files.newInputStream(manifest)) {
            known.load(in);
        }
        return known;
    }
}
