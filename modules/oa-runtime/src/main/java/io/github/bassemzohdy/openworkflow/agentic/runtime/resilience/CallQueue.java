package io.github.bassemzohdy.openworkflow.agentic.runtime.resilience;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Decides which calls may be made now. The others wait here, without a thread: for each service in the order in which they
 * came, and the services take turns. So a service that does not answer holds up the calls to itself, and no others as long as
 * the limit for all of them is not reached.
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
    }

    private final int perService;
    private final int total;
    /** Those with calls. The first one has waited longest for its turn. */
    private final Map<String, Service<C>> services = new LinkedHashMap<>();
    private int running;
    private int waiting;

    CallQueue(int perService, int total) {
        if (perService < 1 || total < perService) {
            throw new IllegalArgumentException("agentic.calls.max-concurrent-per-service (" + perService
                    + ") must be at least 1, and agentic.calls.max-concurrent (" + total + ") not less");
        }
        this.perService = perService;
        this.total = total;
    }

    /** Whether the call may be made now. Otherwise it waits, and {@link #done} returns it later. */
    synchronized boolean add(C call) {
        Service<C> service = services.computeIfAbsent(call.service(), name -> new Service<>());
        if (running < total && service.running < perService) { // Then none of this service waits.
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
        List<C> next = new ArrayList<>();
        for (C call = poll(); call != null; call = poll()) {
            next.add(call);
        }
        removeIdle();
        return next;
    }

    private C poll() {
        if (running >= total) {
            return null;
        }
        for (Map.Entry<String, Service<C>> entry : services.entrySet()) {
            Service<C> service = entry.getValue();
            while (service.running < perService && !service.waiting.isEmpty()) {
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
        services.values().removeIf(service -> service.running == 0 && service.waiting.isEmpty());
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
