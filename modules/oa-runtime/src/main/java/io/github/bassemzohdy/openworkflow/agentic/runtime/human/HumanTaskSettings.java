package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.github.bassemzohdy.openworkflow.agentic.contracts.agent.RiskTier;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanActionFacts.SeparationObligation;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Human tasks (docs/human-tasks.md). The steps are what the deployment has approved: which workflow wait needs a person,
 * who that is, and under which risk policy. With no steps no human task is ever opened.
 */
@ConfigMapping(prefix = "agentic.human")
public interface HumanTaskSettings {

    /** Classpath folder of the access policy for human tasks. */
    @WithDefault("policy/human-tasks")
    String policyFolder();

    /**
     * When tasks that are overdue or no longer waited for are closed, and tasks that nobody decided in time are escalated. A
     * task is unusable from its due time anyway.
     */
    @WithDefault("0 * * * * ?")
    String sweepCron();

    /** How often decisions are looked up that another replica recorded. One recorded by this process is found at once. */
    @WithDefault("PT2S")
    Duration wakeInterval();

    /** Approved human steps by name. */
    Map<String, Step> steps();

    /** What a rejection does to the workflow that asked. */
    enum Rejection {
        /** The workflow is cancelled in the name of the person who rejected. */
        STOP,
        /** The workflow goes on and gets the outcome. Its definition must tell a rejection from an approval. */
        CONTINUE
    }

    /** One approved human step of one tenant's workflow. */
    interface Step {

        String tenant();

        /** {@code namespace/name} of the workflow definition. */
        String definition();

        String definitionVersion();

        /** Where the workflow listens: the JSON pointer of the listen task, for example {@code do/1/approval}. */
        String position();

        String title();

        String instructions();

        RiskTier riskTier();

        /** Whether whoever started the work may act on the task. The default keeps them away from it. */
        @WithDefault("INITIATOR_MUST_NOT_ACT")
        SeparationObligation separation();

        /** The approved risk policy that this step's risk tier and separation come from. */
        String policyId();

        String policyVersion();

        /** User id of the person who gets the task. Without one the task opens unassigned. */
        Optional<String> assignee();

        /** User ids to escalate to, in order. */
        Optional<List<String>> escalationPath();

        /** How long somebody can have the task before it goes to the next one on the path. Without it only people escalate. */
        Optional<Duration> escalateAfter();

        /** How long people have. The workflow wait's own deadline applies when it is earlier. */
        @WithDefault("PT24H")
        Duration dueIn();

        @WithDefault("STOP")
        Rejection onRejection();
    }
}
