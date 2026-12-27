package io.github.bassemzohdy.openworkflow.agentic.runtime.effect;

import io.github.bassemzohdy.openworkflow.agentic.contracts.common.CanonicalEncoder;
import io.github.bassemzohdy.openworkflow.agentic.contracts.common.Checks;
import io.github.bassemzohdy.openworkflow.agentic.contracts.common.ThreadId;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.Effect;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectCommand;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectKey;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectState;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectScope;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.Decision;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.ManualEffect;
import io.github.bassemzohdy.openworkflow.agentic.contracts.port.EffectLedger;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.Transactions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.transaction.Transaction;
import jakarta.transaction.TransactionManager;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import javax.sql.DataSource;

/**
 * Durable ledger. Each operation commits on its own connection; an ambient caller transaction is suspended at the
 * CDI boundary so rolling back business work cannot erase a dispatched intent. Network calls never run inside these
 * transactions. Session advisory locks coordinate cooperating executors across processes; a busy key fails promptly.
 * The internal persistence API does not authorize callers and is not exposed as an HTTP endpoint.
 */
@ApplicationScoped
@Transactional(Transactional.TxType.NOT_SUPPORTED)
public class JdbcEffectLedger implements EffectLedger {
    private static final String WHERE = " where thread_name = ? and node_id = ? and idempotency_key = ?";
    private static final String SELECT = "select * from effect.ledger";
    // PostgreSQL's two-int advisory namespace is disjoint from the bigint audit/lifecycle locks.
    private static final int LOCK_CLASS = 0x4F414546; // OAEF
    private final DataSource dataSource;
    private final EffectAuditProducer projection;
    private final TransactionManager transactions;

    static final String NOT_UNDONE = "effect.compensation.unresolved";
    static final String UNKNOWN = "effect.outcome.unknown";

    public record Prepared(Effect effect, boolean attempted, Instant replayUntil, Instant createdAt) { }

