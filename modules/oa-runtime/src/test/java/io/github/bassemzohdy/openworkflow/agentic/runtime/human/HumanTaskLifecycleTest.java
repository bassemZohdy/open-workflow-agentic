package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.ALICE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.BOB;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.DECIDE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.caller;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskException.Reason;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskSettings.Rejection;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/** What the platform does by itself: it opens the approved task of a workflow wait and closes tasks that ended. */
class HumanTaskLifecycleTest {

    private HumanTaskDatabase database;

    @BeforeEach
    void create() throws Exception {
        database = new HumanTaskDatabase();
    }

    @AfterEach
    void drop() throws Exception {
        database.close();
    }

    private static void refused(Reason reason, Executable request) {
        assertEquals(reason, assertThrows(HumanTaskException.class, request).reason());
    }

    private String state(RetainedHumanTask task) throws SQLException {
        return database.text("select t.status || ' ' || t.version || ' ' || h.kind || ' ' || h.actor_id from human.task t "
                + "join human.transition h on h.task_id = t.task_id and h.version = t.version where t.task_id = ?",
                task.id().value());
    }

    @Test
    void aTaskOpensFromItsApprovedStepAndTheInstancesOwnRecords() throws Exception {
        Subject agent = new Subject(SubjectKind.AGENT, "research-agent");
        InboxWait wait = database.waiting(BOB, database.grant(BOB, agent), Duration.ofMinutes(10));
        RetainedHumanTask task = database.lifecycle(Step.approved().assignedTo(ALICE).escalatingTo("carol")).open(wait);

        assertEquals("human:" + task.id().value(), wait.route());
        assertEquals(wait.instanceId(), task.instanceId());
        assertEquals(wait.key(), task.waitKey());
        assertEquals(wait.task().digest(), task.occurrence());
        assertEquals(BOB, task.initiator());
        assertEquals(agent, task.agent());
        assertEquals(ALICE, task.assignee());
        assertEquals(HumanTaskStatus.IN_PROGRESS, task.status());
        assertEquals(RiskTier.HIGH, task.riskTier());
        assertEquals(SeparationObligation.INITIATOR_MUST_NOT_ACT, task.separation());
        assertEquals(new PolicyRef("risk-policy", "7"), task.riskPolicy());
        assertEquals(List.of("carol"), task.escalationPath());
        assertEquals(task, database.service().get(caller(ALICE, DECIDE), task.id()).task(), "what was returned is stored");
        assertFalse(task.toString().contains("alice"));

        assertEquals("IN_PROGRESS 0 OPENED agentic-human-tasks", state(task));
        assertEquals("human.task.opened SERVICE", database.text("select event_type || ' ' || actor_kind from audit.event "
                + "where resource_id = ? and event_type like 'human.%'", task.id().value()));
        assertEquals(0, database.count("audit.event where attributes::text like '%private instructions%'"));
    }

    @Test
    void theStepsTimeAppliesWhenItEndsBeforeTheWait() throws Exception {
        RetainedHumanTask task = database.lifecycle(Step.approved().dueIn(Duration.ofMinutes(5)))
                .open(database.waiting(BOB, Duration.ofHours(1)));
        assertEquals(Duration.ofMinutes(5), Duration.between(task.createdAt(), task.dueAt()));
        assertNull(task.assignee());
        assertNull(task.agent());
        assertEquals(HumanTaskStatus.OPEN, task.status());
    }

    /** A decision made at the last moment still has to reach the workflow before the wait ends. */
    @Test
    void aTaskIsDueSomeTimeBeforeItsWaitEnds() throws Exception {
        HumanTaskLifecycle lifecycle = database.lifecycle(Step.approved().dueIn(Duration.ofDays(1)));
        for (Duration[] waitAndMargin : new Duration[][] {{Duration.ofSeconds(20), Duration.ofSeconds(2)},
                {Duration.ofMinutes(10), Duration.ofMinutes(1)}, {Duration.ofHours(12), Duration.ofMinutes(1)}}) {
            InboxWait wait = database.waiting(BOB, waitAndMargin[0]);
            RetainedHumanTask task = lifecycle.open(wait);
            long margin = Long.parseLong(database.text("select (extract(epoch from d.deadline - t.due_at) * 1000)::bigint "
                    + "from inbox.delivery d join human.task t using (tenant, instance_id, wait_key) where t.task_id = ?",
                    task.id().value()));
            assertEquals(waitAndMargin[1].toMillis(), margin, 1_000, "the margin of a wait of " + waitAndMargin[0]);
        }
    }

