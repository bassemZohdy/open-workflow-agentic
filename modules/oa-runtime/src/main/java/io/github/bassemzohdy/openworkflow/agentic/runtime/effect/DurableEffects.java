package io.github.bassemzohdy.openworkflow.agentic.runtime.effect;

import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.Effect;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectCommand;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectKey;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectScope;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectState;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.ResourceCallScope;
import io.github.bassemzohdy.openworkflow.agentic.contracts.port.EffectTarget;
import io.github.bassemzohdy.openworkflow.agentic.contracts.port.EffectTarget.Reply;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.AuthorityLostException;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import org.jboss.logging.Logger;

/**
 * Opt-in execution boundary for governed adapters. Does not intercept arbitrary Flow HTTP tasks. Unknown outcomes
 * stay INTENDED; callers must test the returned state before continuing. No credential/policy/target is inferred from
 * user input. Adapters own authorization, read-only lookup and finite network timeouts.
 * Observed thread interruption throws CancellationException with the flag preserved. Committed intent/attempt/outcome
 * facts stay retained; cancellation is never proof of non-application and must not cause a retry under a new key.
 */
@ApplicationScoped
@Transactional(Transactional.TxType.NOT_SUPPORTED)
public class DurableEffects {
    private static final Logger LOG = Logger.getLogger(DurableEffects.class);
    /** The most facts that one effect can have in the audit trail. */
    static final int MAX_FACTS = 128;
    private static final String METRIC = "agentic.effects.outcomes";
    /** Somebody has to take back what a call did, because the service refused to. */
    private static final String NOT_UNDONE = "not_undone";
    private static final List<String> OUTCOMES = List.of("confirmed", "failed", "unknown", "compensated", NOT_UNDONE);
    private final JdbcEffectLedger ledger;
    private final Clock clock;
    private final EffectTelemetry telemetry;
    @Inject MeterRegistry metrics;
    // Each active call uses a claim connection and short transaction connections. Avoid unbounded pool claims.
    private final Semaphore slots = new Semaphore(4);

    @Inject
    public DurableEffects(JdbcEffectLedger ledger,EffectTelemetry telemetry) { this(ledger,Clock.systemUTC(),telemetry); }
    public DurableEffects(JdbcEffectLedger ledger) {this(ledger,Clock.systemUTC());}
    public DurableEffects(JdbcEffectLedger ledger, Clock clock) {
        this(ledger,clock,EffectTelemetry.noop());
    }
    public DurableEffects(JdbcEffectLedger ledger,Clock clock,EffectTelemetry telemetry) {
        this.ledger = Objects.requireNonNull(ledger); this.clock = Objects.requireNonNull(clock);this.telemetry=Objects.requireNonNull(telemetry);
    }

    public Effect execute(EffectCommand command, EffectTarget target) {
        Effect result=telemetry.effect(EffectTelemetry.Operation.EXECUTE,()->executeCommand(command,target,null,null));
        requireNotInterrupted(); // Claim release and optional tracing cleanup can block after the inner outcome check.
        return result;
    }

    /** Explicit audited resource composition; scope/history are trusted internal data, not dispatch authority. */
    public Effect executeResourceScoped(ResourceCallScope scope,EffectCommand command,EffectTarget target,EffectAuditHistory history) {
        Objects.requireNonNull(scope);Objects.requireNonNull(history);
        Effect result=telemetry.effect(EffectTelemetry.Operation.EXECUTE,()->executeCommand(command,target,scope,history));
        requireNotInterrupted();
        return result;
    }

    /** For a workflow instance itself. Its facts are in the central audit trail before the target is called. */
    public Effect executeScoped(EffectScope scope,EffectCommand command,EffectTarget target,EffectAuditHistory history) {
        Objects.requireNonNull(scope);Objects.requireNonNull(history);
        Effect result=telemetry.effect(EffectTelemetry.Operation.EXECUTE,()->executeCommand(command,target,true,
                window->ledger.prepareScoped(scope,command,window,clock.instant()),
                ()->{ history.observedHistory(scope,command.key(),MAX_FACTS); }));
        requireNotInterrupted();
        return result;
    }

    private Effect executeCommand(EffectCommand command,EffectTarget target,ResourceCallScope scope,EffectAuditHistory history) {
        return scope==null
                ? executeCommand(command,target,false,window->ledger.prepare(command,window,clock.instant()),()->{ })
                : executeCommand(command,target,true,window->ledger.prepareResourceScoped(scope,command,window,clock.instant()),
                        ()->{ history.observedResourceHistory(scope,command.key(),MAX_FACTS); });
    }

