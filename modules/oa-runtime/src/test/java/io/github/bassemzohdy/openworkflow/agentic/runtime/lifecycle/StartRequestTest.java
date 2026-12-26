package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** A workflow gets the same input when it starts and when it goes on after a restart. */
class StartRequestTest {

    private static StartRequest request(Map<String, Object> input) {
        return new StartRequest("acme", new Subject(SubjectKind.USER, "alice"), new DefinitionRef("test/orders", "1.0.0"), input,
                "key-1");
    }

    @Test
    void theStoredInputIsTheInput() {
        Map<String, Object> input = Map.of("numbers", Arrays.asList(1, 2.5, -1.7976931348623157e308, 12345678901L, null), "text",
                "Infinity", "nested", Map.of("flag", true));
        assertEquals(input, Json.parse(request(input).canonicalInput()));
    }

    @Test
    void aNumberThatJsonDoesNotKnowIsRefused() {
        for (double number : new double[]{Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NaN}) {
            assertThrows(IllegalArgumentException.class, () -> request(Map.of("n", number)));
            assertThrows(IllegalArgumentException.class, () -> request(Map.of("list", List.of(1, Map.of("n", number)))));
        }
    }
}
