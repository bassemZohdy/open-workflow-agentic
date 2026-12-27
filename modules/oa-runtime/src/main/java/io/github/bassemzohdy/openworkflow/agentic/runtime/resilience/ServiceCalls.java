package io.github.bassemzohdy.openworkflow.agentic.runtime.resilience;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.EffectCalls;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.Backpressure;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.OrderlyStop;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.OwnContext;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.RunningCalls;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.TimeLimitGuard;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowHolders;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.quarkiverse.flow.providers.FaultToleranceProvider;
import io.quarkiverse.flow.providers.HttpClientProvider;
import io.quarkiverse.flow.recorders.WorkflowApplicationBuilderCustomizer;
import io.quarkus.arc.ClientProxy;
import io.quarkus.arc.Unremovable;
import io.quarkus.runtime.StartupEvent;
import io.serverlessworkflow.api.types.CallHTTP;
import io.serverlessworkflow.api.types.CallOpenAPI;
import io.serverlessworkflow.api.types.Endpoint;
import io.serverlessworkflow.api.types.TaskBase;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.WorkflowModel;
import io.serverlessworkflow.impl.WorkflowStatus;
import io.serverlessworkflow.impl.executors.CallableTask;
import io.serverlessworkflow.impl.executors.CallableTaskProxyBuilder;
import io.serverlessworkflow.impl.executors.http.HttpClientResolver;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientRequestFilter;
import jakarta.ws.rs.client.ClientResponseContext;
import jakarta.ws.rs.client.ClientResponseFilter;
import jakarta.ws.rs.core.HttpHeaders;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Keeps slow services from using up the process (ADR 0037, docs/lifecycle.md, 9.19). The engine occupies a thread for each
 * call until the service has answered. Without a limit one service that does not answer would take all threads, also those
 * for the checkpoints and the API.
 *
 * <p>So only some calls are made at the same time, and the others wait without a thread. If too many wait, no new workflow
 * is started. All wait while this process cannot record an answer, or another one may go on with its workflows. The steps that go through the effect ledger have a limit of their own, see {@link EffectCalls}.
 */
@ApplicationScoped
@Unremovable
public class ServiceCalls implements WorkflowApplicationBuilderCustomizer, Backpressure, RunningCalls {

    private static final Logger LOG = Logger.getLogger(ServiceCalls.class);
    private static final Duration SWEEP = Duration.ofSeconds(5);
    private static final long NOT_AGAIN_BEFORE = TimeUnit.MINUTES.toNanos(1);

    private final CallQueue<Call> queue;
    private final int maxConcurrent;
    private final int maxWaiting;
    private final EffectCalls ledger;
    private final TimeLimitGuard limits;
    private final OrderlyStop end;
    private final HttpClientProvider clients;
    private final FaultToleranceProvider guards;
    private final ObjectMapper json;
    private final Timer waited;
    private final Counter refused;
    private final AtomicBoolean sweeping = new AtomicBoolean();
    private final Set<String> pausing = ConcurrentHashMap.newKeySet();
    private final Set<String> traced;
    private final AtomicLong lastWarning = new AtomicLong(System.nanoTime() - NOT_AGAIN_BEFORE);
    private final Set<Client> prepared = Collections.newSetFromMap(new WeakHashMap<>());

    @Inject
    public ServiceCalls(ServiceCallSettings settings, EffectCalls ledger, TimeLimitGuard limits, HttpClientProvider clients,
                        FaultToleranceProvider guards, ObjectMapper json, MeterRegistry metrics, WorkflowHolders holders,
                        OrderlyStop end) {
        this.queue = new CallQueue<>(settings.maxConcurrentPerService(), settings.maxConcurrent(), System::nanoTime,
                () -> !end.isStopping() && holders.mayCall());
        this.maxConcurrent = settings.maxConcurrent();
        this.maxWaiting = settings.maxWaiting();
        this.traced = settings.sendTraceparentTo().orElse(List.of()).stream().map(ServiceCalls::service)
                .collect(Collectors.toUnmodifiableSet());
        if (maxWaiting < 1) {
            throw new IllegalArgumentException("agentic.calls.max-waiting must be at least 1");
        }
        this.ledger = ledger;
        this.limits = limits;
        this.end = end;
        this.clients = clients;
        this.guards = guards;
        this.json = json;
        // The registry can be older than this application, when a process runs several, one after the other. It would keep the
        // gauges of the earlier one, and these show nothing.
        for (String name : List.of("agentic.calls.running", "agentic.calls.waiting", "agentic.calls.slowed.services")) {
            metrics.find(name).meters().forEach(metrics::remove);
        }
        Gauge.builder("agentic.calls.running", queue, CallQueue::running)
                .description("Calls to outside services that are being made").register(metrics);
        Gauge.builder("agentic.calls.waiting", queue, CallQueue::waiting)
                .description("Calls to outside services that wait for their turn").register(metrics);
        Gauge.builder("agentic.calls.slowed.services", queue, CallQueue::slowed)
                .description("Services that get fewer calls than usual, because they fail").register(metrics);
        this.waited = Timer.builder("agentic.calls.waited")
                .description("How long calls to outside services had to wait for their turn").register(metrics);
        this.refused = Counter.builder("agentic.calls.refused.starts")
                .description("Workflows that were not started because too many calls wait").register(metrics);
    }

