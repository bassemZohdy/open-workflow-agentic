package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxTaskClaim;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.HumanWakeRecovery;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.HumanWakeStage;
import java.time.Duration;
import javax.sql.DataSource;

/** Test process that stops abruptly right after it staged the wake-up of a recorded decision. */
public final class HumanWakeCrashWorker {

    static final int EXIT = 77;

    private HumanWakeCrashWorker() {
    }

    /** Arguments: the test database and the decision id. Everything else comes from the retained rows. */
    public static void main(String[] args) {
        DataSource source = HumanTaskDatabase.connectTo(args[0]);
        HumanWakeRecovery.Retained retained = new HumanWakeRecovery(source)
                .load(HumanTaskDatabase.TENANT, Ulid.parse(args[1])).orElseThrow();
        InboxTaskClaim claim = HumanWakeStageTest.leases(source)
                .acquire(retained.waitProfile().task(), "crash-owner", Duration.ofSeconds(5)).orElseThrow().claim();
        if (HumanWakeStageTest.stage(source, retained.decision(), retained.waitProfile(), claim)
                != HumanWakeStage.Result.STAGED) {
            throw new IllegalStateException("expected a new stage");
        }
        Runtime.getRuntime().halt(EXIT);
    }
}
