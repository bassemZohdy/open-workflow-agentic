package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.restassured.response.ValidatableResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** For tests with real workflows that ask people, who find their tasks over HTTP and act on them. */
public abstract class HumanWorkflowSupport extends WorkflowApiSupport {

    static final String APPROVAL = "human-test/approval";
    static final String TWO_APPROVALS = "human-test/two-approvals";
    static final String QUESTIONS = "human-test/questions";

    /** The settings of an approved step of one of the test workflows. */
    public static Map<String, String> step(String name, String tenant, String definition, String position, String assignee) {
        Map<String, String> settings = new HashMap<>();
        Map.of("tenant", tenant, "definition", definition, "definition-version", "1.0.0", "position", position, "title",
                "Approve the report", "instructions", "Read it first.", "risk-tier", "HIGH", "policy-id", "risk-policy",
                "policy-version", "7", "assignee", assignee)
                .forEach((key, value) -> settings.put("agentic.human.steps." + name + "." + key, value));
        return settings;
    }

    /** The task that a person holds for this workflow, once it is there. The ones that are known already do not count. */
    public static String task(String person, String tenant, String instance, String... known) throws Exception {
        return until("a task of " + person + " for " + instance, () -> as(person, tenant, "human-task:decide")
                .get("/human-tasks?mine=true&status=IN_PROGRESS&limit=200").then().statusCode(200).extract()
                .<List<Map<String, Object>>>path("items").stream()
                .filter(item -> instance.equals(item.get("instanceId"))).map(item -> (String) item.get("id"))
                .filter(id -> !List.of(known).contains(id)).findFirst().orElse(null));
    }

    public static ValidatableResponse decide(String person, String tenant, String task, String outcome) throws Exception {
        return decide(person, tenant, task, id(), outcome);
    }

    public static ValidatableResponse decide(String person, String tenant, String task, String decision, String outcome)
            throws Exception {
        return decide(person, tenant, task, decision, 0, outcome);
    }

    public static ValidatableResponse decide(String person, String tenant, String task, String decision, long version,
                                             String outcome) throws Exception {
        return as(person, tenant, "human-task:decide").body(Map.of("decisionId", decision, "expectedVersion", version,
                "outcome", outcome)).post("/human-tasks/" + task + "/decision").then();
    }
}
