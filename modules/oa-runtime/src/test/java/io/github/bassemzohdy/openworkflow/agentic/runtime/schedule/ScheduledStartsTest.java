package io.github.bassemzohdy.openworkflow.agentic.runtime.schedule;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.AuditEvent;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditDraft;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditKeys;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.DelegationGrantStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.DelegationGrants;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.IdentityAudit;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.InstanceAuthorities;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.InstanceAuthorityStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DefinitionNotFoundException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DefinitionRef;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.IdempotencyKeyReusedException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceService;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.LifecycleFaults;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartRequest;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartResult;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowEngine;
import io.github.bassemzohdy.openworkflow.agentic.runtime.schedule.ScheduleStore.Key;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** Which workflows a schedule starts, whatever happens around a check. */
class ScheduledStartsTest {

    private static final Instant SIX = Instant.parse("2030-01-02T06:00:00Z");
    private static final Start REPORT = new Start("acme", "test/report", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "{\"size\":3}",
            "plannedTime");

    record Start(String tenant, String definition, String version, String owner, String cron, String zone, String input,
                 String field) implements ScheduleSettings.Start {
        @Override
        public Optional<String> timeField() {
            return Optional.ofNullable(field);
        }

        Start with(String newVersion, String newCron) {
            return new Start(tenant, definition, newVersion, owner, newCron, zone, input, field);
        }
    }

    private static ScheduleSettings settings(Map<String, Start> starts) {
        return new ScheduleSettings() {
            @Override
            public String checkCron() {
                throw new AssertionError("that is the job's business");
            }

            @Override
            public Map<String, ScheduleSettings.Start> starts() {
                return new HashMap<>(starts);
            }
        };
    }