    @Test
    void aWaitIsRegisteredTogetherWithItsTaskOrNotAtAll() throws Exception {
        HumanTaskLifecycle lifecycle = database.lifecycle(Step.approved());
        InboxWait wait = HumanTaskDatabase.wait(database.instance(BOB, null), id(), Duration.ofHours(1));
        database.update("create function human.test_refuse() returns trigger language plpgsql as $$ begin "
                + "raise exception 'refused'; end $$");
        database.update("create trigger human_test_refuse before insert on human.transition "
                + "for each row execute function human.test_refuse()");
        refused(Reason.UNAVAILABLE, () -> lifecycle.open(wait));
        assertEquals(0, database.count("human.task"));
        assertEquals(0, database.count("inbox.delivery"));
        database.update("drop trigger human_test_refuse on human.transition");

        RetainedHumanTask task = lifecycle.open(wait);
        assertEquals(wait.key(), task.waitKey());
        assertEquals("REGISTERED", database.text("select state from inbox.delivery where wait_key = ?", wait.key()));
        InboxWait restarted = HumanTaskDatabase.wait(wait.instanceId(), id(), Duration.ofHours(1));
        assertEquals(task, lifecycle.open(restarted), "the restarted listener gets the task that people already work on");
        assertEquals(1, database.count("inbox.delivery"), "and does not add a second wait");
    }

    @Test
    void onlyRecordedDecisionsAreFound() throws Exception {
        HumanTaskLifecycle lifecycle = database.lifecycle(Step.approved().assignedTo(ALICE));
        RetainedHumanTask open = lifecycle.open(database.waiting(BOB));
        RetainedHumanTask decided = lifecycle.open(database.waiting(BOB));
        Ulid decision = id();
        database.service().decide(caller(ALICE, DECIDE), decided.id(), decision, 0, HumanDecision.Outcome.REJECT, null);
        HumanTaskStore.TaskKey key = new HumanTaskStore.TaskKey(decided.tenant(), decided.id());
        assertEquals(Map.of(key, decision), lifecycle.decisions(List.of(new HumanTaskStore.TaskKey(open.tenant(), open.id()),
                key, new HumanTaskStore.TaskKey("other", decided.id()))));
        assertEquals(Map.of(), lifecycle.decisions(List.of()));
    }

    /** Going on after a "no" has to be asked for. The step that is approved now decides, not the one at the opening. */
    @Test
    void aRejectionStopsTheWorkflowUnlessTheStepSaysOtherwise() throws Exception {
        InboxWait wait = database.waiting(BOB);
        assertTrue(database.lifecycle(Step.approved()).stopsOnRejection(wait));
        assertFalse(database.lifecycle(Step.approved().onRejection(Rejection.CONTINUE)).stopsOnRejection(wait));
        assertTrue(database.lifecycle().stopsOnRejection(wait));
    }

    /** One listen occurrence asks one question, however often its listener starts. */
    @Test
    void anOccurrenceHasOneTaskForGood() throws Exception {
        HumanTaskLifecycle lifecycle = database.lifecycle(Step.approved().assignedTo(ALICE));
        InboxWait wait = database.waiting(BOB);
        Callable<String> opening = () -> lifecycle.open(wait).id().value();
        List<String> opened = HumanTaskDecisionTest.together(List.of(opening, opening, opening));
        assertEquals(1, opened.stream().distinct().count());
        assertEquals(1, database.count("human.transition"));

        Ulid task = Ulid.parse(opened.getFirst());
        InboxWait restarted = database.listen(wait.instanceId(), id(), Duration.ofHours(1));
        assertEquals(task, lifecycle.open(restarted).id());
        database.service().decide(caller(ALICE, DECIDE), task, id(), 0, HumanDecision.Outcome.APPROVE, null);
        assertEquals(HumanTaskStatus.COMPLETED, lifecycle.open(wait).status());
        assertEquals(HumanTaskStatus.COMPLETED, lifecycle.open(restarted).status());
        assertEquals(1, database.count("human.task"));
    }

