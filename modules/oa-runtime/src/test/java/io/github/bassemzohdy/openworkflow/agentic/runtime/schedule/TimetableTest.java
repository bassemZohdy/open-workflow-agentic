package io.github.bassemzohdy.openworkflow.agentic.runtime.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** When a schedule is due, whatever the moments are at which somebody looks. */
class TimetableTest {

    private static Timetable timetable(String cron, String zone) {
        return new Timetable(cron, ZoneId.of(zone));
    }

    /** Every planned time between these two moments, each found from the one before. */
    private static List<Instant> planned(Timetable timetable, Instant from, Instant to) {
        List<Instant> all = new ArrayList<>();
        for (Instant next = timetable.next(from).orElse(to); next.isBefore(to); next = timetable.next(next).orElse(to)) {
            all.add(next);
        }
        return all;
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "0 0 6 * *", "0 0 25 * * ?", "often", "0 0 6 31 2 ?",
            "* * * * * ?", "0/10 * * * * ?", "0,30 * * * * ?", "0-5 * * * * ?", "? * * * * ?"})
    void aTimetableThatNeverComesOrTooOftenIsRefused(String cron) {
        assertThrows(IllegalArgumentException.class, () -> timetable(cron, "UTC"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            // The clock is put back at 03:00 to 02:00. A time of day comes once, the first time; every hour is an hour.
            "0 30 2 * * ?    | Europe/Berlin        | 2026-10-24T12:00:00Z | 2026-10-25T00:30:00Z 2026-10-26T01:30:00Z",
            "0 0 0/1 * * ?   | Europe/Berlin        | 2026-10-24T23:30:00Z | 2026-10-25T00:00:00Z 2026-10-25T01:00:00Z 2026-10-25T02:00:00Z",
            // Half an hour, at 02:00 to 01:30.
            "0 45 1 * * ?    | Australia/Lord_Howe  | 2026-04-04T00:00:00Z | 2026-04-04T14:45:00Z 2026-04-05T15:15:00Z",
            // The clock is put forward at 02:00 to 03:00. There is no 02:30 on that day.
            "0 30 2 * * ?    | Europe/Berlin        | 2026-03-27T12:00:00Z | 2026-03-28T01:30:00Z 2026-03-30T00:30:00Z",
            "0 30 2 * * ?    | UTC                  | 2026-10-24T12:00:00Z | 2026-10-25T02:30:00Z 2026-10-26T02:30:00Z",
            "0 0 6 L * ?     | America/New_York     | 2026-02-01T00:00:00Z | 2026-02-28T11:00:00Z 2026-03-31T10:00:00Z",
            "15 0 6 ? * MON-FRI | Asia/Kolkata      | 2026-12-25T00:00:00Z | 2026-12-25T00:30:15Z 2026-12-28T00:30:15Z"})
    void theTimesAreMeantInTheZoneOfTheTimetable(String cron, String zone, Instant from, String expected) {
        Timetable timetable = timetable(cron, zone);
        List<Instant> next = new ArrayList<>();
        Instant at = from;
        for (int i = expected.split(" ").length; i > 0; i--) {
            at = timetable.next(at).orElseThrow();
            next.add(at);
        }
        assertEquals(expected, String.join(" ", next.stream().map(Instant::toString).toList()));
    }

    /** Also if somebody looks in the middle of the hour that comes twice, or has not looked for days. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"Europe/Berlin | 2026-10-25T01:00:00Z", "Europe/Berlin | 2026-03-29T01:00:00Z",
            "America/New_York | 2026-11-01T06:00:00Z", "Australia/Lord_Howe | 2026-04-04T15:00:00Z", "UTC | 2026-10-25T01:00:00Z"})
    void everyPlannedTimeIsDueOnceWheneverSomebodyLooks(String zone, Instant change) {
        Random random = new Random(20261225);
        for (String cron : List.of("0 30 2 * * ?", "0 45 1 * * ?", "0 0 2 * * ?", "0 0 * * * ?", "0 0/20 2 * * ?", "0 30 */2 * * ?",
                "0 15,45 1-2 * * ?", "7 0/5 * * * ?")) {
            Timetable timetable = timetable(cron, zone);
            for (int round = 0; round < 10; round++) {
                boolean often = round == 0;
                Instant from = change.minus(Duration.ofHours(often ? 3 : 40));
                Instant to = change.plus(Duration.ofHours(often ? 3 : 40));
                List<Instant> planned = planned(timetable, from, to);
                int seen = 0;
                for (Instant since = from; since.isBefore(to); ) {
                    Instant now = since.plusSeconds(1 + random.nextInt(often ? 120 : 20_000));
                    now = now.isBefore(to) ? now : to.minusMillis(1);
                    Optional<Timetable.Due> due = timetable.due(since, now);
                    if (due.isPresent()) {
                        assertEquals(planned.get(seen), due.get().first(), cron + " after " + since);
                        seen += due.get().missed() + 1;
                        assertEquals(planned.get(seen - 1), due.get().latest(), cron + " by " + now);
                    }
                    since = now.equals(to.minusMillis(1)) ? to : now;
                }
                assertEquals(planned.size(), seen, cron);
            }
        }
    }

    @Test
    void aTimeIsDueFromTheVeryMomentOn() {
        Timetable timetable = timetable("0 0 6 * * ?", "UTC");
        Instant six = Instant.parse("2026-12-25T06:00:00Z");
        assertEquals(Optional.empty(), timetable.due(six.minusSeconds(60), six.minusMillis(1)));
        assertEquals(Optional.of(new Timetable.Due(six, six, 0)), timetable.due(six.minusSeconds(60), six));
        assertEquals(Optional.empty(), timetable.due(six, six.plusSeconds(60)));
        assertEquals(Optional.of(new Timetable.Due(six, six.plus(Duration.ofDays(3)), 3)),
                timetable.due(six.minusSeconds(1), six.plus(Duration.ofDays(4)).minusMillis(1)));
    }

    /** It must not keep the application from starting next year. */
    @Test
    void aTimetableCanHaveAnEnd() {
        Timetable timetable = timetable("0 0 6 25 12 ? 2020", "UTC");
        Instant only = Instant.parse("2020-12-25T06:00:00Z");
        assertEquals(Optional.of(only), timetable.next(only.minusSeconds(1)));
        assertEquals(Optional.empty(), timetable.next(only));
        assertEquals(Optional.of(new Timetable.Due(only, only, 0)), timetable.due(only.minusSeconds(1), Instant.now()));
    }
}