    private Effect executeCommand(EffectCommand command,EffectTarget target,boolean scoped,
                                  Function<Duration,JdbcEffectLedger.Prepared> prepare,Runnable audit) {
        requireNotInterrupted();
        requireTarget(command, target);
        requireNotInterrupted();
        if (!slots.tryAcquire()) throw new JdbcEffectLedger.EffectBusyException();
        try { return ledger.exclusively(command.key(), () -> {
            requireNotInterrupted();if(!scoped)ledger.requireUnscoped(command.key());
            requireNotInterrupted();return executeLocked(command, target,prepare,audit);
        }); }
        finally { slots.release(); }
    }

    private Effect executeLocked(EffectCommand command, EffectTarget target,
                                 Function<Duration,JdbcEffectLedger.Prepared> prepare,Runnable audit) {
        Duration window = Objects.requireNonNull(target.replayWindow(), "replayWindow");
        requireNotInterrupted();
        return executePrepared(command, target, prepare.apply(window),audit);
    }

    private Effect executePrepared(EffectCommand command, EffectTarget target, JdbcEffectLedger.Prepared prepared) {
        return executePrepared(command,target,prepared,() -> { });
    }
    private Effect executePrepared(EffectCommand command, EffectTarget target, JdbcEffectLedger.Prepared prepared,Runnable audit) {
        requireNotInterrupted();
        audit.run();
        requireNotInterrupted();
        Duration window = Objects.requireNonNull(target.replayWindow(), "replayWindow");
        requireNotInterrupted();
        Effect intent = prepared.effect();
        if (intent.state().isResolved()) return intent;
        Reply result;
        RuntimeException withheld = null;
        if (!prepared.attempted()) {
            ledger.markAttempted(command.key()); // This commit MUST succeed before dispatch.
            audit.run(); // The exact intent and dispatch facts must be centrally observed before target entry.
            requireNotInterrupted();
            var attempt = dispatch(target, command.key(), null);
            result = attempt.reply(); withheld = attempt.withheld();
        } else {
            var lookup = lookup(target, command.key());
            result = lookup.reply(); withheld = lookup.withheld();
            Instant now = clock.instant();
            if (result.outcome() == EffectTarget.Outcome.UNKNOWN) requireNotInterrupted();
            if (withheld == null && result.outcome() == EffectTarget.Outcome.UNKNOWN && prepared.replayUntil() != null
                    && now.isBefore(prepared.replayUntil()) && !window.isZero()
                    && now.isBefore(prepared.createdAt().plus(window))) {
                ledger.markAttempted(command.key()); // It is not yet, if only a restored backup made it uncertain.
                audit.run();
                requireNotInterrupted();
                var attempt = dispatch(target, command.key(), prepared);
                result = attempt.reply(); withheld = attempt.withheld();
            }
        }
        if (result.outcome() == EffectTarget.Outcome.UNKNOWN) {
            requireNotInterrupted();
            ledger.requireManualResolution(command.key(), JdbcEffectLedger.UNKNOWN);
            count("unknown");
            LOG.warnf("Effect awaits reconciliation: thread=%s node=%s", command.key().threadId(), command.key().nodeId());
            if (withheld != null) throw withheld;
            requireNotInterrupted();
            audit.run();
            requireNotInterrupted();
            Effect pending=ledger.find(command.key()).orElseThrow();
            requireNotInterrupted();
            return pending;
        }
        // Retain an observed target fact even if cancellation arrived during its I/O. This is history, not advancement.
        Effect resultEffect = ledger.recordOutcome(command.key(), result.outcome() == EffectTarget.Outcome.CONFIRMED
                ? EffectState.CONFIRMED : EffectState.FAILED, result.detail());
        count(resultEffect.state() == EffectState.CONFIRMED ? "confirmed" : "failed");
        if (withheld != null) throw withheld; // Retain history, but do not release the outcome to an unauthorized caller.
        requireNotInterrupted();
        audit.run();
        requireNotInterrupted();
        return resultEffect;
    }

    /** Compensation has its own durable intent/key; loss of its acknowledgment is recovered like any other effect. */
    public Effect compensate(EffectKey original, EffectCommand compensation, EffectTarget target) {
        Effect result=telemetry.effect(EffectTelemetry.Operation.COMPENSATE,()->compensateCommand(original,compensation,target,null,null));
        requireNotInterrupted();
        return result;
    }