    @Inject
    public JdbcEffectLedger(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource);this.projection=null;this.transactions=null;
    }

    /** Explicit opt-in producer; no CDI/Flow registration or target permission. Requires reviewed source schema. */
    public JdbcEffectLedger(DataSource dataSource,TransactionManager transactions,EffectAuditProducer projection) {
        this.dataSource=Objects.requireNonNull(dataSource);this.transactions=Objects.requireNonNull(transactions);
        this.projection=Objects.requireNonNull(projection);
    }

    @Override
    public Effect recordIntent(Effect intent) {
        Objects.requireNonNull(intent, "intent");
        if (intent.state() != EffectState.INTENDED) {
            throw new IllegalArgumentException("an intent must be INTENDED");
        }
        return transaction(c -> insert(c, intent, null, null, "EFFECT").effect());
    }

    /** Fingerprint is bound atomically on first creation and cannot be changed on recovery. */
    public Prepared prepare(EffectCommand command, Duration replayWindow, Instant now) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(now, "now");
        Objects.requireNonNull(replayWindow, "replayWindow");
        if (replayWindow.isNegative() || replayWindow.compareTo(Duration.ofDays(30)) > 0) {
            throw new IllegalArgumentException("replay window must be between zero and 30 days");
        }
        Instant until = replayWindow.isZero() ? null : now.plus(replayWindow);
        EffectKey key = command.key();
        Effect intent = new Effect(key.threadId(), key.nodeId(), key.idempotencyKey(), command.target(),
                EffectState.INTENDED, null, now);
        return transaction(c -> insert(c, intent, command.requestFingerprint(), until, "EFFECT"));
    }

    /**
     * Atomically retain newly established full-owner provenance, intent/journal and original audit draft. Existing
     * unproven legacy intents refuse instead of being backfilled. This returns DATA, never audit receipt/dispatch
     * permission. The governed adapter still proves actual task/target, mandatory central audit and current authority.
     */
    public Prepared prepareScoped(EffectScope scope,EffectCommand command,Duration replayWindow,Instant now) {
        Objects.requireNonNull(scope);Objects.requireNonNull(command);Objects.requireNonNull(replayWindow);Objects.requireNonNull(now);
        scope.requireKey(command.key());
        if(projection==null) throw new IllegalStateException("scoped effect audit producer is not configured");
        if(replayWindow.isNegative() || replayWindow.compareTo(Duration.ofDays(30))>0)
            throw new IllegalArgumentException("replay window must be between zero and 30 days");
        Instant until=replayWindow.isZero()?null:now.plus(replayWindow);
        var key=command.key();var intent=new Effect(key.threadId(),key.nodeId(),key.idempotencyKey(),command.target(),EffectState.INTENDED,null,now);
        // Current structural checks deliberately precede retries. Terminal/cancelled instances use historical DATA
        // readback via the producer, never prepareScoped as fresh current permission or historical upgrade.
        return transaction(c->{projection.lockRoot(c,scope);return insert(c,intent,command.requestFingerprint(),until,"EFFECT",new EffectAuditProducer.Origin(scope,null));});
    }

    /** Atomically bind an existing governed resource occurrence to a new effect and retained audit facts. */
    public Prepared prepareResourceScoped(io.github.bassemzohdy.openworkflow.agentic.contracts.identity.ResourceCallScope scope,
                                          EffectCommand command,Duration replayWindow,Instant now) {
        Objects.requireNonNull(scope);Objects.requireNonNull(command);Objects.requireNonNull(replayWindow);Objects.requireNonNull(now);
        if(!scope.threadId().equals(command.key().threadId()))throw new IllegalArgumentException("effect key belongs to another resource call");
        if(projection==null)throw new IllegalStateException("scoped effect audit producer is not configured");
        if(replayWindow.isNegative() || replayWindow.compareTo(Duration.ofDays(30))>0)
            throw new IllegalArgumentException("replay window must be between zero and 30 days");
        Instant until=replayWindow.isZero()?null:now.plus(replayWindow);
        var key=command.key();var intent=new Effect(key.threadId(),key.nodeId(),key.idempotencyKey(),command.target(),EffectState.INTENDED,null,now);
        return transaction(c->{var origin=projection.resourceOrigin(c,scope);return insert(c,intent,command.requestFingerprint(),until,"EFFECT",origin);});
    }

    /** Conservative replay check based on the database creation timestamp and its current clock.
     * The original window is reconstructed from the two timestamps written together at intent creation, so an
     * application clock skew or a later increase in the target's advertised window cannot extend that contract.
     */
    boolean databaseReplayWindowOpen(Prepared prepared, Duration currentWindow) {
        if (prepared.replayUntil() == null || currentWindow.isNegative() || currentWindow.isZero()) return false;
        Duration originalWindow = Duration.between(prepared.effect().recordedAt(), prepared.replayUntil());
        // PostgreSQL timestamps have microsecond precision; round down rather than extend a replay guarantee.
        originalWindow = originalWindow.minusNanos(1_000);
        if (originalWindow.isNegative() || originalWindow.isZero() || originalWindow.compareTo(Duration.ofDays(30)) > 0)
            return false;
        Instant originalDeadline = prepared.createdAt().plus(originalWindow);
        Instant currentDeadline = prepared.createdAt().plus(currentWindow);
        long started = System.nanoTime();
        Instant sampled = transaction(c -> {
            try (PreparedStatement s = c.prepareStatement("select clock_timestamp()"); ResultSet r = s.executeQuery()) {
                if (!r.next()) throw new SQLException("database clock unavailable");
                return r.getTimestamp(1).toInstant();
            }
        });
        // Include the whole query and cleanup duration, even though the sample occurred partway through it.
        long elapsed = System.nanoTime() - started;
        if (elapsed < 0 || sampled.isBefore(prepared.createdAt())) return false;
        Instant conservativeNow = sampled.plusNanos(elapsed);
        return conservativeNow.isBefore(originalDeadline) && conservativeNow.isBefore(currentDeadline);
    }

    /** For a workflow instance itself, and only while it runs and its wait is not over. */
    public Prepared prepareCompensationScoped(EffectScope scope, EffectKey original, EffectCommand command, Duration window,
                                              Instant now) {
        scope.requireKey(original);
        if (projection == null) throw new IllegalStateException("scoped effect audit producer is not configured");
        return prepareCompensation(original, command, window, now, c -> {
            projection.lockRoot(c, scope);
            var origin = projection.compensationOrigin(c, original);
            if (origin == null || !scope.equals(origin.scope())) {
                throw new IllegalStateException("the original effect belongs to another scope");
            }
        });
    }

    /** A compensation intent and its original link commit together, before any refund can be sent. */
    public Prepared prepareCompensation(EffectKey original, EffectCommand command, Duration window, Instant now) {
        return prepareCompensation(original, command, window, now, c -> { });
    }

    private interface Check {
        void require(Connection c) throws SQLException;
    }

    private Prepared prepareCompensation(EffectKey original, EffectCommand command, Duration window, Instant now, Check check) {
        if (!original.threadId().equals(command.key().threadId()) || original.equals(command.key())) {
            throw new IllegalArgumentException("compensation requires another key in the original scope");
        }
        if (window.isNegative() || window.compareTo(Duration.ofDays(30)) > 0) {
            throw new IllegalArgumentException("replay window must be between zero and 30 days");
        }
        EffectKey key = command.key();
        Effect intent = new Effect(key.threadId(), key.nodeId(), key.idempotencyKey(), command.target(),
                EffectState.INTENDED, null, now);
        return transaction(c -> {
            check.require(c);
            if (locked(c, original).effect().state() == EffectState.INTENDED) {
                throw new IllegalStateException("resolve original outcome first");
            }
            var origin=projection==null?null:projection.compensationOrigin(c,original);
            Prepared result = insert(c, intent, command.requestFingerprint(),
                    window.isZero() ? null : now.plus(window), "COMPENSATION",origin);
            linkCompensation(c, original, key);
            return result;
        });
    }

    /**
     * Since when calls of this workflow can be missing here, because the database is a restored backup, or null. The workflow
     * is in the backup, so it can have gone on after that. Then even a call that is new here may have been made.
     */
    private static Instant lostFrom(Connection c, EffectScope scope) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                select min(p.lost_from) from task.restore_point p join task.instance i on i.created_at <= p.recorded_at
                 where i.tenant = ? and i.id = ? and p.lost_from < p.lost_until""")) {
            s.setString(1, scope.tenant()); s.setString(2, scope.instanceId().value());
            try (ResultSet r = s.executeQuery()) {
                Timestamp lost = r.next() ? r.getTimestamp(1) : null;
                return lost == null ? null : lost.toInstant();
            }
        }
    }

    private Prepared insert(Connection c, Effect intent, String fingerprint, Instant replayUntil, String purpose) throws SQLException {
        return insert(c,intent,fingerprint,replayUntil,purpose,null);
    }

    private Prepared insert(Connection c,Effect intent,String fingerprint,Instant replayUntil,String purpose,
                            EffectAuditProducer.Origin origin) throws SQLException {
        Instant lostFrom = origin == null ? null : lostFrom(c, origin.scope());
        if (lostFrom != null && replayUntil != null) { // A lost call can have been the first one with this key.
            Instant until = lostFrom.plus(Duration.between(intent.recordedAt(), replayUntil));
            replayUntil = until.isAfter(intent.recordedAt()) ? until : null;
        }
        int inserted;
        try (PreparedStatement s = c.prepareStatement("""
                insert into effect.ledger (thread_name, node_id, idempotency_key, target, state, detail, recorded_at,
                    request_fingerprint, replay_until, purpose)
                values (?, ?, ?, ?, 'INTENDED', ?, ?, ?, ?, ?) on conflict do nothing
                """)) {
            bind(s, intent.key());
            s.setString(4, intent.target()); s.setString(5, intent.detail());
            s.setTimestamp(6, Timestamp.from(intent.recordedAt())); s.setString(7, fingerprint);
            s.setTimestamp(8, replayUntil == null ? null : Timestamp.from(replayUntil));
            s.setString(9, purpose);
            inserted = s.executeUpdate();
        }
        // Separate statement: at READ COMMITTED it sees a concurrent winner even when INSERT's snapshot did not.
        try (PreparedStatement s = c.prepareStatement(SELECT + WHERE + " for update")) {
            bind(s, intent.key());
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) throw new IllegalStateException("committed effect intent is missing");
                Prepared stored = prepared(r);
                if (fingerprint != null && !purpose.equals(r.getString("purpose"))) {
                    throw new EffectConflictException("ordinary effect and compensation identities cannot be reused");
                }
                if (!stored.effect().target().equals(intent.target())) {
                    throw new EffectConflictException("effect key is already bound to another target");
                }
                if (fingerprint != null && !fingerprint.equals(r.getString("request_fingerprint"))) {
                    throw new EffectConflictException("effect key is bound to another or unverified request");
                }
                if(inserted==1) {
                    var initial=journal(c,intent.key(),null,EffectState.INTENDED,"effect.intended");
                    if(origin!=null) {
                        projection.bindFresh(c,Objects.requireNonNull(initial),origin);
                        projection.capture(c,initial);
                    }
                } else if(origin!=null) projection.requireOrigin(c,intent.key(),origin);
                return lostFrom == null || stored.attempted() ? stored
                        : new Prepared(stored.effect(), true, stored.replayUntil(), stored.createdAt());
            }
        }
    }

    @Override
    public Effect recordOutcome(EffectKey key, EffectState outcome, String detail) {
        Objects.requireNonNull(key, "key"); Objects.requireNonNull(outcome, "outcome");
        if (detail != null && detail.length() > Effect.MAX_DETAIL_LENGTH) {
            throw new IllegalArgumentException("effect detail is too long");
        }
        return transaction(c -> outcome(c, key, outcome, detail));
    }

    private Effect outcome(Connection c, EffectKey key, EffectState outcome, String detail) throws SQLException {
        Effect current = locked(c, key).effect();
        if (current.state() == outcome) return current;
        if (!current.state().canMoveTo(outcome)) throw new IllegalStateException("illegal effect transition");
        try (PreparedStatement s = c.prepareStatement("update effect.ledger set state = ?, detail = ?, "
                + "recorded_at = clock_timestamp()" + WHERE + " returning *")) {
            s.setString(1, outcome.name()); s.setString(2, detail); bind(s, key, 3);
            try (ResultSet r = s.executeQuery()) {
                r.next(); Effect result = read(r);
                journal(c, key, current.state(), outcome, "effect.outcome");
                closeQueue(c, key);
                return result;
            }
        }
    }

    private static void closeQueue(Connection c, EffectKey key) throws SQLException {
        try (PreparedStatement close = c.prepareStatement("update effect.manual_resolution "
                + "set closed_at = clock_timestamp()" + WHERE + " and closed_at is null")) {
            bind(close, key); close.executeUpdate();
        }
    }

    public Optional<Effect> find(EffectKey key) {
        Objects.requireNonNull(key, "key");
        return transaction(c -> {
            try (PreparedStatement s = c.prepareStatement(SELECT + WHERE)) {
                bind(s, key);
                try (ResultSet r = s.executeQuery()) { return r.next() ? Optional.of(read(r)) : Optional.empty(); }
            }
        });
    }

    @Override
    public List<Effect> findUnresolved(ThreadId threadId) {
        Objects.requireNonNull(threadId, "threadId");
        return transaction(c -> {
            try (PreparedStatement s = c.prepareStatement(SELECT + " where thread_name = ? and state = 'INTENDED' "
                    + "order by created_at, node_id, idempotency_key")) {
                s.setString(1, threadId.value());
                List<Effect> result = new ArrayList<>();
                try (ResultSet r = s.executeQuery()) { while (r.next()) result.add(read(r)); }
                return List.copyOf(result);
            }
        });
    }

    /** Committed before dispatch. On a crash, true means a call MAY have reached the target. */
    public void markAttempted(EffectKey key) {
        transaction(c -> {
            Prepared current = locked(c, key);
            if (current.effect().state() != EffectState.INTENDED) throw new IllegalStateException("effect is resolved");
            if (!current.attempted()) {
                try (PreparedStatement s = c.prepareStatement("update effect.ledger set attempted = true" + WHERE)) {
                    bind(s, key); s.executeUpdate();
                }
                journal(c, key, EffectState.INTENDED, EffectState.INTENDED, "effect.dispatch");
            }
            return null;
        });
    }

    public void requireManualResolution(EffectKey key, String reason) {
        requireManualResolution(key, reason, true);
    }

    /** @param again whether to note it again if it is already open for this reason
     *  @return whether it was noted */
    boolean requireManualResolution(EffectKey key, String reason, boolean again) {
        Checks.requireText("reason", reason, 64);
        return transaction(c -> {
            Prepared stored = locked(c, key);
            Effect current = stored.effect();
            if (!stored.attempted() && UNKNOWN.equals(reason)) {
                // Not by this database, but by the one whose backup it is (insert). There is no dispatch to journal.
                try (PreparedStatement s = c.prepareStatement("update effect.ledger set attempted = true" + WHERE)) {
                    bind(s, key); s.executeUpdate();
                }
            }
            if (!again) {
                try (PreparedStatement s = c.prepareStatement("select 1 from effect.manual_resolution" + WHERE
                        + " and closed_at is null and reason = ?")) {
                    bind(s, key); s.setString(4, reason);
                    try (ResultSet r = s.executeQuery()) {
                        if (r.next()) return false;
                    }
                }
            }
            queue(c, key, current.state(), reason);
            return true;
        });
    }

    private void queue(Connection c, EffectKey key, EffectState state, String reason) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                insert into effect.manual_resolution (thread_name, node_id, idempotency_key, reason)
                values (?, ?, ?, ?) on conflict (thread_name, node_id, idempotency_key) do update
                set reason = excluded.reason, last_seen = clock_timestamp(), closed_at = null
                """)) {
            bind(s, key); s.setString(4, reason); s.executeUpdate();
        }
        journal(c, key, state, state, reason);
    }

    /** Whether the service has refused to undo this effect, and nobody has done it in another way yet. */
    static boolean awaitsUndo(Connection c, EffectKey key) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("select 1 from effect.manual_resolution" + WHERE
                + " and closed_at is null and reason = ?")) {
            bind(s, key); s.setString(4, NOT_UNDONE);
            try (ResultSet r = s.executeQuery()) { return r.next(); }
        }
    }

    /** The effect that this one undoes, or is there to undo. */
    Optional<EffectKey> undoneBy(EffectKey compensation) {
        return transaction(c -> original(c, compensation));
    }

    private static Optional<EffectKey> original(Connection c, EffectKey compensation) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("select thread_name, node_id, idempotency_key from effect.compensation "
                + "where thread_name = ? and compensation_node = ? and compensation_key = ?")) {
            bind(s, compensation);
            try (ResultSet r = s.executeQuery()) { return r.next() ? Optional.of(key(r)) : Optional.empty(); }
        }
    }

    private static void lock(Connection c, EffectKey key) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("select pg_advisory_xact_lock(?, ?)")) {
            s.setInt(1, LOCK_CLASS); s.setInt(2, lockKey(key)); s.execute();
        }
    }

    /**
     * Applies a retained decision after all row locks are held; audit and current authority/policy precede mutation. If the
     * effect is there to undo another one, that one is changed as well, because the workflow may have no step left that does it.
     */
    Effect applyManualDecision(long decisionId, EffectKey key, EffectState desired,
                               Runnable currentAuthority, java.util.function.Supplier<Decision> recheckPolicy) {
        if (projection == null) throw new IllegalStateException("scoped effect audit producer is not configured");
        if (decisionId < 1 || desired == null || desired == EffectState.INTENDED)
            throw new IllegalArgumentException("invalid manual effect decision");
        Objects.requireNonNull(currentAuthority);Objects.requireNonNull(recheckPolicy);
        return boundedTransaction(c -> {
            // Serialize the terminal mutation with automatic dispatch/reconciliation, which holds the same
            // session advisory lock across target I/O. The transaction lock is bounded by lock_timeout.
            // First the effect that this one undoes, in the order of the automatic work.
            Optional<EffectKey> original=original(c,key);
            if(original.isPresent())lock(c,original.get());
            lock(c,key);
            lockManualInstance(c,key);
            if(original.isPresent())locked(c,original.get());
            Effect current=locked(c,key).effect();
            // Retained attribution must remain intact even when replaying an already-applied decision.
            projection.bound(c,key).orElseThrow(()->new IllegalStateException("effect audit scope is unavailable"));
            try(var q=c.prepareStatement("select desired_state,actor_kind,actor_id,source_key from effect.manual_decision where decision_id=? and thread_name=? and node_id=? and idempotency_key=?")) {
                q.setLong(1,decisionId);bind(q,key,2);
                try(var r=q.executeQuery()) {
                    if(!r.next() || !desired.name().equals(r.getString(1)) || !"USER".equals(r.getString(2)))
                        throw new IllegalStateException("manual decision does not match this effect");
                }
            }
            try(var q=c.prepareStatement("select effect_event_id,resulting_state from effect.manual_decision_applied where decision_id=?")) {
                q.setLong(1,decisionId);try(var r=q.executeQuery()) {
                    if(r.next()) {
                        if(!desired.name().equals(r.getString(2)) || current.state()!=desired)
                            throw new IllegalStateException("applied manual decision readback differs");
                        currentAuthority.run();
                        Decision fresh=Objects.requireNonNull(recheckPolicy.get());
                        if(!fresh.allows()) throw new io.github.bassemzohdy.openworkflow.agentic.runtime.policy.PolicyDenied(fresh);
                        currentAuthority.run();
                        return current;
                    }
                }
            }
            if(desired==EffectState.COMPENSATED) {
                if(current.state()!=EffectState.CONFIRMED||!awaitsUndo(c,key))throw new IllegalStateException("effect no longer waits for somebody to undo it");
            } else {
                if(current.state()!=EffectState.INTENDED) throw new IllegalStateException("effect is no longer unresolved");
                if(!lockedAttempted(c,key)) throw new IllegalStateException("effect has not been attempted");
                if(!hasUnknown(c,key)) throw new IllegalStateException("effect has no retained unknown outcome");
            }
            // Row-lock waits above may have consumed token or made authorization stale.
            currentAuthority.run();
            Decision fresh=Objects.requireNonNull(recheckPolicy.get());
            if(!fresh.allows()) throw new io.github.bassemzohdy.openworkflow.agentic.runtime.policy.PolicyDenied(fresh);
            currentAuthority.run();
            try(var q=c.prepareStatement("update effect.ledger set state=?,detail=?,recorded_at=clock_timestamp()"+WHERE+" and state=? returning *")) {
                q.setString(1,desired.name());q.setString(2,"manual resolution");bind(q,key,3);q.setString(6,current.state().name());
                try(var r=q.executeQuery()) {
                    if(!r.next()) throw new IllegalStateException("effect resolution lost its unresolved state");
                    Effect resolved=read(r);EffectAuditProducer.Fact fact=journal(c,key,current.state(),desired,"effect.outcome");
                    try(var applied=c.prepareStatement("insert into effect.manual_decision_applied(decision_id,thread_name,node_id,idempotency_key,effect_event_id,resulting_state) values(?,?,?,?,?,?)")) {
                        applied.setLong(1,decisionId);bind(applied,key,2);applied.setLong(5,fact.id());applied.setString(6,desired.name());applied.executeUpdate();
                    }
                    closeQueue(c,key);
                    if(original.isPresent())settleOriginal(c,original.get(),desired);
                    return resolved;
                }
            }
        });
    }

    private static boolean lockedAttempted(Connection c,EffectKey key) throws SQLException {
        try(var q=c.prepareStatement("select attempted from effect.ledger"+WHERE)) {bind(q,key);try(var r=q.executeQuery()){return r.next()&&r.getBoolean(1);}}
    }
    private static boolean hasUnknown(Connection c,EffectKey key) throws SQLException {
        try(var q=c.prepareStatement("select 1 from effect.event"+WHERE+" and reason='effect.outcome.unknown' and from_state='INTENDED' and to_state='INTENDED' limit 1")) {bind(q,key);try(var r=q.executeQuery()){return r.next();}}
    }
    private static void lockManualInstance(Connection c,EffectKey key) throws SQLException {
        try(var q=c.prepareStatement("""
            select r.id from effect.audit_scope s join task.instance r on r.id=s.registry_instance_id
            where s.thread_name=? and s.node_id=? and s.idempotency_key=? for update of r
            """)) {bind(q,key);try(var r=q.executeQuery()){if(!r.next())throw new IllegalStateException("effect scope has no current registry instance");}}
    }
    /** The same as when the service itself had answered to the undo. */
    private void settleOriginal(Connection c, EffectKey original, EffectState undo) throws SQLException {
        EffectState state = locked(c, original).effect().state();
        if (state != EffectState.CONFIRMED) return; // Somebody has undone it already.
        if (undo == EffectState.CONFIRMED) outcome(c, original, EffectState.COMPENSATED, "compensation.confirmed");
        else if (undo == EffectState.FAILED && !awaitsUndo(c, original)) queue(c, original, state, NOT_UNDONE);
    }

    /** Bounded, thread-scoped internal queue; public operator access requires the verified caller/PEP integration. */
    public List<ManualEffect> manualQueue(ThreadId thread, int limit) {
        Objects.requireNonNull(thread, "thread"); Checks.requireInRange("limit", limit, 1, 200);
        return transaction(c -> {
            try (PreparedStatement s = c.prepareStatement("select * from effect.manual_resolution "
                    + "where thread_name = ? and closed_at is null order by first_seen, node_id, idempotency_key limit ?")) {
                s.setString(1, thread.value()); s.setInt(2, limit);
                List<ManualEffect> result = new ArrayList<>();
                try (ResultSet r = s.executeQuery()) {
                    while (r.next()) result.add(new ManualEffect(key(r), r.getString("reason"),
                            r.getTimestamp("first_seen").toInstant(), r.getTimestamp("last_seen").toInstant()));
                }
                return List.copyOf(result);
            }
        });
    }

    /** Links exactly one persisted compensation to an original. Both effects share the original scope. */
    private static void linkCompensation(Connection c, EffectKey original, EffectKey compensation) throws SQLException {
            try (PreparedStatement s = c.prepareStatement("""
                    insert into effect.compensation (thread_name, node_id, idempotency_key, compensation_node,
                        compensation_key) values (?, ?, ?, ?, ?) on conflict do nothing
                    """)) {
                bind(s, original); s.setString(4, compensation.nodeId());
                s.setString(5, compensation.idempotencyKey()); s.executeUpdate();
            }
            try (PreparedStatement s = c.prepareStatement("select compensation_node, compensation_key "
                    + "from effect.compensation" + WHERE)) {
                bind(s, original);
                try (ResultSet r = s.executeQuery()) {
                    if (!r.next() || !compensation.nodeId().equals(r.getString(1))
                            || !compensation.idempotencyKey().equals(r.getString(2))) {
                        throw new IllegalStateException("original is bound to another compensation");
                    }
                }
            }
    }

    /** Refuse silently treating a retained scoped effect as an unaudited legacy effect. */
    void requireUnscoped(EffectKey key) {
        Objects.requireNonNull(key);
        transaction(c -> {
            // V77 is absent on older migration baselines; it is the first version that can contain scopes.
            try(var q=c.prepareStatement("select pg_catalog.to_regclass('effect.audit_scope')" );var r=q.executeQuery()) {
                if(!r.next())throw new IllegalStateException("effect scope catalog is unavailable");
                if(r.getString(1)==null) {
                    try(var history=c.prepareStatement("select exists(select 1 from public.flyway_schema_history where version='77' and success)");
                        var versions=history.executeQuery()) {
                        if(!versions.next() || versions.getBoolean(1))
                            throw new IllegalStateException("effect scope table is missing after migration");
                    }
                    return null;
                }
            }
            try(var q=c.prepareStatement("select 1 from effect.audit_scope"+WHERE)) {
                bind(q,key);try(var r=q.executeQuery()) {
                    if(r.next())throw new IllegalStateException("scoped effect requires audited execution");
                }
            }
            return null;
        });
    }

    /** Session lock, not a network-spanning transaction. Competing workers fail without waiting. */
    public <T> T exclusively(EffectKey key, Supplier<T> work) {
        return isolated(()->claim(key,work));
    }

    private <T> T claim(EffectKey key,Supplier<T> work) {
        int lock = lockKey(key);
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(true);
            try (PreparedStatement s = c.prepareStatement("select pg_try_advisory_lock(?, ?)")) {
                s.setInt(1, LOCK_CLASS); s.setInt(2, lock);
                try (ResultSet r = s.executeQuery()) {
                    r.next();
                    if (!r.getBoolean(1)) throw new EffectBusyException();
                }
            }
            try { return work.get(); }
            finally {
                try (PreparedStatement s = c.prepareStatement("select pg_advisory_unlock(?, ?)")) {
                    s.setInt(1, LOCK_CLASS); s.setInt(2, lock); s.execute();
                }
            }
        } catch (SQLException e) { throw new StoreUnavailableException("effect claim database failed", e); }
    }

    private static int lockKey(EffectKey key) {
        byte[] digest=java.util.HexFormat.of().parseHex(CanonicalEncoder.sha256Hex(
                new CanonicalEncoder("oa.effect.lock.v1").text(key.threadId().value())
                        .text(key.nodeId()).text(key.idempotencyKey()).toBytes()));
        return ByteBuffer.wrap(digest).getInt();
    }

    public static class EffectBusyException extends RuntimeException {
        public EffectBusyException() { super("effect is being handled by another worker; retry later with the same key"); }
    }

    /** The key stands for something else. No later attempt with it can succeed. */
    public static class EffectConflictException extends IllegalStateException {
        public EffectConflictException(String message) { super(message); }
    }

    private static Prepared locked(Connection c, EffectKey key) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(SELECT + WHERE + " for update")) {
            bind(s, key);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) throw new NoSuchElementException("effect intent does not exist");
                return prepared(r);
            }
        }
    }

    private static Prepared prepared(ResultSet r) throws SQLException {
        Timestamp until = r.getTimestamp("replay_until");
        return new Prepared(read(r), r.getBoolean("attempted"), until == null ? null : until.toInstant(),
                r.getTimestamp("created_at").toInstant());
    }

    private static Effect read(ResultSet r) throws SQLException {
        EffectKey key = key(r);
        return new Effect(key.threadId(), key.nodeId(), key.idempotencyKey(), r.getString("target"),
                EffectState.valueOf(r.getString("state")), r.getString("detail"),
                r.getTimestamp("recorded_at").toInstant());
    }

    private static EffectKey key(ResultSet r) throws SQLException {
        return new EffectKey(ThreadId.parse(r.getString("thread_name")), r.getString("node_id"),
                r.getString("idempotency_key"));
    }

    private static void bind(PreparedStatement s, EffectKey key) throws SQLException { bind(s, key, 1); }
    private static void bind(PreparedStatement s, EffectKey key, int offset) throws SQLException {
        s.setString(offset, key.threadId().value()); s.setString(offset + 1, key.nodeId());
        s.setString(offset + 2, key.idempotencyKey());
    }

    private EffectAuditProducer.Fact journal(Connection c, EffectKey key, EffectState from, EffectState to, String reason)
            throws SQLException {
        EffectAuditProducer.Fact fact;
        try (PreparedStatement s = c.prepareStatement("""
                insert into effect.event (thread_name, node_id, idempotency_key, from_state, to_state, reason)
                values (?, ?, ?, ?, ?, ?)
                """+(projection==null?"":" returning id,occurred_at"))) {
            bind(s, key); s.setString(4, from == null ? null : from.name());
            s.setString(5, to.name()); s.setString(6, reason);
            if(projection==null){s.executeUpdate();return null;}
            try(var r=s.executeQuery()) {
                r.next();fact=new EffectAuditProducer.Fact(r.getLong(1),r.getTimestamp(2).toInstant(),key,from,to,reason);
            }
        }
        projection.capture(c,fact);return fact;
    }

    private <T> T transaction(Transactions.Work<T> work) {
        return isolated(()->Transactions.inTransaction(dataSource,work));
    }
    private <T> T boundedTransaction(Transactions.Work<T> work) {
        return isolated(()->Transactions.inBoundedPostgresTransaction(dataSource,work,2_000,5_000,5_000));
    }
    private <T> T isolated(Supplier<T> work) {
        if(projection==null)return work.get(); // Existing legacy/CDI behavior remains unchanged.
        Transaction suspended;
        try{suspended=transactions.suspend();}catch(Exception failed){throw new StoreUnavailableException("caller transaction cannot be suspended",failed);}
        Throwable primary=null;
        try{return work.get();}
        catch(RuntimeException | Error failed){primary=failed;throw failed;}
        finally {
            if(suspended!=null)try{transactions.resume(suspended);}
            catch(Exception failed){
                if(primary==null)throw new StoreUnavailableException("caller transaction cannot be resumed",failed);
                if(primary!=failed)primary.addSuppressed(failed);
            }
        }
    }
}
