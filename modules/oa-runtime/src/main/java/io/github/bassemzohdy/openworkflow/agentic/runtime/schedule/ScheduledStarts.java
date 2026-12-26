package io.github.bassemzohdy.openworkflow.agentic.runtime.schedule;

import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditDraft;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditKeys;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditSink;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditTrail;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.InstanceAuthorities;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DefinitionNotFoundException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.IdempotencyKeyReusedException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceService;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartCapacityException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartRequest;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartResult;
import io.github.bassemzohdy.openworkflow.agentic.runtime.schedule.ScheduleStore.Key;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jboss.logging.Logger;

/**
 * Starts the workflows of the approved schedules (docs/lifecycle.md, section 13). A planned time starts one workflow, however
 * often and by however many processes it is looked at, because the idempotency key of the instance is made from it. If the
 * process stops before the workflow runs, the reconciler starts it.
 */
@ApplicationScoped
public class ScheduledStarts {

    static final String REASON = "start.schedule";
    static final Subject ACTOR = new Subject(SubjectKind.SERVICE, "system:schedule");

    /** So long can a schedule be away from the settings, by mistake or while two versions run, without a new beginning. */
    private static final Duration FORGET_AFTER = Duration.ofDays(1);
    private static final Logger LOG = Logger.getLogger(ScheduledStarts.class);

    private static final String METRIC = "agentic.schedule.starts";
    private static final List<String> OUTCOMES = List.of("started", "duplicate", "missed", "failed");
    private final Schedules schedules;
    private final ScheduleStore store;
    private final InstanceService instances;
    private final InstanceAuthorities authorities;
    private final AuditSink audit;
    private final MeterRegistry metrics;
    private final Clock clock;

    @Inject
    public ScheduledStarts(ScheduleSettings settings, ScheduleStore store, InstanceService instances,
                           InstanceAuthorities authorities, AuditTrail audit, MeterRegistry metrics) {
        this(settings, store, instances, authorities, audit, metrics, Clock.systemUTC());
    }

    ScheduledStarts(ScheduleSettings settings, ScheduleStore store, InstanceService instances, InstanceAuthorities authorities,
                    AuditSink audit, MeterRegistry metrics, Clock clock) {
        this.schedules = new Schedules(settings);
        this.store = store;
        this.instances = instances;
        this.authorities = authorities;
        this.audit = audit;
        this.metrics = metrics;
        this.clock = clock;
    }

    /** From now on the planned times of new schedules count. */
    void begin() {
        Instant now = now();
        for (Schedules.Schedule schedule : schedules.all()) {
            store.begin(schedule.key(), now);
            LOG.infof("schedule %s of tenant %s starts %s version %s, next at %s", schedule.key().name(), schedule.key().tenant(),
                    schedule.definition().definitionId(), schedule.definition().version(),
                    schedule.timetable().next(now).map(Instant::toString).orElse("no time any more"));
        }
    }

    /** Starts what is due. What cannot be started now stays due, and does not keep the others from starting. */
    void startDue() {
        Instant now = now();
        Map<Key, Instant> rows = store.checkedUntil();
        for (Schedules.Schedule schedule : schedules.all()) {
            Instant checkedUntil = rows.remove(schedule.key());
            try {
                if (checkedUntil == null) {
                    store.begin(schedule.key(), now);
                    continue;
                }
                checkedUntil = withoutLost(schedule, checkedUntil);
                startDue(schedule, checkedUntil, now);
                // If the clock was ahead, the times until then come once more. Those that started a workflow do not again.
                store.checked(schedule.key(), checkedUntil, now);
            } catch (RuntimeException failure) {
                count("failed", 1);
                boolean known = failure instanceof DefinitionNotFoundException || failure instanceof StartCapacityException;
                LOG.errorf(known ? null : failure, "schedule %s of tenant %s could not start its workflow; the next check tries again: %s",
                        schedule.key().name(), schedule.key().tenant(), failure.getMessage());
            }
        }
        rows.forEach((schedule, checkedUntil) -> {
            if (checkedUntil.isBefore(now.minus(FORGET_AFTER))) {
                store.forget(schedule, checkedUntil);
            }
        });
    }

    /** What was planned while a restored database had lost its record can have been started, so it is not started again. */
    private Instant withoutLost(Schedules.Schedule schedule, Instant checkedUntil) {
        Instant lostUntil = store.lostUntil(checkedUntil);
        if (!lostUntil.isAfter(checkedUntil)) {
            return checkedUntil;
        }
        store.checked(schedule.key(), checkedUntil, lostUntil);
        schedule.timetable().due(checkedUntil, lostUntil).ifPresent(lost -> {
            count("missed", lost.missed() + 1);
            LOG.warnf("schedule %s of tenant %s starts nothing for %d planned times from %s to %s, because the restored database "
                    + "does not know whether they were started", schedule.key().name(), schedule.key().tenant(), lost.missed() + 1,
                    lost.first(), lost.latest());
        });
        return lostUntil;
    }

    private void startDue(Schedules.Schedule schedule, Instant since, Instant now) {
        Timetable.Due due = schedule.timetable().due(since, now).orElse(null);
        if (due == null) {
            return;
        }
        StartRequest request = schedule.start(due.latest());
        Ulid instance;
        boolean created;
        try {
            StartResult result = instances.start(request, REASON, ACTOR,
                    authorities.bindAtStart(request.tenant(), request.owner(), null, null));
            instance = result.record().id();
            created = result.created();
        } catch (IdempotencyKeyReusedException before) {
            // The entry was changed after it had started a workflow for this time.
            instance = before.existingInstance();
            created = false;
        }
        record(schedule, due, instance, created);
        count(created ? "started" : "duplicate", 1);
        if (due.missed() > 0) {
            count("missed", due.missed());
            LOG.warnf("schedule %s of tenant %s missed %d planned times since %s; only the latest one, %s, starts a workflow",
                    schedule.key().name(), schedule.key().tenant(), due.missed(), due.first(), due.latest());
        }
    }

    private void record(Schedules.Schedule schedule, Timetable.Due due, Ulid instance, boolean created) {
        Map<String, String> attributes = new HashMap<>(Map.of(AuditKeys.TENANT, schedule.key().tenant(),
                AuditKeys.INSTANCE, instance.value(), "schedule.time", due.latest().toString(),
                "schedule.created", Boolean.toString(created), "schedule.sha256", schedule.hash()));
        if (due.missed() > 0) {
            attributes.put("schedule.missed", Integer.toString(due.missed()));
            attributes.put("schedule.missed.since", due.first().toString());
        }
        audit.record(AuditDraft.of(UlidGenerator.shared().next(), now(), ACTOR, "schedule.started", "schedule",
                schedule.key().name(), attributes));
    }

    private void count(String outcome, int times) {
        metrics.counter(METRIC, "outcome", outcome).increment(times);
    }

    /** The database rounds to microseconds. A note that was rounded up could pass over a planned time. */
    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /** Counts from zero. Of a counter that only appears with its first event, a monitoring system does not see that event. */
    static void countFromStart(@Observes StartupEvent start, MeterRegistry metrics) {
        OUTCOMES.forEach(outcome -> metrics.counter(METRIC, "outcome", outcome));
    }
}