    @Test
    void nobodyIsAskedWithoutAnApprovedStep() throws Exception {
        InboxWait wait = database.waiting(BOB);
        Step step = Step.approved();
        for (HumanTaskLifecycle other : List.of(database.lifecycle(),
                database.lifecycle(new Step("other", step.definition(), "1", step.position(), "t", "i", RiskTier.LOW,
                        SeparationObligation.NONE, "p", "1", step.assignee(), step.escalationPath(), step.dueIn(),
                        step.onRejection())),
                database.lifecycle(new Step(step.tenant(), "agentic/other", "1", step.position(), "t", "i", RiskTier.LOW,
                        SeparationObligation.NONE, "p", "1", step.assignee(), step.escalationPath(), step.dueIn(),
                        step.onRejection())),
                database.lifecycle(new Step(step.tenant(), step.definition(), "2", step.position(), "t", "i", RiskTier.LOW,
                        SeparationObligation.NONE, "p", "1", step.assignee(), step.escalationPath(), step.dueIn(),
                        step.onRejection())),
                database.lifecycle(new Step(step.tenant(), step.definition(), "1", "do/1/human", "t", "i", RiskTier.LOW,
                        SeparationObligation.NONE, "p", "1", step.assignee(), step.escalationPath(), step.dueIn(),
                        step.onRejection())))) {
            refused(Reason.DENIED, () -> other.open(wait));
        }
        assertEquals(0, database.count("human.task"));
    }

    @Test
    void onlyALiveWaitForAHumanDecisionOpensATask() throws Exception {
        HumanTaskLifecycle lifecycle = database.lifecycle(Step.approved());
        InboxWait wait = database.waiting(BOB);
        InboxWait otherEvent = new InboxWait(wait.tenant(), wait.instanceId(), wait.applicationId(), wait.engineInstanceId(),
                wait.namespace(), wait.definition(), wait.version(), wait.taskPosition(), wait.iteration(), wait.route(),
                "another.event", wait.filterDigest(), wait.maxWait());
        InboxWait otherRoute = new InboxWait(wait.tenant(), wait.instanceId(), wait.applicationId(), wait.engineInstanceId(),
                wait.namespace(), wait.definition(), wait.version(), wait.taskPosition(), wait.iteration(), "human:alice",
                wait.eventType(), wait.filterDigest(), wait.maxWait());
        refused(Reason.INVALID, () -> lifecycle.open(otherEvent));
        refused(Reason.INVALID, () -> lifecycle.open(otherRoute));

        database.cancel(wait);
        refused(Reason.CONFLICT, () -> lifecycle.open(wait));
        InboxWait stopped = database.waiting(BOB);
        database.move(stopped.instanceId(), InstanceStatus.CANCEL_REQUESTED);
        refused(Reason.CONFLICT, () -> lifecycle.open(stopped));
        long waits = database.count("inbox.delivery");
        Ulid ended = database.instance(BOB, null);
        database.move(ended, InstanceStatus.CANCEL_REQUESTED);
        refused(Reason.CONFLICT, () -> lifecycle.open(HumanTaskDatabase.wait(ended, id(), Duration.ofHours(1))));
        refused(Reason.CONFLICT, () -> lifecycle.open(HumanTaskDatabase.wait(id(), id(), Duration.ofHours(1))));
        InboxWait otherEngine = new InboxWait(wait.tenant(), wait.instanceId(), wait.applicationId(), "engine-other",
                wait.namespace(), wait.definition(), wait.version(), wait.taskPosition(), wait.iteration(), wait.route(),
                wait.eventType(), wait.filterDigest(), wait.maxWait());
        refused(Reason.CONFLICT, () -> lifecycle.open(otherEngine));
        assertEquals(0, database.count("human.task"));
        assertEquals(waits, database.count("inbox.delivery"), "a refused opening registers nothing");
    }

    @Test
    void aConfiguredPersonWhoMayNotHoldTheTaskLeavesItOpen() throws Exception {
        assertNull(database.open(ALICE, Step.approved().assignedTo(ALICE)).assignee());
        InboxWait wait = database.waiting(BOB, database.grant(BOB, new Subject(SubjectKind.SERVICE, "alice")),
                Duration.ofHours(1));
        RetainedHumanTask task = database.lifecycle(Step.approved().assignedTo(ALICE)).open(wait);
        assertEquals(HumanTaskStatus.OPEN, task.status());
        assertEquals("OPEN 0 OPENED agentic-human-tasks", state(task));
    }

