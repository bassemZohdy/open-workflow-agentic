package io.github.bassemzohdy.openworkflow.agentic.runtime.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class RetryAfterTest {

    private static final Clock NOON = Clock.fixed(Instant.parse("2026-12-25T12:00:00Z"), ZoneOffset.UTC);

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            7                             | PT7S
            ' 7 '                         | PT7S
            0                             | PT0S
            99999999999999999999          | PT999999999S
            -3                            | PT0S
            1.5                           | PT0S
            soon                          | PT0S
            ''                            | PT0S
            Fri, 25 Dec 2026 12:01:30 GMT | PT1M30S
            Fri, 25 Dec 2026 11:59:59 GMT | PT0S
            """)
    void aNumberOrADate(String header, Duration expected) {
        assertEquals(expected, RetryAfter.of(header, NOON));
    }

    @Test
    void withoutTheHeaderThereIsNoPause() {
        assertEquals(Duration.ZERO, RetryAfter.of(null, NOON));
    }
}
