package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.ALICE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.BOB;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.CANCEL;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.CAROL;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.DAVE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.DECIDE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.ROUTE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.caller;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.api.PageRequest;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanActionFacts.SeparationObligation;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanDecision.Outcome;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTaskChange.Kind;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTaskStatus;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerAuthority;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditTrail;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.Step;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskException.Reason;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskService.Receipt;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.function.Executable;

/** Claiming, assigning, reassigning, delegating, escalating and withdrawing human tasks. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HumanTaskRoutingTest {

    private static final CallerAuthority ROUTER = caller(CAROL, ROUTE);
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

    private Receipt change(CallerAuthority by, RetainedHumanTask task, long version, Kind kind, Subject assignee) {
        return service.change(by, task.id(), id(), version, kind, assignee == null ? null : assignee.id(), null);
    }

    private static void refused(Reason reason, Executable request) {
        assertEquals(reason, assertThrows(HumanTaskException.class, request).reason());
    }

    private RetainedHumanTask stored(RetainedHumanTask task) {
        return service.get(ROUTER, task.id()).task();
    }

    /** The task's history in short, one entry per version, and proof that each entry has its own audit event. */
    private List<String> history(RetainedHumanTask task) throws SQLException {
        List<String> entries = new ArrayList<>();
        for (HumanTaskTransition row : service.history(ROUTER, task.id(), PageRequest.of(null, 200)).items()) {
            assertEquals(entries.size(), row.version());
            assertEquals(1, database.count("audit.event where event_id = ? and resource_id = ? and actor_id = ?",
                    row.auditEventId().value(), task.id().value(), row.actor().id()));
            entries.add(row.kind() + " " + (row.toAssignee() == null ? "-" : row.toAssignee().id()));
        }
        assertEquals(entries.size(), database.count("audit.event where resource_type = 'human-task' and resource_id = ? "
                + "and event_type like 'human.%'", task.id().value()));
        return entries;
    }

    @Test
    void aTaskPassesFromHandToHandAndEveryStepIsRecorded() throws Exception {
        RetainedHumanTask task = database.open(BOB, Step.approved().escalatingTo("dave"));
        assertEquals(HumanTaskStatus.IN_PROGRESS, change(caller(ALICE, ROUTE), task, 0, Kind.CLAIM, null).status());
        assertEquals(CAROL, change(caller(ALICE, ROUTE), task, 1, Kind.DELEGATE, CAROL).assignee());
        assertEquals(ALICE, change(caller(DAVE, ROUTE), task, 2, Kind.REASSIGN, ALICE).assignee());
        assertEquals(DAVE, change(ROUTER, task, 3, Kind.ESCALATE, null).assignee());
        assertEquals(1, stored(task).escalationLevel());
        assertEquals(5, service.decide(caller(DAVE, DECIDE), task.id(), id(), 4, Outcome.REJECT, null).version());
        assertEquals(List.of("OPENED -", "CLAIMED alice", "DELEGATED carol", "REASSIGNED alice", "ESCALATED dave",
                "REJECTED dave"), history(task));
        assertEquals("alice > dave by carol", database.text("select (attributes ->> 'human.previous-assignee') || ' > ' "
                + "|| (attributes ->> 'human.assignee') || ' by ' || actor_id from audit.event "
                + "where resource_id = ? and event_type = 'human.task.escalated'", task.id().value()));
    }

    @Test
    void anUnassignedTaskIsClaimedOnceOrAssigned() throws Exception {
        RetainedHumanTask claimed = database.open(BOB, Step.approved());
        List<Callable<String>> claims = new ArrayList<>();
        for (Subject person : List.of(ALICE, CAROL, DAVE)) {
            claims.add(() -> {
                try {
                    return change(caller(person, ROUTE), claimed, 0, Kind.CLAIM, null).kind().name();
                } catch (HumanTaskException late) {
                    return late.reason().name();
                }
            });
        }
        assertEquals(List.of("CLAIMED", "CONFLICT", "CONFLICT"), HumanTaskDecisionTest.together(claims));
        refused(Reason.CONFLICT, () -> change(caller(ALICE, ROUTE), claimed, 1, Kind.CLAIM, null));
        refused(Reason.CONFLICT, () -> change(ROUTER, claimed, 1, Kind.ASSIGN, ALICE));

        RetainedHumanTask assigned = database.open(BOB, Step.approved());
        refused(Reason.CONFLICT, () -> change(ROUTER, assigned, 0, Kind.REASSIGN, ALICE));
        refused(Reason.CONFLICT, () -> change(ROUTER, assigned, 0, Kind.DELEGATE, ALICE));
        assertEquals(ALICE, change(ROUTER, assigned, 0, Kind.ASSIGN, ALICE).assignee());
        assertEquals(List.of("OPENED -", "ASSIGNED alice"), history(assigned));
    }

    /** No route leads the task to the person who started the work, not even through a colleague. */
    @Test
    void theInitiatorCannotGetTheTask() throws Exception {
        CallerAuthority bob = caller(BOB, ROUTE, DECIDE);
        RetainedHumanTask open = database.open(BOB, Step.approved().escalatingTo("bob"));
        refused(Reason.DENIED, () -> change(bob, open, 0, Kind.CLAIM, null));
        refused(Reason.DENIED, () -> change(bob, open, 0, Kind.ASSIGN, ALICE));
        refused(Reason.DENIED, () -> change(ROUTER, open, 0, Kind.ASSIGN, BOB));
        refused(Reason.CONFLICT, () -> change(ROUTER, open, 0, Kind.ESCALATE, null));
        change(ROUTER, open, 0, Kind.ASSIGN, ALICE);
        refused(Reason.DENIED, () -> change(ROUTER, open, 1, Kind.REASSIGN, BOB));
        refused(Reason.DENIED, () -> change(caller(ALICE, ROUTE), open, 1, Kind.DELEGATE, BOB));
        refused(Reason.CONFLICT, () -> change(ROUTER, open, 1, Kind.ESCALATE, null));
        assertEquals(List.of("OPENED -", "ASSIGNED alice"), history(open));

        RetainedHumanTask free = database.open(BOB, Step.approved().separated(SeparationObligation.NONE));
        assertEquals(BOB, change(bob, free, 0, Kind.CLAIM, null).assignee());
    }

    /** The agents of the instance's grants and those they passed a part on to, also from before a re-authorization. */
    @Test
    void theAgentsThatDidTheWorkCannotGetTheTask() throws Exception {
        Subject first = new Subject(SubjectKind.AGENT, "first-agent");
        Subject helper = new Subject(SubjectKind.SERVICE, "helper");
        Subject current = new Subject(SubjectKind.AGENT, "current-agent");
        Ulid grant = database.grant(BOB, first);
        database.grants().delegate(grant, first, helper, Set.of("tasks"), HumanTaskDatabase.now().plusSeconds(60), null);
        InboxWait wait = database.waiting(BOB, grant, Duration.ofHours(1));
        database.renew(wait, database.grant(BOB, current));
        RetainedHumanTask task = database.lifecycle(Step.approved().escalatingTo("helper", "alice")).open(wait);
        assertEquals(current, task.agent());
        for (Subject worker : List.of(first, helper, current)) {
            assertKeptAway(worker, task);
        }
        // The helper is on the path and is passed over.
        assertEquals(ALICE, change(ROUTER, task, 0, Kind.ESCALATE, null).assignee());
        assertEquals(2, stored(task).escalationLevel());
        assertEquals(List.of("OPENED -", "ESCALATED alice"), history(task));
    }

    /** A service that started the work is not a person, also where the risk policy lets an initiator act. */
    @Test
    void aServiceThatStartedTheWorkCannotGetTheTask() throws Exception {
        Subject importer = new Subject(SubjectKind.SERVICE, "importer");
        for (SeparationObligation separation : SeparationObligation.values()) {
            RetainedHumanTask task = database.open(importer, Step.approved().separated(separation)
                    .assignedTo(HumanTaskDatabase.person("importer")));
            assertEquals(importer, task.initiator());
            assertKeptAway(importer, task);
            assertEquals(List.of("OPENED -"), history(task));
        }
    }

    /** Neither as what it is nor with a token that does not say so. */
    private void assertKeptAway(Subject worker, RetainedHumanTask task) {
        Subject disguised = HumanTaskDatabase.person(worker.id());
        refused(Reason.DENIED, () -> change(caller(worker, ROUTE), task, 0, Kind.CLAIM, null));
        refused(Reason.DENIED, () -> change(caller(disguised, ROUTE), task, 0, Kind.CLAIM, null));
        refused(Reason.DENIED, () -> change(ROUTER, task, 0, Kind.ASSIGN, disguised));
        refused(Reason.DENIED, () -> service.change(caller(disguised, CANCEL), task.id(), id(), 0, Kind.CANCEL, null, null));
    }

    @Test
    void escalationFollowsTheApprovedPathUntilItEnds() throws Exception {
        RetainedHumanTask task = database.open(BOB, Step.approved().assignedTo(ALICE).escalatingTo("alice", "carol", "dave"));
        assertEquals(CAROL, change(ROUTER, task, 0, Kind.ESCALATE, null).assignee());
        assertEquals(DAVE, change(ROUTER, task, 1, Kind.ESCALATE, null).assignee());
        refused(Reason.CONFLICT, () -> change(ROUTER, task, 2, Kind.ESCALATE, null));
        change(ROUTER, task, 2, Kind.REASSIGN, ALICE);
        refused(Reason.CONFLICT, () -> change(ROUTER, task, 3, Kind.ESCALATE, null));
        assertEquals(List.of("OPENED alice", "ESCALATED carol", "ESCALATED dave", "REASSIGNED alice"), history(task));
    }

    @Test
    void onlyTheHolderDelegatesAndOnlyToSomeoneElse() throws Exception {
        RetainedHumanTask task = database.open(BOB, Step.approved().assignedTo(ALICE));
        refused(Reason.DENIED, () -> change(ROUTER, task, 0, Kind.DELEGATE, DAVE));
        refused(Reason.DENIED, () -> change(caller(ALICE, DECIDE), task, 0, Kind.DELEGATE, DAVE));
        refused(Reason.CONFLICT, () -> change(caller(ALICE, ROUTE), task, 0, Kind.DELEGATE, ALICE));
        refused(Reason.CONFLICT, () -> change(ROUTER, task, 0, Kind.REASSIGN, ALICE));
        refused(Reason.CONFLICT, () -> change(ROUTER, task, 7, Kind.REASSIGN, DAVE));
        assertEquals(DAVE, change(caller(ALICE, ROUTE), task, 0, Kind.DELEGATE, DAVE).assignee());
        refused(Reason.DENIED, () -> service.decide(caller(ALICE, DECIDE), task.id(), id(), 1, Outcome.APPROVE, null));
        assertEquals(List.of("OPENED alice", "DELEGATED dave"), history(task));
    }

    /** The initiator may withdraw their own request. It needs the scope for that, and it approves nothing. */
    @Test
    void aWithdrawnTaskIsOver() throws Exception {
        RetainedHumanTask task = database.open(BOB, Step.approved().assignedTo(ALICE));
        refused(Reason.DENIED, () -> change(caller(BOB, ROUTE, DECIDE), task, 0, Kind.CANCEL, null));
        Ulid id = id();
        Receipt receipt = service.change(caller(BOB, CANCEL), task.id(), id, 0, Kind.CANCEL, null, "no longer needed");
        assertEquals(HumanTaskStatus.CANCELLED, receipt.status());
        assertTrue(service.change(caller(BOB, CANCEL), task.id(), id, 0, Kind.CANCEL, null, "no longer needed").replayed());
        refused(Reason.CONFLICT, () -> service.decide(caller(ALICE, DECIDE), task.id(), id(), 1, Outcome.APPROVE, null));
        refused(Reason.CONFLICT, () -> change(ROUTER, task, 1, Kind.REASSIGN, DAVE));
        refused(Reason.CONFLICT, () -> change(caller(BOB, CANCEL), task, 1, Kind.CANCEL, null));
        assertEquals(List.of("OPENED alice", "CANCELLED alice"), history(task));
        assertEquals(0, database.count("human.decision where task_id = ?", task.id().value()));
    }

    /** A task can be withdrawn although its workflow stopped waiting. Nothing else can be done with it. */
    @Test
    void withoutItsWaitATaskCanOnlyBeWithdrawn() throws Exception {
        RetainedHumanTask task = database.open(BOB, Step.approved().assignedTo(ALICE).escalatingTo("dave"));
        database.update("update inbox.delivery set state = 'CANCELLED' where instance_id = ?", task.instanceId().value());
        refused(Reason.CONFLICT, () -> change(ROUTER, task, 0, Kind.REASSIGN, DAVE));
        refused(Reason.CONFLICT, () -> change(ROUTER, task, 0, Kind.ESCALATE, null));
        change(caller(CAROL, CANCEL), task, 0, Kind.CANCEL, null);
        assertEquals(List.of("OPENED alice", "CANCELLED alice"), history(task));
    }

    @Test
    void anExactRepeatReturnsTheFirstResultAlsoAfterLaterChanges() throws Exception {
        RetainedHumanTask task = database.open(BOB, Step.approved().assignedTo(ALICE));
        Ulid id = id();
        Receipt first = service.change(ROUTER, task.id(), id, 0, Kind.REASSIGN, "dave", "holiday");
        change(ROUTER, task, 1, Kind.REASSIGN, ALICE);
        Receipt repeated = service.change(ROUTER, task.id(), id, 0, Kind.REASSIGN, "dave", "holiday");
        assertTrue(repeated.replayed());
        assertEquals(first.occurredAt(), repeated.occurredAt());
        assertEquals(DAVE, repeated.assignee());
        refused(Reason.CONFLICT, () -> service.change(ROUTER, task.id(), id, 0, Kind.REASSIGN, "dave", "changed"));
        refused(Reason.CONFLICT, () -> service.change(ROUTER, task.id(), id, 0, Kind.REASSIGN, "erin", "holiday"));
        refused(Reason.CONFLICT, () -> service.change(caller(DAVE, ROUTE), task.id(), id, 0, Kind.REASSIGN, "dave",
                "holiday"));
        refused(Reason.CONFLICT, () -> service.decide(caller(ALICE, DECIDE), task.id(), id, 2, Outcome.APPROVE, null));
        assertEquals(List.of("OPENED alice", "REASSIGNED dave", "REASSIGNED alice"), history(task));
        database.damage("update audit.event set actor_id = 'mallory' where event_id = (select audit_event_id "
                + "from human.transition where request_id = ?)", id.value());
        refused(Reason.CONFLICT, () -> service.change(ROUTER, task.id(), id, 0, Kind.REASSIGN, "dave", "holiday"));
    }

    @Test
    void aLostCommitReplyOfAChangeIsUnknownAndTheRepeatTellsTheResult() throws Exception {
        RetainedHumanTask task = database.open(BOB, Step.approved().assignedTo(ALICE));
        Ulid id = id();
        HumanTaskService unlucky = HumanTaskDatabase.service(HumanTaskDatabase.afterCommit(database.dataSource(), () -> {
            if (database.count("human.transition where request_id = ?", id.value()) == 1) {
                throw new SQLException("the reply was lost", "08006");
            }
        }), HumanTaskDatabase.shippedPolicy(), new AuditTrail(database.dataSource()), Clock.systemUTC());
        refused(Reason.UNAVAILABLE, () -> unlucky.change(ROUTER, task.id(), id, 0, Kind.REASSIGN, "dave", null));
        assertTrue(service.change(ROUTER, task.id(), id, 0, Kind.REASSIGN, "dave", null).replayed());
        assertEquals(List.of("OPENED alice", "REASSIGNED dave"), history(task));
    }

    /** The reason belongs to the people who may read the task. It is in the history and nowhere else. */
    @Test
    void aReasonIsKeptInTheHistoryAndNotInTheAuditTrail() throws Exception {
        RetainedHumanTask task = database.open(BOB, Step.approved().assignedTo(ALICE));
        service.change(ROUTER, task.id(), id(), 0, Kind.REASSIGN, "dave", "a private reason");
        HumanTaskTransition row = service.history(ROUTER, task.id(), PageRequest.of("0", 10)).items().getFirst();
        assertEquals("a private reason", row.reason());
        assertFalse(row.toString().contains("private"));
        assertNull(service.history(ROUTER, task.id(), PageRequest.of(null, 1)).items().getFirst().reason());
        assertEquals(0, database.count("audit.event where attributes::text like '%private%'"));
    }

    @Test
    void changesThatAreNotValidAreRefused() throws Exception {
        RetainedHumanTask task = database.open(BOB, Step.approved());
        for (Executable request : List.<Executable>of(
                () -> change(ROUTER, task, 0, Kind.ASSIGN, null),
                () -> change(ROUTER, task, 0, Kind.CLAIM, ALICE),
                () -> service.change(ROUTER, task.id(), id(), 0, Kind.ASSIGN, " ", null),
                () -> service.change(ROUTER, task.id(), id(), 0, Kind.ASSIGN, "a\0b", null),
                () -> service.change(ROUTER, task.id(), id(), 0, Kind.CLAIM, null, "x".repeat(1_001)),
                () -> service.change(ROUTER, task.id(), id(), -1, Kind.CLAIM, null, null),
                () -> service.change(ROUTER, task.id(), null, 0, Kind.CLAIM, null, null))) {
            refused(Reason.INVALID, request);
        }
        assertEquals(List.of("OPENED -"), history(task));
    }
}
