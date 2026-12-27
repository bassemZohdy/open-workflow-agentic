package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DefinitionRef;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.JdbcInstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.RestoredDatabase;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartRequest;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** When the application notices that its database is a copy (WP-401, ADR 0044). A real restore: {@code RestoreDrillTest}. */
class RestoredDatabaseTest {

    private static final String RECORD = "insert into task.restore_point (lost_from, lost_until, note) "
            + "values (now(), now(), 'test')";

    private MigratedDatabase database;
    private RestoredDatabase restored;

    @BeforeEach
    void create() throws SQLException {
        database = new MigratedDatabase();
        restored = new RestoredDatabase(database.dataSource());
    }

    @AfterEach
    void drop() throws SQLException {
        database.close();
    }

    private void execute(String sql) throws SQLException {
        try (var connection = database.dataSource().getConnection(); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private long known() throws SQLException {
        try (var connection = database.dataSource().getConnection(); var statement = connection.createStatement();
             var row = statement.executeQuery("select count(*) from task.database_identity")) {
            row.next();
            return row.getLong(1);
        }
    }

    private void unfinishedWorkflow() {
        var request = new StartRequest("restored", new Subject(SubjectKind.USER, "bob"), new DefinitionRef("test/restored", "1"),
                Map.of(), "start");
        new JdbcInstanceStore(database.dataSource()).insertIfAbsent(InstanceRecord.starting(UlidGenerator.shared().next(), request,
                Instant.now().truncatedTo(ChronoUnit.MICROS)), "test.start");
    }

    /** As if the application had used another database before this one. */
    private void copied() throws SQLException {
        execute("update task.database_identity set database_oid = database_oid + 1 "
                + "where id = (select max(id) from task.database_identity)");
    }

    @Test
    void aCopyWithUnfinishedWorkflowsNeedsARecordOfWhatIsLost() throws Exception {
        unfinishedWorkflow();
        restored.check(); // An application that is updated to this version has used no database before.
        restored.check();
        assertEquals(1, known());

        copied();
        assertThrows(IllegalStateException.class, restored::check);
        assertThrows(IllegalStateException.class, restored::check, "nothing was recorded by the refusal");
        execute(RECORD);
        restored.check();
        assertEquals(2, known());

        copied();
        assertThrows(IllegalStateException.class, restored::check, "the record was about an earlier restore");
    }

    @Test
    void withoutUnfinishedWorkflowsNothingCanBeRepeated() throws Exception {
        restored.check();
        copied();
        restored.check();
        assertEquals(2, known());
    }

    /** Then a standby has replaced the server, or it was restored to a point in time. Only the operator knows whether anything is lost. */
    @Test
    void anotherTimelineOfTheSameDatabaseIsOnlyReported() throws Exception {
        unfinishedWorkflow();
        restored.check();
        execute("update task.database_identity set timeline = 'FFFFFFFF'");
        restored.check();
        assertEquals(2, known());
    }

    @Test
    void whatIsLostCannotEndBeforeItBeginsOrInTheFuture() {
        for (String times : new String[] {"now(), now() - interval '1 second'", "now(), now() + interval '1 hour'"}) {
            assertThrows(SQLException.class,
                    () -> execute("insert into task.restore_point (lost_from, lost_until, note) values (" + times + ", 'test')"));
        }
    }
}
