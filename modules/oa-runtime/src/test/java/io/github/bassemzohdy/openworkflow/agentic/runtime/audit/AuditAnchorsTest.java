package io.github.bassemzohdy.openworkflow.agentic.runtime.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditAnchors.Head;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What the database itself cannot tell: that a chain was written again with its recorded heads, or has lost its end (WP-401). */
class AuditAnchorsTest {

    private static final Instant NOON = Instant.parse("2026-12-26T12:00:00Z");

    private final AuditTrail trail = new AuditTrail(AuditTestDatabase.dataSource());
    private final ChainVerifier inside = new ChainVerifier(AuditTestDatabase.dataSource());

    @TempDir
    Path directory;

    private AuditAnchors anchors;
    private ChainVerifier verifier;

    @BeforeEach
    void create() {
        anchors = new AuditAnchors(directory);
        verifier = new ChainVerifier(AuditTestDatabase.dataSource(), anchors);
    }

    private void append(String chain, int events) {
        for (int i = 1; i <= events; i++) {
            trail.append(AuditTrailTest.draft(chain, "step." + i));
        }
    }

    /** As a restore of an earlier state does it, or an owner of the tables. */
    private static void cut(String chain, int after) throws SQLException {
        Tamper.run("delete from audit.event where chain_id = '" + chain + "' and seq > " + after,
                "delete from audit.head_log where chain_id = '" + chain + "' and seq > " + after);
    }

    @Test
    void aChainThatWasWrittenAgainNoLongerFits() throws SQLException {
        String chain = AuditTestDatabase.newChain();
        append(chain, 5);
        verifier.verifyAllAndKeepHeads(NOON);
        assertTrue(verifier.verify(chain).intact());
        append(chain, 2);
        assertTrue(verifier.verify(chain).intact(), "it may grow");

        cut(chain, 3);
        append(chain, 6);
        assertTrue(inside.verify(chain).intact(), "the database alone does not show it");
        ChainReport report = verifier.verify(chain);
        assertEquals(List.of(false, 9L, 5L), List.of(report.intact(), report.eventCount(), report.firstBrokenSequence()));
        assertTrue(report.reason().contains("was changed"), report.reason());

        // The next check does not make the new content the right one.
        Head before = anchors.latest().get(chain);
        verifier.verifyAllAndKeepHeads(NOON.plusSeconds(3_600));
        assertEquals(before, anchors.latest().get(chain));
        assertFalse(verifier.verify(chain).intact());
    }

    @Test
    void lostEventsAreMissing() throws SQLException {
        String chain = AuditTestDatabase.newChain();
        String gone = AuditTestDatabase.newChain();
        append(chain, 5);
        append(gone, 1);
        verifier.verifyAllAndKeepHeads(NOON);
        cut(chain, 3);
        cut(gone, 0);

        ChainReport report = verifier.verify(chain);
        assertEquals(List.of(false, 3L, 4L), List.of(report.intact(), report.eventCount(), report.firstBrokenSequence()));
        assertTrue(report.reason().contains("sequence 5"), report.reason());
        assertTrue(inside.verifyAll().stream().noneMatch(one -> one.chainId().equals(gone)));
        assertFalse(verifier.verifyAll().stream().filter(one -> one.chainId().equals(gone)).findFirst().orElseThrow().intact());
    }

    @Test
    void theLatestCompleteFileCountsAndNoneIsChanged() throws Exception {
        Head first = new Head(1, "a".repeat(64));
        Head second = new Head(2, "b".repeat(64));
        assertEquals(Map.of(), anchors.latest());
        anchors.keep(Map.of("default", first), NOON);
        anchors.keep(Map.of("default", second, "human", first), NOON.plusNanos(1_000));
        assertEquals(Map.of("default", second, "human", first), anchors.latest());
        assertThrows(UncheckedIOException.class, () -> anchors.keep(Map.of("default", first), NOON));

        Files.writeString(directory.resolve("audit-heads-20270101T000000.000000000Z.txt"), "3 " + "c".repeat(64));
        assertEquals(second, anchors.latest().get("default"), "the process stopped while it wrote the last file");
        Files.writeString(directory.resolve("audit-heads-20270101T010000.000000000Z.txt"), "3 forged default\n# complete\n");
        assertThrows(IllegalStateException.class, anchors::latest);
        assertThrows(IllegalArgumentException.class, () -> new AuditAnchors(directory.resolve("missing")));
    }
}
