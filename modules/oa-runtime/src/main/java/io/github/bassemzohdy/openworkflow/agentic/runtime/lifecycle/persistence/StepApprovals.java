package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import java.util.Map;

/**
 * What the deployment has approved for the steps of a definition, as far as a workflow relies on it until it ends
 * (docs/lifecycle.md, 9.21).
 */
public interface StepApprovals {

    /** @return by the position of the step, in words that only change if the approval means something else */
    Map<String, String> of(String definition, String version);
}
