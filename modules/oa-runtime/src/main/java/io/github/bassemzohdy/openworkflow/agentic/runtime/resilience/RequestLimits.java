package io.github.bassemzohdy.openworkflow.agentic.runtime.resilience;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * One caller, or one tenant, cannot take all the time of the application. Whoever sends more requests than their share is told
 * when to come back. Only verified callers are counted, so nobody can use up the share of somebody else, and there are not more
 * entries than callers.
 */
@ApplicationScoped
public class RequestLimits {

    private record Caller(String tenant, String subject) {
    }

    /** What is left of a share. It fills up again all the time. */
    private static final class Share {
        private double left;
        private long since;

        Share(double left, long since) {
            this.left = left;
            this.since = since;
        }
    }

    private static final double NANOS = 1_000_000_000;
    /** Shares that are full again say nothing. They are removed this often. */
    private static final long CLEANING = Duration.ofMinutes(1).toNanos();

    private final int perCaller;
    private final int perTenant;
    private final int burstSeconds;
    private final LongSupplier clock;
    private final Counter refusedCallers;
    private final Counter refusedTenants;
    private final Map<Object, Share> shares = new HashMap<>();
    private long cleaned;

    @Inject
    public RequestLimits(RequestLimitSettings settings, MeterRegistry metrics) {
        this(settings.perCaller(), settings.perTenant(), settings.burstSeconds(), metrics, System::nanoTime);
    }

    /** @param clock in nanoseconds */
    RequestLimits(int perCaller, int perTenant, int burstSeconds, MeterRegistry metrics, LongSupplier clock) {
        if (perCaller < 0 || perTenant < 0 || burstSeconds < 1) {
            throw new IllegalArgumentException("agentic.requests.per-caller and per-tenant cannot be negative,"
                    + " and burst-seconds must be at least 1");
        }
        this.perCaller = perCaller;
        this.perTenant = perTenant;
        this.burstSeconds = burstSeconds;
        this.clock = clock;
        this.refusedCallers = refused(metrics, "caller");
        this.refusedTenants = refused(metrics, "tenant");
        this.cleaned = clock.getAsLong();
    }

    /** Counts from zero. Of a counter that only appears with its first event, a monitoring system does not see that event. */
    static void countFromStart(@Observes StartupEvent start, MeterRegistry metrics) {
        refused(metrics, "caller");
        refused(metrics, "tenant");
    }

    private static Counter refused(MeterRegistry metrics, String limit) {
        return Counter.builder("agentic.requests.refused").tag("limit", limit)
                .description("Requests over the limit of their caller or tenant").register(metrics);
    }

    /**
     * Counts a request.
     *
     * @return zero if it is taken, otherwise how long the caller has to wait for the next one. Then it does not count.
     */
    public synchronized Duration take(String tenant, String subject) {
        long now = clock.getAsLong();
        clean(now);
        Share caller = share(new Caller(tenant, subject), perCaller, now);
        Share all = share(tenant, perTenant, now);
        Duration wait = missing(caller, perCaller);
        if (!wait.isZero()) {
            refusedCallers.increment();
            return wait;
        }
        wait = missing(all, perTenant);
        if (!wait.isZero()) {
            refusedTenants.increment();
            return wait;
        }
        caller.left--;
        all.left--;
        return Duration.ZERO;
    }

    private Share share(Object of, int perSecond, long now) {
        Share share = shares.computeIfAbsent(of, unknown -> new Share((double) perSecond * burstSeconds, now));
        fill(share, perSecond, now);
        return share;
    }

    private void fill(Share share, int perSecond, long now) {
        share.left = Math.min((double) perSecond * burstSeconds, share.left + (now - share.since) / NANOS * perSecond);
        share.since = now;
    }

    private static Duration missing(Share share, int perSecond) {
        return perSecond == 0 || share.left >= 1 ? Duration.ZERO
                : Duration.ofNanos((long) Math.ceil((1 - share.left) / perSecond * NANOS));
    }

    private void clean(long now) {
        if (now - cleaned > CLEANING) {
            cleaned = now;
            shares.entrySet().removeIf(entry -> {
                int perSecond = entry.getKey() instanceof Caller ? perCaller : perTenant;
                fill(entry.getValue(), perSecond, now);
                return entry.getValue().left >= (double) perSecond * burstSeconds;
            });
        }
    }

    synchronized int size() {
        return shares.size();
    }
}
