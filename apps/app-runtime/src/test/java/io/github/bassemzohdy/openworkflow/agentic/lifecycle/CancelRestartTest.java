package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanQuarkusProcessRunner;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The application crashes while workflows are being ended. After the next start each of them ends, in the way in which it
 * would have ended without the crash, and none of its steps runs again. {@link CancelRestartProcessPhase} is what the two
 * processes do.
 */
class CancelRestartTest {

    private static String setting(String name, String otherwise) {
        return System.getenv().getOrDefault(name, otherwise);
    }

    @Test
    void everyWorkflowThatWasBeingEndedEndsAfterTheRestart() throws Exception {
        String database = "owa_cancel_" + UUID.randomUUID().toString().replace("-", "");
        String server = setting("DB_URL", "jdbc:postgresql://localhost:5432/agentic");
        String here = server.substring(0, server.lastIndexOf('/') + 1);
        Path manifest = Files.createTempFile("cancel-restart-", ".properties");
        try (var admin = DriverManager.getConnection(here + "postgres", setting("DB_USER", "postgres"),
                setting("DB_PASSWORD", "postgres")); var statement = admin.createStatement()) {
            statement.execute("create database " + database);
            try {
                Map<String, String> environment = Map.of(CancelRestartProcessPhase.DATABASE, here + database,
                        CancelRestartProcessPhase.MANIFEST, manifest.toAbsolutePath().toString());
                String phase = CancelRestartProcessPhase.class.getName();
                HumanQuarkusProcessRunner.run(phase + "#leaveWorkflowsAtEveryPointAndCrash", environment, 137);
                HumanQuarkusProcessRunner.run(phase + "#endThemAfterTheRestart", environment, 0);
            } finally {
                statement.execute("drop database " + database + " with (force)");
            }
        } finally {
            Files.deleteIfExists(manifest);
        }
    }
}
