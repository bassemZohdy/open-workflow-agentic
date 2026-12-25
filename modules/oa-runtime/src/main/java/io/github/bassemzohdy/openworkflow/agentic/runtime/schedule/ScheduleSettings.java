package io.github.bassemzohdy.openworkflow.agentic.runtime.schedule;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import java.util.Map;
import java.util.Optional;

/**
 * Workflows that start at fixed times (docs/lifecycle.md, section 13). The entries are what the deployment has approved.
 * Without one no workflow starts by itself, whatever its definition says.
 */
@ConfigMapping(prefix = "agentic.schedule")
public interface ScheduleSettings {

    /** When the planned times that have come are looked for. A workflow starts at the first such moment after its time. */
    @WithDefault("0 * * * * ?")
    String checkCron();

    /**
     * Approved starts by name. The name is part of what makes a planned time unique, so an entry with another name is another
     * schedule, whose times count from its first use.
     */
    Map<String, Start> starts();

    /** One timetable and the workflow that it starts. */
    interface Start {

        String tenant();

        /** {@code namespace/name} of the definition. */
        String definition();

        /** The version that runs. A change counts from the next planned time that has not started a workflow yet. */
        String version();

        /** The service in whose name the workflow runs. It has none of the rights that a user can delegate. */
        String owner();

        /** The planned times, as a Quartz expression with a fixed second: at most one a minute. */
        String cron();

        /** The time zone that the expression is meant in, for example {@code Europe/Berlin}. */
        @WithDefault("UTC")
        String zone();

        /** The input of the workflow, as the text of a JSON object. */
        @WithDefault("{}")
        String input();

        /** A field of the input that gets the planned time, for example {@code 2026-12-25T06:00:00Z}. */
        Optional<String> timeField();
    }
}
