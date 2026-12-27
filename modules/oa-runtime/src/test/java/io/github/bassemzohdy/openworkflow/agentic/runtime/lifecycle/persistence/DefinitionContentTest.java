package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.serverlessworkflow.api.WorkflowFormat;
import io.serverlessworkflow.api.WorkflowReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class DefinitionContentTest {

    private static final String DEFINITION = """
            document: {dsl: '1.0.0', namespace: test, name: content, version: '1.0.0'}
            timeout: {after: {hours: 2}}
            do:
              - attempt:
                  try:
                    - first:
                        call: http
                        with: {method: post, endpoint: {uri: https://example.com/first}, headers: {a: '1', b: '2'}, body: {x: 1.0, y: [1, 2]}}
                  catch:
                    errors: {with: {status: 503}}
                    retry: {delay: {seconds: 1}, limit: {attempt: {count: 3}}}
              - both:
                  fork:
                    compete: false
                    branches:
                      - left: {set: {l: 1}}
                      - right: {wait: PT5M}
              - decide:
                  switch:
                    - many: {when: .x > 1, then: last}
                    - few: {then: end}
              - last:
                  listen: {to: {one: {with: {type: test.event}}}}
            """;

    private static DefinitionContent content(String yaml) throws IOException {
        return DefinitionContent.of(WorkflowReader.readWorkflowFromString(yaml, WorkflowFormat.YAML));
    }

    @Test
    void theFormatDoesNotCount() throws IOException {
        DefinitionContent content = content(DEFINITION);
        assertEquals(content, content("# A comment\n" + DEFINITION.replace("{a: '1', b: '2'}", "{b: \"2\", a: \"1\"}")));
        assertTrue(content.saysTheSameAs(content.json()));
        assertEquals(64, content.digest().length());
    }

    /** As if another version of the SDK had written it. */
    @Test
    void whoWroteTheRecordDoesNotCount() throws IOException {
        DefinitionContent content = content(DEFINITION);
        String other = content.json().replaceFirst("\\{", "{ ");
        assertNotEquals(content.json(), other);
        assertTrue(content.saysTheSameAs(other));
    }

    /** The last text has only half of a character. PostgreSQL would store a question mark for it. */
    @ParameterizedTest
    @ValueSource(strings = {"\\0", "\u00e9 \u2028", "\\ud83d"})
    void anyTextStaysTheSameInTheDatabase(String text) throws IOException {
        DefinitionContent content = content(DEFINITION.replace("status: 503", "status: 503, title: \"" + text + "\""));
        String stored = new String(content.json().getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
        assertEquals(content.json(), stored);
        assertTrue(content.saysTheSameAs(" " + stored));
        assertFalse(content.saysTheSameAs(content(DEFINITION).json()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"hours: 2|hours: 3", "/first|/other", "status: 503|status: 500", "count: 3|count: 4",
            "compete: false|compete: true", ".x > 1|.x > 2", "test.event|test.other", "first:|second:", "PT5M|PT6M", "[1, 2]|[2, 1]"})
    void anyOtherChangeCounts(String before, String after) throws IOException {
        String changed = DEFINITION.replace(before, after);
        assertNotEquals(DEFINITION, changed);
        assertFalse(content(changed).saysTheSameAs(content(DEFINITION).json()));
    }

    @Test
    void aRecordThatNobodyCanReadIsNotTheSame() throws IOException {
        assertFalse(content(DEFINITION).saysTheSameAs("{"));
        assertFalse(content(DEFINITION).saysTheSameAs("{}"));
    }
}
