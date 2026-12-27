package io.github.bassemzohdy.openworkflow.agentic.runtime.effect;

import io.github.bassemzohdy.openworkflow.agentic.contracts.common.ThreadId;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectKey;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectState;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectScope;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.ResourceCallScope;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerAuthority;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditAppendOnce;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditStoreException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.Transactions;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowLog;
import io.github.bassemzohdy.openworkflow.agentic.runtime.policy.Pep;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.TransactionManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * Settles calls that wait for somebody (ADR 0047, docs/lifecycle.md, 9.18): an operator has found out whether the service has
 * done what it was asked for, or has undone it in another way. A step that waits for that goes on. It also works after the
 * workflow has ended, because then nobody else will do it.
 */
@ApplicationScoped
public class EffectSettlement {
    private static final Logger LOG = Logger.getLogger(EffectSettlement.class);
    private static final String LOCK_TIMEOUT = "55P03";
    private static final int ATTEMPTS = 3;

    /** What an operator has found out. */
    public enum Finding {
        DONE("done", EffectState.CONFIRMED), NOT_DONE("not-done", EffectState.FAILED), UNDONE("undone", EffectState.COMPENSATED);

        private final String wire;
        private final EffectState state;

        Finding(String wire, EffectState state) {
            this.wire = wire;
            this.state = state;
        }

        /** The name in requests, answers and the audit trail. */
        public String wire() {
            return wire;
        }

        public static Optional<Finding> of(String wire) {
            for (Finding finding : values()) {
                if (finding.wire.equals(wire)) {
                    return Optional.of(finding);
                }
            }
            return Optional.empty();
        }
    }

    public enum Refusal {
        /** The workflow has made no such call. */
        NOT_FOUND,
        /** The call is being made now. */
        BUSY,
        /** There is nothing to settle, or not this. */
        CONFLICT,
        /** The outcome could not be recorded, or not all of it is in the audit trail. The same request can be sent again. */
        UNAVAILABLE
    }

    /** Why nothing was settled. The message is for the operator. */
    public static final class RefusedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final Refusal refusal;

        RefusedException(Refusal refusal, String message, Throwable cause) {
            super(message, cause);
            this.refusal = refusal;
        }

