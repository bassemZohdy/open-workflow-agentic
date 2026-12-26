package io.github.bassemzohdy.openworkflow.agentic.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/**
 * The application crashes at every point between the receipt of an event and the confirmation of its effect, and while many
 * events arrive. After the next start every workflow goes on with its own events, each of them once.
 * {@link ExternalEventRestartPhase} is what the two processes do.
 */
class ExternalEventRestartTest {

    @Test
    void aCrashLosesNoEventAndUsesNoneTwice() throws Exception {
        Map<String, String> engines = new HashMap<>();
        String printed = RestartRun.of(ExternalEventRestartPhase.class,
                "receiveAndCrash", (database, known) -> {
                    try (var statement = database.createStatement()) {
                        statement.execute("drop function inbox.test_stop() cascade");
                    }
                }, "continueAfterTheCrash", (database, known) -> engines.putAll(engines(database, known)));

        assertEquals(ExternalEventRestartPhase.CROWD, engines.size());
        engines.forEach((instance, engine) -> {
            // Before the crash or after it. A call that was running at the crash can come twice, as with every restart.
            long payments = calls(printed, engine, "paid 50");
            assertTrue(payments == 1 || payments == 2, payments + " payments of " + instance);
            assertEquals(1, calls(printed, engine, "delivered by bike"), instance);
        });
    }

    private static long calls(String printed, String engine, String effect) {
        return printed.lines().filter(line -> line.contains("probe-effect instance=" + engine + " ")
                && line.contains(" mode=" + effect + " ")).count();
    }

    private static Map<String, String> engines(Connection database, Properties known) throws SQLException {
        Map<String, String> engines = new HashMap<>();
        try (var select = database.prepareStatement("select id, engine_instance_id from task.instance where id = any (?)")) {
            select.setArray(1, database.createArrayOf("text", known.getProperty("crowd").split(",")));
            try (var row = select.executeQuery()) {
                while (row.next()) {
                    engines.put(row.getString(1), row.getString(2));
                }
            }
        }
        return engines;
    }
}