    private static final class Time extends Clock {
        private Instant now = SIX.minusSeconds(30);

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static <T> T unused(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, arguments) -> {
            throw new AssertionError("not expected: " + method);
        }));
    }

    /** The database: what it has of schedules and instances. */
    private final Map<Key, Instant> checked = new HashMap<>();
    private final Map<String, InstanceRecord> rows = new LinkedHashMap<>();
    /** What does not work at the moment. */
    private final Set<String> undeployed = new HashSet<>();
    private boolean unwritable;
    /** The end of the time that the database has lost in a restore, or null. */
    private Instant lostUntil;
    private boolean unaudited;

    private final Time clock = new Time();
    private final List<AuditEvent> audit = new ArrayList<>();
    private final List<String> causes = new ArrayList<>();
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();

    private final ScheduleStore store = new ScheduleStore(unused(DataSource.class)) {
        @Override
        Map<Key, Instant> checkedUntil() {
            return new HashMap<>(checked);
        }

        @Override
        void begin(Key schedule, Instant now) {
            checked.putIfAbsent(schedule, now);
        }

        @Override
        Instant lostUntil(Instant checkedUntil) {
            return lostUntil != null && lostUntil.isAfter(checkedUntil) ? lostUntil : checkedUntil;
        }

        @Override
        void checked(Key schedule, Instant since, Instant until) {
            if (unwritable) {
                throw new StoreUnavailableException("not now", null);
            }
            checked.replace(schedule, since, until.plusNanos(500).truncatedTo(ChronoUnit.MICROS));
        }

        @Override
        void forget(Key schedule, Instant checkedUntil) {
            assertTrue(checked.remove(schedule, checkedUntil));
        }
    };

    private final InstanceService instances = new InstanceService(unused(InstanceStore.class), unused(WorkflowEngine.class),
            LifecycleFaults.none()) {
        @Override
        public StartResult start(StartRequest request, String reason, Subject cause, InstanceStore.InsertHook onCreate) {
            InstanceRecord known = rows.get(request.idempotencyKey());
            if (known != null) {
                if (!known.requestFingerprint().equals(request.fingerprint())) {
                    throw new IdempotencyKeyReusedException(known.id());
                }
                return new StartResult(known, false);
            }
            if (undeployed.contains(request.definition().definitionId())) {
                throw new DefinitionNotFoundException(request.definition());
            }
            InstanceRecord row = InstanceRecord.starting(UlidGenerator.shared().next(), request, clock.now);
            try {
                onCreate.afterInsert(null, row.id());
            } catch (SQLException impossible) {
                throw new AssertionError(impossible);
            }
            causes.add(reason + " by " + cause);
            rows.put(request.idempotencyKey(), row);
            return new StartResult(row, true);
        }
    };

    private ScheduledStarts starts(Map<String, Start> starts) {
        var ids = UlidGenerator.shared();
        var identities = new IdentityAudit(audit::add, clock, ids);
        var authorities = new InstanceAuthorities(new InstanceAuthorityStore(unused(DataSource.class)), new DelegationGrants(
                new DelegationGrantStore(unused(DataSource.class)), identities, clock, ids, Duration.ofDays(1)), identities, clock) {
            @Override
            public InstanceStore.InsertHook bindAtStart(String tenant, Subject owner, Ulid grant, String correlation) {
                assertEquals(null, grant, "nobody has delegated anything to a schedule");
                return (connection, instance) -> causes.add("authority of " + owner + " in " + tenant);
            }
        };
        var starting = new ScheduledStarts(settings(starts), store, instances, authorities, this::record, metrics, clock);
        starting.begin();
        return starting;
    }

    private void record(AuditEvent event) {
        if (unaudited) {
            throw new StoreUnavailableException("not now", null);
        }
        audit.add(event);
    }

    private double counted(String outcome) {
        var counter = metrics.find("agentic.schedule.starts").tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    private static void at(ScheduledStarts starts, Time clock, Instant now) {
        clock.now = now;
        starts.startDue();
    }

    /** The planned times that have started a workflow, in this order. */
    private List<String> started() {
        return rows.values().stream().map(row -> String.valueOf(row.input().get("plannedTime"))).toList();
    }

    @Test
    void everyPlannedTimeStartsOneWorkflowInTheNameOfTheOwner() {
        ScheduledStarts starts = starts(Map.of("daily", REPORT));
        at(starts, clock, SIX.minusNanos(1_000));
        assertEquals(0, rows.size());
        at(starts, clock, SIX.plusSeconds(20));

        InstanceRecord row = rows.values().iterator().next();
        assertEquals("acme", row.tenant());
        assertEquals(new Subject(SubjectKind.SERVICE, "reporting"), row.owner());
        assertEquals(new DefinitionRef("test/report", "1.0.0"), row.definition());
        assertEquals(Map.of("size", 3, "plannedTime", "2030-01-02T06:00:00Z"), row.input());
        assertEquals(List.of("authority of " + row.owner() + " in acme", "start.schedule by " + ScheduledStarts.ACTOR), causes);
        AuditEvent recorded = audit.getLast();
        assertEquals("schedule.started", recorded.action());
        assertEquals(ScheduledStarts.ACTOR, recorded.actor());
        assertEquals("daily", recorded.resourceId());
        assertEquals("acme", recorded.attributes().get(AuditKeys.TENANT));
        assertEquals(row.id().value(), recorded.attributes().get(AuditKeys.INSTANCE));
        assertEquals("2030-01-02T06:00:00Z", recorded.attributes().get("schedule.time"));
        assertEquals("true", recorded.attributes().get("schedule.created"));
        assertFalse(recorded.attributes().containsKey("schedule.missed"));

        at(starts, clock, SIX.plusSeconds(80));
        assertEquals(1, rows.size());
        assertEquals(1, audit.size());
        at(starts, clock, SIX.plus(Duration.ofDays(1)));
        assertEquals(List.of("2030-01-02T06:00:00Z", "2030-01-03T06:00:00Z"), started());
        assertEquals(2, counted("started"));
        assertEquals(0, counted("missed") + counted("duplicate") + counted("failed"));
    }

    @Test
    void aNewScheduleCountsFromItsApproval() {
        clock.now = SIX.plusSeconds(1);
        ScheduledStarts starts = starts(Map.of("daily", REPORT));
        at(starts, clock, SIX.plusSeconds(20));
        assertEquals(List.of(), started());
        at(starts, clock, SIX.plus(Duration.ofDays(1)));
        assertEquals(List.of("2030-01-03T06:00:00Z"), started());
    }

    @Test
    void afterAnOutageOnlyTheLatestTimeStartsAWorkflow() {
        starts(Map.of("daily", REPORT));
        clock.now = SIX.plus(Duration.ofDays(3)).minusSeconds(1);
        ScheduledStarts starts = starts(Map.of("daily", REPORT)); // the next process
        starts.startDue();
        assertEquals(List.of("2030-01-04T06:00:00Z"), started());
        assertEquals("2030-01-04T06:00:00Z", audit.getLast().attributes().get("schedule.time"));
        assertEquals("2", audit.getLast().attributes().get("schedule.missed"));
        assertEquals("2030-01-02T06:00:00Z", audit.getLast().attributes().get("schedule.missed.since"));
        assertEquals(2, counted("missed"));
        at(starts, clock, SIX.plus(Duration.ofDays(3)));
        assertEquals(List.of("2030-01-04T06:00:00Z", "2030-01-05T06:00:00Z"), started());
        assertEquals(2, counted("missed"));
    }

    /** Whether they started their workflows is lost too, so nobody knows it. */
    @Test
    void whatWasPlannedInALostTimeStartsNothing() {
        starts(Map.of("daily", REPORT));
        lostUntil = SIX.plus(Duration.ofDays(1)).plusSeconds(1);
        ScheduledStarts starts = starts(Map.of("daily", REPORT));
        undeployed.add("test/report");
        at(starts, clock, SIX.plus(Duration.ofDays(2)).plusSeconds(20));
        at(starts, clock, SIX.plus(Duration.ofDays(2)).plusSeconds(80));
        assertEquals(List.of(), started());
        assertEquals(2, counted("failed"));
        assertEquals(2, counted("missed"), "each lost time counts once, also if the start after them fails");
        undeployed.clear();
        starts.startDue();
        assertEquals(List.of("2030-01-04T06:00:00Z"), started(), "the time after the loss");
    }

    @Test
    void aCheckRightBeforeAPlannedTimeDoesNotPassOverIt() {
        ScheduledStarts starts = starts(Map.of("daily", REPORT));
        at(starts, clock, SIX.minusNanos(400));
        assertEquals(List.of(), started());
        at(starts, clock, SIX.plusSeconds(60));
        assertEquals(List.of("2030-01-02T06:00:00Z"), started());
    }

    /** The process stopped after the start, or the database was gone. */
    @Test
    void aStartThatWasNotNotedIsNotRepeated() {
        ScheduledStarts starts = starts(Map.of("daily", REPORT));
        unwritable = true;
        at(starts, clock, SIX);
        assertEquals(1, rows.size());
        assertEquals(1, counted("failed"));
        unwritable = false;
        at(starts, clock, SIX.plusSeconds(60));
        assertEquals(1, rows.size());
        assertEquals(1, counted("duplicate"));
        assertEquals("false", audit.getLast().attributes().get("schedule.created"));
        at(starts, clock, SIX.plusSeconds(120));
        assertEquals(2, audit.size(), "now it is noted");
    }

    @Test
    void noStartStaysWithoutItsAuditRecord() {
        ScheduledStarts starts = starts(Map.of("daily", REPORT));
        unaudited = true;
        at(starts, clock, SIX);
        assertEquals(1, rows.size());
        assertEquals(0, audit.size());
        unaudited = false;
        at(starts, clock, SIX.plusSeconds(60));
        assertEquals(1, rows.size());
        assertEquals(rows.values().iterator().next().id().value(), audit.getFirst().attributes().get(AuditKeys.INSTANCE));
    }

    @Test
    void aScheduleThatFailsKeepsItsTimeAndDoesNotHoldUpOthers() {
        undeployed.add("test/a");
        undeployed.add("test/z");
        Start other = new Start("acme", "test/a", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "{}", "plannedTime");
        Start last = new Start("acme", "test/z", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "{}", "plannedTime");
        ScheduledStarts starts = starts(Map.of("a", other, "m", REPORT, "z", last));
        at(starts, clock, SIX);
        assertEquals(List.of("test/report"), rows.values().stream().map(row -> row.definition().definitionId()).toList());
        assertEquals(2, counted("failed"));

        undeployed.clear();
        at(starts, clock, SIX.plus(Duration.ofHours(5)));
        assertEquals(List.of("test/report", "test/a", "test/z"),
                rows.values().stream().map(row -> row.definition().definitionId()).toList());
        assertEquals(Set.of("2030-01-02T06:00:00Z"), Set.copyOf(started()));
    }

    @Test
    void aChangedEntryDoesNotStartATimeAgain() {
        ScheduledStarts starts = starts(Map.of("daily", REPORT));
        unwritable = true;
        at(starts, clock, SIX);
        unwritable = false;
        ScheduledStarts changed = starts(Map.of("daily", REPORT.with("2.0.0", "0 0 6 * * ?")));
        at(changed, clock, SIX.plusSeconds(60));
        assertEquals(1, rows.size());
        assertEquals(1, counted("duplicate"));
        at(changed, clock, SIX.plus(Duration.ofDays(1)));
        assertEquals(List.of("1.0.0", "2.0.0"), rows.values().stream().map(row -> row.definition().version()).toList());
    }

    /** What the timetable of tomorrow would have started yesterday is nobody's business. */
    @Test
    void aNewTimetableCountsFromTheLastCheck() {
        ScheduledStarts starts = starts(Map.of("daily", REPORT));
        at(starts, clock, SIX.plus(Duration.ofHours(4)));
        ScheduledStarts changed = starts(Map.of("daily", REPORT.with("1.0.0", "0 0 9 * * ?")));
        at(changed, clock, SIX.plus(Duration.ofHours(5)));
        assertEquals(List.of("2030-01-02T06:00:00Z"), started());
        at(changed, clock, SIX.plus(Duration.ofHours(27)));
        assertEquals(List.of("2030-01-02T06:00:00Z", "2030-01-03T09:00:00Z"), started());
    }

    @Test
    void aClockThatWasAheadHoldsNothingUpAndRepeatsNothing() {
        ScheduledStarts starts = starts(Map.of("daily", REPORT));
        at(starts, clock, SIX.plus(Duration.ofDays(1)));
        assertEquals(List.of("2030-01-03T06:00:00Z"), started());

        at(starts, clock, SIX.plusSeconds(60)); // the real time
        at(starts, clock, SIX.plus(Duration.ofDays(1)).plusSeconds(5));
        assertEquals(List.of("2030-01-03T06:00:00Z"), started());
        assertEquals(1, counted("duplicate"));
        at(starts, clock, SIX.plus(Duration.ofDays(2)));
        assertEquals(List.of("2030-01-03T06:00:00Z", "2030-01-04T06:00:00Z"), started());
    }

    @Test
    void aScheduleIsForgottenOnlyAfterADay() {
        starts(Map.of("daily", REPORT));
        ScheduledStarts without = starts(Map.of());
        at(without, clock, clock.now.plus(Duration.ofDays(1)));
        assertEquals(1, checked.size());
        ScheduledStarts again = starts(Map.of("daily", REPORT));
        again.startDue();
        assertEquals(List.of("2030-01-02T06:00:00Z"), started(), "it was only away by mistake");

        at(without, clock, clock.now.plus(Duration.ofDays(1)).plusSeconds(1));
        assertEquals(0, checked.size());
        ScheduledStarts afterAll = starts(Map.of("daily", REPORT));
        afterAll.startDue();
        assertEquals(1, rows.size(), "it begins again");

        checked.clear();
        afterAll.startDue();
        assertEquals(1, rows.size(), "nobody knows what was missed");
        assertEquals(1, checked.size());
    }

    /** Two processes, and two versions of the platform, must come to the same key. */
    @Test
    void theKeyIsMadeFromTheTenantTheNameAndThePlannedTimeOnly() {
        at(starts(Map.of("daily", REPORT)), clock, SIX);
        String key = rows.keySet().iterator().next();
        assertEquals("schedule-e0c4593ce99ea64d7f2f0b02a21a8f198121b4cc71296a2515b16feb9f224419", key);
        assertTrue(InstanceService.isOwnKey(key));

        checked.clear();
        clock.now = SIX.minusSeconds(1);
        at(starts(Map.of("daily", new Start("acme", "test/other", "7", "nobody", "0 0 0/2 * * ?", "Asia/Tokyo", "{}", null))),
                clock, SIX);
        assertEquals(Set.of(key), rows.keySet());

        checked.clear();
        clock.now = SIX.minusSeconds(1);
        at(starts(Map.of("nightly", REPORT, "daily", new Start("umbrella", "test/report", "1.0.0", "reporting", "0 0 6 * * ?",
                "UTC", "{}", null))), clock, SIX);
        assertEquals(3, rows.size());
    }

    @Test
    void aWorkflowGetsThePlannedTimeOnlyIfTheEntrySaysWhere() {
        at(starts(Map.of("daily", new Start("acme", "test/report", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "{}", null))), clock, SIX);
        assertEquals(Map.of(), rows.values().iterator().next().input());
    }

    @Test
    void theAuditTrailTellsTheSettingsApart() {
        at(starts(Map.of("daily", REPORT)), clock, SIX);
        assertEquals(hash("daily", REPORT), audit.getLast().attributes().get("schedule.sha256"));

        List<Start> changed = List.of(
                new Start("umbrella", "test/report", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "{\"size\":3}", "plannedTime"),
                new Start("acme", "test/other", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "{\"size\":3}", "plannedTime"),
                new Start("acme", "test/report", "1.0.1", "reporting", "0 0 6 * * ?", "UTC", "{\"size\":3}", "plannedTime"),
                new Start("acme", "test/report", "1.0.0", "somebody", "0 0 6 * * ?", "UTC", "{\"size\":3}", "plannedTime"),
                new Start("acme", "test/report", "1.0.0", "reporting", "0 0 6 ? * *", "UTC", "{\"size\":3}", "plannedTime"),
                new Start("acme", "test/report", "1.0.0", "reporting", "0 0 6 * * ?", "Etc/UTC", "{\"size\":3}", "plannedTime"),
                new Start("acme", "test/report", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "{\"size\":4}", "plannedTime"),
                new Start("acme", "test/report", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "{\"size\":3}", "at"),
                new Start("acme", "test/report", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "{\"size\":3}", null));
        Set<String> hashes = new HashSet<>(Set.of(hash("daily", REPORT), hash("nightly", REPORT)));
        changed.forEach(start -> hashes.add(hash("daily", start)));
        assertEquals(changed.size() + 2, hashes.size());
    }

    private static String hash(String name, Start start) {
        return new Schedules(settings(Map.of(name, start))).all().getFirst().hash();
    }

    @Test
    void settingsThatCannotWorkAreRefusedByName() {
        Map<String, Start> wrong = new LinkedHashMap<>();
        wrong.put("tenant", new Start(" ", "test/report", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "{}", null));
        wrong.put("definition", new Start("acme", "", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "{}", null));
        wrong.put("version", new Start("acme", "test/report", "", "reporting", "0 0 6 * * ?", "UTC", "{}", null));
        wrong.put("owner", new Start("acme", "test/report", "1.0.0", "", "0 0 6 * * ?", "UTC", "{}", null));
        wrong.put("platform-owner", new Start("acme", "test/report", "1.0.0", "agentic-runtime", "0 0 6 * * ?", "UTC", "{}", null));
        wrong.put("cron", new Start("acme", "test/report", "1.0.0", "reporting", "0 0 6 * *", "UTC", "{}", null));
        wrong.put("seconds", new Start("acme", "test/report", "1.0.0", "reporting", "* * * * * ?", "UTC", "{}", null));
        wrong.put("zone", new Start("acme", "test/report", "1.0.0", "reporting", "0 0 6 * * ?", "Atlantis/Capital", "{}", null));
        wrong.put("no-object", new Start("acme", "test/report", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "[\"secret\"]", null));
        wrong.put("null", new Start("acme", "test/report", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "null", null));
        wrong.put("broken", new Start("acme", "test/report", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "{\"a\":secret}", null));
        wrong.put("twice", new Start("acme", "test/report", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "{\"secret\":1,\"secret\":2}", null));
        wrong.put("more", new Start("acme", "test/report", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "{} secret", null));
        wrong.put("infinite", new Start("acme", "test/report", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "{\"a\":1e999}", null));
        wrong.put("field", new Start("acme", "test/report", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "{\"at\":1}", "at"));
        wrong.put("empty-field", new Start("acme", "test/report", "1.0.0", "reporting", "0 0 6 * * ?", "UTC", "{}", " "));
        wrong.put("n".repeat(129), REPORT);
        wrong.forEach((name, start) -> {
            var refused = assertThrows(IllegalArgumentException.class, () -> starts(Map.of("daily", REPORT, name, start)), name);
            assertTrue(refused.getMessage().startsWith("agentic.schedule.starts." + name + ": "), refused.getMessage());
            assertFalse(refused.getMessage().contains("secret"), refused.getMessage());
        });
        assertEquals(Map.of(), checked, "nothing begins with settings that are refused");

        Map<String, Start> many = new HashMap<>();
        for (int i = 0; i < 256; i++) {
            many.put("schedule" + i, REPORT);
        }
        assertDoesNotThrow(() -> starts(many));
        many.put("one-more", REPORT);
        assertThrows(IllegalArgumentException.class, () -> starts(many));
    }
}
