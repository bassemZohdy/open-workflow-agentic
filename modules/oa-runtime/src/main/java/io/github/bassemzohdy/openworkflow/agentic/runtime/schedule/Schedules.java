package io.github.bassemzohdy.openworkflow.agentic.runtime.schedule;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.github.bassemzohdy.openworkflow.agentic.contracts.common.CanonicalEncoder;
import io.github.bassemzohdy.openworkflow.agentic.contracts.common.Checks;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DefinitionRef;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceService;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartRequest;
import io.github.bassemzohdy.openworkflow.agentic.runtime.schedule.ScheduleStore.Key;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** The schedules that the deployment has approved, checked. They are read once, so they hold for the life of the process. */
final class Schedules {

    private static final int MOST = 256;
    private static final ObjectMapper JSON = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    /**
     * @param owner     the service in whose name the workflow runs
     * @param timeField the field of the input that gets the planned time, or null
     * @param hash      identifies all settings of the entry, for the audit trail
     */
    record Schedule(Key key, DefinitionRef definition, Subject owner, Map<String, Object> input, String timeField,
                    Timetable timetable, String hash) {

        /** The start for this planned time. It has the same key in every process, whatever else the settings say there. */
        StartRequest start(Instant planned) {
            Map<String, Object> data = new TreeMap<>(input);
            if (timeField != null) {
                data.put(timeField, planned.toString());
            }
            return new StartRequest(key.tenant(), owner, definition, data, "schedule-" + CanonicalEncoder.sha256Hex(
                    new CanonicalEncoder("oa.schedule.start.key.v1").text(key.tenant()).text(key.name()).text(planned.toString())
                            .toBytes()));
        }
    }

    private final List<Schedule> all = new ArrayList<>();

    /** @throws IllegalArgumentException the settings are not acceptable, which must prevent the start of the application */
    Schedules(ScheduleSettings settings) {
        if (settings.starts().size() > MOST) {
            throw new IllegalArgumentException("too many schedules");
        }
        new TreeMap<>(settings.starts()).forEach((name, start) -> {
            try {
                Schedule schedule = schedule(name, start);
                schedule.start(Instant.EPOCH); // The same checks as for a real one.
                all.add(schedule);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("agentic.schedule.starts." + name + ": " + invalid.getMessage(), invalid);
            }
        });
    }

    private static Schedule schedule(String name, ScheduleSettings.Start start) {
        Key key = new Key(Checks.requireText("tenant", start.tenant(), 256), Checks.requireText("name", name, 128));
        DefinitionRef definition = new DefinitionRef(start.definition(), start.version());
        Subject owner = InstanceService.serviceOwner(start.owner());
        Map<String, Object> input = input(start.input());
        String timeField = start.timeField().orElse(null);
        if (timeField != null && input.containsKey(Checks.requireText("time-field", timeField, 128))) {
            throw new IllegalArgumentException("the input has the field of the planned time already");
        }
        var encoder = new CanonicalEncoder("oa.schedule.v1").text(key.tenant()).text(name).text(definition.definitionId())
                .text(definition.version()).text(owner.id()).text(start.cron()).text(start.zone()).text(start.input())
                .optionalText(timeField);
        return new Schedule(key, definition, owner, input, timeField, new Timetable(start.cron(), zone(start.zone())),
                CanonicalEncoder.sha256Hex(encoder.toBytes()));
    }

    private static ZoneId zone(String id) {
        try {
            return ZoneId.of(id);
        } catch (DateTimeException unknown) {
            throw new IllegalArgumentException("unknown time zone " + id, unknown);
        }
    }

    private static Map<String, Object> input(String text) {
        try {
            Map<String, Object> input = JSON.readValue(text, new TypeReference<>() { });
            if (input != null) {
                return input;
            }
        } catch (JsonProcessingException invalid) {
            // The message of the parser can contain the text, which can be confidential.
        }
        throw new IllegalArgumentException("the input is not a JSON object");
    }

    List<Schedule> all() {
        return List.copyOf(all);
    }
}
