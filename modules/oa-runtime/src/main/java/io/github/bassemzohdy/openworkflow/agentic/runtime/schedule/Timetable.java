package io.github.bassemzohdy.openworkflow.agentic.runtime.schedule;

import com.cronutils.model.CronType;
import com.cronutils.model.definition.CronDefinitionBuilder;
import com.cronutils.model.time.ExecutionTime;
import com.cronutils.parser.CronParser;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Optional;

/**
 * The planned times of a schedule: a Quartz expression, and the time zone that it is meant in.
 *
 * <p>Where the clock is put back, an hour comes twice. A time of day that is planned once a day counts only the first time then.
 * If the clock is put forward, a time of day that does not exist that day is left out.
 */
final class Timetable {

    private static final CronParser PARSER = new CronParser(CronDefinitionBuilder.instanceDefinitionFor(CronType.QUARTZ));

    private final ExecutionTime times;
    private final ZoneId zone;

    /**
     * @param first  the first planned time that has come and has not been looked at
     * @param latest the last one, which is the one that starts a workflow
     * @param missed how many came before it
     */
    record Due(Instant first, Instant latest, int missed) {
    }

    /** @throws IllegalArgumentException the expression is not valid, never comes true, or could come more than once a minute */
    Timetable(String cron, ZoneId zone) {
        if (!cron.strip().split("\\s+")[0].matches("[0-5]?[0-9]")) {
            throw new IllegalArgumentException("the timetable needs a fixed second, so that it comes at most once a minute: " + cron);
        }
        this.times = ExecutionTime.forCron(PARSER.parse(cron).validate());
        this.zone = zone;
        ZonedDateTime now = ZonedDateTime.now(zone);
        if (times.nextExecution(now).isEmpty() && times.lastExecution(now).isEmpty()) {
            throw new IllegalArgumentException("the timetable has no time that ever comes: " + cron);
        }
    }

    /** The first planned time after this moment; empty if there is none any more. */
    Optional<Instant> next(Instant after) {
        return first(after).map(ZonedDateTime::toInstant);
    }

    private Optional<ZonedDateTime> first(Instant after) {
        return times.nextExecution(after.atZone(zone)).flatMap(next -> isRepeated(next) ? times.nextExecution(next) : Optional.of(next));
    }

    /** Counted from the planned time before it, this one would not come: it is the same time of day again. */
    private boolean isRepeated(ZonedDateTime time) {
        return times.lastExecution(time).flatMap(times::nextExecution).filter(next -> !next.isEqual(time)).isPresent();
    }

    /** The planned times after {@code since} that have come by now. */
    Optional<Due> due(Instant since, Instant now) {
        ZonedDateTime first = first(since).orElse(null);
        ZonedDateTime latest = null;
        int missed = -1;
        for (ZonedDateTime next = first; next != null && !next.toInstant().isAfter(now); next = times.nextExecution(next).orElse(null)) {
            latest = next;
            missed++;
        }
        return latest == null ? Optional.empty() : Optional.of(new Due(first.toInstant(), latest.toInstant(), missed));
    }
}
