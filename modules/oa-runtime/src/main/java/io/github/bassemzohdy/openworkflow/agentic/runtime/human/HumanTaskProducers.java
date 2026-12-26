package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditTrail;
import io.github.bassemzohdy.openworkflow.agentic.runtime.policy.CedarPolicyDecisionPoint;
import io.github.bassemzohdy.openworkflow.agentic.runtime.policy.ManifestPolicySnapshotSource;
import io.github.bassemzohdy.openworkflow.agentic.runtime.policy.Pep;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

/** Builds the enforcement point for human tasks and checks their settings before the application serves anything. */
@ApplicationScoped
public class HumanTaskProducers {

    /** A step that cannot be used stops the application, without building the native policy engine. */
    void validateSteps(@Observes StartupEvent event, HumanTaskSettings settings) {
        HumanTaskSteps.of(settings);
    }

    /**
     * A missing or changed policy folder leaves the engine unavailable, so every request is refused. Human tasks and
     * reads never use the safe-recovery rule.
     */
    @Produces
    @Singleton
    @HumanTaskPolicy
    public Pep humanTaskPep(AuditTrail audit, HumanTaskSettings settings) {
        CedarPolicyDecisionPoint engine = new CedarPolicyDecisionPoint();
        engine.refresh(ManifestPolicySnapshotSource.ofClasspath(Thread.currentThread().getContextClassLoader(),
                settings.policyFolder()));
        return new Pep(engine, audit);
    }
}