    /**
     * For a workflow instance itself. An unknown outcome of the compensation is in the queue for somebody under its own key.
     * If the target refused it, the original is in the queue.
     *
     * @return the original, which is COMPENSATED only if the compensation is CONFIRMED or somebody has recorded that
     */
    public Effect compensateScoped(EffectScope scope,EffectKey original,EffectCommand compensation,EffectTarget target,
                                   EffectAuditHistory history) {
        Objects.requireNonNull(scope);Objects.requireNonNull(history);
        requireTarget(compensation, target);
        Runnable auditOriginal=()->history.observedHistory(scope,original,MAX_FACTS);
        Effect result=telemetry.effect(EffectTelemetry.Operation.COMPENSATE,()->{
            requireNotInterrupted();
            if (!slots.tryAcquire()) throw new JdbcEffectLedger.EffectBusyException();
            try {
                return ledger.exclusively(original, () -> {
                    requireNotInterrupted();
                    auditOriginal.run();
                    Effect before = ledger.find(original).orElseThrow();
                    if (before.state() == EffectState.COMPENSATED) return before;
                    if (before.state() == EffectState.INTENDED) throw new IllegalStateException("resolve original first");
                    Effect undo = ledger.exclusively(compensation.key(), () -> executePrepared(compensation, target,
                            ledger.prepareCompensationScoped(scope, original, compensation, target.replayWindow(), clock.instant()),
                            ()->history.observedHistory(scope,compensation.key(),MAX_FACTS)));
                    if (undo.state() == EffectState.CONFIRMED) {
                        ledger.recordOutcome(original, EffectState.COMPENSATED, "compensation.confirmed");
                        count("compensated");
                    } else if (undo.state() == EffectState.FAILED
                            && ledger.requireManualResolution(original, "effect.compensation.unresolved", false)) {
                        count(NOT_UNDONE);
                        LOG.warnf("Effect was not undone: thread=%s node=%s", original.threadId(), original.nodeId());
                    }
                    auditOriginal.run();
                    return ledger.find(original).orElseThrow();
                });
            } finally { slots.release(); }
        });
        requireNotInterrupted();
        return result;
    }

    /** Explicit audited compensation; current authority and a trustworthy target remain the caller's responsibility. */
    public Effect compensateResourceScoped(ResourceCallScope scope,EffectKey original,EffectCommand compensation,
                                           EffectTarget target,EffectAuditHistory history) {
        Objects.requireNonNull(scope);Objects.requireNonNull(history);
        if(!scope.threadId().equals(original.threadId()))throw new IllegalArgumentException("original effect belongs to another resource call");
        Effect result=telemetry.effect(EffectTelemetry.Operation.COMPENSATE,
                ()->compensateCommand(original,compensation,target,scope,history));
        requireNotInterrupted();return result;
    }
    private Effect compensateCommand(EffectKey original,EffectCommand compensation,EffectTarget target,
                                     ResourceCallScope scope,EffectAuditHistory history) {
        requireNotInterrupted();
        requireTarget(compensation, target);
        requireNotInterrupted();
        if (!original.threadId().equals(compensation.key().threadId()) || original.equals(compensation.key())) {
            throw new IllegalArgumentException("compensation requires another key in the original scope");
        }
        if (!slots.tryAcquire()) throw new JdbcEffectLedger.EffectBusyException();
        try {
            return ledger.exclusively(original, () -> {
                requireNotInterrupted();
                if(scope==null)ledger.requireUnscoped(original);
                requireNotInterrupted();
                Runnable auditOriginal=scope==null?() -> { }:() -> {history.observedResourceHistory(scope,original,128);};
                auditOriginal.run();requireNotInterrupted();
                Effect before = ledger.find(original).orElseThrow();
                requireNotInterrupted();
                if (before.state() == EffectState.INTENDED) throw new IllegalStateException("resolve original first");
                Effect undo = ledger.exclusively(compensation.key(), () -> {
                    requireNotInterrupted();
                    if(scope==null)ledger.requireUnscoped(compensation.key());
                    requireNotInterrupted();
                    Duration window=Objects.requireNonNull(target.replayWindow(),"replayWindow");
                    requireNotInterrupted();
                    JdbcEffectLedger.Prepared prepared = ledger.prepareCompensation(original, compensation,
                            window, clock.instant());
                    requireNotInterrupted();
                    Runnable auditUndo=scope==null?() -> { }:() -> {history.observedResourceHistory(scope,compensation.key(),128);};
                    if (before.state() == EffectState.COMPENSATED) {
                        if(scope!=null && prepared.effect().state()!=EffectState.CONFIRMED)
                            throw new IllegalStateException("compensation outcome differs from the original");
                        auditUndo.run();requireNotInterrupted();return prepared.effect();
                    }
                    return executePrepared(compensation, target, prepared,auditUndo);
                });
                if (before.state() == EffectState.COMPENSATED) {requireNotInterrupted();return before;}
                if (undo.state() == EffectState.CONFIRMED) {
                    Effect result = ledger.recordOutcome(original, EffectState.COMPENSATED, "compensation.confirmed");
                    count("compensated");
                    requireNotInterrupted();auditOriginal.run();
                    requireNotInterrupted();
                    return result;
                }
                requireNotInterrupted();
                ledger.requireManualResolution(original, "effect.compensation.unresolved");
                requireNotInterrupted();auditOriginal.run();
                requireNotInterrupted();
                Effect pending=ledger.find(original).orElseThrow();
                requireNotInterrupted();
                return pending;
            });
        } finally { slots.release(); }
    }

