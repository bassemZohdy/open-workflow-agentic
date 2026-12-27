package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectMethod;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

/** Runs one named Quarkus test phase in its own JVM, with a non-zero status on any failure. */
public final class HumanQuarkusProcessRunner {

    private static final long LIMIT_SECONDS = 180;

    private HumanQuarkusProcessRunner() {
    }

    /**
     * Runs {@code Class#method} in a new JVM, which has to end with this status, and returns what it printed. A class of
     * another package is given with its full name.
     */
    public static String run(String phase, Map<String, String> environment, int expectedExit) throws Exception {
        Path args = Files.createTempFile("human-quarkus-process-", ".args");
        Path output = Files.createTempFile("human-quarkus-process-", ".log");
        try {
            Process child = start(phase, environment, args, output);
            try {
                assertTrue(child.waitFor(LIMIT_SECONDS, TimeUnit.SECONDS),
                        () -> "application process did not stop: " + read(output));
                String printed = read(output);
                assertEquals(expectedExit, child.exitValue(), printed);
                return printed;
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    child.waitFor(10, TimeUnit.SECONDS);
                }
            }
        } finally {
            Files.deleteIfExists(args);
            Files.deleteIfExists(output);
        }
    }

    /** Begins {@code Class#method} in a new JVM. The caller ends it, and removes the two files afterwards. */
    public static Process start(String phase, Map<String, String> environment, Path args, Path output) throws java.io.IOException {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Files.writeString(args, "-Dquarkus.http.test-port=0\n"
                + "-Djava.util.logging.manager=org.jboss.logmanager.LogManager\n-cp\n\""
                + classpath.replace("\\", "\\\\").replace("\"", "\\\"") + "\"\n");
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + args,
                HumanQuarkusProcessRunner.class.getName(), phase)
                .redirectErrorStream(true).redirectOutput(output.toFile());
        builder.environment().putAll(environment);
        return builder.start();
    }

    private static String read(Path output) {
        try {
            return Files.readString(output);
        } catch (java.io.IOException lost) {
            return "its output cannot be read: " + lost;
        }
    }

    public static void main(String[] args) {
        if (args.length != 1 || !args[0].matches("[A-Za-z][A-Za-z0-9.]*#[A-Za-z][A-Za-z0-9]*")) {
            throw new IllegalArgumentException();
        }
        String phase = args[0].contains(".") ? args[0] : HumanQuarkusProcessRunner.class.getPackageName() + "." + args[0];
        var request = LauncherDiscoveryRequestBuilder.request().selectors(selectMethod(phase)).build();
        var listener = new SummaryGeneratingListener();
        var launcher = LauncherFactory.create();
        launcher.registerTestExecutionListeners(listener);
        launcher.execute(request);
        var summary = listener.getSummary();
        summary.printFailuresTo(new PrintWriter(System.err, true));
        if (summary.getTestsFoundCount() != 1 || summary.getTestsSucceededCount() != 1) {
            System.exit(1);
        }
    }
}
