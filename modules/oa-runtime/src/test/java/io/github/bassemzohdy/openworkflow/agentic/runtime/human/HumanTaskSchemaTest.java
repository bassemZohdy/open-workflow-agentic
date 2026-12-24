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
 * commit. Each case first shows that the same write without its flaw is accepted, so a refusal has the stated cause.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HumanTaskSchemaTest {

    private static final String REFUSED = "23514";
    private static final String RETAINED = "42501";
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

    private void refused(String state, String why, Work work) {
        SQLException refusal = assertThrows(SQLException.class, () -> commit(work), why);
        assertEquals(state, refusal.getSQLState(), why + ": " + refusal.getMessage());
    }

    private void refused(String state, String sql, Object... values) {
        refused(state, sql, connection -> {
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
                SeparationObligation.INITIATOR_MUST_NOT_ACT, new PolicyRef("risk", "1"), List.of("carol", "dave"), 0, now,
                now.plusSeconds(60));
    }

    private static RetainedHumanTask at(RetainedHumanTask task, long version, HumanTaskStatus status, Subject assignee,
                                        int level) {
        return new RetainedHumanTask(task.tenant(), task.id(), task.instanceId(), task.waitKey(), task.occurrence(), version,
                status, task.title(), task.instructions(), task.initiator(), task.agent(), assignee, task.riskTier(),
                task.separation(), task.riskPolicy(), task.escalationPath(), level, task.createdAt(), task.dueAt());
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
        for (RetainedHumanTask forged : List.of(
                task(wait, CAROL, agent, ALICE),
                task(wait, new Subject(SubjectKind.SERVICE, "bob"), agent, ALICE),
                task(wait, BOB, null, ALICE),
                task(wait, BOB, new Subject(SubjectKind.AGENT, "another"), ALICE),
                task(plain, BOB, agent, ALICE),
                task(wait, BOB, agent, BOB),
                task(imported, importer, null, HumanTaskDatabase.person("importer")),
                at(good, 1, HumanTaskStatus.IN_PROGRESS, ALICE, 0),
                at(good, 0, HumanTaskStatus.OPEN, ALICE, 0),
                at(good, 0, HumanTaskStatus.IN_PROGRESS, null, 0),
                at(good, 0, HumanTaskStatus.CANCELLED, ALICE, 0),
                at(good, 0, HumanTaskStatus.IN_PROGRESS, ALICE, 1))) {
            refused(REFUSED, "initiator=" + forged.initiator() + " agent=" + forged.agent() + " assignee=" + forged.assignee()
                    + " " + forged, connection -> store.insert(connection, forged));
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
                good.riskPolicy(), List.of(), 0, good.createdAt(), good.dueAt());
        RetainedHumanTask tooLong = new RetainedHumanTask(TENANT, good.id(), good.instanceId(), good.waitKey(),
                good.occurrence(), 0, good.status(), "title", "instructions", BOB, null, ALICE, RiskTier.HIGH,
                good.separation(), good.riskPolicy(), List.of(), 0, good.createdAt(), good.createdAt().plusSeconds(3_600));
        refused(REFUSED, "a wait for another task", connection -> store.insert(connection, otherId));
        refused(REFUSED, "a due time after the wait", connection -> store.insert(connection, tooLong));
        database.cancel(wait);
        refused(REFUSED, "a wait that is over", connection -> store.insert(connection, good));
        database.damage("update inbox.delivery set state = 'REGISTERED' where wait_key = ?", wait.key());
        open(good);
    }

    @Test
    void anOpeningWithoutItsHistoryOrAuditEventDoesNotCommit() throws Exception {
        RetainedHumanTask task = task(database.waiting(BOB), BOB, null, ALICE);
        refused(REFUSED, "no history row", connection -> store.insert(connection, task));
        HumanTaskTransition opening = step(null, task, Kind.OPENED, HumanTaskLifecycle.PLATFORM);
        refused("23503", "no audit event", connection -> {
            store.insert(connection, task);
            history(connection, opening);
        });
        // An audit event exists, but it is the one of another task.
        String foreign = database.text("select audit_event_id from human.transition where task_id = ?",
                opened(ALICE).id().value());
        refused("23505", "an audit event that is already used", connection -> {
            store.insert(connection, task);
            history(connection, new HumanTaskTransition(TENANT, task.id(), 0, Kind.OPENED, null, task.status(), null, ALICE,
                    0, HumanTaskLifecycle.PLATFORM, null, null, null, null, Ulid.parse(foreign), opening.occurredAt()));
        });
        refused(REFUSED, "an audit event about another task", connection -> {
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
                "occurrence = '" + "0".repeat(64) + "'", "escalation_path = array['mallory']",
                "due_at = due_at + interval '1 minute'", "created_at = created_at - interval '1 minute'",
                "tenant = 'other'")) {
            refused(REFUSED, "update human.task set version = version + 1, assignee_id = 'carol', " + change
                    + " where task_id = ?", task);
        }
    }

    @Test
    void onlyTheNamedTransitionsArePossible() throws Exception {
        RetainedHumanTask held = opened(ALICE);
        RetainedHumanTask open = opened(null);
        HumanTaskStatus progress = HumanTaskStatus.IN_PROGRESS;
        record Case(String why, RetainedHumanTask from, RetainedHumanTask to, Kind kind, Subject actor) {
        }
        for (Case bad : List.of(
                new Case("back to open", held, at(held, 1, HumanTaskStatus.OPEN, null, 0), Kind.REASSIGNED, CAROL),
                new Case("the same person again", held, at(held, 1, progress, ALICE, 0), Kind.REASSIGNED, CAROL),
                new Case("to the initiator", held, at(held, 1, progress, BOB, 0), Kind.REASSIGNED, CAROL),
                new Case("completed without a decision", held, at(held, 1, HumanTaskStatus.COMPLETED, ALICE, 0),
                        Kind.APPROVED, ALICE),
                new Case("completed while nobody holds it", open, at(open, 1, HumanTaskStatus.COMPLETED, ALICE, 0),
                        Kind.APPROVED, ALICE),
                new Case("expired early", held, at(held, 1, HumanTaskStatus.EXPIRED, ALICE, 0), Kind.EXPIRED,
                        HumanTaskLifecycle.PLATFORM),
                new Case("closed for someone else", held, at(held, 1, HumanTaskStatus.CANCELLED, CAROL, 0), Kind.CANCELLED,
                        CAROL),
                new Case("closed at another level", held, at(held, 1, HumanTaskStatus.CANCELLED, ALICE, 1), Kind.CANCELLED,
                        CAROL),
                new Case("escalated past the path", held, at(held, 1, progress, CAROL, 3), Kind.ESCALATED, CAROL),
                new Case("escalated to someone not on the path", held, at(held, 1, progress, HumanTaskDatabase.person("erin"),
                        1), Kind.ESCALATED, CAROL),
                new Case("a kind that does not fit the status", held, at(held, 1, HumanTaskStatus.CANCELLED, ALICE, 0),
                        Kind.REASSIGNED, CAROL),
                new Case("routed by the platform", held, at(held, 1, progress, CAROL, 0), Kind.REASSIGNED,
                        HumanTaskLifecycle.PLATFORM))) {
            refused(REFUSED, bad.why(), move(bad.from(), bad.to(), bad.kind(), bad.actor()));
        }
        refused(REFUSED, "update human.task set assignee_id = 'carol' where task_id = ?", held.id().value());
        refused(REFUSED, "update human.task set assignee_id = 'carol', version = version + 2 where task_id = ?",
                held.id().value());
        refused(REFUSED, "update human.task set assignee_id = 'carol', version = version + 1 where task_id = ?",
                held.id().value());

        commit(move(held, at(held, 1, progress, CAROL, 1), Kind.ESCALATED, CAROL));
        RetainedHumanTask escalated = at(held, 1, progress, CAROL, 1);
        refused(REFUSED, "escalated backwards", move(escalated, at(held, 2, progress, ALICE, 0), Kind.REASSIGNED, CAROL));
        commit(move(escalated, at(held, 2, HumanTaskStatus.CANCELLED, CAROL, 1), Kind.CANCELLED,
                HumanTaskLifecycle.PLATFORM));
        RetainedHumanTask closed = at(held, 2, HumanTaskStatus.CANCELLED, CAROL, 1);
        refused(REFUSED, "a closed task", move(closed, at(held, 3, progress, ALICE, 1), Kind.REASSIGNED, CAROL));
    }

    /** The history cannot run ahead of the task, skip a version or claim another past. */
    @Test
    void historyFollowsTheTask() throws Exception {
        RetainedHumanTask held = opened(ALICE);
        RetainedHumanTask next = at(held, 1, HumanTaskStatus.IN_PROGRESS, CAROL, 0);
        refused(REFUSED, "history without the change", connection -> store.record(connection,
                step(held, next, Kind.REASSIGNED, CAROL), held.instanceId()));
        RetainedHumanTask wrongPast = at(held, 0, HumanTaskStatus.IN_PROGRESS, HumanTaskDatabase.DAVE, 0);
        refused(REFUSED, "another previous holder", move(wrongPast, next, Kind.REASSIGNED, CAROL));
        HumanTaskTransition unnamed = step(held, next, Kind.REASSIGNED, CAROL);
        refused(REFUSED, "a person without a request", connection -> {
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
        refused(REFUSED, "the task was not completed", connection -> store.record(connection, decided(held, done, good,
                Kind.APPROVED), good, held));
        refused(REFUSED, "the history says something else", decide(held, done, good, Kind.REJECTED));
        HumanDecision stranger = new HumanDecision(id(), TENANT, held.id(), 0, CAROL, HumanDecision.Outcome.APPROVE, null);
        refused(REFUSED, "someone who does not hold the task", decide(held, done, stranger, Kind.APPROVED));
        HumanDecision older = new HumanDecision(id(), TENANT, held.id(), 3, ALICE, HumanDecision.Outcome.APPROVE, null);
        refused(REFUSED, "a decision about another version", decide(held, done, older, Kind.APPROVED));
        refused(RETAINED, "a wake-up that is taken away again", connection -> {
            decide(held, done, good, Kind.APPROVED).run(connection);
            execute(connection, "delete from human.pending where decision_id = '" + good.id().value() + "'");
        });
        commit(decide(held, done, good, Kind.APPROVED));
        refused(REFUSED, "insert into human.pending select tenant, decision_id, audit_event_id, audit_occurred_at, audit_state, "
                + "'STAGED' from human.pending where decision_id = ?", good.id().value());
        refused(REFUSED, "update human.pending set wake_state = 'STAGED' where decision_id = ?", good.id().value());
        refused("23505", "insert into human.decision select tenant, ?, task_id, expected_version, actor_id, outcome, content, "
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
        refused(RETAINED, "update human.decision set content = 'changed' where decision_id = ?", id);
        refused(RETAINED, "delete from human.decision where decision_id = ?", id);
        refused(RETAINED, "update human.transition set reason = 'changed' where request_id = ?", id);
        refused(RETAINED, "delete from human.transition where request_id = ?", id);
        refused(RETAINED, "delete from human.pending where decision_id = ?", id);
        refused(RETAINED, "update human.pending set audit_occurred_at = now() where decision_id = ?", id);
        refused(RETAINED, "delete from human.task where task_id = ?", task.id().value());
        for (String table : List.of("task", "transition", "decision", "pending", "wake_stage")) {
            refused(RETAINED, "truncate human." + table + " cascade");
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
