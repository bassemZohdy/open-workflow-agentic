package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.event.HumanDecisionWake;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.HumanWakeRegistrations;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.DelegationGrants;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.Reconciler;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.serverlessworkflow.impl.WorkflowApplication;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Real workflows that wait for people, over HTTP. Nothing in the test connects a workflow with its task or a decision with
 * its workflow. The regular pass comes only once a minute here, so everything has to happen at once and by itself.
 */
@QuarkusTest
@TestProfile(HumanTaskWorkflowTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class HumanTaskWorkflowTest extends HumanWorkflowSupport {

    private static final Subject BOB = new Subject(SubjectKind.USER, "bob");

    /** In one tenant a rejection stops the workflow. In the other one it is an answer like any other. */
    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            String strict = "human-strict-" + UUID.randomUUID();
            String lenient = "human-lenient-" + UUID.randomUUID();
            Map<String, String> settings = new HashMap<>(Map.of("agentic.human.sweep-cron", "off",
                    "agentic.human.wake-interval", "PT1M", "agentic.persistence.commit-timeout", "PT3S",
                    "agentic.human.steps.answer.on-rejection", "CONTINUE",
                    "agentic.human.steps.question.on-rejection", "CONTINUE"));
            settings.putAll(step("approval", strict, APPROVAL, "do/0/approval", "alice"));
            settings.putAll(step("answer", lenient, APPROVAL, "do/0/approval", "alice"));
            settings.putAll(step("question", lenient, QUESTIONS, "do/0/each/do/0/ask/try/0/question", "alice"));
            settings.putAll(step("strict-question", strict, QUESTIONS, "do/0/each/do/0/ask/try/0/question", "alice"));
            settings.putAll(step("first", strict, TWO_APPROVALS, "do/0/both/branch/0/first/do/0/ask", "alice"));
            settings.putAll(step("second", strict, TWO_APPROVALS, "do/0/both/branch/1/second/do/0/ask", "carol"));
            return settings;
        }
    }

    @Inject HumanTaskSettings settings;
    @Inject HumanTaskLifecycle lifecycle;
    @Inject Reconciler reconciler;
    @Inject DelegationGrants grants;
    @Inject WorkflowApplication application;

    private String strict() {
        return settings.steps().get("approval").tenant();
    }

    private String lenient() {
        return settings.steps().get("answer").tenant();
    }

    @Test
    void anApprovalLetsTheWorkflowGoOnOnce() throws Exception {
        String tenant = strict();
        String instance = start(tenant, APPROVAL, Map.of());
        String task = task("alice", tenant, instance);
        as("alice", tenant, "human-task:decide").get("/human-tasks/" + task).then().statusCode(200)
                .body("task.initiator.id", equalTo("bob")).body("task.title", equalTo("Approve the report"));

        decide("bob", tenant, task, "APPROVE").statusCode(403);
        decide("carol", tenant, task, "APPROVE").statusCode(403);
        // Whoever can publish events cannot answer for alice either.
        given().contentType("application/json").body(Map.of("type", HumanDecisionWake.TYPE)).post("/dev/lifecycle/events")
                .then().statusCode(202);
        assertEquals(InstanceStatus.WAITING, until("the wait", () -> {
            InstanceStatus status = row(tenant, instance).status();
            return status == InstanceStatus.RUNNING ? null : status;
        }));

        String decision = id();
        decide("alice", tenant, task, decision, "APPROVE").statusCode(200).body("replayed", equalTo(false));
        decide("alice", tenant, task, decision, "APPROVE").statusCode(200).body("replayed", equalTo(true));
        decide("alice", tenant, task, "REJECT").statusCode(409);
        assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));
        assertEquals(List.of("APPROVE"), effects(tenant, instance));
        assertEquals(1, count("human.task where instance_id = ?", instance));
        assertEquals(1, count("inbox.delivery where state = 'ACKNOWLEDGED' and instance_id = ?", instance));
    }

    @Test
    void aRejectionStopsTheWorkflowInTheNameOfThePerson() throws Exception {
        String tenant = strict();
        String instance = start(tenant, APPROVAL, Map.of());
        decide("alice", tenant, task("alice", tenant, instance), "REJECT").statusCode(200);
        assertEquals(InstanceStatus.CANCELLED, end(tenant, instance));
        assertEquals(List.of(), effects(tenant, instance));
        assertEquals(1, count("task.instance_event where reason = 'human.task.rejected' and actor_kind = 'USER' "
                + "and actor_id = 'alice' and instance_id = ?", instance));
    }

    /** The engine ends the step with a timeout error, which this workflow handles by asking again. */
    @Test
    void aRejectionAlsoStopsAWorkflowThatWouldAskAgain() throws Exception {
        String tenant = strict();
        String instance = start(tenant, QUESTIONS, Map.of("items", List.of("one"), "first", Map.of("one", "PT5M"),
                "later", "PT5M"));
        decide("alice", tenant, task("alice", tenant, instance), "REJECT").statusCode(200);
        assertEquals(InstanceStatus.CANCELLED, end(tenant, instance));
        anApprovalLetsTheWorkflowGoOnOnce(); // Time for a second question, which must not come.
        assertEquals(1, count("human.task where instance_id = ?", instance));
        assertEquals(List.of(), effects(tenant, instance));
    }

    @Test
    void aRejectionIsAnAnswerWhereTheApprovedStepSaysSo() throws Exception {
        String tenant = lenient();
        String instance = start(tenant, APPROVAL, Map.of());
        decide("alice", tenant, task("alice", tenant, instance), "REJECT").statusCode(200);
        assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));
        assertEquals(List.of("REJECT"), effects(tenant, instance));
    }

    @Test
    void aQuestionThatNobodyAnswersIsAskedAgain() throws Exception {
        String tenant = lenient();
        String instance = start(tenant, QUESTIONS, Map.of("items", List.of("one", "two"), "first",
                Map.of("one", "PT4S", "two", "PT5M"), "later", "PT5M"));
        String missed = task("alice", tenant, instance);
        String again = task("alice", tenant, instance, missed);
        decide("alice", tenant, missed, "APPROVE").statusCode(409);
        decide("alice", tenant, again, "APPROVE").statusCode(200);
        decide("alice", tenant, task("alice", tenant, instance, missed), "REJECT").statusCode(200);
        assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));
        assertEquals(List.of("one APPROVE", "two REJECT"), effects(tenant, instance));
        assertEquals(List.of(), listens(tenant, instance), "the engine itself never gives up the one that was missed");

        lifecycle.closeEnded();
        assertEquals(1, count("human.task where status = 'EXPIRED' and task_id = ?", missed));
        assertEquals(2, count("human.task where status = 'COMPLETED' and instance_id = ?", instance));
    }

    @Test
    void twoPeopleAnswerInParallelBranches() throws Exception {
        String tenant = strict();
        String instance = start(tenant, TWO_APPROVALS, Map.of());
        String first = task("alice", tenant, instance);
        String second = task("carol", tenant, instance);
        decide("alice", tenant, second, "APPROVE").statusCode(403);
        atTheSameTime(List.of(() -> decide("alice", tenant, first, "APPROVE").statusCode(200),
                () -> decide("carol", tenant, second, "APPROVE").statusCode(200)));
        assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));
        assertEquals(List.of("first APPROVE", "second APPROVE"), effects(tenant, instance).stream().sorted().toList());

        // The other branch has long ended when the second person answers.
        String slow = start(tenant, TWO_APPROVALS, Map.of());
        String later = task("carol", tenant, slow);
        decide("alice", tenant, task("alice", tenant, slow), "APPROVE").statusCode(200);
        until("the first branch", () -> effects(tenant, slow).equals(List.of("first APPROVE")));
        assertEquals(InstanceStatus.RUNNING, row(tenant, slow).status());
        decide("carol", tenant, later, "APPROVE").statusCode(200);
        assertEquals(InstanceStatus.COMPLETED, end(tenant, slow));
        assertEquals(List.of("first APPROVE", "second APPROVE"), effects(tenant, slow));

        // One no is enough to stop all branches. Then the other person's task is of no use any more.
        String stopped = start(tenant, TWO_APPROVALS, Map.of());
        String open = task("alice", tenant, stopped);
        decide("carol", tenant, task("carol", tenant, stopped), "REJECT").statusCode(200);
        assertEquals(InstanceStatus.CANCELLED, end(tenant, stopped));
        decide("alice", tenant, open, "APPROVE").statusCode(409);
        lifecycle.closeEnded();
        assertEquals(1, count("human.task where status = 'CANCELLED' and task_id = ?", open));
        assertEquals(List.of(), effects(tenant, stopped));
    }

    @Test
    void aWithdrawnTaskWakesNothing() throws Exception {
        String tenant = strict();
        String instance = start(tenant, APPROVAL, Map.of());
        String task = task("alice", tenant, instance);
        as("bob", tenant, "human-task:cancel").body(Map.of("requestId", id(), "expectedVersion", 0, "action", "CANCEL"))
                .post("/human-tasks/" + task + "/actions").then().statusCode(200).body("status", equalTo("CANCELLED"));
        anApprovalLetsTheWorkflowGoOnOnce(); // Another workflow is served in the meantime.
        assertEquals(InstanceStatus.WAITING, row(tenant, instance).status());
        cancelWorkflow(tenant, instance).statusCode(202);
        assertEquals(InstanceStatus.CANCELLED, end(tenant, instance));
        assertEquals(List.of(), effects(tenant, instance));
    }

    @Test
    void aStepThatNobodyApprovedAsksNobody() throws Exception {
        String tenant = "human-unknown-" + UUID.randomUUID();
        String instance = start(tenant, APPROVAL, Map.of());
        until("the wait", () -> row(tenant, instance).status() == InstanceStatus.WAITING);
        anApprovalLetsTheWorkflowGoOnOnce();
        assertEquals(0, count("human.task where instance_id = ?", instance));
        assertEquals(0, count("inbox.delivery where instance_id = ?", instance));
        assertEquals(InstanceStatus.WAITING, row(tenant, instance).status());
        cancelWorkflow(tenant, instance).statusCode(202);
        assertEquals(InstanceStatus.CANCELLED, end(tenant, instance));

        // Nor does it hold what the engine leaves behind each time.
        String repeated = start(tenant, QUESTIONS, Map.of("items", List.of("one"), "first", Map.of("one", "PT4S"), "later",
                "PT5M"));
        until("the first time", () -> listens(tenant, repeated).equals(List.of(1)));
        until("only the second time", () -> listens(tenant, repeated).equals(List.of(2)));
        assertEquals(0, count("human.task where instance_id = ?", repeated));
        cancelWorkflow(tenant, repeated).statusCode(202);
        assertEquals(InstanceStatus.CANCELLED, end(tenant, repeated));
        assertEquals(List.of(), listens(tenant, repeated));
    }

    /** The iterations of the steps of this workflow whose listen is still held. */
    private List<Integer> listens(String tenant, String instance) {
        String engine = row(tenant, instance).engineInstanceId();
        return ((HumanWakeRegistrations) application.eventConsumer()).listening().stream()
                .filter(step -> step.workflow().instanceData().id().equals(engine)).map(step -> step.task().iteration())
                .sorted().toList();
    }

    /** An approval does not replace the authority that a workflow runs under. A rejection needs none to stop it. */
    @Test
    void anApprovalWaitsUntilTheAuthorityOfItsWorkflowIsRenewed() throws Exception {
        String tenant = strict();
        Ulid withdrawn = grant(tenant);
        String approved = start(tenant, APPROVAL, Map.of(), withdrawn);
        String rejected = start(tenant, APPROVAL, Map.of(), withdrawn);
        String task = task("alice", tenant, approved);
        String other = task("alice", tenant, rejected);
        grants.revoke(withdrawn, BOB, "withdrawn", null);
        decide("alice", tenant, task, "APPROVE").statusCode(200);
        decide("alice", tenant, other, "REJECT").statusCode(200);
        assertEquals(InstanceStatus.CANCELLED, end(tenant, rejected));
        TimeUnit.SECONDS.sleep(1);
        assertEquals(InstanceStatus.WAITING, row(tenant, approved).status());
        assertEquals(List.of(), effects(tenant, approved));

        long renewed = System.nanoTime();
        as("bob", tenant, "oa.operate").body(Map.of("delegationGrantId", grant(tenant).value()))
                .post("/instances/" + approved + "/reauthorize").then().statusCode(200);
        assertEquals(InstanceStatus.COMPLETED, end(tenant, approved));
        assertTrue(System.nanoTime() - renewed < TimeUnit.SECONDS.toNanos(10), "it does not wait for the regular pass");
        assertEquals(List.of("APPROVE"), effects(tenant, approved));
        assertEquals(List.of(), effects(tenant, rejected));
    }

    private Ulid grant(String tenant) {
        return grants.grant(tenant, BOB, BOB, new Subject(SubjectKind.AGENT, "research-agent"), Set.of("cases:read"),
                Instant.now().plusSeconds(3_600), null).id();
    }

    @Test
    void aWorkflowThatIsCancelledWhileItsDecisionArrivesEndsInOneWayOrTheOther() throws Exception {
        String tenant = strict();
        for (int pause = 0; pause < 150; pause += 6) {
            String instance = start(tenant, APPROVAL, Map.of());
            decide("alice", tenant, task("alice", tenant, instance), "APPROVE").statusCode(200);
            TimeUnit.MILLISECONDS.sleep(pause);
            int cancel = cancelWorkflow(tenant, instance).extract().statusCode();
            InstanceStatus end = end(tenant, instance);
            List<String> effects = effects(tenant, instance);
            assertTrue(end == InstanceStatus.COMPLETED ? effects.equals(List.of("APPROVE"))
                    : cancel == 202 && (effects.isEmpty() || effects.equals(List.of("APPROVE"))), end + " " + effects);
        }
        given().get("/q/health/ready").then().statusCode(200);
        anApprovalLetsTheWorkflowGoOnOnce();
    }

    /** Every workflow gets its own answer, and one that is cancelled at the same moment ends in one way or the other. */
    @Test
    void manyDecisionsAndCancellationsAtTheSameTime() throws Exception {
        String tenant = lenient();
        int workflows = 40;
        List<String> started = new ArrayList<>();
        List<String> tasks = new ArrayList<>();
        for (int i = 0; i < workflows; i++) {
            started.add(start(tenant, APPROVAL, Map.of()));
        }
        for (String instance : started) {
            tasks.add(task("alice", tenant, instance));
        }
        List<Callable<?>> work = new ArrayList<>();
        List<String> putOff = new CopyOnWriteArrayList<>();
        for (int i = 0; i < workflows; i++) {
            String instance = started.get(i);
            String task = tasks.get(i);
            String outcome = i % 2 == 0 ? "APPROVE" : "REJECT";
            boolean cancelled = i % 4 < 2;
            work.add(() -> {
                int status = decide("alice", tenant, task, outcome).extract().statusCode();
                assertTrue(status == 200 || cancelled && status == 409, "status " + status);
                return status;
            });
            if (cancelled) {
                work.add(() -> cancelWorkflow(tenant, instance).extract().path("note") != null && putOff.add(instance));
            }
        }
        atTheSameTime(work);
        // The platform changes four workflows at a time and leaves the rest to the reconciler, which is off in tests.
        putOff.forEach(instance -> assertEquals(0, reconciler.recover(tenant, instance).count("busy")));
        int completed = 0;
        for (int i = 0; i < workflows; i++) {
            InstanceStatus end = end(tenant, started.get(i));
            List<String> effects = effects(tenant, started.get(i));
            String outcome = i % 2 == 0 ? "APPROVE" : "REJECT";
            if (end == InstanceStatus.COMPLETED) {
                completed++;
                assertEquals(List.of(outcome), effects);
            } else {
                assertEquals(InstanceStatus.CANCELLED, end);
                assertTrue(i % 4 < 2, "cancelled without a request");
                assertTrue(effects.isEmpty() || effects.equals(List.of(outcome)), "effects " + effects);
            }
        }
        given().get("/q/health/ready").then().statusCode(200);
        assertNotEquals(0, completed);
    }

    private static void atTheSameTime(List<Callable<?>> work) throws Exception {
        var go = new CountDownLatch(1);
        try (var people = Executors.newFixedThreadPool(Math.min(work.size(), 16))) {
            List<Future<?>> done = new ArrayList<>();
            for (Callable<?> one : work) {
                done.add(people.submit(() -> {
                    go.await();
                    return one.call();
                }));
            }
            go.countDown();
            for (Future<?> one : done) {
                one.get();
            }
        }
    }
}
