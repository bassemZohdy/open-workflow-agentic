package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.serverlessworkflow.api.WorkflowFormat;
import io.serverlessworkflow.api.WorkflowReader;
import io.serverlessworkflow.api.types.Workflow;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class WorkflowTimeLimitTest {

    private static Workflow workflow(String more) throws Exception {
        return WorkflowReader.readWorkflowFromString("""
                document: { dsl: '1.0.0', namespace: test, name: limited, version: '1.0.0' }
                %s
                do:
                  - work: { set: { result: done }, timeout: { after: PT7S } }
                """.formatted(more), WorkflowFormat.YAML);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "timeout: { after: { days: 1, hours: 2, minutes: 3, seconds: 4, milliseconds: 5 } } | PT26H3M4.005S",
            "timeout: { after: PT90M } | PT90M",
            "timeout: { after: { milliseconds: 1 } } | PT0.001S",
            "timeout: { after: { days: 36500 } } | PT876000H"})
    void aLimitIsWrittenInTheDefinition(String timeout, Duration expected) throws Exception {
        assertEquals(Optional.of(expected), WorkflowTimeLimit.of(workflow(timeout)));
    }

    @Test
    void aLimitCanHaveAName() throws Exception {
        String named = "use: { timeouts: { short: { after: PT5S }, long: { after: { hours: 3 } } } }\ntimeout: ";
        assertEquals(Optional.of(Duration.ofHours(3)), WorkflowTimeLimit.of(workflow(named + "long")));
        for (String unknown : new String[] {named + "none", "timeout: long", "use: { errors: { } }\ntimeout: long"}) {
            Workflow workflow = workflow(unknown);
            assertTrue(assertThrows(IllegalArgumentException.class, () -> WorkflowTimeLimit.of(workflow), unknown).getMessage()
                    .endsWith("is not defined"));
        }
    }

    @Test
    void withoutALimitOfItsOwnAWorkflowHasNone() throws Exception {
        assertEquals(Optional.empty(), WorkflowTimeLimit.of(workflow("")), "the one of a step does not count");
        assertEquals(Optional.empty(), WorkflowTimeLimit.of(workflow("use: { timeouts: { short: { after: PT5S } } }")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "timeout: { after: '${ .limit }' } | fixed time", "timeout: { after: P1Y } | not a duration",
            "timeout: { after: { seconds: 0 } } | between",
            "timeout: { after: { seconds: -5 } } | between", "timeout: { after: PT0.0009S } | between",
            "timeout: { after: { days: 36500, milliseconds: 1 } } | between", "timeout: { after: PT9223372036854775807S } | between"})
    void aLimitThatCannotHoldIsRefused(String timeout, String why) throws Exception {
        Workflow workflow = workflow(timeout);
        String message = assertThrows(IllegalArgumentException.class, () -> WorkflowTimeLimit.of(workflow)).getMessage();
        assertTrue(message.contains(why), message);
    }
}