        public Refusal refusal() {
            return refusal;
        }
    }

    private record Call(EffectKey key, EffectState state, boolean attempted, boolean unknown, boolean awaitsUndo, EffectScope scope,
                        String resourceCall) {
    }

    private final DataSource dataSource;
    private final MeterRegistry metrics;
    private final JdbcEffectLedger ledger;
    private final EffectAuditHistory history;
    private final ManualEffectResolver resolver;

    @Inject
    public EffectSettlement(DataSource dataSource, TransactionManager transactions, Pep pep, MeterRegistry metrics) {
        this.dataSource = dataSource;
        this.metrics = metrics;
        var producer = new EffectAuditProducer();
        var audit = new AuditAppendOnce(dataSource);
        this.ledger = new JdbcEffectLedger(dataSource, transactions, producer);
        this.history = new EffectAuditHistory(dataSource, transactions, producer,
                new EffectAuditDelivery(dataSource, transactions, producer, audit::appendOnce));
        this.resolver = new ManualEffectResolver(dataSource, transactions, pep, audit, ledger);
    }

    /** For the container's proxy. */
    protected EffectSettlement() {
        dataSource = null;
        metrics = null;
        ledger = null;
        history = null;
        resolver = null;
    }

    /**
     * Records the outcome of a call. The caller has decided already that this operator may do it; that is decided again, with
     * their current rights, when the outcome is written.
     *
     * @param key  the key that the service got with the call, as the operator view shows it
     * @param note how the operator knows
     * @return false if this outcome was known already
     * @throws RefusedException if nothing was settled
     */
    public boolean settle(CallerAuthority authority, Ulid instance, String key, Finding finding, String note) {
        String tenant = authority.caller().tenant();
        Call call = find(tenant, instance, key).orElseThrow(() -> new RefusedException(Refusal.NOT_FOUND,
                "the workflow has made no such call", null));
        boolean settled = false;
        try {
            if (call.state() != finding.state) {
                requireOpen(call, finding);
                resolver.resolve(authority, call.key(), UlidGenerator.shared().next(), finding.state, "OPERATOR_VERIFIED", note);
                settled = true;
            }
            Optional<EffectKey> original = ledger.undoneBy(call.key());
            if (settled && original.isPresent() && finding != Finding.UNDONE) {
                metrics.counter(DurableEffects.METRIC, "outcome", finding == Finding.DONE ? "compensated"
                        : DurableEffects.NOT_UNDONE).increment();
            }
            // The step that waits for the outcome does this too. After the end of the workflow nobody else does.
            deliver(call, call.key());
            original.ifPresent(earlier -> deliver(call, earlier));
            return settled;
        } catch (JdbcEffectLedger.EffectBusyException busy) {
            throw busy(busy);
        } catch (StoreUnavailableException failed) {
            throw failed.getCause() instanceof SQLException sql && LOCK_TIMEOUT.equals(sql.getSQLState()) ? busy(failed)
                    : unavailable(settled, failed);
        } catch (AuditStoreException failed) {
            throw unavailable(settled, failed);
        } catch (IllegalStateException failed) {
            // Somebody else, or the service, may have been faster.
            if (!settled && find(tenant, instance, key).orElse(call).state() != call.state()) {
                throw new RefusedException(Refusal.CONFLICT, "the outcome of the call has just become known; read it again", failed);
            }
            throw unavailable(settled, failed);
        }
    }

    private void requireOpen(Call call, Finding finding) {
        if (finding == Finding.UNDONE) {
            if (!call.awaitsUndo()) {
                throw new RefusedException(Refusal.CONFLICT, call.state() == EffectState.INTENDED
                        ? "nobody knows yet whether the call was done" : "the call does not wait for somebody to undo it", null);
            }
            return;
        }
        if (call.state() != EffectState.INTENDED) {
            throw new RefusedException(Refusal.CONFLICT, "the outcome is known already: the call was "
                    + switch (call.state()) {
                        case CONFIRMED -> "done";
                        case COMPENSATED -> "done, and undone later";
                        default -> "not done";
                    }, null);
        }
        if (!call.attempted() && !call.unknown()) {
            throw new RefusedException(Refusal.CONFLICT, "the call was not made", null);
        }
        if (!call.unknown()) {
            // The process stopped during the call, and the workflow has not come back to it. If it is still being made, the
            // ledger is busy.
            ledger.exclusively(call.key(), () -> {
                if (ledger.find(call.key()).orElseThrow().state() == EffectState.INTENDED) {
                    ledger.requireManualResolution(call.key(), JdbcEffectLedger.UNKNOWN, false);
                }
                return null;
            });
        }
    }

    private Optional<Call> find(String tenant, Ulid instance, String key) {
        return Transactions.inTransaction(dataSource, c -> {
            try (var select = c.prepareStatement("""
                    select l.thread_name, l.node_id, l.state, l.attempted, a.owner_kind, a.owner_id, a.resource_call_key,
                           exists (select from effect.event e where e.thread_name = l.thread_name and e.node_id = l.node_id
                                      and e.idempotency_key = l.idempotency_key and e.reason = 'effect.outcome.unknown'),
                           coalesce(m.closed_at is null and m.reason = 'effect.compensation.unresolved', false)
                      from effect.audit_scope a join effect.ledger l using (thread_name, node_id, idempotency_key)
                      left join effect.manual_resolution m using (thread_name, node_id, idempotency_key)
                     where a.tenant = ? and a.registry_instance_id = ? and l.idempotency_key = ?""")) {
                select.setString(1, tenant);
                select.setString(2, instance.value());
                select.setString(3, key);
                try (ResultSet row = select.executeQuery()) {
                    if (!row.next()) {
                        return Optional.empty();
                    }
                    var call = new Call(new EffectKey(ThreadId.parse(row.getString(1)), row.getString(2), key),
                            EffectState.valueOf(row.getString(3)), row.getBoolean(4), row.getBoolean(8), row.getBoolean(9),
                            new EffectScope(tenant, instance, new Subject(SubjectKind.valueOf(row.getString(5)), row.getString(6))),
                            row.getString(7));
                    if (row.next()) {
                        throw new RefusedException(Refusal.CONFLICT, "several calls of the workflow have this key", null);
                    }
                    return Optional.of(call);
                }
            }
        });
    }

    /** Puts what the ledger has recorded into the audit trail. If the step does it at the same moment, one of the two repeats it. */
    private void deliver(Call call, EffectKey key) {
        ResourceCallScope resource = call.resourceCall() == null ? null
                : Transactions.inTransaction(dataSource, c -> EffectAuditProducer.resourceCall(c, call.resourceCall()));
        for (int attempt = 1; ; attempt++) {
            try {
                if (resource == null) {
                    history.observedHistory(call.scope(), key, DurableEffects.MAX_FACTS);
                } else {
                    history.observedResourceHistory(resource, key, DurableEffects.MAX_FACTS);
                }
                return;
            } catch (IllegalStateException changed) {
                if (attempt == ATTEMPTS) {
                    throw changed;
                }
                WorkflowLog.about(call.scope().instanceId(), key.nodeId(),
                        () -> LOG.debugf(changed, "the history of a call has changed while it was delivered"));
            }
        }
    }

    private static RefusedException busy(RuntimeException cause) {
        return new RefusedException(Refusal.BUSY, "the call is being made at the moment; send the request again later", cause);
    }

    private static RefusedException unavailable(boolean settled, RuntimeException cause) {
        return new RefusedException(Refusal.UNAVAILABLE, settled
                ? "the outcome is recorded, but not all of it is in the audit trail; send the same request again"
                : "the outcome could not be recorded; send the same request again", cause);
    }
}
