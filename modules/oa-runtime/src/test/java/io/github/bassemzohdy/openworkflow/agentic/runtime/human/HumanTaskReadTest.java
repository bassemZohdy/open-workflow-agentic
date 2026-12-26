package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.ALICE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.BOB;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.CANCEL;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.CAROL;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.DECIDE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.ROUTE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.TENANT;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.caller;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.bassemzohdy.openworkflow.agentic.contracts.api.PageRequest;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.DecisionOutcome;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.Decision;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanDecision;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTaskChange.Kind;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTaskStatus;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.PolicyRef;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerAuthority;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerContext;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.Step;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskException.Reason;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.function.Executable;

/** What people see of human tasks, and what they do not. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HumanTaskReadTest {

    private static final PageRequest FIRST = PageRequest.of(null, 200);
    private HumanTaskDatabase database;
    private HumanTaskService service;
    private RetainedHumanTask alices;
    private RetainedHumanTask carols;
    private RetainedHumanTask open;

    @BeforeAll
    void create() throws Exception {
        database = new HumanTaskDatabase();
        service = database.service();
        alices = database.open(BOB, Step.approved().assignedTo(ALICE));
        carols = database.open(BOB, Step.approved().assignedTo(CAROL));
        open = database.open(BOB, Step.approved());
    }

    @AfterAll
    void drop() throws Exception {
        database.close();
    }

    private static void refused(Reason reason, Executable request) {
        assertEquals(reason, assertThrows(HumanTaskException.class, request).reason());
    }

    private List<Ulid> listed(CallerAuthority by, boolean mine, HumanTaskStatus status) {
        return service.list(by, mine, status, FIRST).items().stream().map(RetainedHumanTask::id).toList();
    }

    @Test
    void peopleSeeTheTasksTheyHoldAndRoutersSeeAll() {
        assertEquals(List.of(alices.id()), listed(caller(ALICE, DECIDE), false, null));
        assertEquals(List.of(alices.id()), listed(caller(ALICE, DECIDE), true, HumanTaskStatus.IN_PROGRESS));
        assertEquals(List.of(), listed(caller(ALICE, DECIDE), false, HumanTaskStatus.OPEN));
        assertEquals(List.of(), listed(caller(BOB, DECIDE), false, null));
        for (String wide : List.of(ROUTE, CANCEL)) {
            assertEquals(List.of(alices.id(), carols.id(), open.id()), listed(caller(CAROL, wide), false, null));
            assertEquals(List.of(carols.id()), listed(caller(CAROL, wide), true, null));
            assertEquals(List.of(open.id()), listed(caller(CAROL, wide), false, HumanTaskStatus.OPEN));
        }
        CallerAuthority elsewhere = caller("other", ALICE, Clock.systemUTC(), Instant.now().plusSeconds(60), ROUTE, DECIDE);
        assertEquals(List.of(), listed(elsewhere, false, null));
        refused(Reason.NOT_FOUND, () -> service.get(elsewhere, alices.id()));
        refused(Reason.NOT_FOUND, () -> service.history(elsewhere, alices.id(), FIRST));
    }

    /** A task that exists and one that does not look the same to someone who may not see it. */
    @Test
    void aTaskTheCallerMayNotSeeIsNotFound() {
        CallerAuthority alice = caller(ALICE, DECIDE);
        for (Ulid task : List.of(carols.id(), open.id(), id())) {
            assertEquals("no such human task",
                    assertThrows(HumanTaskException.class, () -> service.get(alice, task)).getMessage());
            refused(Reason.NOT_FOUND, () -> service.history(alice, task, FIRST));
        }
        assertEquals(alices, service.get(alice, alices.id()).task());
    }

    @Test
    void aDecisionIsShownWithItsTask() throws Exception {
        RetainedHumanTask task = database.open(BOB, Step.approved().assignedTo(ALICE));
        CallerAuthority alice = caller(ALICE, DECIDE);
        assertNull(service.get(alice, task.id()).decision());
        var receipt = service.decide(alice, task.id(), id(), 0, HumanDecision.Outcome.REJECT, "too expensive");
        HumanTaskService.Detail detail = service.get(alice, task.id());
        assertEquals("too expensive", detail.decision().content());
        assertEquals(ALICE, detail.decision().actor());
        assertEquals(receipt.occurredAt(), detail.decidedAt());
        assertFalse(detail.toString().contains("too expensive"));
        // The rest of the class expects three tasks.
        database.damage("update human.task set tenant = 'done' where task_id = ?", task.id().value());
    }

    @Test
    void listsAndHistoriesArePagedInOrder() throws Exception {
        CallerAuthority carol = caller(CAROL, ROUTE);
        List<Ulid> seen = new ArrayList<>();
        String next = null;
        do {
            var page = service.list(carol, false, null, PageRequest.of(next, 2));
            page.items().forEach(task -> seen.add(task.id()));
            next = page.next();
        } while (next != null);
        assertEquals(List.of(alices.id(), carols.id(), open.id()), seen);

        for (int version = 0; version < 3; version++) {
            service.change(carol, carols.id(), id(), version, Kind.REASSIGN, version % 2 == 0 ? "alice" : "carol", null);
        }
        service.change(carol, carols.id(), id(), 3, Kind.REASSIGN, "carol", null);
        var first = service.history(carol, carols.id(), PageRequest.of(null, 3));
        var second = service.history(carol, carols.id(), PageRequest.of(first.next(), 3));
        assertEquals(List.of(0L, 1L, 2L), first.items().stream().map(HumanTaskTransition::version).toList());
        assertEquals(List.of(3L, 4L), second.items().stream().map(HumanTaskTransition::version).toList());
        assertNull(second.next());
        refused(Reason.INVALID, () -> service.list(carol, false, null, PageRequest.of("not-an-id", 2)));
        refused(Reason.INVALID, () -> service.history(carol, carols.id(), PageRequest.of("x", 2)));
    }

    @Test
    void readingNeedsAPersonAScopeAndAWorkingPolicy() {
        for (CallerAuthority nobody : List.of(caller(ALICE), caller(ALICE, "tasks:act"),
                caller(new Subject(SubjectKind.AGENT, "alice"), DECIDE, ROUTE),
                CallerAuthority.unverified(new CallerContext(TENANT, ALICE, Set.of(ROUTE)), Clock.systemUTC()))) {
            refused(Reason.DENIED, () -> service.list(nobody, false, null, FIRST));
            refused(Reason.DENIED, () -> service.get(nobody, alices.id()));
            refused(Reason.DENIED, () -> service.history(nobody, alices.id(), FIRST));
        }
        HumanTaskService broken = database.service(request -> new Decision("test", DecisionOutcome.ERROR, "down",
                new PolicyRef("test", "1"), Instant.now()));
        refused(Reason.UNAVAILABLE, () -> broken.list(caller(ALICE, DECIDE), false, null, FIRST));
        refused(Reason.UNAVAILABLE, () -> broken.get(caller(ALICE, DECIDE), alices.id()));
    }
}
