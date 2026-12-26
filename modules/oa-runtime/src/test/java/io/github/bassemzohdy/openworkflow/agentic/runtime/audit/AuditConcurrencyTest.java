package io.github.bassemzohdy.openworkflow.agentic.runtime.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.AuditEvent;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.AuditHash;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.ChainVerification;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Many appenders on one chain: the advisory lock must give a gap-free, correctly linked chain (WP-111). */
class AuditConcurrencyTest {

    private static final int APPENDERS = 20;
    private static final int EVENTS_EACH = 10;

    @Test
    void twentyConcurrentAppendersProduceAGapFreeLinkedChain() throws Exception {
        AuditTrail trail = new AuditTrail(AuditTestDatabase.dataSource());
        String chain = AuditTestDatabase.newChain();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(APPENDERS);
        try {
            List<Future<?>> appenders = new ArrayList<>();
            for (int a = 0; a < APPENDERS; a++) {
                int appender = a;
                appenders.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < EVENTS_EACH; i++) {
                        trail.append(AuditTrailTest.draft(chain, "appender." + appender));
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> appender : appenders) {
                appender.get(120, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        int expected = APPENDERS * EVENTS_EACH;
        List<AuditEvent> events = AuditTrailTest.readChain(chain);
        assertEquals(expected, events.size());
        for (int i = 0; i < events.size(); i++) {
            assertEquals(i + 1L, events.get(i).sequence(), "sequence must be gap-free");
        }
        ChainVerification verification = AuditHash.verifyChain(events, events.get(expected - 1).hash());
        assertTrue(verification.valid(), verification.reason());
        assertEquals(expected, new HashSet<>(events.stream().map(e -> e.id().value()).toList()).size());
        assertEquals(expected, headLogRows(chain));
    }

    /**
     * While another process has the chain, events wait here. They are appended together, and one that cannot be stored fails alone.
     */
    @Test
    void waitingEventsShareATransactionAndOnlyABadOneFails() throws Exception {
        AuditTrail trail = new AuditTrail(AuditTestDatabase.dataSource());
        String chain = AuditTestDatabase.newChain();
        AuditEvent first = trail.append(AuditTrailTest.draft(chain, "first"));
        List<Future<AuditEvent>> appended = new ArrayList<>();
        Future<AuditEvent> bad;
        try (ExecutorService pool = Executors.newFixedThreadPool(APPENDERS); Connection other = AuditTestDatabase.connection()) {
            other.setAutoCommit(false);
            AuditTrail.appendInTransaction(other, chain, AuditTrailTest.draft(chain, "other"));
            for (int i = 0; i < APPENDERS - 1; i++) {
                appended.add(pool.submit(() -> trail.append(AuditTrailTest.draft(chain, "waiting"))));
            }
            bad = pool.submit(() -> trail.append(first)); // Its id is taken.
            Thread.sleep(500);
            assertTrue(appended.stream().noneMatch(Future::isDone) && !bad.isDone());
            other.commit();
        }
        assertInstanceOf(AuditStoreException.class, assertThrows(ExecutionException.class, bad::get).getCause());
        List<AuditEvent> events = AuditTrailTest.readChain(chain);
        assertEquals(2 + appended.size(), events.size());
        for (Future<AuditEvent> one : appended) {
            assertTrue(events.contains(one.get()));
        }
        assertTrue(new ChainVerifier(AuditTestDatabase.dataSource()).verify(chain).intact());
    }

    /** Otherwise the slowest answer of the database would limit all processes together. */
    @Test
    void manyWaitingEventsNeedFewTransactions() throws Exception {
        String chain = AuditTestDatabase.newChain();
        AuditTrail trail = new AuditTrail(AuditTestDatabase.dataSource());
        try (ExecutorService pool = Executors.newFixedThreadPool(50); Connection other = AuditTestDatabase.connection()) {
            other.setAutoCommit(false);
            AuditTrail.appendInTransaction(other, chain, AuditTrailTest.draft(chain, "other"));
            for (int i = 0; i < 50; i++) {
                pool.submit(() -> trail.append(AuditTrailTest.draft(chain, "waiting")));
            }
            Thread.sleep(500);
            other.commit();
        }
        assertEquals(51, headLogRows(chain));
        try (Connection connection = AuditTestDatabase.connection(); Statement statement = connection.createStatement();
             var rs = statement.executeQuery("select count(distinct xmin::text) from audit.head_log where chain_id = '" + chain + "'")) {
            rs.next();
            assertTrue(rs.getInt(1) <= 4, "transactions: " + rs.getInt(1));
        }
    }

    private static int headLogRows(String chain) throws SQLException {
        try (Connection connection = AuditTestDatabase.connection();
             Statement statement = connection.createStatement();
             var rs = statement.executeQuery("select count(*) from audit.head_log where chain_id = '" + chain + "'")) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