    /** For the container's proxy. */
    protected ServiceCalls() {
        queue = null;
        traced = null;
        maxConcurrent = 0;
        maxWaiting = 0;
        ledger = null;
        limits = null;
        end = null;
        clients = null;
        guards = null;
        json = null;
        waited = null;
        refused = null;
    }

    void check(@Observes StartupEvent starting,
               @ConfigProperty(name = "quarkus.thread-pool.max-threads") Optional<Integer> configured) {
        requireThreads(maxConcurrent + ledger.maxConcurrent(),
                configured.orElse(Math.max(8 * Runtime.getRuntime().availableProcessors(), 200))); // the default of Quarkus
    }

    static void requireThreads(int calls, int threads) {
        if (calls > threads * 3 / 4) {
            throw new IllegalArgumentException("agentic.calls.max-concurrent and agentic.effects.calls allow " + calls
                    + " calls at the same time, more than three quarters of the " + threads + " threads"
                    + " (quarkus.thread-pool.max-threads)");
        }
    }

    @Override
    public void customize(WorkflowApplication.Builder builder) {
        // The first calls would create these. When two did so at the same time, one failed ("Error creating synthetic bean"),
        // and its workflow with it.
        ClientProxy.unwrap(clients);
        ClientProxy.unwrap(guards);
        builder.withAdditionalObject(HttpClientResolver.HTTP_CLIENT_PROVIDER,
                (workflow, step) -> prepared(clients.clientFor(workflow.definition().id(), step.taskName())));
        builder.withCallableProxy(new CallableTaskProxyBuilder() {
            @Override
            public boolean accept(TaskBase task) {
                return task instanceof CallHTTP || task instanceof CallOpenAPI;
            }

            /** Inside the time limit, which must not hold a place after the service has answered. */
            @Override
            public int priority() {
                return Integer.MIN_VALUE / 2 + 1;
            }

            @Override
            public CallableTask build(CallableTask request) {
                return (workflow, step, input) -> ledger.isApproved(workflow, step) ? request.apply(workflow, step, input)
                        : begin(new Call(service(workflow, step, input), request, workflow, step, input));
            }
        });
    }

    private Client prepared(Client client) {
        synchronized (prepared) {
            if (prepared.add(client)) {
                client.register(new ReadableAnswers(json));
                client.register((ClientResponseFilter) this::observe);
                if (!traced.isEmpty()) {
                    client.register((ClientRequestFilter) this::sendTraceparent);
                }
            }
            return client;
        }
    }

    private static String service(WorkflowContext workflow, TaskContext step, WorkflowModel input) {
        Endpoint endpoint = step.task() instanceof CallHTTP http ? http.getWith().getEndpoint()
                : ((CallOpenAPI) step.task()).getWith().getDocument().getEndpoint();
        try {
            return service(workflow.definition().resourceLoader().uriSupplier(endpoint).apply(workflow, step, input));
        } catch (RuntimeException unknown) {
            return "unknown"; // The engine finds that out as well, and says what is wrong.
        }
    }

    private static String service(URI address) {
        return address.getScheme() + "://" + address.getHost() + ":" + address.getPort();
    }

    private void sendTraceparent(ClientRequestContext request) {
        if (traced.contains(service(request.getUri()))) {
            W3CTraceContextPropagator.getInstance().inject(Context.current(), request, (to, name, value) -> {
                if ("traceparent".equals(name)) {
                    to.getHeaders().putSingle(name, value);
                }
            });
        }
    }

    /** Sees each answer, also those to approved steps. */
    private void observe(ClientRequestContext request, ClientResponseContext response) {
        String service = service(request.getUri());
        switch (response.getStatus()) {
            case 429, 502, 503, 504 -> {
                Duration pause = response.getStatus() == 429 || response.getStatus() == 503
                        ? RetryAfter.of(response.getHeaderString(HttpHeaders.RETRY_AFTER), Clock.systemUTC()) : Duration.ZERO;
                if (queue.failed(service, pause)) {
                    slowed(service, "its latest answer has the status " + response.getStatus());
                }
            }
            case 0 -> { } // There was no answer. The call finds out why.
            default -> queue.answered(service);
        }
    }

