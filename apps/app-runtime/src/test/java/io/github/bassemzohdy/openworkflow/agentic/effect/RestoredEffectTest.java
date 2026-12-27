package io.github.bassemzohdy.openworkflow.agentic.effect;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectScope;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectState;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.MigratedDatabase;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.EffectAuditProducer;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.JdbcEffectLedger;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DefinitionRef;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.JdbcInstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartRequest;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.transaction.TransactionManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** What the ledger says about a new call of a workflow after a restore (WP-401, ADR 0044). */
@QuarkusTest
class RestoredEffectTest {

    private static final Subject BOB = new Subject(SubjectKind.USER, "bob");
    private static final Duration WINDOW = Duration.ofHours(1);

    @Inject
    TransactionManager transactions;

    private MigratedDatabase database;
    private JdbcEffectLedger ledger;

    @BeforeEach
    void create() throws SQLException {
        database = new MigratedDatabase();
        ledger = new JdbcEffectLedger(database.dataSource(), transactions, new EffectAuditProducer());
    }

    @AfterEach
    void drop() throws SQLException {
        database.close();
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private EffectScope workflow() {
        Ulid id = UlidGenerator.shared().next();
        var store = new JdbcInstanceStore(database.dataSource());
        InstanceRecord row = store.insertIfAbsent(InstanceRecord.starting(id, new StartRequest("restored", BOB,
                new DefinitionRef("test/restored", "1"), Map.of(), id.value()), now()), "test.start").record();
        store.replace(row.successor(now(), InstanceStatus.RUNNING, "engine-" + id, 1, null, null), row.version(), "test.running", BOB);
        return new EffectScope("restored", id, BOB);
    }

    private void lost(String from, String until) throws SQLException {
        try (var connection = database.dataSource().getConnection(); var statement = connection.createStatement()) {
            statement.execute("insert into task.restore_point (lost_from, lost_until, note) values (now() - interval '" + from
                    + "', now() - interval '" + until + "', 'test')");
        }
    }

    private JdbcEffectLedger.Prepared call(EffectScope workflow, String step) {
        return ledger.prepareScoped(workflow, workflow.command(step, "1", "test", "{}"), WINDOW, now());
    }

    @Test
    void aCallThatCanBeLostIsUncertainFromTheBackupOn() throws Exception {
        EffectScope restored = workflow();
        assertEquals(false, call(restored, "before").attempted());
        lost("0", "0");
        assertEquals(false, call(restored, "nothing-lost").attempted());

        lost("10 minutes", "5 minutes");
        var uncertain = call(restored, "uncertain");
        assertEquals(true, uncertain.attempted());
        assertEquals(50, Duration.between(now(), uncertain.replayUntil()).plusSeconds(30).toMinutes(),
                "the service can have got the key right after the backup");
        assertEquals(true, call(restored, "before").attempted(), "the backup knows the call, and not that it was sent");
        assertEquals(false, call(workflow(), "uncertain").attempted(), "a workflow that began after the restore");

        lost("2 hours", "1 hour");
        var late = call(restored, "late");
        assertEquals(true, late.attempted());
        assertEquals(null, late.replayUntil(), "the service can have forgotten the key");
        assertEquals(EffectState.INTENDED, late.effect().state());
    }
}
