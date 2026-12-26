package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.ALICE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.BOB;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.DECIDE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.FILTER_HASH;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.SNAPSHOT;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.TENANT;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.caller;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.event.HumanDecisionWake;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxListenGroup;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxTaskClaim;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanDecision;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.HumanWakeRecovery;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.HumanWakeStage;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.JdbcEventInbox;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.JdbcInboxCheckpointProof;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.JdbcInboxTaskLease;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.JdbcOwnedInbox;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.Step;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/** The wake-up of a recorded decision: bound once, to its own wait, by the current owner of the task, or not at all. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HumanWakeStageTest {

    /** ALICE's recorded decision and the wait that asked for it. */
    private record Decided(InboxWait asked, HumanDecision decision) {
    }

    private HumanTaskDatabase database;
    private HumanTaskService service;
    private JdbcInboxTaskLease leases;
    private HumanWakeRecovery recovery;

    @BeforeAll
    void create() throws Exception {
        database = new HumanTaskDatabase();
        service = database.service();
        leases = leases(database.dataSource());
        recovery = new HumanWakeRecovery(database.dataSource());
    }

    @AfterAll
    void drop() throws Exception {
        database.close();
    }

    static JdbcInboxTaskLease leases(DataSource source) {
        return new JdbcInboxTaskLease(source, event -> { }, Clock.systemUTC());
    }

    /** Stages a wake-up the way a delivery process does. */
    static HumanWakeStage.Result stage(DataSource source, HumanDecision decision, InboxWait wait, InboxTaskClaim claim) {
        JdbcEventInbox inbox = new JdbcEventInbox(source);
        JdbcOwnedInbox owned = new JdbcOwnedInbox(source, leases(source), inbox, new JdbcInboxCheckpointProof(source),
                event -> { }, Clock.systemUTC());
        InboxListenGroup group = new InboxListenGroup(wait.task(), InboxListenGroup.Strategy.ONE, List.of(FILTER_HASH),
                InboxListenGroup.Stop.NONE, List.of(), null, InboxListenGroup.snapshotFingerprint(SNAPSHOT));
        return new HumanWakeStage(source, inbox, owned, Clock.systemUTC()).stage(decision, wait, claim, group, SNAPSHOT);
    }

    private HumanWakeStage.Result stage(Decided decided, InboxTaskClaim claim) {
        return stage(database.dataSource(), decided.decision(), decided.asked(), claim);
    }

    private Decided decided() throws SQLException {
        return decided(database.waiting(BOB));
    }

    private Decided decided(InboxWait wait) throws SQLException {
        RetainedHumanTask task = database.lifecycle(Step.approved().assignedTo(ALICE)).open(wait);
        HumanDecision decision = new HumanDecision(id(), TENANT, task.id(), 0, ALICE, HumanDecision.Outcome.APPROVE,
                "private");
        service.decide(caller(ALICE, DECIDE), task.id(), decision.id(), 0, decision.outcome(), decision.content());
        return new Decided(wait, decision);
    }

    private InboxTaskClaim claim(Decided decided, Duration ttl) {
        return leases.acquire(decided.asked().task(), "owner-" + id().value(), ttl).orElseThrow().claim();
    }

    private InboxTaskClaim claim(Decided decided) {
        return claim(decided, Duration.ofSeconds(30));
    }

    private HumanWakeRecovery.State state(Decided decided) {
        return recovery.load(TENANT, decided.decision().id()).orElseThrow().state();
    }

    private String retained(Decided decided) throws SQLException {
        return database.text("select wake_state || ' ' || (select count(*) from inbox.message m where m.tenant = p.tenant "
                + "and m.source = '" + HumanDecisionWake.SOURCE + "' and m.event_id = p.decision_id) || ' ' "
                + "|| (select count(*) from human.wake_stage w where w.decision_id = p.decision_id) || ' ' "
                + "|| (select count(*) from inbox.signal s where s.event_id = p.decision_id) from human.pending p "
                + "where p.decision_id = ?", decided.decision().id().value());
    }

    private void assertStagedOnce(Decided decided) throws SQLException {
        assertEquals("STAGED 1 1 1", retained(decided));
        assertEquals(Optional.of(HumanDecisionWake.message(decided.decision(), decided.asked())),
                new JdbcEventInbox(database.dataSource()).boundSignal(decided.asked()));
    }

    private void assertNotStaged(Decided decided) throws SQLException {
        assertEquals("BLOCKED 0 0 0", retained(decided));
    }

    @Test
    void aRecordedDecisionStaysBlockedAndCanBeFound() throws Exception {
        Decided decided = decided();
        assertNotStaged(decided);
        HumanWakeRecovery.Retained found = recovery.load(TENANT, decided.decision().id()).orElseThrow();
        assertEquals(HumanWakeRecovery.State.BLOCKED, found.state());
        assertEquals(decided.decision(), found.decision());
        assertEquals(decided.asked(), found.waitProfile());
        assertFalse(found.toString().contains("private"));
        assertTrue(recovery.load("other-tenant", decided.decision().id()).isEmpty());
        assertTrue(recovery.load(TENANT, id()).isEmpty());
    }

    @Test
    void recoveryPagesThroughAllDecisionsOfATenant() throws Exception {
        Decided first = decided();
        Decided second = decided();
        Decided third = decided();
        database.cancel(second.asked());
        assertEquals(HumanWakeRecovery.State.BLOCKED, state(first));
        assertEquals(HumanWakeRecovery.State.TERMINAL, state(second));

        List<Ulid> found = new ArrayList<>();
        for (List<Ulid> page = recovery.scan(TENANT, null, 2); !page.isEmpty();
                page = recovery.scan(TENANT, found.getLast(), 2)) {
            assertTrue(page.size() <= 2);
            found.addAll(page);
        }
        assertEquals(found.stream().map(Ulid::value).sorted().distinct().toList(), found.stream().map(Ulid::value).toList());
        assertTrue(found.containsAll(List.of(first.decision().id(), second.decision().id(), third.decision().id())));
        assertTrue(recovery.scan("other-tenant", null, 2).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> recovery.scan(TENANT, null, 0));
        assertThrows(IllegalArgumentException.class, () -> recovery.scan(TENANT, null, 101));
        assertNotStaged(first);
        assertNotStaged(second);
    }

    @Test
    void theOwnerStagesTheWakeUpAndANewOwnerFindsItStaged() throws Exception {
        Decided decided = decided();
        InboxTaskClaim claim = claim(decided);
        assertEquals(HumanWakeStage.Result.STAGED, stage(decided, claim));
        assertStagedOnce(decided);
        assertEquals(HumanWakeRecovery.State.STAGED, state(decided));
        assertEquals(HumanWakeStage.Result.ALREADY_STAGED, stage(decided, claim));
        assertTrue(leases.release(claim));
        assertEquals(HumanWakeStage.Result.ALREADY_STAGED, stage(decided, claim(decided)));
        assertStagedOnce(decided);
    }

    /** One branch of a fork goes on while the other one still waits for a person. */
    @Test
    void aWaitOfARunningInstanceIsStagedToo() throws Exception {
        Decided decided = decided();
        database.move(decided.asked().instanceId(), InstanceStatus.RUNNING);
        assertEquals(HumanWakeStage.Result.STAGED, stage(decided, claim(decided)));
        assertStagedOnce(decided);
    }

    @Test
    void whatACrashedOwnerStagedIsContinuedByTheNext() throws Exception {
        Decided decided = decided();
        HumanTaskDecisionTest.run(HumanWakeCrashWorker.class, HumanWakeCrashWorker.EXIT, database.name(),
                decided.decision().id().value());
        assertStagedOnce(decided);
        Optional<JdbcInboxTaskLease.Lease> next = Optional.empty();
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (next.isEmpty()) {
            assertTrue(System.nanoTime() < limit, "the lease of the crashed owner never ended");
            next = leases.acquire(decided.asked().task(), "next-owner", Duration.ofSeconds(30));
            Thread.sleep(50);
        }
        assertEquals(HumanWakeStage.Result.ALREADY_STAGED, stage(decided, next.get().claim()));
        assertStagedOnce(decided);
    }

    @Test
    void concurrentAttemptsStageOnce() throws Exception {
        Decided decided = decided();
        InboxTaskClaim claim = claim(decided);
        Callable<String> attempt = () -> stage(decided, claim).name();
        assertEquals(List.of("ALREADY_STAGED", "ALREADY_STAGED", "STAGED"),
                HumanTaskDecisionTest.together(List.of(attempt, attempt, attempt)));
        assertStagedOnce(decided);
    }

    @Test
    void aStagedWakeUpOfACancelledWaitIsOver() throws Exception {
        Decided decided = decided();
        stage(decided, claim(decided));
        database.cancel(decided.asked());
        assertEquals(HumanWakeRecovery.State.TERMINAL, state(decided));
    }

    /** Nobody marks a wait whose time passes while no process runs. It is over all the same, whatever was done before. */
    @Test
    void aDecisionWhoseWaitRanOutIsOver() throws Exception {
        Decided untouched = decided(database.waiting(BOB, Duration.ofSeconds(5)));
        Decided staged = decided(database.waiting(BOB, Duration.ofSeconds(5)));
        stage(staged, claim(staged));
        assertEquals(HumanWakeRecovery.State.BLOCKED, state(untouched));
        assertEquals(HumanWakeRecovery.State.STAGED, state(staged));
        String ended = "select state || ' ' || (deadline <= clock_timestamp()) from inbox.delivery where instance_id = ?";
        while (!"REGISTERED true".equals(database.text(ended, staged.asked().instanceId().value()))) {
            Thread.sleep(50);
        }
        assertEquals(HumanWakeRecovery.State.TERMINAL, state(untouched));
        assertEquals(HumanWakeRecovery.State.TERMINAL, state(staged));
        assertThrows(IllegalStateException.class, () -> stage(untouched, claim(untouched)));
        assertNotStaged(untouched);
    }

    @Test
    void aFormerOwnerStagesNothing() throws Exception {
        Decided decided = decided();
        InboxTaskClaim claim = claim(decided);
        assertTrue(leases.release(claim));
        assertThrows(IllegalStateException.class, () -> stage(decided, claim));
        assertNotStaged(decided);
    }

    /** The delay's name sorts before human_staged_wake_live, so the lease is over when the database looks at it. */
    @Test
    void aLeaseThatEndsDuringTheCommitStagesNothing() throws Exception {
        Decided decided = decided();
        database.update("create function human.test_delay() returns trigger language plpgsql as $$ "
                + "begin perform pg_sleep(2.5); return null; end $$");
        database.update("create constraint trigger human_stage_delay after insert on human.wake_stage "
                + "deferrable initially deferred for each row execute function human.test_delay()");
        try {
            InboxTaskClaim claim = claim(decided, Duration.ofSeconds(2));
            assertThrows(StoreUnavailableException.class, () -> stage(decided, claim));
        } finally {
            database.update("drop trigger human_stage_delay on human.wake_stage");
            database.update("drop function human.test_delay()");
        }
        assertNotStaged(decided);
        stage(decided, claim(decided));
        assertStagedOnce(decided);
    }

    @Test
    void anotherDecisionOrAnotherWaitStagesNothing() throws Exception {
        Decided decided = decided();
        Decided other = decided();
        InboxTaskClaim claim = claim(decided);
        HumanDecision real = decided.decision();
        HumanDecision forged = new HumanDecision(real.id(), TENANT, real.taskId(), 0, ALICE, HumanDecision.Outcome.REJECT,
                "changed");
        assertThrows(IllegalStateException.class, () -> stage(new Decided(decided.asked(), forged), claim));
        HumanDecision unrecorded = new HumanDecision(id(), TENANT, real.taskId(), 0, ALICE, HumanDecision.Outcome.APPROVE,
                null);
        assertThrows(IllegalStateException.class, () -> stage(new Decided(decided.asked(), unrecorded), claim));
        assertThrows(IllegalArgumentException.class, () -> stage(new Decided(decided.asked(), other.decision()), claim));
        assertThrows(IllegalArgumentException.class, () -> stage(new Decided(other.asked(), other.decision()), claim));
        assertNotStaged(decided);
        assertNotStaged(other);
        assertEquals(HumanWakeStage.Result.STAGED, stage(decided, claim));
    }

    /** Neither staging nor recovery repairs or guesses retained data, and neither repeats its private text. */
    @Test
    void retainedDataThatNoLongerAgreesStagesNothing() throws Exception {
        for (String damage : List.of(
                "delete from inbox.wait_profile where wait_key = (select wait_key from human.decision where decision_id = ?)",
                "update human.decision set content = 'private-tampered' where decision_id = ?",
                "update human.pending set audit_occurred_at = audit_occurred_at + interval '1 second' where decision_id = ?",
                "update audit.event set actor_id = 'mallory' where event_id = ?",
                "update human.task set assignee_id = 'mallory' where task_id = (select task_id from human.decision "
                        + "where decision_id = ?)")) {
            Decided decided = decided();
            InboxTaskClaim claim = claim(decided);
            database.damage(damage, decided.decision().id().value());
            IllegalStateException refusal = assertThrows(IllegalStateException.class, () -> state(decided), damage);
            assertFalse(refusal.toString().contains("private"), damage);
            // Without its profile the wait can still be proven by its registration, so that case is for recovery only.
            if (!damage.contains("wait_profile")) {
                assertThrows(IllegalStateException.class, () -> stage(decided, claim), damage);
                assertNotStaged(decided);
            }
        }
    }
}
