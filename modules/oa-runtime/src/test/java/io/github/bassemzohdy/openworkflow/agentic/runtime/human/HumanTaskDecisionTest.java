package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.ALICE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.BOB;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.CAROL;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.DECIDE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.ROUTE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.TENANT;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.caller;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.id;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.person;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.Decision;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.DecisionOutcome;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanActionFacts.SeparationObligation;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanDecision.Outcome;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTaskChange;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTaskStatus;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.PolicyRef;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.contracts.port.PolicyDecisionPoint;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerAuthority;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerContext;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditTrail;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.Step;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskException.Reason;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskService.Receipt;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.AuthorityLostException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.VerifiedToken;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.policy.Pep;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.function.Executable;

/** Deciding a human task: who may, exactly once, and with nothing recorded when anything is wrong. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HumanTaskDecisionTest {

    /** Something a test does while the policy is being asked. */
    private interface Meanwhile {
        void run() throws Exception;
    }

    private static final String COMMENT = "a private comment";
    private HumanTaskDatabase database;
    private HumanTaskService service;

    @BeforeAll
    void create() throws Exception {
        database = new HumanTaskDatabase();
        service = database.service();
    }

    @AfterAll
    void drop() throws Exception {
        database.close();
    }

    /** A task of BOB's workflow that ALICE holds. */
    private RetainedHumanTask held() throws SQLException {
        return database.open(BOB, Step.approved().assignedTo(ALICE));
    }

    private Receipt approve(HumanTaskService by, CallerAuthority authority, RetainedHumanTask task, Ulid id) {
        return by.decide(authority, task.id(), id, 0, Outcome.APPROVE, COMMENT);
    }

    private static void refused(Reason reason, Executable request) {
        assertEquals(reason, assertThrows(HumanTaskException.class, request).reason());
    }

    /** The task is as it was opened: no decision, no wake-up, no further history or audit event. */
    private void assertUntouched(RetainedHumanTask task) throws SQLException {
        String id = task.id().value();
        assertEquals("0", database.text("select version from human.task where task_id = ?", id));
        assertEquals(1, database.count("human.transition where task_id = ?", id));
        assertEquals(0, database.count("human.decision where task_id = ?", id));
        assertEquals(1, database.count("audit.event where resource_type = 'human-task' and resource_id = ? "
                + "and event_type like 'human.%'", id));
        assertEquals(0, database.count("inbox.signal where instance_id = ?", task.instanceId().value()));
    }

    /** One decision with its wake-up, its history row and its audit event. */
    private void assertDecidedOnce(RetainedHumanTask task, Ulid decision) throws SQLException {
        assertEquals(1, database.count("human.decision where task_id = ?", task.id().value()));
        assertEquals("COMPLETED 1", database.text("select status || ' ' || version from human.task where task_id = ?",
                task.id().value()));
        assertEquals("RECORDED BLOCKED", database.text("select audit_state || ' ' || wake_state from human.pending "
                + "where decision_id = ?", decision.value()));
        assertEquals(2, database.count("human.transition where task_id = ?", task.id().value()));
        assertEquals(1, database.count("audit.event where event_id = ? and event_type = 'human.decision.recorded'",
                decision.value()));
        assertEquals(0, database.count("inbox.signal where instance_id = ?", task.instanceId().value()));
    }

    private static Decision answer(DecisionOutcome outcome) {
        return new Decision("test", outcome, "scripted", new PolicyRef("test-policy", "1"), Instant.now());
    }

    private static PolicyDecisionPoint allowing(Meanwhile meanwhile) {
        return request -> {
            try {
                meanwhile.run();
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
            return answer(DecisionOutcome.ALLOW);
        };
    }

    // ---- recording -------------------------------------------------------------------------------------------------

    @Test
    void theAssigneeDecidesAndTheWakeUpStaysBlocked() throws Exception {
        RetainedHumanTask task = held();
        Ulid id = id();
        Receipt receipt = approve(service, caller(ALICE, DECIDE), task, id);
        assertEquals(new Receipt(task.id(), id, 1, HumanTaskTransition.Kind.APPROVED, HumanTaskStatus.COMPLETED, ALICE,
                receipt.occurredAt(), false), receipt);
        assertDecidedOnce(task, id);
        assertEquals("human-tasks.act", database.text(
                "select policy_id from human.transition where request_id = ?", id.value()));
        assertFalse(database.text("select attributes::text from audit.event where event_id = ?", id.value())
                .contains(COMMENT), "the comment is not audited");
    }

    @Test
    void aRejectionIsRecordedTheSameWay() throws Exception {
        RetainedHumanTask task = held();
        Ulid id = id();
        Receipt receipt = service.decide(caller(ALICE, DECIDE), task.id(), id, 0, Outcome.REJECT, null);
        assertEquals(HumanTaskTransition.Kind.REJECTED, receipt.kind());
        assertDecidedOnce(task, id);
        assertEquals("REJECT", database.text("select outcome from human.decision where task_id = ?", task.id().value()));
    }

    @Test
    void anExactRepeatReturnsTheFirstResultAndAnythingElseConflicts() throws Exception {
        RetainedHumanTask task = held();
        RetainedHumanTask other = held();
        Ulid id = id();
        CallerAuthority alice = caller(ALICE, DECIDE);
        Receipt first = approve(service, alice, task, id);
        assertEquals(new Receipt(first.taskId(), first.requestId(), first.version(), first.kind(), first.status(),
                first.assignee(), first.occurredAt(), true), approve(service, alice, task, id));
        refused(Reason.CONFLICT, () -> service.decide(alice, task.id(), id, 0, Outcome.REJECT, COMMENT));
        refused(Reason.CONFLICT, () -> service.decide(alice, task.id(), id, 0, Outcome.APPROVE, "changed"));
        refused(Reason.CONFLICT, () -> service.decide(alice, task.id(), id, 1, Outcome.APPROVE, COMMENT));
        refused(Reason.CONFLICT, () -> approve(service, alice, other, id));
        refused(Reason.CONFLICT, () -> approve(service, caller(CAROL, DECIDE), task, id));
        refused(Reason.CONFLICT, () -> service.change(caller(CAROL, ROUTE), other.id(), id, 0,
                HumanTaskChange.Kind.ESCALATE, null, null));
        assertDecidedOnce(task, id);
        assertUntouched(other);
    }

    @Test
    void aRepeatAsksThePolicyNothingButStillNeedsTheScope() throws Exception {
        RetainedHumanTask task = held();
        Ulid id = id();
        AtomicInteger asked = new AtomicInteger();
        HumanTaskService counted = database.service(allowing(asked::incrementAndGet));
        approve(counted, caller(ALICE, DECIDE), task, id);
        assertTrue(approve(counted, caller(ALICE, DECIDE), task, id).replayed());
        assertEquals(1, asked.get());
        refused(Reason.DENIED, () -> approve(counted, caller(ALICE, ROUTE), task, id));
    }

    @Test
    void requestsThatAreNotValidChangeNothing() throws Exception {
        RetainedHumanTask task = held();
        CallerAuthority alice = caller(ALICE, DECIDE);
        for (Executable request : List.<Executable>of(
                () -> service.decide(alice, task.id(), null, 0, Outcome.APPROVE, null),
                () -> service.decide(alice, task.id(), id(), -1, Outcome.APPROVE, null),
                () -> service.decide(alice, task.id(), id(), 0, null, null),
                () -> service.decide(alice, task.id(), id(), 0, Outcome.APPROVE, "a\0b"),
                () -> service.decide(alice, task.id(), id(), 0, Outcome.APPROVE, "x".repeat(16_385)))) {
            refused(Reason.INVALID, request);
        }
        refused(Reason.CONFLICT, () -> service.decide(alice, task.id(), id(), 3, Outcome.APPROVE, null));
        refused(Reason.NOT_FOUND, () -> service.decide(alice, id(), id(), 0, Outcome.APPROVE, null));
        assertUntouched(task);
    }

    // ---- who may not -----------------------------------------------------------------------------------------------

    @Test
    void theInitiatorIsKeptAwayUnlessTheRiskPolicySaysOtherwise() throws Exception {
        RetainedHumanTask separated = held();
        refused(Reason.DENIED, () -> approve(service, caller(BOB, DECIDE, ROUTE), separated, id()));
        assertUntouched(separated);

        RetainedHumanTask free = database.open(BOB, Step.approved().separated(SeparationObligation.NONE).assignedTo(BOB));
        Ulid id = id();
        approve(service, caller(BOB, DECIDE), free, id);
        assertDecidedOnce(free, id);
    }

    @Test
    void onlyThePersonWhoHoldsTheTaskNowCanDecideIt() throws Exception {
        RetainedHumanTask task = held();
        refused(Reason.DENIED, () -> approve(service, caller(CAROL, DECIDE), task, id()));
        assertUntouched(task);
        service.change(caller(CAROL, ROUTE), task.id(), id(), 0, HumanTaskChange.Kind.REASSIGN, CAROL.id(), null);
        refused(Reason.DENIED, () -> service.decide(caller(ALICE, DECIDE), task.id(), id(), 1, Outcome.APPROVE, null));
        assertEquals(0, database.count("human.decision where task_id = ?", task.id().value()));
        service.decide(caller(CAROL, DECIDE), task.id(), id(), 1, Outcome.APPROVE, null);
        assertEquals("carol", database.text("select actor_id from human.decision where task_id = ?", task.id().value()));
    }

    @Test
    void callersWithoutScopeOrPersonOrTenantAreRefusedBeforeThePolicyEngine() throws Exception {
        RetainedHumanTask task = held();
        AtomicInteger asked = new AtomicInteger();
        HumanTaskService counted = database.service(allowing(asked::incrementAndGet));
        refused(Reason.DENIED, () -> approve(counted, caller(ALICE, "tasks:act", ROUTE), task, id()));
        for (SubjectKind kind : Set.of(SubjectKind.AGENT, SubjectKind.WORKFLOW, SubjectKind.SERVICE)) {
            refused(Reason.DENIED, () -> approve(counted, caller(new Subject(kind, "alice"), DECIDE), task, id()));
        }
        CallerAuthority elsewhere = caller("other", ALICE, Clock.systemUTC(), Instant.now().plusSeconds(60), DECIDE);
        refused(Reason.NOT_FOUND, () -> approve(counted, elsewhere, task, id()));
        refused(Reason.DENIED, () -> approve(counted, CallerAuthority.unverified(new CallerContext(TENANT, ALICE,
                Set.of(DECIDE)), Clock.systemUTC()), task, id()));
        VerifiedToken delegated = new VerifiedToken("issuer", ALICE, Set.of("api"), Set.of(DECIDE), TENANT,
                Instant.now(), Instant.now().plusSeconds(60), "id", List.of("agent"));
        refused(Reason.DENIED, () -> approve(counted, CallerAuthority.ofDelegatedToken(delegated, Clock.systemUTC(),
                (token, scopes) -> { }), task, id()));
        CallerAuthority expired = caller(TENANT, ALICE, Clock.offset(Clock.systemUTC(), Duration.ofMinutes(5)),
                Instant.now().plusSeconds(60), DECIDE);
        assertEquals(AuthorityLostException.Reason.EXPIRED, assertThrows(AuthorityLostException.class,
                () -> approve(counted, expired, task, id())).reason());
        assertEquals(0, asked.get());
        assertUntouched(task);
    }

    /** A service account whose token does not say what it is looks like a person. It still did this work. */
    @Test
    void whoeverDidTheWorkForTheInitiatorCannotApproveIt() throws Exception {
        Subject first = new Subject(SubjectKind.AGENT, "first-agent");
        Subject helper = new Subject(SubjectKind.AGENT, "helper-agent");
        Subject current = new Subject(SubjectKind.AGENT, "current-agent");
        Ulid grant = database.grant(BOB, first);
        database.grants().delegate(grant, first, helper, Set.of("tasks"), HumanTaskDatabase.now().plusSeconds(60), null);
        InboxWait wait = database.waiting(BOB, grant, Duration.ofHours(1));
        database.renew(wait, database.grant(BOB, current));
        RetainedHumanTask task = database.lifecycle(Step.approved().assignedTo(ALICE)).open(wait);
        assertEquals(current, task.agent());
        for (Subject worker : List.of(first, helper, current)) {
            // The retained assignee is the worker's own id, as if someone had managed to give it the task.
            database.damage("update human.task set assignee_id = ? where task_id = ?", worker.id(), task.id().value());
            refused(Reason.DENIED, () -> approve(service, caller(worker, DECIDE), task, id()));
            refused(Reason.DENIED, () -> approve(service, caller(person(worker.id()), DECIDE), task, id()));
        }
        database.damage("update human.task set assignee_id = 'alice' where task_id = ?", task.id().value());
        assertUntouched(task);

        // Being an agent elsewhere does not take a person's own approvals away.
        database.grant(CAROL, new Subject(SubjectKind.AGENT, ALICE.id()));
        Ulid id = id();
        approve(service, caller(ALICE, DECIDE), task, id);
        assertDecidedOnce(task, id);
    }

    // ---- policy ----------------------------------------------------------------------------------------------------

    @Test
    void withoutARecordedAllowNothingIsDecided() throws Exception {
        RetainedHumanTask task = held();
        CallerAuthority alice = caller(ALICE, DECIDE);
        refused(Reason.DENIED, () -> approve(database.service(request -> answer(DecisionOutcome.DENY)), alice, task, id()));
        refused(Reason.UNAVAILABLE, () -> approve(database.service(request -> answer(DecisionOutcome.ERROR)), alice, task,
                id()));
        refused(Reason.UNAVAILABLE, () -> approve(database.service(request -> {
            throw new IllegalStateException("engine down");
        }), alice, task, id()));
        refused(Reason.UNAVAILABLE, () -> approve(database.service(request -> null), alice, task, id()));
        refused(Reason.UNAVAILABLE, () -> approve(HumanTaskDatabase.service(database.dataSource(),
                request -> answer(DecisionOutcome.ALLOW), event -> {
                    throw new IllegalStateException("audit down");
                }, Clock.systemUTC()), alice, task, id()));
        assertUntouched(task);
    }

    /** An answer that comes too late is no answer, whatever it says in the end. */
    @Test
    void aLatePolicyAnswerDecidesNothing() throws Exception {
        RetainedHumanTask task = held();
        CountDownLatch asked = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        CountDownLatch answered = new CountDownLatch(1);
        PolicyDecisionPoint slow = request -> {
            asked.countDown();
            boolean interrupted = false;
            while (true) {
                try {
                    answer.await();
                    break;
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            answered.countDown();
            return answer(DecisionOutcome.ALLOW);
        };
        HumanTaskService impatient = new HumanTaskService(database.dataSource(), new Pep(slow,
                new AuditTrail(database.dataSource()), Duration.ofMillis(200), Clock.systemUTC()),
                HumanTaskDatabase.telemetry(), Clock.systemUTC());
        refused(Reason.UNAVAILABLE, () -> approve(impatient, caller(ALICE, DECIDE), task, id()));
        assertEquals(0, asked.getCount());
        answer.countDown();
        assertTrue(answered.await(5, TimeUnit.SECONDS));
        assertUntouched(task);
        Ulid id = id();
        approve(service, caller(ALICE, DECIDE), task, id);
        assertDecidedOnce(task, id);
    }

    /** An allow is for the facts it was given. Whatever changed in the meantime, the old allow decides nothing. */
    @Test
    void anAllowForOlderFactsDecidesNothing() throws Exception {
        CallerAuthority alice = caller(ALICE, DECIDE);
        CallerAuthority router = caller(CAROL, ROUTE, HumanTaskDatabase.CANCEL);

        RetainedHumanTask reassigned = held();
        refused(Reason.CONFLICT, () -> approve(database.service(allowing(() -> service.change(router, reassigned.id(),
                id(), 0, HumanTaskChange.Kind.REASSIGN, CAROL.id(), null))), alice, reassigned, id()));

        RetainedHumanTask withdrawn = held();
        refused(Reason.CONFLICT, () -> approve(database.service(allowing(() -> service.change(router, withdrawn.id(), id(),
                0, HumanTaskChange.Kind.CANCEL, null, null))), alice, withdrawn, id()));

        RetainedHumanTask unwaited = held();
        refused(Reason.CONFLICT, () -> approve(database.service(allowing(() -> database.update(
                "update inbox.delivery set state = 'CANCELLED' where instance_id = ?", unwaited.instanceId().value()))),
                alice, unwaited, id()));

        RetainedHumanTask stopped = held();
        refused(Reason.CONFLICT, () -> approve(database.service(allowing(() -> database.move(stopped.instanceId(),
                InstanceStatus.CANCEL_REQUESTED))), alice, stopped, id()));

        RetainedHumanTask overdue = database.open(BOB, Step.approved().assignedTo(ALICE).dueIn(Duration.ofSeconds(1)));
        refused(Reason.CONFLICT, () -> approve(database.service(allowing(() -> Thread.sleep(1_100))), alice, overdue,
                id()));

        for (RetainedHumanTask task : List.of(reassigned, withdrawn, unwaited, stopped, overdue)) {
            assertEquals(0, database.count("human.decision where task_id = ?", task.id().value()));
        }
        assertUntouched(overdue);
    }

    @Test
    void anOverdueOrAnsweredTaskIsAConflictAndNotADenial() throws Exception {
        RetainedHumanTask overdue = database.open(BOB, Step.approved().assignedTo(ALICE).dueIn(Duration.ofSeconds(1)));
        Thread.sleep(1_100);
        refused(Reason.CONFLICT, () -> approve(service, caller(ALICE, DECIDE), overdue, id()));
        refused(Reason.DENIED, () -> approve(service, caller(CAROL, DECIDE), overdue, id()));
        assertUntouched(overdue);

        RetainedHumanTask answered = held();
        Ulid id = id();
        approve(service, caller(ALICE, DECIDE), answered, id);
        refused(Reason.CONFLICT, () -> service.decide(caller(ALICE, DECIDE), answered.id(), id(), 1, Outcome.REJECT, null));
        assertDecidedOnce(answered, id);
    }

    // ---- waits -----------------------------------------------------------------------------------------------------

    @Test
    void aTaskWhoseWorkflowNoLongerWaitsCannotBeDecided() throws Exception {
        RetainedHumanTask unwaited = held();
        database.update("update inbox.delivery set state = 'CANCELLED' where instance_id = ?",
                unwaited.instanceId().value());
        RetainedHumanTask stopped = held();
        database.move(stopped.instanceId(), InstanceStatus.CANCEL_REQUESTED);
        RetainedHumanTask restarted = held();
        database.damage("update task.instance set engine_instance_id = 'another-run' where id = ?",
                restarted.instanceId().value());
        for (RetainedHumanTask task : List.of(unwaited, stopped, restarted)) {
            refused(Reason.CONFLICT, () -> approve(service, caller(ALICE, DECIDE), task, id()));
            assertUntouched(task);
        }
    }

    /** The database looks at its own clock once more after everything else the commit does. */
    @Test
    void aWaitThatExpiresDuringTheCommitRefusesTheDecision() throws Exception {
        InboxWait wait = database.waiting(BOB, Duration.ofSeconds(3));
        RetainedHumanTask task = database.lifecycle(Step.approved().assignedTo(ALICE)).open(wait);
        database.update("create function human.test_delay() returns trigger language plpgsql as $$ "
                + "begin perform pg_sleep(3.5); return null; end $$");
        // Its name sorts before human_registered_wait_live, so it runs first.
        database.update("create constraint trigger human_decision_delay after insert on human.decision "
                + "deferrable initially deferred for each row execute function human.test_delay()");
        try {
            refused(Reason.CONFLICT, () -> approve(service, caller(ALICE, DECIDE), task, id()));
        } finally {
            database.update("drop trigger human_decision_delay on human.decision");
            database.update("drop function human.test_delay()");
        }
        assertUntouched(task);
    }

    // ---- faults ----------------------------------------------------------------------------------------------------

    @Test
    void authorityThatEndsWhileTheAuditWaitsUndoesEverything() throws Exception {
        RetainedHumanTask task = held();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.now());
        CallerAuthority alice = caller(TENANT, ALICE, reading(now), now.get().plusSeconds(60), DECIDE);
        try (var pool = Executors.newSingleThreadExecutor(); var other = database.dataSource().getConnection()) {
            other.setAutoCommit(false);
            try (var lock = other.createStatement()) {
                lock.execute("select pg_advisory_xact_lock(hashtextextended('human', 0))");
            }
            var deciding = pool.submit(() -> approve(service, alice, task, id()));
            long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (database.count("pg_stat_activity where datname = ? and wait_event_type = 'Lock'", database.name()) == 0) {
                assertTrue(System.nanoTime() < limit, "the decision never waited for the audit chain");
                Thread.sleep(10);
            }
            now.set(now.get().plusSeconds(61));
            other.rollback();
            var failure = assertThrows(ExecutionException.class, () -> deciding.get(10, TimeUnit.SECONDS));
            assertEquals(AuthorityLostException.Reason.EXPIRED,
                    ((AuthorityLostException) failure.getCause()).reason());
        }
        assertUntouched(task);
    }

    @Test
    void authorityThatEndsWhileThePolicyIsAskedDecidesNothing() throws Exception {
        RetainedHumanTask task = held();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.now());
        CallerAuthority alice = caller(TENANT, ALICE, reading(now), now.get().plusSeconds(60), DECIDE);
        HumanTaskService slow = database.service(allowing(() -> now.set(now.get().plusSeconds(61))));
        assertEquals(AuthorityLostException.Reason.EXPIRED,
                assertThrows(AuthorityLostException.class, () -> approve(slow, alice, task, id())).reason());
        assertUntouched(task);
    }

    /** Once it is committed, the decision stands. The caller learns the result only with authority that still holds. */
    @Test
    void authorityThatEndsAfterTheCommitHidesTheResultButKeepsTheDecision() throws Exception {
        RetainedHumanTask task = held();
        Ulid id = id();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.now());
        CallerAuthority alice = caller(TENANT, ALICE, reading(now), now.get().plusSeconds(60), DECIDE);
        HumanTaskService late = HumanTaskDatabase.service(HumanTaskDatabase.afterCommit(database.dataSource(), () -> {
            if (database.count("human.decision where decision_id = ?", id.value()) == 1) {
                now.set(now.get().plusSeconds(61));
            }
        }), HumanTaskDatabase.shippedPolicy(), new AuditTrail(database.dataSource()), Clock.systemUTC());
        assertEquals(AuthorityLostException.Reason.EXPIRED,
                assertThrows(AuthorityLostException.class, () -> approve(late, alice, task, id)).reason());
        assertDecidedOnce(task, id);
        assertTrue(approve(service, caller(ALICE, DECIDE), task, id).replayed());
        assertDecidedOnce(task, id);
    }

    private static Clock reading(AtomicReference<Instant> now) {
        return new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
    }

    @Test
    void aFailedAuditAppendRecordsNoDecision() throws Exception {
        RetainedHumanTask task = held();
        Ulid id = id();
        database.update("create function human.test_refuse() returns trigger language plpgsql as $$ begin "
                + "if new.event_type = 'human.decision.recorded' then raise exception 'audit refused'; end if; "
                + "return new; end $$");
        database.update("create trigger human_test_refuse before insert on audit.event "
                + "for each row execute function human.test_refuse()");
        try {
            refused(Reason.UNAVAILABLE, () -> approve(service, caller(ALICE, DECIDE), task, id));
        } finally {
            database.update("drop trigger human_test_refuse on audit.event");
            database.update("drop function human.test_refuse()");
        }
        assertUntouched(task);
        approve(service, caller(ALICE, DECIDE), task, id);
        assertDecidedOnce(task, id);
    }

    @Test
    void aLostCommitReplyIsReportedAsUnknownAndTheRepeatTellsTheResult() throws Exception {
        RetainedHumanTask task = held();
        Ulid id = id();
        HumanTaskService unlucky = HumanTaskDatabase.service(HumanTaskDatabase.afterCommit(database.dataSource(), () -> {
            if (database.count("human.decision where decision_id = ?", id.value()) == 1) {
                throw new SQLException("the reply was lost", "08006");
            }
        }), HumanTaskDatabase.shippedPolicy(), new AuditTrail(database.dataSource()), Clock.systemUTC());
        refused(Reason.UNAVAILABLE, () -> approve(unlucky, caller(ALICE, DECIDE), task, id));
        assertDecidedOnce(task, id);
        assertTrue(approve(service, caller(ALICE, DECIDE), task, id).replayed());
        assertDecidedOnce(task, id);
    }

    @Test
    void aDecisionSurvivesTheProcessThatRecordedIt() throws Exception {
        RetainedHumanTask task = held();
        Ulid id = id();
        run(HumanDecisionCrashWorker.class, HumanDecisionCrashWorker.EXIT, database.name(), task.id().value(), id.value());
        assertDecidedOnce(task, id);
        assertTrue(service.decide(caller(ALICE, DECIDE), task.id(), id, 0, Outcome.APPROVE,
                HumanDecisionCrashWorker.COMMENT).replayed());
        assertDecidedOnce(task, id);
    }

    /** Runs a main class in a JVM of its own and expects its exit status. */
    static void run(Class<?> main, int status, String... arguments) throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path options = Files.createTempFile("human-worker-", ".args");
        Path output = Files.createTempFile("human-worker-", ".log");
        try {
            Files.writeString(options, "-cp\n\"" + classpath.replace("\\", "\\\\").replace("\"", "\\\"") + "\"\n");
            var command = new java.util.ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java")
                    .toString(), "@" + options, main.getName()));
            command.addAll(List.of(arguments));
            Process worker = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
            try {
                assertTrue(worker.waitFor(40, TimeUnit.SECONDS), "the worker did not stop");
                assertEquals(status, worker.exitValue(), Files.readString(output, StandardCharsets.UTF_8));
            } finally {
                worker.destroyForcibly();
            }
        } finally {
            Files.deleteIfExists(options);
            Files.deleteIfExists(output);
        }
    }

    // ---- concurrency -----------------------------------------------------------------------------------------------

    @Test
    void concurrentExactRequestsRecordOneDecision() throws Exception {
        RetainedHumanTask task = held();
        Ulid id = id();
        Callable<String> request = () -> Boolean.toString(approve(service, caller(ALICE, DECIDE), task, id).replayed());
        assertEquals(List.of("false", "true", "true", "true"), together(List.of(request, request, request, request)));
        assertDecidedOnce(task, id);
    }

    /** An identical request is recorded before each statement with which the service reads, one after the other. */
    @Test
    void anIdenticalRequestCanBeRecordedAtAnyTimeWhileThisOneIsJudged() throws Exception {
        int statements = 0;
        for (boolean reached = true; reached; statements++) {
            RetainedHumanTask task = held();
            Ulid id = id();
            int recordedBefore = statements;
            AtomicInteger seen = new AtomicInteger();
            AtomicBoolean writes = new AtomicBoolean();
            AtomicBoolean recorded = new AtomicBoolean();
            var source = HumanTaskDatabase.beforeStatement(database.dataSource(), sql -> {
                // From then on this request holds locks, and the other one has to wait.
                writes.compareAndSet(false, sql.contains(" for ") || sql.contains("insert "));
                if (!writes.get() && seen.getAndIncrement() == recordedBefore) {
                    recorded.set(true);
                    assertFalse(approve(service, caller(ALICE, DECIDE), task, id).replayed());
                }
            });
            HumanTaskService late = HumanTaskDatabase.service(source, HumanTaskDatabase.shippedPolicy(),
                    new AuditTrail(database.dataSource()), Clock.systemUTC());
            boolean replayed = approve(late, caller(ALICE, DECIDE), task, id).replayed();
            reached = recorded.get();
            assertEquals(reached, replayed);
            assertDecidedOnce(task, id);
        }
        assertTrue(statements > 3, statements + " statements");
    }

    @Test
    void ofTwoOppositeDecisionsOneIsRecorded() throws Exception {
        RetainedHumanTask task = held();
        List<Callable<String>> requests = new java.util.ArrayList<>();
        for (Outcome outcome : Outcome.values()) {
            requests.add(() -> {
                try {
                    return service.decide(caller(ALICE, DECIDE), task.id(), id(), 0, outcome, null).kind().name();
                } catch (HumanTaskException late) {
                    return late.reason().name();
                }
            });
        }
        List<String> results = together(requests);
        assertTrue(results.contains("CONFLICT") && new HashSet<>(results).size() == 2, results.toString());
        assertEquals(1, database.count("human.decision where task_id = ?", task.id().value()));
    }

    /** Runs the requests at the same time and returns their results in alphabetical order. */
    static List<String> together(List<Callable<String>> requests) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(requests.size())) {
            var running = requests.stream().map(request -> pool.submit(() -> {
                start.await();
                return request.call();
            })).toList();
            start.countDown();
            List<String> results = new java.util.ArrayList<>();
            for (var result : running) {
                results.add(result.get(20, TimeUnit.SECONDS));
            }
            results.sort(null);
            return results;
        }
    }

    // ---- damaged data ----------------------------------------------------------------------------------------------

    @Test
    void retainedDataThatNoLongerAgreesIsNotTakenForSuccess() throws Exception {
        for (String damage : List.of(
                "delete from human.pending where decision_id = ?",
                "update human.pending set audit_occurred_at = audit_occurred_at + interval '1 second' where decision_id = ?",
                "update human.decision set content = 'changed' where decision_id = ?",
                "update human.decision set wait_key = 'other' where decision_id = ?",
                "update human.task set wait_key = 'other' where task_id = (select task_id from human.decision "
                        + "where decision_id = ?)",
                "update human.transition set occurred_at = occurred_at + interval '1 second' where request_id = ?",
                "update audit.event set actor_id = 'mallory' where event_id = ?",
                "delete from audit.head_log h using audit.event e where e.event_id = ? and h.chain_id = 'human' "
                        + "and h.seq = e.seq")) {
            RetainedHumanTask task = held();
            Ulid id = id();
            approve(service, caller(ALICE, DECIDE), task, id);
            database.damage(damage, id.value());
            assertEquals(Reason.CONFLICT, assertThrows(HumanTaskException.class,
                    () -> approve(service, caller(ALICE, DECIDE), task, id), damage).reason(), damage);
        }
    }
}