    private static void slowed(String service, String reason) {
        LOG.warnf("%s does not work now, so it gets one call at a time until it does: %s", service, reason);
    }

    private CompletableFuture<WorkflowModel> begin(Call call) {
        if (queue.add(call)) {
            call.make();
        } else {
            sweepLater(call.executor());
            continueAfterPause(call.service, call.executor());
        }
        return call.answer;
    }

    private void done(Call call) {
        make(queue.done(call.service));
        continueAfterPause(call.service, call.executor());
    }

    private void make(List<Call> calls) {
        for (Call call : calls) {
            call.executor().execute(OwnContext.wrap(call.trace, call::make));
        }
    }

    private void continueAfterPause(String service, Executor executor) {
        Duration pause = queue.pause(service);
        if (!pause.isZero() && queue.waiting() > 0 && pausing.add(service)) {
            CompletableFuture.delayedExecutor(pause.toMillis() + 1, TimeUnit.MILLISECONDS, executor).execute(() -> {
                pausing.remove(service);
                make(queue.next());
                continueAfterPause(service, executor); // It can have asked for more time.
            });
        }
    }

    private void sweepLater(Executor executor) {
        if (sweeping.compareAndSet(false, true)) {
            CompletableFuture.delayedExecutor(SWEEP.toMillis(), TimeUnit.MILLISECONDS, executor).execute(() -> {
                queue.removeObsolete();
                make(queue.next());
                sweeping.set(false);
                if (queue.waiting() > 0) {
                    sweepLater(executor);
                }
            });
        }
    }

    @Override
    public int running() {
        return queue.running();
    }

    @Override
    public boolean refusesNewWork() {
        int waiting = queue.waiting();
        if (waiting < maxWaiting) {
            return false;
        }
        refused.increment();
        long now = System.nanoTime();
        long last = lastWarning.get();
        if (now - last >= NOT_AGAIN_BEFORE && lastWarning.compareAndSet(last, now)) {
            LOG.warnf("no new workflow is started, because %d calls wait for their turn, most of them to %s", waiting,
                    queue.busiest());
        }
        return true;
    }

    private static boolean isWithoutAnswer(Throwable failure) {
        for (int depth = 0; failure != null && depth < 16; depth++, failure = failure.getCause()) {
            if (failure instanceof ProcessingException) {
                return true;
            }
        }
        return false;
    }

    /** One call of a step. */
    private final class Call implements CallQueue.Call {
        private final String service;
        private final CallableTask request;
        private final WorkflowContext workflow;
        private final TaskContext step;
        private final WorkflowModel input;
        private final Context trace = Context.current();
        private final long since = System.nanoTime();
        /** What the engine waits for, from the beginning. The request may be made much later. */
        private final CompletableFuture<WorkflowModel> answer = new CompletableFuture<>();

        Call(String service, CallableTask request, WorkflowContext workflow, TaskContext step, WorkflowModel input) {
            this.service = service;
            this.request = request;
            this.workflow = workflow;
            this.step = step;
            this.input = input;
        }

        @Override
        public String service() {
            return service;
        }

        @Override
        public boolean isObsolete() {
            WorkflowStatus status = workflow.instanceData().status();
            return answer.isDone() || status == WorkflowStatus.CANCELLED || status == WorkflowStatus.FAULTED
                    || status == WorkflowStatus.COMPLETED || limits.isTooLate(step);
        }

        Executor executor() {
            return workflow.definition().application().executorService();
        }

        void make() {
            long begin = System.nanoTime();
            waited.record(begin - since, TimeUnit.NANOSECONDS);
            CompletableFuture<WorkflowModel> result;
            try {
                result = request.apply(workflow, step, input);
            } catch (RuntimeException | Error failure) {
                result = CompletableFuture.failedFuture(failure);
            }
            result.whenComplete((model, failure) -> {
                if (failure != null && end.isOver()) {
                    return; // This process has cut it. The next one makes the call again.
                }
                try {
                    if (isWithoutAnswer(failure) && queue.unanswered(service, begin)) {
                        slowed(service, "the latest calls got no answer");
                    }
                } finally {
                    release(model, failure);
                }
            });
        }

        private void release(WorkflowModel model, Throwable failure) {
            try {
                done(this);
            } finally {
                if (failure == null) {
                    answer.complete(model);
                } else {
                    answer.completeExceptionally(failure);
                }
            }
        }
    }
}