    @Test
    void theSweepClosesWhatEndedAndNothingElse() throws Exception {
        HumanTaskLifecycle lifecycle = database.lifecycle(Step.approved().assignedTo(ALICE));
        RetainedHumanTask live = lifecycle.open(database.waiting(BOB));
        RetainedHumanTask unwaited = lifecycle.open(database.waiting(BOB));
        database.update("update inbox.delivery set state = 'CANCELLED' where instance_id = ?", unwaited.instanceId().value());
        RetainedHumanTask stopped = lifecycle.open(database.waiting(BOB));
        database.move(stopped.instanceId(), InstanceStatus.CANCEL_REQUESTED);
        RetainedHumanTask overdue = database.open(BOB, Step.approved().dueIn(Duration.ofSeconds(1)));
        RetainedHumanTask waitOver = lifecycle.open(database.waiting(BOB, Duration.ofSeconds(1)));
        RetainedHumanTask decided = lifecycle.open(database.waiting(BOB));
        database.service().decide(caller(ALICE, DECIDE), decided.id(), id(), 0, HumanDecision.Outcome.APPROVE, null);
        Thread.sleep(1_100);

        assertEquals(4, lifecycle.closeEnded());
        assertEquals(0, lifecycle.closeEnded());
        assertEquals("IN_PROGRESS 0 OPENED agentic-human-tasks", state(live));
        assertEquals("CANCELLED 1 CANCELLED agentic-human-tasks", state(unwaited));
        assertEquals("CANCELLED 1 CANCELLED agentic-human-tasks", state(stopped));
        assertEquals("EXPIRED 1 EXPIRED agentic-human-tasks", state(overdue));
        assertEquals("EXPIRED 1 EXPIRED agentic-human-tasks", state(waitOver));
        assertEquals("COMPLETED 1 APPROVED alice", state(decided));
        assertEquals(2, database.count("audit.event where event_type = 'human.task.expired'"));
        assertEquals(2, database.count("audit.event where event_type = 'human.task.cancelled'"));
        assertEquals(1, database.count("human.pending"), "closing a task wakes nobody");
    }

    /** Two sweeps, or a sweep and a person, can meet at the same task. */
    @Test
    void concurrentSweepsCloseATaskOnce() throws Exception {
        HumanTaskLifecycle lifecycle = database.lifecycle(Step.approved().assignedTo(ALICE));
        for (int i = 0; i < 5; i++) {
            InboxWait wait = database.waiting(BOB);
            lifecycle.open(wait);
            database.cancel(wait);
        }
        Callable<String> sweep = () -> Integer.toString(lifecycle.closeEnded());
        int closed = HumanTaskDecisionTest.together(List.of(sweep, sweep, sweep)).stream().mapToInt(Integer::parseInt).sum();
        assertEquals(5, closed);
        assertEquals(10, database.count("human.transition"));
    }

    /** A row that cannot be closed must not keep the ones after it open, in this batch or the next. */
    @Test
    void aTaskThatCannotBeClosedDoesNotBlockTheOthers() throws Exception {
        HumanTaskLifecycle lifecycle = database.lifecycle(Step.approved().assignedTo(ALICE));
        List<RetainedHumanTask> tasks = new ArrayList<>();
        for (int i = 0; i < HumanTaskLifecycle.BATCH + 5; i++) {
            InboxWait wait = database.waiting(BOB);
            tasks.add(lifecycle.open(wait));
            database.cancel(wait);
        }
        database.update("create function human.test_refuse() returns trigger language plpgsql as $$ begin "
                + "if new.task_id = '" + tasks.getFirst().id().value() + "' then raise exception 'refused'; end if; "
                + "return new; end $$");
        database.update("create trigger human_test_refuse before insert on human.transition "
                + "for each row execute function human.test_refuse()");
        assertEquals(tasks.size() - 1, lifecycle.closeEnded());
        assertTrue(state(tasks.getFirst()).startsWith("IN_PROGRESS 0"));
        database.update("drop trigger human_test_refuse on human.transition");
        assertEquals(1, lifecycle.closeEnded());
    }

    @Test
    void anUnreachableDatabaseIsReportedAsUnavailable() throws Exception {
        InboxWait wait = database.waiting(BOB);
        HumanTaskLifecycle lifecycle = new HumanTaskLifecycle(HumanTaskDatabase.afterCommit(database.dataSource(), () -> {
            throw new SQLException("the reply was lost", "08006");
        }), HumanTaskDatabase.Settings.of(Step.approved()), HumanTaskDatabase.telemetry());
        refused(Reason.UNAVAILABLE, () -> lifecycle.open(wait));
        refused(Reason.UNAVAILABLE, lifecycle::closeEnded);
        assertEquals("OPENED", database.text("select kind from human.transition"));
        assertEquals(1, database.count("human.task"), "the opening was recorded although its reply was lost");
        database.lifecycle(Step.approved()).open(wait);
        assertEquals(1, database.count("human.task"));
    }
}
