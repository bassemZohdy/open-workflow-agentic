package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowHolders;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/** The two replicas of {@link HumanTaskFailoverTest}. They run at the same time, each in its own process, on one database. */
@QuarkusTest
@TestProfile(HumanFailoverProcessPhase.Profile.class)
@QuarkusTestResource(value = HumanFailoverProcessPhase.Idp.class, restrictToAnnotatedClass = true)
class HumanFailoverProcessPhase extends HumanWorkflowSupport {

    static final String DATABASE = "HUMAN_FAILOVER_DATABASE";
    /** Where the two leave notes for each other. */
    static final String NOTES = "HUMAN_FAILOVER_NOTES";
    static final String PORT = "HUMAN_FAILOVER_PORT";
    static final String IDP_PORT = "HUMAN_FAILOVER_IDP_PORT";
    /** The workflows send their effects to the replica that survives. */
    static final String SURVIVOR_PORT = "HUMAN_FAILOVER_SURVIVOR_PORT";
    private static final String TENANT = "human-failover";

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = new HashMap<>(Map.of("quarkus.datasource.jdbc.url", System.getenv(DATABASE),
                    "agentic.reconciler.enabled", "true", "agentic.reconciler.interval", "PT1S",
                    "agentic.reconciler.multi-replica", "true", "agentic.replicas.lease", "PT4S",
                    "agentic.human.sweep-cron", "off", "agentic.persistence.commit-timeout", "PT3S",
                    "quarkus.http.test-port", System.getenv(PORT)));
            settings.putAll(step("approval", TENANT, APPROVAL, "do/0/approval", "alice"));
            settings.putAll(step("question", TENANT, QUESTIONS, "do/0/each/do/0/ask/try/0/question", "alice"));
            return settings;
        }
    }

    public static class Idp extends FakeIdpResource {
        @Override
        protected int port() {
            return Integer.parseInt(System.getenv(IDP_PORT));
        }
    }

    @Inject WorkflowHolders holders;

    private static Path note(String name) {
        return Path.of(System.getenv(NOTES), name);
    }

    private static void leave(String name, Properties content) throws Exception {
        Path draft = note(name + ".draft");
        try (var out = Files.newOutputStream(draft)) {
            content.store(out, null);
        }
        Files.move(draft, note(name), StandardCopyOption.ATOMIC_MOVE);
    }

    private static Properties read(String name) throws Exception {
        until("the note " + name, java.time.Duration.ofSeconds(90), () -> Files.exists(note(name)));
        Properties content = new Properties();
        try (var in = Files.newInputStream(note(name))) {
            content.load(in);
        }
        return content;
    }

    private static String startHere(String definition, Map<String, Object> input) throws Exception {
        Map<String, Object> all = new HashMap<>(input);
        all.put("effectUrl", "http://localhost:" + System.getenv(SURVIVOR_PORT) + "/dev/lifecycle/effects");
        return as("bob", TENANT, "oa.operate").body(Map.of("definitionId", definition, "definitionVersion", "1.0.0",
                "idempotencyKey", id(), "input", all)).post("/instances").then().statusCode(202).extract().path("id");
    }

    private boolean isHeldHere(String instance) throws Exception {
        return count("task.instance where id = ? and holder = ?", instance, holders.id()) == 1;
    }

    /** Asks people, and is lost while their workflows wait. */
    @Test
    void askAndGetLost() throws Exception {
        leave("first", new Properties());
        read("second");
        Properties known = new Properties();
        known.put("elsewhere", startHere(APPROVAL, Map.of()));
        known.put("open", startHere(APPROVAL, Map.of()));
        known.put("timed", startHere(QUESTIONS, Map.of("items", List.of("one"), "first", Map.of("one", "PT12S"), "later", "PT5M")));
        for (String name : List.of("elsewhere", "open", "timed")) {
            known.put(name + ".task", task("alice", TENANT, known.getProperty(name)));
        }
        leave("asked", known);

        read("decided");
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, known.getProperty("elsewhere")));
        assertEquals(true, isHeldHere(known.getProperty("elsewhere")), "an answer to the other replica reaches the one that runs it");
        assertEquals(true, isHeldHere(known.getProperty("open")));
        assertEquals(true, isHeldHere(known.getProperty("timed")));
        leave("lost", new Properties());
        Runtime.getRuntime().halt(137);
        fail("the process must have ended");
    }

    /** Runs beside the other one, and goes on with its workflows when it is lost. */
    @Test
    void takeOver() throws Exception {
        leave("second", new Properties());
        Properties known = read("asked");
        String elsewhere = known.getProperty("elsewhere"), open = known.getProperty("open"), timed = known.getProperty("timed");
        decide("alice", TENANT, known.getProperty("elsewhere.task"), "APPROVE").statusCode(200);
        leave("decided", new Properties());
        read("lost");
        assertEquals(List.of("APPROVE"), effects(TENANT, elsewhere));

        // The answer comes before this replica has taken the workflow over, and is not lost.
        decide("alice", TENANT, known.getProperty("open.task"), "APPROVE").statusCode(200);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, open));
        assertEquals(true, isHeldHere(open));
        assertEquals(List.of("APPROVE"), effects(TENANT, open));
        assertEquals(1, count("human.task where instance_id = ?", open), "nobody was asked twice");

        // Nobody answers this one in time, so the workflow asks once more.
        String again = task("alice", TENANT, timed, known.getProperty("timed.task"));
        assertEquals(true, isHeldHere(timed));
        decide("alice", TENANT, again, "APPROVE").statusCode(200);
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, timed));
        assertEquals(List.of("one APPROVE"), effects(TENANT, timed));
        assertEquals(2, count("human.task where instance_id = ?", timed));

        for (String instance : List.of(elsewhere, open, timed)) {
            assertEquals(1, count("task.instance_event where instance_id = ? and from_status <> to_status "
                    + "and to_status in ('COMPLETED', 'FAILED', 'CANCELLED')", instance));
        }
        assertEquals(2, count("task.repair_event where kind = 'takeover' and outcome = 'restored'"));
        assertEquals(0, count("inbox.delivery where state = 'DISPATCHED'"), "every wake-up is acknowledged");
    }
}
