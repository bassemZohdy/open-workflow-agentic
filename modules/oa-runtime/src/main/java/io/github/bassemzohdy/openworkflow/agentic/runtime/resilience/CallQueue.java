package io.github.bassemzohdy.openworkflow.agentic.runtime.resilience;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * Decides which calls may be made now. The others wait here, without a thread: for each service in the order in which they
 * came, and the services take turns. So a service that does not answer holds up the calls to itself, and no others as long as
 * the limit for all of them is not reached.
 *
 * <p>A service that fails again and again gets only one call at a time, until it works. If it says how long it wants to be left
 * alone, it is. No call fails because of that: it only waits longer.
 *
 * @param <C> a call
 */
final class CallQueue<C extends CallQueue.Call> {

    interface Call {
        String service();

        /** Whether nobody waits for the answer any more. Such a call is not made. */
        boolean isObsolete();
    }

    private static final class Service<C> {
        private final ArrayDeque<C> waiting = new ArrayDeque<>();
        private int running;
        private int limit;
        private int failures; // since the last good answer
        private long lastFailure;
        private long lastGood;
        private long pausedUntil;

        Service(int limit, long now) {
            this.limit = limit;
            lastFailure = now;
            lastGood = now;
            pausedUntil = now;
        }
    }

    /** So many failures one after another mean that the service does not work. */
    static final int FAILURES = 5;
    /** A service can ask for a longer time, but then one call tries it earlier. */
    static final Duration LONGEST_PAUSE = Duration.ofMinutes(5);
    /** So long a service without calls is remembered after a failure. */
    static final Duration MEMORY = Duration.ofMinutes(10);

    private final int perService;
    private final int total;
    private final LongSupplier clock;
    private final BooleanSupplier open;
    /** Those with calls. The first one has waited longest for its turn. */
    private final Map<String, Service<C>> services = new LinkedHashMap<>();
    private int running;
    private int waiting;

    /**
     * @param clock in nanoseconds
     * @param open whether calls may be made at all now. The others wait
     */
    CallQueue(int perService, int total, LongSupplier clock, BooleanSupplier open) {
        if (perService < 1 || total < perService) {
            throw new IllegalArgumentException("agentic.calls.max-concurrent-per-service (" + perService
                    + ") must be at least 1, and agentic.calls.max-concurrent (" + total + ") not less");
        }
        this.perService = perService;
        this.total = total;
        this.clock = clock;
        this.open = open;
    }

    private Service<C> service(String name) {
        return services.computeIfAbsent(name, unknown -> new Service<>(perService, clock.getAsLong()));
    }

    /** Whether the call may be made now. Otherwise it waits, and {@link #done} or {@link #next} returns it later. */
    synchronized boolean add(C call) {
        Service<C> service = service(call.service());
        if (running < total && open.getAsBoolean() && service.waiting.isEmpty() && isOpen(service)) {
            service.running++;
            running++;
            return true;
        }
        service.waiting.add(call);
        waiting++;
        return false;
    }

    /** One call to this service has ended. Returns those that may be made now. */
    synchronized List<C> done(String name) {
        Service<C> service = services.get(name);
        service.running--;
        running--;
        return next();
    }

    /** Those that may be made now, for example after a pause. */
    synchronized List<C> next() {
        List<C> next = new ArrayList<>();
        for (C call = poll(); call != null; call = poll()) {
            next.add(call);
        }
        removeIdle();
        return next;
    }

    /** The service did what it was asked for, or said why not. */
    synchronized void answered(String name) {
        Service<C> service = services.get(name);
        if (service != null) {
            service.failures = 0;
            service.lastGood = clock.getAsLong();
            service.limit = Math.min(perService, service.limit * 2);
        }
    }

    /**
     * The service said that it does not work now.
     *
     * @param pause how long it wants to be left alone, or zero
     * @return whether it has worked until now, and is slowed down from now on
     */
    synchronized boolean failed(String name, Duration pause) {
        Service<C> service = service(name);
        long now = clock.getAsLong();
        service.failures++;
        service.lastFailure = now;
        long end = now + (pause.compareTo(LONGEST_PAUSE) < 0 ? pause : LONGEST_PAUSE).toNanos();
        if (end - service.pausedUntil > 0) {
            service.pausedUntil = end;
        }
        boolean worked = service.limit == perService;
        if (service.failures >= FAILURES || !pause.isZero() || !worked) {
            service.limit = 1;
            return worked && (perService > 1 || service.failures == FAILURES);
        }
        return false;
    }

    /** A call made at this time got no answer. That counts only if no other call got one in the meantime. */
    synchronized boolean unanswered(String name, long since) {
        Service<C> service = services.get(name);
        return (service == null || service.lastGood - since <= 0) && failed(name, Duration.ZERO);
    }

    /** How long the service still wants to be left alone. */
    synchronized Duration pause(String name) {
        Service<C> service = services.get(name);
        return service == null ? Duration.ZERO : Duration.ofNanos(Math.max(0, service.pausedUntil - clock.getAsLong()));
    }

    /** The services that get fewer calls than usual. */
    synchronized int slowed() {
        return (int) services.values().stream().filter(service -> service.limit < perService).count();
    }

    private boolean isOpen(Service<C> service) {
        return service.running < service.limit && service.pausedUntil - clock.getAsLong() <= 0;
    }

    private C poll() {
        if (running >= total || !open.getAsBoolean()) {
            return null;
        }
        for (Map.Entry<String, Service<C>> entry : services.entrySet()) {
            Service<C> service = entry.getValue();
            while (!service.waiting.isEmpty() && isOpen(service)) {
                C call = service.waiting.remove();
                waiting--;
                if (!call.isObsolete()) {
                    service.running++;
                    running++;
                    services.remove(entry.getKey());
                    services.put(call.service(), service);
                    return call;
                }
            }
        }
        return null;
    }

    /** Otherwise the calls to a service that does not answer would stay after their workflows have ended. */
    synchronized void removeObsolete() {
        for (Service<C> service : services.values()) {
            int before = service.waiting.size();
            service.waiting.removeIf(Call::isObsolete);
            waiting -= before - service.waiting.size();
        }
        removeIdle();
    }

    private void removeIdle() {
        long now = clock.getAsLong();
        services.values().removeIf(service -> service.running == 0 && service.waiting.isEmpty()
                && (service.failures == 0 && service.limit == perService || now - service.lastFailure > MEMORY.toNanos()));
    }

    synchronized int running() {
        return running;
    }

    synchronized int waiting() {
        return waiting;
    }

    /** The service that most calls wait for. */
    synchronized String busiest() {
        Collection<Map.Entry<String, Service<C>>> all = services.entrySet();
        return all.isEmpty() ? "none"
                : Collections.max(all, (a, b) -> Integer.compare(a.getValue().waiting.size(), b.getValue().waiting.size())).getKey();
    }
}
