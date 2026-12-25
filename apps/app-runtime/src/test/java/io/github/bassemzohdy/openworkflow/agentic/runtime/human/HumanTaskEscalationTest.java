package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Questions that nobody answers, with the sweep on its real schedule. Nothing in the test escalates or closes a task. */
@QuarkusTest
@TestProfile(HumanTaskEscalationTest.Profile.class)
@QuarkusTestResource(value = FakeIdpResource.class, restrictToAnnotatedClass = true)
class HumanTaskEscalationTest extends HumanWorkflowSupport {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = new HashMap<>(Map.of("agentic.human.sweep-cron", "* * * * * ?",
                    "quarkus.db-scheduler.polling-interval", "PT0.2S"));
            for (String name : List.of("escalating", "expiring")) {
                settings.putAll(step(name, "human-" + name + "-" + UUID.randomUUID(), APPROVAL, "do/0/approval", "alice"));
                settings.put("agentic.human.steps." + name + ".escalation-path", "bob,carol");
                settings.put("agentic.human.steps." + name + ".escalate-after", "PT2S");
            }
            settings.put("agentic.human.steps.expiring.due-in", "PT4S");
            return settings;
        }
    }

    @Inject HumanTaskSettings settings;

    /** The workflow notices nothing of it: it still waits for one decision, whoever makes it. */
    @Test
    void theNextPersonDecidesWhatTheFirstOneDidNot() throws Exception {
        String tenant = settings.steps().get("escalating").tenant();
        String instance = start(tenant, APPROVAL, Map.of());
        String task = task("carol", tenant, instance); // bob is first on the path, but it is his work
        as("carol", tenant, "human-task:decide").get("/human-tasks/" + task).then().statusCode(200)
                .body("task.version", equalTo(1)).body("escalationLevel", equalTo(2))
                .body("task.escalatesAt", nullValue());
        as("alice", tenant, "human-task:decide").get("/human-tasks/" + task).then().statusCode(404);
        decide("alice", tenant, task, id(), 1, "APPROVE").statusCode(403);
        decide("carol", tenant, task, id(), 1, "APPROVE").statusCode(200);
        assertEquals(InstanceStatus.COMPLETED, end(tenant, instance));
        assertEquals(List.of("APPROVE"), effects(tenant, instance));
        assertEquals(1, count("human.task where instance_id = ?", instance));
        assertEquals(List.of("OPENED alice", "ESCALATED carol", "APPROVED carol"), history(tenant, task));
    }

    @Test
    void whatNobodyDecidesExpiresInTheEnd() throws Exception {
        String tenant = settings.steps().get("expiring").tenant();
        String instance = start(tenant, APPROVAL, Map.of());
        until("the end of the task", () -> count("human.task where status = 'EXPIRED' and instance_id = ?", instance) == 1);
        String task = as("dave", tenant, "human-task:route").get("/human-tasks").then().statusCode(200).extract()
                .path("items[0].id");
        assertEquals(List.of("OPENED alice", "ESCALATED carol", "EXPIRED carol"), history(tenant, task));
        decide("carol", tenant, task, id(), 1, "APPROVE").statusCode(409);
        assertEquals(InstanceStatus.WAITING, row(tenant, instance).status());
        cancelWorkflow(tenant, instance).statusCode(202);
        assertEquals(InstanceStatus.CANCELLED, end(tenant, instance));
        assertEquals(List.of(), effects(tenant, instance));
    }

    private static List<String> history(String tenant, String task) throws Exception {
        return as("dave", tenant, "human-task:route").get("/human-tasks/" + task + "/history").then().statusCode(200)
                .extract().<List<Map<String, Object>>>path("items").stream()
                .map(entry -> entry.get("kind") + " " + entry.get("toAssignee")).toList();
    }
}