    private void count(String outcome) {
        if (metrics != null) metrics.counter(METRIC, "outcome", outcome).increment();
    }

    private static void requireTarget(EffectCommand command, EffectTarget target) {
        Objects.requireNonNull(command, "command"); Objects.requireNonNull(target, "target");
        if (!command.target().equals(target.target())) throw new IllegalArgumentException("adapter target mismatch");
    }

    /** Cooperative thread cancellation only; it is not a substitute for registry, lease or current identity checks. */
    private static void requireNotInterrupted() {
        if(Thread.currentThread().isInterrupted()) throw new CancellationException("effect caller interrupted");
    }

    private record DispatchAttempt(Reply reply, RuntimeException withheld) { }

    private DispatchAttempt dispatch(EffectTarget target, EffectKey key, JdbcEffectLedger.Prepared replay) {
        var withheld = new java.util.concurrent.atomic.AtomicReference<RuntimeException>();
        Reply reply = telemetry.target(EffectTelemetry.Operation.DISPATCH,()->{
            requireNotInterrupted(); // After blocking intent/attempt writes and telemetry setup, immediately before target I/O.
            if (replay != null) {
                // Setup may block and an adapter may withdraw or shorten its guarantee after the earlier lookup.
                Duration currentWindow = Objects.requireNonNull(target.replayWindow(), "replayWindow");
                requireNotInterrupted();
                Instant now = clock.instant();
                if (currentWindow.isZero() || currentWindow.isNegative() || !now.isBefore(replay.replayUntil())
                        || !now.isBefore(replay.createdAt().plus(currentWindow)))
                    return new Reply(EffectTarget.Outcome.UNKNOWN, null);
                if (!ledger.databaseReplayWindowOpen(replay, currentWindow))
                    return new Reply(EffectTarget.Outcome.UNKNOWN, null);
                requireNotInterrupted();
            }
            try { return Objects.requireNonNull(target.execute(key.idempotencyKey()), "target reply"); }
            catch (EffectTarget.ObservedOutcomeException observed) {
                withheld.set(observed.refusal());return observed.observed();
            } catch (AuthorityLostException lost) {
                withheld.set(lost); return new Reply(EffectTarget.Outcome.UNKNOWN, null);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); return new Reply(EffectTarget.Outcome.UNKNOWN, null);
            } catch (Exception e) { return new Reply(EffectTarget.Outcome.UNKNOWN, null); }
        });
        return new DispatchAttempt(reply,withheld.get());
    }

    private DispatchAttempt lookup(EffectTarget target, EffectKey key) {
        var withheld = new java.util.concurrent.atomic.AtomicReference<RuntimeException>();
        Reply reply=telemetry.target(EffectTelemetry.Operation.LOOKUP,()->{
            requireNotInterrupted();
            try { return Objects.requireNonNull(target.lookup(key.idempotencyKey()), "lookup reply"); }
            catch (EffectTarget.ObservedOutcomeException observed) {
                withheld.set(observed.refusal());return observed.observed();
            } catch (AuthorityLostException lost) {
                withheld.set(lost); return new Reply(EffectTarget.Outcome.UNKNOWN, null);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); return new Reply(EffectTarget.Outcome.UNKNOWN, null);
            } catch (Exception e) { return new Reply(EffectTarget.Outcome.UNKNOWN, null); }
        });
        return new DispatchAttempt(reply,withheld.get());
    }

    /** Counts from zero. Of a counter that only appears with its first event, a monitoring system does not see that event. */
    static void countFromStart(@Observes StartupEvent start, MeterRegistry metrics) {
        OUTCOMES.forEach(outcome -> metrics.counter(METRIC, "outcome", outcome));
    }
}
