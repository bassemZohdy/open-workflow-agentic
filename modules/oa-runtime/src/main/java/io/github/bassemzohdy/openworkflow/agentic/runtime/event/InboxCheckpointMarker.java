package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxTaskClaim;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowLog;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.OverdueCheckpointException;
import io.serverlessworkflow.impl.TaskContextData;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.WorkflowContextData;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.jboss.logging.Logger;

/**
 * Trusted runtime metadata, installed after audited reservation and before invoking the SDK callback. No payload/token.
 *
 * @param limit empty for a step without a time limit
 */
public record InboxCheckpointMarker(InboxWait occurrence, String receiptFingerprint, int attempt, InboxTaskClaim claim,
                                    Optional<TimeLimit> limit) {
    private static final Logger LOG = Logger.getLogger(InboxCheckpointMarker.class);
    static final String PREFIX = "oa.inbox.checkpoint.";
    /** What the engine needs at most to go on after the last check of the checkpoint. */
    private static final Duration RELEASE = Duration.ofMillis(50);

    /**
     * The engine counts the checkpoint as a part of the step. If the time limit passed during the checkpoint, the workflow
     * would go on as if nothing had come, and the receipt would be used up all the same.
     *
     * @param commitBy until when the checkpoint may commit
     * @param end      when the engine gives the step up, at the earliest
     */
    public record TimeLimit(Instant commitBy, Instant end) {
        public TimeLimit { Objects.requireNonNull(commitBy); Objects.requireNonNull(end); }
    }

    public InboxCheckpointMarker {
        Objects.requireNonNull(occurrence);
        Objects.requireNonNull(claim);
        Objects.requireNonNull(limit);
        if(!occurrence.task().equals(claim.task())) throw new IllegalArgumentException("claim is for another task occurrence");
        if (receiptFingerprint == null || !receiptFingerprint.matches("[0-9a-f]{64}") || attempt < 1) {
            throw new IllegalArgumentException("invalid dispatch checkpoint marker");
        }
    }

    public static void install(WorkflowContext workflow, TaskContextData task, JdbcInboxDispatch.Reserved reserved, InboxTaskClaim claim) {
        install(workflow,task,reserved,claim,Optional.empty());
    }

    public static void install(WorkflowContext workflow, TaskContextData task, JdbcInboxDispatch.Reserved reserved, InboxTaskClaim claim,
                               Optional<TimeLimit> limit) {
        InboxWait wait = reserved.occurrence();
        if (!reserved.receipt().tenant().equals(wait.tenant()) || !reserved.receipt().instanceId().equals(wait.instanceId())
                || !reserved.receipt().correlationKey().equals(wait.route()) || !reserved.receipt().type().equals(wait.eventType())) {
            throw new IllegalArgumentException("reservation receipt does not identify this occurrence");
        }
        var marker = new InboxCheckpointMarker(wait, reserved.receipt().fingerprint(), reserved.attempt(),claim,limit);
        marker.requireCheckpoint(workflow,task);
        String key = PREFIX + wait.digest();
        // A restart/replay may replace an older attempt of the SAME immutable receipt. The DB fence verifies the attempt.
        workflow.instance().removeMetadata(key);
        workflow.instance().addMetadataIfAbsent(key, marker::asMetadata);
    }

    /**
     * Removes the markers of earlier runs of this step, and of earlier attempts to wake it. A checkpoint would take one of the
     * same run for its own, and the engine stores all metadata of the workflow again with every step.
     */
    static void clear(WorkflowContext workflow, TaskContextData task) {
        String position = task.position().jsonPointer();
        workflow.instance().metadata().forEach((key, value) -> {
            if (key.startsWith(PREFIX) && value instanceof Map<?,?> marker && position.equals(marker.get("position"))) {
                workflow.instance().removeMetadata(key);
            }
        });
    }

    /**
     * To be called as the last thing before the commit.
     *
     * @throws OverdueCheckpointException the checkpoint has to be rolled back, and the step ends by its time limit
     */
    void requireTimeToCommit() {
        if (limit.isPresent() && !Instant.now().isBefore(limit.get().commitBy())) {
            WorkflowLog.aboutEngine(occurrence.engineInstanceId(), occurrence.taskPosition(),
                    () -> LOG.warnf("the checkpoint of step %s (run %d, engine instance %s) comes too late for its time limit and is rolled back",
                            occurrence.taskPosition(), occurrence.iteration(), occurrence.engineInstanceId()));
            throw new OverdueCheckpointException();
        }
    }

    /** To be called as the last thing before the engine goes on. A failure means that nobody knows which way it goes. */
    void requireTimeToGoOn() {
        if (limit.isPresent() && !Instant.now().plus(RELEASE).isBefore(limit.get().end()))
            throw new IllegalStateException("the time limit of the step passed while its checkpoint was finalized");
    }

    void requireCheckpoint(WorkflowContextData workflow, TaskContextData task) {
        var id = workflow.definition().id();
        InboxWait w = occurrence;
        if (!w.applicationId().equals(workflow.definition().application().id())
                || !w.engineInstanceId().equals(workflow.instanceData().id())
                || !w.namespace().equals(id.namespace()) || !w.definition().equals(id.name()) || !w.version().equals(id.version())
                || !w.taskPosition().equals(task.position().jsonPointer()) || w.iteration() != task.iteration()) {
            throw new IllegalStateException("checkpoint does not identify the reserved occurrence");
        }
    }

    /** Plain string map survives the SDK's existing durable metadata serializer without a custom object codec. */
    private Map<String,String> asMetadata() {
        InboxWait w = occurrence;
        Map<String,String> m = new LinkedHashMap<>();
        m.put("format","2"); m.put("claimOwner",claim.owner()); m.put("claimEpoch",Long.toString(claim.epoch()));
        m.put("tenant",w.tenant()); m.put("instance",w.instanceId().value()); m.put("application",w.applicationId());
        m.put("engine",w.engineInstanceId()); m.put("namespace",w.namespace()); m.put("definition",w.definition());
        m.put("version",w.version()); m.put("position",w.taskPosition()); m.put("iteration",Integer.toString(w.iteration()));
        m.put("route",w.route()); m.put("type",w.eventType()); m.put("filter",w.filterDigest());
        m.put("maxWait",w.maxWait().toString()); m.put("receipt",receiptFingerprint); m.put("attempt",Integer.toString(attempt));
        limit.ifPresent(l -> { m.put("commitBy",l.commitBy().toString()); m.put("end",l.end().toString()); });
        return m;
    }

    static List<InboxCheckpointMarker> forCheckpoint(WorkflowContextData workflow, TaskContextData task) {
        List<InboxCheckpointMarker> markers = new ArrayList<>();
        for (var entry : workflow.instanceData().metadata().entrySet()) {
            if (!entry.getKey().startsWith(PREFIX)) continue;
            if (!(entry.getValue() instanceof Map<?,?> m)) throw new IllegalStateException("malformed checkpoint marker");
            // Other parallel waits/earlier iterations may be in the workflow metadata snapshot. They are NOT this checkpoint.
            if (!Objects.equals(m.get("position"),task.position().jsonPointer())
                    || !Objects.equals(m.get("iteration"),Integer.toString(task.iteration()))) continue;
            InboxWait wait = new InboxWait(text(m,"tenant"),Ulid.parse(text(m,"instance")),text(m,"application"),
                    text(m,"engine"),text(m,"namespace"),text(m,"definition"),text(m,"version"),text(m,"position"),
                    Integer.parseInt(text(m,"iteration")),text(m,"route"),text(m,"type"),text(m,"filter"),
                    Duration.parse(text(m,"maxWait")));
            if (!entry.getKey().equals(PREFIX+wait.digest())) throw new IllegalStateException("checkpoint marker identity changed");
            if(!text(m,"format").equals("2")) throw new IllegalStateException("unsupported checkpoint marker format");
            var claim=new InboxTaskClaim(wait.task(),text(m,"claimOwner"),Long.parseLong(text(m,"claimEpoch")));
            Optional<TimeLimit> limit = m.containsKey("end")
                    ? Optional.of(new TimeLimit(Instant.parse(text(m,"commitBy")),Instant.parse(text(m,"end")))) : Optional.empty();
            var marker = new InboxCheckpointMarker(wait,text(m,"receipt"),Integer.parseInt(text(m,"attempt")),claim,limit);
            marker.requireCheckpoint(workflow,task); markers.add(marker);
        }
        return List.copyOf(markers);
    }
    private static String text(Map<?,?> values, String key) {
        if (!(values.get(key) instanceof String value)) throw new IllegalStateException("missing checkpoint marker field " + key);
        return value;
    }
}
