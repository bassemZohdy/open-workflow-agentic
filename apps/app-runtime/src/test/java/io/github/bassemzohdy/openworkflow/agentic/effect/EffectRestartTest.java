package io.github.bassemzohdy.openworkflow.agentic.effect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun;
import java.sql.Connection;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;

/** A service does nothing twice, whether the process stops before its answer or after it. */
class EffectRestartTest {

    @Test
    void aCrashRepeatsNoEffect() throws Exception {
        RestartRun.of(EffectRestartPhase.class, "callAndCrash", (database, known) -> {
            try (var statement = database.createStatement()) {
                statement.execute("drop function service_test.stop() cascade");
            }
        }, "goOn", (database, known) -> {
            // The first number counts the requests, the second one the keys, and the third one what the service did.
            assertEquals("1 1 1", calls(database, "answered", "charge"));
            assertEquals("1 1 1", calls(database, "answered", "ship"), "the answer was known");
            assertEquals("2 1 1", calls(database, "crash", "charge"), "the same key again");
            assertEquals("1 1 1", calls(database, "crash", "ship"));
            assertEquals("1 1 1", calls(database, "unknown", "charge"), "the service gives no guarantee");
            assertEquals("1 1 1", calls(database, "undo", "charge"));
            String refund = calls(database, "undo", "refund");
            assertTrue(refund.endsWith(" 1 1") && !refund.startsWith("1 "), "the same key again: " + refund);
        });
    }

    private static String calls(Connection database, String order, String what) throws SQLException {
        try (var select = database.prepareStatement("""
                select count(*) || ' ' || count(distinct key) || ' '
                       || (select count(*) from service_test.done d where d.order_id = r.order_id and d.what = r.what)
                  from service_test.request r where order_id = ? and what = ? group by order_id, what""")) {
            select.setString(1, order);
            select.setString(2, what);
            try (var row = select.executeQuery()) {
                return row.next() ? row.getString(1) : "none";
            }
        }
    }
}
