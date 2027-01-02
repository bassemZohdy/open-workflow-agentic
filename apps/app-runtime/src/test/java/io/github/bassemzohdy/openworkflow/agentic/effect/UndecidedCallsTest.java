package io.github.bassemzohdy.openworkflow.agentic.effect;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanQuarkusProcessRunner;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** A step that a crash would repeat without anybody knowing keeps the application from starting. */
class UndecidedCallsTest {

    @Test
    void theApplicationDoesNotStartAndNamesTheSteps() throws Exception {
        String printed = HumanQuarkusProcessRunner.run(UndecidedCallsPhase.class.getName() + "#start", Map.of(), 1);
        assertFalse(printed.contains(UndecidedCallsPhase.STARTED), printed);
        assertTrue(printed.contains("Approve them with agentic.effects.calls, or list them in agentic.effects.repeatable"), printed);
        assertTrue(printed.contains("effect-test/order:1.0.0 do/"), printed);
        assertFalse(printed.contains("agentic/research-and-approve:0.1.0 do/0/runAgent"), "the examples are listed\n" + printed);
    }
}
