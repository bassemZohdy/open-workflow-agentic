package io.github.bassemzohdy.openworkflow.agentic.runtime.effect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.StepOccurrences.Around;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.StepOccurrences.Earlier;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Which steps have exactly one run of an earlier step to undo. */
class StepPlacesTest {

    private static Earlier earlier(String steps, String one, String other) {
        try {
            return StepPlaces.earlier(new ObjectMapper().readTree("{\"do\": [" + steps.replace('\'', '"') + "]}"), one, other);
        } catch (IOException invalid) {
            throw new IllegalStateException(invalid);
        }
    }

    @Test
    void theListsAroundOnlyTheEarlierStepAreKnown() {
        String steps = """
                {'round': {'for': {'each': 'x'}, 'do': [
                    {'group': {'do': [{'attempt': {'try': [{'a': {}}], 'catch': {}}}]}},
                    {'other': {'try': [{'c': {}}], 'catch': {'do': [{'b': {}}]}}}]}}""";
        assertEquals(new Earlier("do/0/round/do/0/group/do/0/attempt/try/0/a", 1, false,
                        List.of(new Around("do/0/round/do/0/group/do", ""), new Around("do/0/round/do/0/group/do/0/attempt/try", "try"))),
                earlier(steps, "do/0/round/do/0/group/do/0/attempt/try/0/a", "do/0/round/do/1/other/catch/do/0/b"));
        assertEquals(new Earlier("do/0/round/do/1/other/try/0/c", 1, true, List.of()),
                earlier(steps, "do/0/round/do/1/other/try/0/c", "do/0/round/do/1/other/catch/do/0/b"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "{'l': {'for': {}, 'do': [{'a': {}}]}}, {'b': {}} | do/0/l/do/0/a | do/1/b | loop",
            "{'f': {'fork': {'branches': [{'a': {}}, {'b': {}}]}}} | do/0/f/fork/branches/0/a | do/0/f/fork/branches/1/b | does not run after",
            "{'f': {'fork': {'branches': [{'a': {}}]}}}, {'b': {}} | do/0/f/fork/branches/0/a | do/1/b | parallel",
            "{'t': {'try': [{'x': {}}], 'catch': {'do': [{'a': {}}]}}}, {'b': {}} | do/0/t/catch/do/0/a | do/1/b | catch",
            "{'t': {'try': [{'b': {}}], 'catch': {'do': [{'a': {}}]}}} | do/0/t/catch/do/0/a | do/0/t/try/0/b | does not run after",
            "{'b': {}}, {'a': {}} | do/1/a | do/0/b | does not run after",
            "{'a': {}}, {'x': {'then': 'a'}}, {'b': {}} | do/0/a | do/2/b | leads back",
            "{'a': {}}, {'x': {'switch': [{'c': {'when': '1', 'then': 'a'}}]}}, {'b': {}} | do/0/a | do/2/b | leads back",
            "{'t': {'try': [{'a': {'then': 'a'}}], 'catch': {'do': [{'b': {}}]}}} | do/0/t/try/0/a | do/0/t/catch/do/0/b | leads back"})
    void otherPlacesAreRefused(String steps, String one, String other, String reason) {
        String refusal = assertThrows(IllegalArgumentException.class, () -> earlier(steps, one, other)).getMessage();
        assertTrue(refusal.contains(reason), refusal);
    }

    @Test
    void aStepThatLeadsForwardIsNoProblem() {
        assertEquals(0, earlier("{'a': {'then': 'b'}}, {'x': {}}, {'b': {'then': 'end'}}", "do/0/a", "do/2/b").shared());
    }
}
