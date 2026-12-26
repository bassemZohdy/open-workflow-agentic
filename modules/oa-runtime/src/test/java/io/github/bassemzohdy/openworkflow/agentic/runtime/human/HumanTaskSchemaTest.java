package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.ALICE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.BOB;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.CAROL;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.DECIDE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.TENANT;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.caller;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.agent.RiskTier;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanActionFacts.SeparationObligation;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanDecision;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTaskStatus;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.PolicyRef;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.Step;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskTransition.Kind;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * The rules of the {@code human} schema by themselves: a write that goes around the service, by a bug or by hand, does not
 * commit. Several rules would refuse most of these writes, so each case names the one it is about. The same write without
 * its flaw is accepted.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HumanTaskSchemaTest {

    private static final String REFUSED = "23514";
    private static final String RETAINED = "42501";

    // What the rules say.
    private static final String ORIGIN = "must start from its registered wait and retained initiator";
    private static final String FACTS = "the creation facts of a human task do not change";
    private static final String TRANSITION = "invalid human task transition";
    private static final String PATH = "an escalation follows the approved path";
    private static final String WITHOUT_HISTORY = "needs its history row and audit event";
    private static final String INCOMPLETE = "human decision, audit or wakeup is incomplete";
    private static final String TIMER = "the platform escalates a human task only after the approved time";
    private static final String HISTORY = "human task history is retained";
    private static final String WAKE = "invalid human wake transition";

    private final HumanTaskStore store = new HumanTaskStore();
    private HumanTaskDatabase database;

    private interface Work {
        void run(Connection connection) throws SQLException;
    }

    @BeforeAll
    void create() throws Exception {
        database = new HumanTaskDatabase();
    }

    @AfterAll
    void drop() throws Exception {
        database.close();
    }

    private void commit(Work work) throws SQLException {
        try (Connection connection = database.dataSource().getConnection()) {
            connection.setAutoCommit(false);
            try {
                work.run(connection);
                connection.commit();
            } catch (SQLException refused) {
                connection.rollback();
                throw refused;
            }
        }
    }

    private void refused(String state, String rule, String why, Work work) {
        SQLException refusal = assertThrows(SQLException.class, () -> commit(work), why);
        assertEquals(state, refusal.getSQLState(), why + ": " + refusal.getMessage());
        assertTrue(refusal.getMessage().contains(rule), why + ": " + refusal.getMessage());
    }

    private void refused(String state, String rule, String sql, Object... values) {
        refused(state, rule, sql, connection -> {
            try (var statement = connection.prepareStatement(sql)) {
                for (int i = 0; i < values.length; i++) {
                    statement.setObject(i + 1, values[i]);
                }
                statement.executeUpdate();
            }
        });
    }

    private static RetainedHumanTask task(InboxWait wait, Subject initiator, Subject agent, Subject assignee) {
        Instant now = HumanTaskDatabase.now();
        return new RetainedHumanTask(TENANT, Ulid.parse(wait.route().substring("human:".length())), wait.instanceId(),
                wait.key(), wait.task().digest(), 0, assignee == null ? HumanTaskStatus.OPEN : HumanTaskStatus.IN_PROGRESS,
                "title", "instructions", initiator, agent, assignee, RiskTier.HIGH,
                SeparationObligation.INITIATOR_MUST_NOT_ACT, new PolicyRef("risk", "1"), List.of("carol", "dave"), 0, null,
                now, now, now.plusSeconds(60));
    }

    /** The same new task, which the platform may escalate along this path after this time. */
    private static RetainedHumanTask timed(RetainedHumanTask task, List<String> path, Duration escalateAfter) {
        return new RetainedHumanTask(task.tenant(), task.id(), task.instanceId(), task.waitKey(), task.occurrence(), 0,
                task.status(), task.title(), task.instructions(), task.initiator(), task.agent(), task.assignee(),
                task.riskTier(), task.separation(), task.riskPolicy(), path, 0, escalateAfter, task.createdAt(),
                task.changedAt(), task.dueAt());
    }

    private static RetainedHumanTask at(RetainedHumanTask task, long version, HumanTaskStatus status, Subject assignee,
                                        int level) {
        return new RetainedHumanTask(task.tenant(), task.id(), task.instanceId(), task.waitKey(), task.occurrence(), version,
                status, task.title(), task.instructions(), task.initiator(), task.agent(), assignee, task.riskTier(),
                task.separation(), task.riskPolicy(), task.escalationPath(), level, task.escalateAfter(), task.createdAt(),
                task.changedAt(), task.dueAt());
    }

    /** How {@code next} follows {@code task}, done by the platform or by a person with a request. */
    private static HumanTaskTransition step(RetainedHumanTask task, RetainedHumanTask next, Kind kind, Subject actor) {
        boolean person = actor.kind() == SubjectKind.USER;
        return new HumanTaskTransition(next.tenant(), next.id(), next.version(), kind, task == null ? null : task.status(),
                next.status(), task == null ? null : task.assignee(), next.assignee(), next.escalationLevel(), actor, null,
                person ? id() : null, person ? "0".repeat(64) : null, person ? new PolicyRef("allow", "1") : null, id(),
                HumanTaskDatabase.now());
    }

    private void open(RetainedHumanTask task) throws SQLException {
        commit(connection -> {
            store.insert(connection, task);
            store.record(connection, step(null, task, Kind.OPENED, HumanTaskLifecycle.PLATFORM), task.instanceId());
        });
    }

    private RetainedHumanTask opened(Subject assignee) throws SQLException {
        RetainedHumanTask task = task(database.waiting(BOB), BOB, null, assignee);
        open(task);
        return task;
    }

    private Work move(RetainedHumanTask task, RetainedHumanTask next, Kind kind, Subject actor) {
        HumanTaskTransition transition = step(task, next, kind, actor);
        return connection -> {
            store.advance(connection, task, transition);
            store.record(connection, transition, task.instanceId());
        };
    }

    // ---- opening ---------------------------------------------------------------------------------------------------

    @Test
    void aTaskStartsFromTheInstancesOwnRecords() throws Exception {
        Subject agent = new Subject(SubjectKind.AGENT, "research-agent");
        InboxWait granted = database.waiting(BOB, database.grant(BOB, agent), Duration.ofHours(1));
        InboxWait plain = database.waiting(BOB);
        open(task(granted, BOB, agent, ALICE));

        Subject importer = new Subject(SubjectKind.SERVICE, "importer");
        InboxWait imported = database.waiting(importer);

        InboxWait wait = database.waiting(BOB, database.grant(BOB, agent), Duration.ofHours(1));
        RetainedHumanTask good = task(wait, BOB, agent, ALICE);
        String separated = "human_task_separated_assignee";
        String assignee = "human_task_assignee_shape";
        record Forged(String rule, RetainedHumanTask task) {
        }
        for (Forged forged : List.of(
                new Forged(ORIGIN, task(wait, CAROL, agent, ALICE)),
                new Forged(ORIGIN, task(wait, new Subject(SubjectKind.SERVICE, "bob"), agent, ALICE)),
                new Forged(ORIGIN, task(wait, BOB, null, ALICE)),
                new Forged(ORIGIN, task(wait, BOB, new Subject(SubjectKind.AGENT, "another"), ALICE)),
                new Forged(ORIGIN, task(plain, BOB, agent, ALICE)),
                new Forged(separated, task(wait, BOB, agent, BOB)),
                new Forged(separated, task(imported, importer, null, HumanTaskDatabase.person("importer"))),
                new Forged(ORIGIN, at(good, 1, HumanTaskStatus.IN_PROGRESS, ALICE, 0)),
                new Forged(assignee, at(good, 0, HumanTaskStatus.OPEN, ALICE, 0)),
                new Forged(assignee, at(good, 0, HumanTaskStatus.IN_PROGRESS, null, 0)),
                new Forged(ORIGIN, at(good, 0, HumanTaskStatus.CANCELLED, ALICE, 0)),
                new Forged(ORIGIN, at(good, 0, HumanTaskStatus.IN_PROGRESS, ALICE, 1)))) {
            RetainedHumanTask task = forged.task();
            refused(REFUSED, forged.rule(), "initiator=" + task.initiator() + " agent=" + task.agent() + " assignee="
                    + task.assignee() + " " + task, connection -> store.insert(connection, task));
        }
        open(good);
        open(task(imported, importer, null, ALICE));
    }

    @Test
    void aTaskNeedsTheRegisteredWaitThatNamesItAndOutlivesIt() throws Exception {
        InboxWait wait = database.waiting(BOB, Duration.ofMinutes(10));
        RetainedHumanTask good = task(wait, BOB, null, ALICE);
        RetainedHumanTask otherId = new RetainedHumanTask(TENANT, id(), good.instanceId(), good.waitKey(), good.occurrence(),
                0, good.status(), "title", "instructions", BOB, null, ALICE, RiskTier.HIGH, good.separation(),
                good.riskPolicy(), List.of(), 0, null, good.createdAt(), good.createdAt(), good.dueAt());
        RetainedHumanTask tooLong = new RetainedHumanTask(TENANT, good.id(), good.instanceId(), good.waitKey(),
                good.occurrence(), 0, good.status(), "title", "instructions", BOB, null, ALICE, RiskTier.HIGH,
                good.separation(), good.riskPolicy(), List.of(), 0, null, good.createdAt(), good.createdAt(),
                good.createdAt().plusSeconds(3_600));
        refused(REFUSED, ORIGIN, "a wait for another task", connection -> store.insert(connection, otherId));
        refused(REFUSED, ORIGIN, "a due time after the wait", connection -> store.insert(connection, tooLong));
        database.cancel(wait);
        refused(REFUSED, ORIGIN, "a wait that is over", connection -> store.insert(connection, good));
        database.damage("update inbox.delivery set state = 'REGISTERED' where wait_key = ?", wait.key());
        open(good);
    }

    @Test
    void anOpeningWithoutItsHistoryOrAuditEventDoesNotCommit() throws Exception {
        RetainedHumanTask task = task(database.waiting(BOB), BOB, null, ALICE);
        refused(REFUSED, WITHOUT_HISTORY, "no history row", connection -> store.insert(connection, task));
        HumanTaskTransition opening = step(null, task, Kind.OPENED, HumanTaskLifecycle.PLATFORM);
        refused("23503", "transition_audit_event_id_fkey", "no audit event", connection -> {
            store.insert(connection, task);
            history(connection, opening);
        });
        // An audit event exists, but it is the one of another task.
        String foreign = database.text("select audit_event_id from human.transition where task_id = ?",
                opened(ALICE).id().value());
        refused("23505", "human_transition_audit_uk", "an audit event that is already used", connection -> {
            store.insert(connection, task);
            history(connection, new HumanTaskTransition(TENANT, task.id(), 0, Kind.OPENED, null, task.status(), null, ALICE,
                    0, HumanTaskLifecycle.PLATFORM, null, null, null, null, Ulid.parse(foreign), opening.occurredAt()));
        });
        refused(REFUSED, WITHOUT_HISTORY, "an audit event about another task", connection -> {
            store.insert(connection, task);
            HumanTaskTransition other = step(null, task(database.waiting(BOB), BOB, null, ALICE), Kind.OPENED,
                    HumanTaskLifecycle.PLATFORM);
            io.github.bassemzohdy.openworkflow.agentic.runtime.audit.HumanTaskAudit.append(connection,
                    new io.github.bassemzohdy.openworkflow.agentic.runtime.audit.HumanTaskAudit.Change(other.auditEventId(),
                            TENANT, task.instanceId(), other.taskId(), 0, "opened", null, "IN_PROGRESS", null, "alice", 0,
                            HumanTaskLifecycle.PLATFORM, other.occurredAt()));
            history(connection, new HumanTaskTransition(TENANT, task.id(), 0, Kind.OPENED, null, task.status(), null, ALICE,
                    0, HumanTaskLifecycle.PLATFORM, null, null, null, null, other.auditEventId(), other.occurredAt()));
        });
        open(task);
    }

    /** Only the history row, without the audit event that {@link HumanTaskStore#record} writes first. */
    private static void history(Connection connection, HumanTaskTransition row) throws SQLException {
        try (var insert = connection.prepareStatement("insert into human.transition (tenant, task_id, version, kind, "
                + "from_status, to_status, from_assignee, to_assignee, escalation_level, actor_kind, actor_id, "
                + "audit_event_id, occurred_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            Object[] values = {row.tenant(), row.taskId().value(), row.version(), row.kind().name(),
                    row.from() == null ? null : row.from().name(), row.to().name(),
                    row.fromAssignee() == null ? null : row.fromAssignee().id(),
                    row.toAssignee() == null ? null : row.toAssignee().id(), row.escalationLevel(),
                    row.actor().kind().name(), row.actor().id(), row.auditEventId().value(),
                    java.sql.Timestamp.from(row.occurredAt())};
            for (int i = 0; i < values.length; i++) {
                insert.setObject(i + 1, values[i]);
            }
            insert.executeUpdate();
        }
    }

    // ---- changing --------------------------------------------------------------------------------------------------

    @Test
    void theFactsATaskWasOpenedWithDoNotChange() throws Exception {
        String task = opened(ALICE).id().value();
        for (String change : List.of("initiator_id = 'mallory'", "agent_kind = 'AGENT', agent_id = 'x'", "separation = 'NONE'",
                "risk_tier = 'LOW'", "policy_version = '2'", "title = 'other'", "instructions = 'other'", "wait_key = 'other'",
                "occurrence = '" + "0".repeat(64) + "'", "escalation_path = array['mallory']", "escalate_after_ms = 1000",
                "due_at = due_at + interval '1 minute'", "created_at = created_at - interval '1 minute'",
                "tenant = 'other'")) {
            refused(REFUSED, FACTS, "update human.task set version = version + 1, assignee_id = 'carol', " + change
                    + " where task_id = ?", task);
        }
    }

    @Test
    void onlyTheNamedTransitionsArePossible() throws Exception {
        RetainedHumanTask held = opened(ALICE);
        RetainedHumanTask open = opened(null);
        HumanTaskStatus progress = HumanTaskStatus.IN_PROGRESS;
        String closing = "closing a human task does not change who held it";
        String assignee = "human_task_separated_assignee";
        record Case(String why, String rule, RetainedHumanTask from, RetainedHumanTask to, Kind kind, Subject actor) {
        }
        for (Case bad : List.of(
                new Case("back to open", TRANSITION, held, at(held, 1, HumanTaskStatus.OPEN, null, 0), Kind.REASSIGNED,
                        CAROL),
                new Case("the same person again", "routing a human task changes its assignee", held,
                        at(held, 1, progress, ALICE, 0), Kind.REASSIGNED, CAROL),
                new Case("to the initiator", assignee, held, at(held, 1, progress, BOB, 0), Kind.REASSIGNED, CAROL),
                new Case("completed without a decision", INCOMPLETE, held, at(held, 1, HumanTaskStatus.COMPLETED, ALICE, 0),
                        Kind.APPROVED, ALICE),
                new Case("completed while nobody holds it", TRANSITION, open,
                        at(open, 1, HumanTaskStatus.COMPLETED, ALICE, 0), Kind.APPROVED, ALICE),
                new Case("expired early", "a human task does not expire before its due time", held,
                        at(held, 1, HumanTaskStatus.EXPIRED, ALICE, 0), Kind.EXPIRED, HumanTaskLifecycle.PLATFORM),
                new Case("closed for someone else", closing, held, at(held, 1, HumanTaskStatus.CANCELLED, CAROL, 0),
                        Kind.CANCELLED, CAROL),
                new Case("closed at another level", closing, held, at(held, 1, HumanTaskStatus.CANCELLED, ALICE, 1),
                        Kind.CANCELLED, CAROL),
                new Case("escalated past the path", PATH, held, at(held, 1, progress, CAROL, 3),
                        Kind.ESCALATED, CAROL),
                new Case("escalated to someone not on the path", PATH, held,
                        at(held, 1, progress, HumanTaskDatabase.person("erin"), 1), Kind.ESCALATED, CAROL),
                new Case("a kind that does not fit the status", WITHOUT_HISTORY, held,
                        at(held, 1, HumanTaskStatus.CANCELLED, ALICE, 0), Kind.REASSIGNED, CAROL),
                new Case("routed by the platform", "human_transition_actor", held, at(held, 1, progress, CAROL, 0),
                        Kind.REASSIGNED, HumanTaskLifecycle.PLATFORM))) {
            refused(REFUSED, bad.rule(), bad.why(), move(bad.from(), bad.to(), bad.kind(), bad.actor()));
        }
        refused(REFUSED, TRANSITION, "update human.task set assignee_id = 'carol' where task_id = ?", held.id().value());
        refused(REFUSED, TRANSITION,
                "update human.task set assignee_id = 'carol', version = version + 2 where task_id = ?", held.id().value());
        refused(REFUSED, WITHOUT_HISTORY,
                "update human.task set assignee_id = 'carol', version = version + 1 where task_id = ?", held.id().value());

        commit(move(held, at(held, 1, progress, CAROL, 1), Kind.ESCALATED, CAROL));
        RetainedHumanTask escalated = at(held, 1, progress, CAROL, 1);
        refused(REFUSED, PATH, "escalated backwards",
                move(escalated, at(held, 2, progress, ALICE, 0), Kind.REASSIGNED, CAROL));
        commit(move(escalated, at(held, 2, HumanTaskStatus.CANCELLED, CAROL, 1), Kind.CANCELLED,
                HumanTaskLifecycle.PLATFORM));
        RetainedHumanTask closed = at(held, 2, HumanTaskStatus.CANCELLED, CAROL, 1);
        refused(REFUSED, TRANSITION, "a closed task",
                move(closed, at(held, 3, progress, ALICE, 1), Kind.REASSIGNED, CAROL));
    }

    /** A person may escalate at any time, the platform only when the approved step says so. */
    @Test
    void thePlatformEscalatesOnlyAfterTheApprovedTime() throws Exception {
        List<String> path = List.of("carol", "dave");
        RetainedHumanTask plain = task(database.waiting(BOB), BOB, null, ALICE);
        for (RetainedHumanTask bad : List.of(timed(plain, List.of(), Duration.ofSeconds(30)),
                timed(plain, path, Duration.ofMillis(999)), timed(plain, path, Duration.ofDays(30).plusMillis(1)))) {
            refused(REFUSED, "human_task_escalate_after", bad.escalationPath() + " after " + bad.escalateAfter(),
                    connection -> store.insert(connection, bad));
        }
        RetainedHumanTask held = timed(plain, path, Duration.ofSeconds(30));
        open(held);
        RetainedHumanTask untimed = opened(ALICE);
        database.age(untimed, Duration.ofHours(1));
        refused(REFUSED, TIMER, "no time was approved", move(untimed, at(untimed, 1, HumanTaskStatus.IN_PROGRESS, CAROL, 1),
                Kind.ESCALATED, HumanTaskLifecycle.PLATFORM));

        RetainedHumanTask first = at(held, 1, HumanTaskStatus.IN_PROGRESS, CAROL, 1);
        database.age(held, Duration.ofSeconds(25));
        refused(REFUSED, TIMER, "too early", move(held, first, Kind.ESCALATED, HumanTaskLifecycle.PLATFORM));
        database.age(held, Duration.ofSeconds(5));
        refused(REFUSED, TIMER, "not a step on the path", move(held, at(held, 1, HumanTaskStatus.IN_PROGRESS, CAROL, 0),
                Kind.ESCALATED, HumanTaskLifecycle.PLATFORM));
        commit(move(held, first, Kind.ESCALATED, HumanTaskLifecycle.PLATFORM));

        Work second = move(first, at(held, 2, HumanTaskStatus.IN_PROGRESS, HumanTaskDatabase.DAVE, 2), Kind.ESCALATED,
                HumanTaskLifecycle.PLATFORM);
        refused(REFUSED, TIMER, "the time of the next person has only begun", second);
        database.age(held, Duration.ofSeconds(30));
        database.damage("update human.task set created_at = created_at - interval '2 minutes', "
                + "due_at = due_at - interval '2 minutes' where task_id = ?", held.id().value());
        refused(REFUSED, TIMER, "the task is overdue", second);
        database.damage("update human.task set created_at = created_at + interval '2 minutes', "
                + "due_at = due_at + interval '2 minutes' where task_id = ?", held.id().value());
        commit(second);
    }

    /** The history cannot run ahead of the task, skip a version or claim another past. */
    @Test
    void historyFollowsTheTask() throws Exception {
        RetainedHumanTask held = opened(ALICE);
        RetainedHumanTask next = at(held, 1, HumanTaskStatus.IN_PROGRESS, CAROL, 0);
        refused(REFUSED, "human task history is ahead of its task", "history without the change",
                connection -> store.record(connection, step(held, next, Kind.REASSIGNED, CAROL), held.instanceId()));
        RetainedHumanTask wrongPast = at(held, 0, HumanTaskStatus.IN_PROGRESS, HumanTaskDatabase.DAVE, 0);
        refused(REFUSED, "human task history does not follow its previous version", "another previous holder",
                move(wrongPast, next, Kind.REASSIGNED, CAROL));
        HumanTaskTransition unnamed = step(held, next, Kind.REASSIGNED, CAROL);
        refused(REFUSED, "human_transition_authority", "a person without a request", connection -> {
            store.advance(connection, held, unnamed);
            store.record(connection, new HumanTaskTransition(TENANT, held.id(), 1, Kind.REASSIGNED, held.status(),
                    next.status(), ALICE, CAROL, 0, CAROL, null, null, null, null, id(), unnamed.occurredAt()),
                    held.instanceId());
        });
        commit(move(held, next, Kind.REASSIGNED, CAROL));
    }

    // ---- decisions -------------------------------------------------------------------------------------------------

    @Test
    void aDecisionNeedsItsTaskItsActorItsAuditEventAndItsWakeUp() throws Exception {
        RetainedHumanTask held = opened(ALICE);
        HumanDecision good = new HumanDecision(id(), TENANT, held.id(), 0, ALICE, HumanDecision.Outcome.APPROVE, "yes");
        RetainedHumanTask done = at(held, 1, HumanTaskStatus.COMPLETED, ALICE, 0);
        refused(REFUSED, "decision requires a completed task", "the task was not completed",
                connection -> store.record(connection, decided(held, done, good, Kind.APPROVED), good, held));
        refused(REFUSED, INCOMPLETE, "the history says something else", decide(held, done, good, Kind.REJECTED));
        HumanDecision stranger = new HumanDecision(id(), TENANT, held.id(), 0, CAROL, HumanDecision.Outcome.APPROVE, null);
        refused(REFUSED, INCOMPLETE, "someone who does not hold the task", decide(held, done, stranger, Kind.APPROVED));
        HumanDecision older = new HumanDecision(id(), TENANT, held.id(), 3, ALICE, HumanDecision.Outcome.APPROVE, null);
        refused(REFUSED, INCOMPLETE, "a decision about another version", decide(held, done, older, Kind.APPROVED));
        refused(RETAINED, WAKE, "a wake-up that is taken away again", connection -> {
            decide(held, done, good, Kind.APPROVED).run(connection);
            execute(connection, "delete from human.pending where decision_id = '" + good.id().value() + "'");
        });
        commit(decide(held, done, good, Kind.APPROVED));
        refused(REFUSED, "a human wake must start blocked",
                "insert into human.pending select tenant, decision_id, audit_event_id, audit_occurred_at, audit_state, "
                + "'STAGED' from human.pending where decision_id = ?", good.id().value());
        refused(REFUSED, "human wake is not an audited owned wait binding",
                "update human.pending set wake_state = 'STAGED' where decision_id = ?", good.id().value());
        refused("23505", "decision_tenant_task_id_key",
                "insert into human.decision select tenant, ?, task_id, expected_version, actor_id, outcome, content, "
                + "fingerprint, instance_id, wait_key from human.decision where decision_id = ?", id().value(),
                good.id().value());
    }

    private static HumanTaskTransition decided(RetainedHumanTask task, RetainedHumanTask done, HumanDecision decision,
                                               Kind kind) {
        return new HumanTaskTransition(TENANT, task.id(), done.version(), kind, task.status(), done.status(),
                task.assignee(), done.assignee(), done.escalationLevel(), decision.actor(), null, decision.id(),
                decision.fingerprint(), new PolicyRef("allow", "1"), decision.id(), HumanTaskDatabase.now());
    }

    private Work decide(RetainedHumanTask task, RetainedHumanTask done, HumanDecision decision, Kind kind) {
        HumanTaskTransition transition = decided(task, done, decision, kind);
        return connection -> {
            store.advance(connection, task, transition);
            store.record(connection, transition, decision, task);
        };
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    @Test
    void whatHappenedIsNeverRewritten() throws Exception {
        RetainedHumanTask task = database.open(BOB, Step.approved().assignedTo(ALICE));
        Ulid decision = id();
        HumanTaskService service = database.service();
        service.decide(caller(ALICE, DECIDE), task.id(), decision, 0, HumanDecision.Outcome.APPROVE, "yes");
        String id = decision.value();
        refused(RETAINED, HISTORY, "update human.decision set content = 'changed' where decision_id = ?", id);
        refused(RETAINED, HISTORY, "delete from human.decision where decision_id = ?", id);
        refused(RETAINED, HISTORY, "update human.transition set reason = 'changed' where request_id = ?", id);
        refused(RETAINED, HISTORY, "delete from human.transition where request_id = ?", id);
        refused(RETAINED, WAKE, "delete from human.pending where decision_id = ?", id);
        refused(RETAINED, WAKE, "update human.pending set audit_occurred_at = now() where decision_id = ?", id);
        refused(RETAINED, HISTORY, "delete from human.task where task_id = ?", task.id().value());
        for (String table : List.of("task", "transition", "decision", "pending", "wake_stage")) {
            refused(RETAINED, HISTORY, "truncate human." + table + " cascade");
        }
    }

    /** What the database says about a refused row can hold private text, so callers and logs do not get it. */
    @Test
    void aRefusalDoesNotCarryTheRefusedRow() throws Exception {
        RetainedHumanTask task = task(database.waiting(BOB), BOB, null, ALICE);
        SQLException raw = assertThrows(SQLException.class, () -> commit(connection -> {
            store.insert(connection, task);
            execute(connection, "insert into human.decision (tenant, decision_id, task_id, expected_version, actor_id, outcome, "
                    + "content, fingerprint, instance_id, wait_key) values ('tenant', 'no-id', '" + task.id().value()
                    + "', 0, 'alice', 'APPROVE', 'private words', '" + "0".repeat(64) + "', 'i', 'w')");
        }));
        assertEquals(true, raw.getMessage().contains("private words"), "PostgreSQL quotes the row");
        HumanTaskException refusal = assertThrows(HumanTaskException.class, () -> HumanTaskStore.write(database.dataSource(),
                connection -> {
                    throw raw;
                }));
        assertEquals(HumanTaskException.Reason.CONFLICT, refusal.reason());
        java.io.StringWriter logged = new java.io.StringWriter();
        refusal.printStackTrace(new java.io.PrintWriter(logged));
        assertFalse(logged.toString().contains("private words"));
        assertEquals(true, logged.toString().contains("violates check constraint"), logged.toString());
    }
}
