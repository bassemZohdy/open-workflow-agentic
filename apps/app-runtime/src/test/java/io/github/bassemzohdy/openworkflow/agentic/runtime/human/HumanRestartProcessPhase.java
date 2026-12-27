package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/**
 * The two lives of the application for {@link HumanTaskRestartTest}, each in its own process on the same database. The first
 * one ends in a crash.
 */
@QuarkusTest
@TestProfile(HumanRestartProcessPhase.Profile.class)
@QuarkusTestResource(value = HumanRestartProcessPhase.Idp.class, restrictToAnnotatedClass = true)
class HumanRestartProcessPhase extends HumanWorkflowSupport {

    static final String DATABASE = "HUMAN_RESTART_DATABASE";
    static final String MANIFEST = "HUMAN_RESTART_MANIFEST";
    /** The same for both, because a workflow keeps the address of its effects. */
    static final String PORT = "HUMAN_RESTART_PORT";
    static final String IDP_PORT = "HUMAN_RESTART_IDP_PORT";
    private static final String TENANT = "human-restart";
    private static final String ESCALATING = "human-restart-escalating";
    private static final int CROWD = 24;

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = new HashMap<>(Map.of("quarkus.datasource.jdbc.url", System.getenv(DATABASE),
                    "agentic.reconciler.enabled", "true", "agentic.reconciler.interval", "PT1S",
                    "agentic.human.sweep-cron", "off", "agentic.persistence.commit-timeout", "PT3S",
                    "agentic.human.steps.question.on-rejection", "CONTINUE"));
            settings.put("quarkus.http.test-port", System.getenv(PORT));
            settings.putAll(step("approval", TENANT, APPROVAL, "do/0/approval", "alice"));
            settings.putAll(step("question", TENANT, QUESTIONS, "do/0/each/do/0/ask/try/0/question", "alice"));
            settings.putAll(step("first", TENANT, TWO_APPROVALS, "do/0/both/branch/0/first/do/0/ask", "alice"));
            settings.putAll(step("second", TENANT, TWO_APPROVALS, "do/0/both/branch/1/second/do/0/ask", "carol"));
            settings.putAll(step("escalating", ESCALATING, APPROVAL, "do/0/approval", "alice"));
            settings.put("agentic.human.steps.escalating.escalation-path", "carol");
            settings.put("agentic.human.steps.escalating.escalate-after", "PT5S");
            return settings;
        }
    }

    /** The application of an earlier test class can still run in the process of the test, with its identity provider. */
    public static class Idp extends FakeIdpResource {
        @Override
        protected int port() {
            return Integer.parseInt(System.getenv(IDP_PORT));
        }
    }

    @Inject HumanTaskLifecycle lifecycle;

    private static Path manifest() {
        return Path.of(System.getenv(MANIFEST));
    }

    private void execute(String... statements) throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        }
    }

    private static String question(String first) throws Exception {
        return start(TENANT, QUESTIONS, Map.of("items", List.of("one"), "first", Map.of("one", first), "later", "PT5M"));
    }

    @Test
    void askAndCrash() throws Exception {
        Properties known = new Properties();
        String asked = question("PT5S");
        String missed = task("alice", TENANT, asked);

        String open = start(TENANT, APPROVAL, Map.of());
        known.put("open", open);
        known.put("open.task", task("alice", TENANT, open));

        String undecided = start(ESCALATING, APPROVAL, Map.of());
        known.put("undecided", undecided);
        known.put("undecided.task", task("alice", ESCALATING, undecided));

        String half = start(TENANT, TWO_APPROVALS, Map.of());
        decide("alice", TENANT, task("alice", TENANT, half), "APPROVE").statusCode(200);
        until("the first branch", () -> effects(TENANT, half).equals(List.of("first APPROVE")));
        known.put("half", half);
        known.put("half.task", task("carol", TENANT, half));

        // The database refuses what the platform does next with these decisions, so they are only recorded.
        String approved = start(TENANT, APPROVAL, Map.of());
        String rejected = start(TENANT, APPROVAL, Map.of());
        String approval = id();
        String tooLate = id();
        String noInTime = id();
        execute("create function human.test_refuse() returns trigger language plpgsql as "
                        + "$$ begin raise exception 'refused by the test'; end $$",
                "create trigger test_refuse before insert on human.wake_stage for each row when (new.decision_id in ('"
                        + String.join("', '", approval, tooLate, noInTime) + "')) execute function human.test_refuse()",
                "create trigger test_refuse before update on task.instance for each row when (new.id = '" + rejected
                        + "' and new.status = 'CANCEL_REQUESTED') execute function human.test_refuse()");
        decide("alice", TENANT, task("alice", TENANT, approved), approval, "APPROVE").statusCode(200);
        decide("alice", TENANT, task("alice", TENANT, rejected), "REJECT").statusCode(200);
        until("the attempt to deliver", () -> count("inbox.task_claim where instance_id = ?", approved) == 1);
        known.put("approved", approved);
        known.put("rejected", rejected);

        String again = task("alice", TENANT, asked, missed);
        known.put("asked", asked);
        known.put("asked.missed", missed);
        known.put("asked.task", again);

        List<String> crowd = new ArrayList<>();
        List<String> tasks = new ArrayList<>();
        for (int i = 0; i < CROWD; i++) {
            crowd.add(start(TENANT, APPROVAL, Map.of()));
        }
        for (String instance : crowd) {
            tasks.add(task("alice", TENANT, instance));
        }
        known.put("crowd", String.join(",", crowd));
        known.put("crowd.tasks", String.join(",", tasks));

        // The time of these questions runs out before the next start. Two of them are answered in time, without effect.
        String late = question("PT12S");
        String lateYes = question("PT12S");
        String lateNo = question("PT12S");
        known.put("late", late);
        known.put("late.missed", task("alice", TENANT, late));
        known.put("lateYes", lateYes);
        known.put("lateYes.answered", task("alice", TENANT, lateYes));
        known.put("lateNo", lateNo);
        decide("alice", TENANT, known.getProperty("lateYes.answered"), tooLate, "APPROVE").statusCode(200);
        decide("alice", TENANT, task("alice", TENANT, lateNo), noInTime, "REJECT").statusCode(200);
        // The same with a long time. HumanTaskRestartTest lets it run out.
        String unheard = id();
        String unheardNo = id();
        execute("create trigger test_refuse_these before insert on human.wake_stage for each row when (new.decision_id in ('"
                + unheard + "', '" + unheardNo + "')) execute function human.test_refuse()");
        String day = question("PT24H");
        String dayYes = question("PT24H");
        String dayNo = question("PT24H");
        known.put("day", day);
        known.put("day.missed", task("alice", TENANT, day));
        known.put("dayYes", dayYes);
        known.put("dayYes.answered", task("alice", TENANT, dayYes));
        known.put("dayNo", dayNo);
        decide("alice", TENANT, known.getProperty("dayYes.answered"), unheard, "APPROVE").statusCode(200);
        decide("alice", TENANT, task("alice", TENANT, dayNo), unheardNo, "REJECT").statusCode(200);
        try (var out = Files.newOutputStream(manifest())) {
            known.store(out, null);
        }

        // In the middle of many decisions: some are carried out, some on their way, some not yet made.
        try (ExecutorService people = Executors.newFixedThreadPool(4)) {
            tasks.forEach(task -> people.submit(() -> decide("alice", TENANT, task, "APPROVE")));
            until("the first ones", () -> count("task.instance where status = 'COMPLETED' and id = any (?)",
                    (Object) crowd.toArray(String[]::new)) >= 3);
            Runtime.getRuntime().halt(137);
        }
        fail("the process must have ended");
    }

    @Test
    void continueAfterTheCrash() throws Exception {
        Properties known = new Properties();
        try (var in = Files.newInputStream(manifest())) {
            known.load(in);
        }
        // Their time ran out while nobody was there to ask again. An approval has no effect then, but a rejection has.
        String late = known.getProperty("late");
        decide("alice", TENANT, task("alice", TENANT, late, known.getProperty("late.missed")), "APPROVE").statusCode(200);
        String lateYes = known.getProperty("lateYes");
        decide("alice", TENANT, task("alice", TENANT, lateYes, known.getProperty("lateYes.answered")), "APPROVE")
                .statusCode(200);
        String lateNo = known.getProperty("lateNo");
        assertEquals(InstanceStatus.CANCELLED, end(TENANT, lateNo));
        assertEquals(List.of(), effects(TENANT, lateNo));
        assertEquals(1, count("human.task where instance_id = ?", lateNo), "nobody is asked again after a rejection");

        // The step does not get its whole day again. The workflow asks once more, as it does when nobody answers.
        String day = known.getProperty("day");
        String dayYes = known.getProperty("dayYes");
        for (String instance : List.of(day, dayYes)) {
            String next = task("alice", TENANT, instance,
                    known.getProperty(instance.equals(day) ? "day.missed" : "dayYes.answered"));
            assertEquals(1, count("human.task where task_id = ? and due_at < clock_timestamp() + interval '6 minutes'", next));
            decide("alice", TENANT, next, "APPROVE").statusCode(200);
        }
        String dayNo = known.getProperty("dayNo");
        assertEquals(InstanceStatus.CANCELLED, end(TENANT, dayNo));
        assertEquals(List.of(), effects(TENANT, dayNo));
        assertEquals(1, count("human.task where instance_id = ?", dayNo), "nobody is asked again after a rejection");

        // Everybody else still has the same task.
        String open = known.getProperty("open");
        assertEquals(known.getProperty("open.task"), task("alice", TENANT, open));
        decide("alice", TENANT, known.getProperty("open.task"), "APPROVE").statusCode(200);
        // Nobody decided this one in time, and the time counts from before the crash.
        String undecided = known.getProperty("undecided");
        assertEquals(1, lifecycle.escalateUndecided());
        assertEquals(known.getProperty("undecided.task"), task("carol", ESCALATING, undecided));
        decide("alice", ESCALATING, known.getProperty("undecided.task"), id(), 1, "APPROVE").statusCode(403);
        decide("carol", ESCALATING, known.getProperty("undecided.task"), id(), 1, "APPROVE").statusCode(200);
        String half = known.getProperty("half");
        assertEquals(known.getProperty("half.task"), task("carol", TENANT, half));
        decide("carol", TENANT, known.getProperty("half.task"), "APPROVE").statusCode(200);
        String asked = known.getProperty("asked");
        assertEquals(known.getProperty("asked.task"), task("alice", TENANT, asked, known.getProperty("asked.missed")));
        decide("alice", TENANT, known.getProperty("asked.task"), "REJECT").statusCode(200);

        // A decision whose first delivery fails reaches its workflow with the next one.
        String unlucky = start(TENANT, APPROVAL, Map.of());
        String decision = id();
        execute("create sequence human.test_attempts", "create function human.test_refuse_once() returns trigger "
                        + "language plpgsql as $$ begin if nextval('human.test_attempts') = 1 then "
                        + "raise exception 'refused by the test'; end if; return new; end $$",
                "create trigger test_refuse_once before insert on human.wake_stage for each row when (new.decision_id = '"
                        + decision + "') execute function human.test_refuse_once()");
        decide("alice", TENANT, task("alice", TENANT, unlucky), decision, "APPROVE").statusCode(200);

        String[] crowd = known.getProperty("crowd").split(",");
        String[] tasks = known.getProperty("crowd.tasks").split(",");
        for (int i = 0; i < crowd.length; i++) {
            if (count("human.decision where task_id = ?", tasks[i]) == 0) {
                assertEquals(tasks[i], task("alice", TENANT, crowd[i]));
                decide("alice", TENANT, tasks[i], "APPROVE").statusCode(200);
            }
        }

        for (String instance : List.of(late, lateYes, day, dayYes)) {
            assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance));
            assertEquals(List.of("one APPROVE"), effects(TENANT, instance));
            assertEquals(2, count("human.task where instance_id = ?", instance));
        }
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, open));
        assertEquals(List.of("APPROVE"), effects(TENANT, open));
        assertEquals(InstanceStatus.COMPLETED, end(ESCALATING, undecided));
        assertEquals(List.of("APPROVE"), effects(ESCALATING, undecided));
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, half));
        assertEquals(List.of("second APPROVE"), effects(TENANT, half), "the first branch had ended before the crash");
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, asked));
        assertEquals(List.of("one REJECT"), effects(TENANT, asked));

        String approved = known.getProperty("approved");
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, approved));
        assertEquals(List.of("APPROVE"), effects(TENANT, approved));
        String rejected = known.getProperty("rejected");
        assertEquals(InstanceStatus.CANCELLED, end(TENANT, rejected));
        assertEquals(List.of(), effects(TENANT, rejected));
        assertEquals(1, count("task.instance_event where reason = 'human.task.rejected' and actor_id = 'alice' "
                + "and instance_id = ?", rejected));

        for (int i = 0; i < crowd.length; i++) {
            assertEquals(InstanceStatus.COMPLETED, end(TENANT, crowd[i]));
            assertTrue(effects(TENANT, crowd[i]).size() <= 1);
            assertEquals(1, count("human.task where instance_id = ?", crowd[i]), "nobody was asked twice");
        }
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, unlucky));
        assertEquals(List.of("APPROVE"), effects(TENANT, unlucky));

        assertEquals(0, count("inbox.delivery where state = 'DISPATCHED'"), "every wake-up is acknowledged");
        lifecycle.closeEnded();
        assertEquals(0, count("human.task where status not in ('COMPLETED', 'EXPIRED')"));
        assertEquals(3, count("human.task where status = 'EXPIRED'"), "only those that nobody answered in time");
    }
}
