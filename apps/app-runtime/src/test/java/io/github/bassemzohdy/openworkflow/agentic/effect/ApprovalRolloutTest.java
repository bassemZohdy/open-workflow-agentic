package io.github.bassemzohdy.openworkflow.agentic.effect;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun.Life;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun.Look;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A release that changes the approval of a call does not make a running workflow repeat it without its key (WP-302). */
class ApprovalRolloutTest {

    private static final String CHANGED = "do not have the approval that they had when it began: do/0/order/try/0/charge";

    @Test
    void aCallIsNeverRepeatedWithoutItsKey() throws Exception {
        Look onlyOnce = (database, known) -> assertEquals("1 1 1", EffectRestartTest.calls(database, "order", "charge"));
        List<String> printed = RestartRun.of(ApprovalRolloutPhase.class, new Life("callAndCrash", onlyOnce),
                new Life("withoutTheApproval", onlyOnce), new Life("withAnotherHeader", onlyOnce),
                new Life("withTheApproval", (database, known) -> {
                    assertEquals("2 1 1", EffectRestartTest.calls(database, "order", "charge"), "the same key again");
                    assertEquals("1 1 1", EffectRestartTest.calls(database, "order", "ship"));
                    assertEquals("2 2 2", EffectRestartTest.calls(database, "order", "gift"));
                }));
        for (int life = 0; life < printed.size(); life++) {
            assertEquals(life == 1 || life == 2, printed.get(life).contains(CHANGED), "life " + (life + 1) + "\n" + printed.get(life));
        }
    }
}
