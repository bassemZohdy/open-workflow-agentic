package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanDecision;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditTrail;
import java.sql.Connection;
import java.time.Clock;
import javax.sql.DataSource;

/** Test process that stops abruptly between the commit of ALICE's decision and its reply. */
public final class HumanDecisionCrashWorker {

    static final int EXIT = 77;
    static final String COMMENT = "decided before the crash";

    private HumanDecisionCrashWorker() {
    }

    /** Arguments: the test database, the task and the decision id. */
    public static void main(String[] args) throws Exception {
        DataSource database = HumanTaskDatabase.connectTo(args[0]);
        DataSource crashing = HumanTaskDatabase.afterCommit(database, () -> {
            try (Connection connection = database.getConnection(); var select = connection.prepareStatement(
                    "select 1 from human.decision where decision_id = ?")) {
                select.setString(1, args[2]);
                if (select.executeQuery().next()) {
                    Runtime.getRuntime().halt(EXIT);
                }
            }
        });
        HumanTaskDatabase.service(crashing, HumanTaskDatabase.shippedPolicy(), new AuditTrail(database), Clock.systemUTC())
                .decide(HumanTaskDatabase.caller(HumanTaskDatabase.ALICE, HumanTaskDatabase.DECIDE), Ulid.parse(args[1]),
                        Ulid.parse(args[2]), 0, HumanDecision.Outcome.APPROVE, COMMENT);
        throw new IllegalStateException("the decision was reported although the process should have stopped");
    }
}
