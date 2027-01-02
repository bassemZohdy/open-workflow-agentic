package io.github.bassemzohdy.openworkflow.agentic.runtime.effect;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.agroal.api.AgroalDataSource;
import io.github.bassemzohdy.openworkflow.agentic.contracts.common.CanonicalEncoder;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.Effect;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectCommand;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectKey;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectScope;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectState;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.contracts.port.EffectTarget;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditAppendOnce;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.JdbcEffectLedger.EffectBusyException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.JdbcEffectLedger.EffectConflictException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.OrderlyStop;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.RunningCalls;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.TimeLimitGuard;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowLog;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.StepApprovals;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.StepOccurrences;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.context.Context;
import io.quarkiverse.flow.recorders.WorkflowApplicationBuilderCustomizer;
import io.quarkus.arc.Unremovable;
import io.quarkus.runtime.StartupEvent;
import io.serverlessworkflow.api.types.CallHTTP;
import io.serverlessworkflow.api.types.HTTPArguments;
import io.serverlessworkflow.api.types.TaskBase;
import io.serverlessworkflow.api.types.Workflow;
import io.quarkiverse.flow.config.FlowHttpConfig;
import io.quarkiverse.flow.config.HttpClientConfig;
import io.serverlessworkflow.impl.TaskContext;
import io.serverlessworkflow.impl.WorkflowApplication;
import io.serverlessworkflow.impl.WorkflowContext;
import io.serverlessworkflow.impl.WorkflowDefinition;
import io.serverlessworkflow.impl.WorkflowError;
import io.serverlessworkflow.impl.WorkflowException;
import io.serverlessworkflow.impl.WorkflowModel;
import io.serverlessworkflow.impl.WorkflowUtils;
import io.serverlessworkflow.impl.executors.CallableTask;
import io.serverlessworkflow.impl.executors.CallableTaskProxyBuilder;
import io.serverlessworkflow.impl.executors.http.HttpExecutorBuilder;
import io.serverlessworkflow.impl.executors.http.HttpRequestDecorator;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.transaction.TransactionManager;
import jakarta.ws.rs.ProcessingException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.WeakHashMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.sql.DataSource;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.faulttolerance.exceptions.CircuitBreakerOpenException;
import org.jboss.logging.Logger;

/**
 * Lets approved {@code call: http} steps call their service through the effect ledger (ADR 0036, docs/lifecycle.md, 9.18).
 *
 * <p>Before the call the ledger has recorded that it will be made, and with which key. The engine makes the call as always;
 * only the key is added, in a header. If the outcome stays unknown, because the connection broke or the process stopped, the
 * call is repeated with the same key for as long as the service promises to recognize it. After that the step waits until
 * somebody has recorded what happened. It never goes on, and never fails, with an unknown outcome.
 *
 * <p>A step can be there to undo the call of an earlier one (ADR 0040). It is made only if that call was done, and the ledger
 * then shows the earlier call as undone.
 */
@ApplicationScoped
@Unremovable
public class EffectCalls implements WorkflowApplicationBuilderCustomizer, RunningCalls, StepApprovals {
    private static final Logger LOG = Logger.getLogger(EffectCalls.class);
    private static final ObjectMapper JSON = new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    static final String CONFLICT = "urn:open-workflow-agentic:effect-conflict";
    static final String NO_ANSWER = "urn:open-workflow-agentic:effect-without-answer";
    /** The service has not done what the call asked for, as somebody has recorded. */
    static final String NOT_DONE = "urn:open-workflow-agentic:effect-not-done";

    /** How soon the step asks again whether something has changed. */
    private static final Duration SOON = Duration.ofMillis(200);
    private static final Duration POLL = Duration.ofSeconds(5);
    private static final Duration FIRST_REPLAY = Duration.ofSeconds(1);
    private static final Duration LONGEST_PAUSE = Duration.ofMinutes(5);
    /** Each repetition adds a fact to the audit trail of the effect, which has a limit. This leaves room for the others. */
    private static final int MOST_REPLAYS = DurableEffects.MAX_FACTS - 28;

    private final ApprovedCalls approved;
    private final DataSource dataSource;
    private final JdbcEffectLedger ledger;
    private final EffectAuditHistory history;
    private final EffectTelemetry telemetry;
    private final MeterRegistry metrics;
    private final EffectReplies replies;
    private final StepOccurrences occurrences;
    private final TimeLimitGuard limits;
    private final OrderlyStop end;
    private final Map<String, Service> services = new ConcurrentHashMap<>();
    /** The header that belongs to the call of a step. */
    private final Map<TaskContext, Header> headers = Collections.synchronizedMap(new WeakHashMap<>());

    private record Header(String name, String key) {
    }

    /** Each approved step has threads of its own, so that a slow service does not hold up the calls to others. */
    private record Service(ApprovedCalls.Call call, DurableEffects effects, ThreadPoolExecutor threads) {
    }

    @Inject
    public EffectCalls(EffectCallSettings settings, DataSource dataSource, TransactionManager transactions,
                       EffectTelemetry telemetry, MeterRegistry metrics, EffectReplies replies, StepOccurrences occurrences,
                       TimeLimitGuard limits, OrderlyStop end) {
        this.approved = new ApprovedCalls(settings);
        this.dataSource = dataSource;
        this.telemetry = telemetry;
        this.metrics = metrics;
        this.replies = replies;
        this.occurrences = occurrences;
        this.limits = limits;
        this.end = end;
        var producer = new EffectAuditProducer();
        this.ledger = new JdbcEffectLedger(dataSource, transactions, producer);
        this.history = new EffectAuditHistory(dataSource, transactions, producer,
                new EffectAuditDelivery(dataSource, transactions, producer, new AuditAppendOnce(dataSource)::appendOnce));
    }

    /** For the container's proxy. */
    protected EffectCalls() {
        approved = null;
        dataSource = null;
        ledger = null;
        history = null;
        telemetry = null;
        metrics = null;
        replies = null;
        occurrences = null;
        limits = null;
        end = null;
    }

    /**
     * A crash repeats a step that is not approved, and nobody would notice. So somebody has to decide about each one before
     * the application starts: approve it, or say that a repetition does no harm.
     */
    void check(@Observes StartupEvent starting, @Any Instance<WorkflowDefinition> definitions, FlowHttpConfig clients,
               @ConfigProperty(name = "agentic.effects.repeatable") Optional<List<String>> repeatable,
               @ConfigProperty(name = "agentic.effects.refuse-unapproved", defaultValue = "true") boolean refuse) {
        List<Workflow> workflows = new ArrayList<>();
        for (Instance.Handle<WorkflowDefinition> definition : definitions.handles()) {
            workflows.add(definition.get().workflow());
        }
        List<String> undecided = ApprovedCalls.undecided(approved.check(workflows), repeatable.orElse(List.of()));
        if (!undecided.isEmpty()) {
            String problem = "These steps can change something in a service, and do it twice after a crash or a lost answer. "
                    + "Approve them with agentic.effects.calls, or list them in agentic.effects.repeatable if that does no harm: "
                    + undecided;
            if (refuse) {
                throw new IllegalStateException(problem);
            }
            LOG.warn(problem);
        }
        Map<String, Integer> retries = new TreeMap<>();
        retries.put("", retries(clients));
        clients.named().forEach((name, client) -> retries.put(name, retries(client)));
        approved.requireNoRetries(retries);
        requireConnections();
    }

    private static int retries(HttpClientConfig client) {
        return client.resilience().retry().maxRetries().orElse(3); // the default of the client
    }

    /** The calls hold connections while they wait for a service. The rest of the application needs some as well. */
    private void requireConnections() {
        try {
            int most = dataSource.isWrapperFor(AgroalDataSource.class) ? dataSource.unwrap(AgroalDataSource.class)
                    .getConfiguration().connectionPoolConfiguration().maxSize() : Integer.MAX_VALUE;
            if (approved.maxConnections() > most / 2) {
                throw new IllegalArgumentException("the calls of agentic.effects.calls can hold " + approved.maxConnections()
                        + " database connections, more than half of the " + most + " that there are");
            }
        } catch (SQLException unknown) {
            throw new IllegalStateException("the number of database connections is not known", unknown);
        }
    }

    @Override
    public void customize(WorkflowApplication.Builder builder) {
        if (approved.isEmpty()) {
            return;
        }
        HttpRequestDecorator key = (request, workflow, step) -> {
            Header header = headers.get(step);
            if (header != null) {
                request.header(header.name(), header.key());
            }
        };
        builder.withAdditionalObject(HttpExecutorBuilder.HTTP_REQUEST_DECORATOR_KEY, () -> List.of(key));
        builder.withCallableProxy(new CallableTaskProxyBuilder() {
            @Override
            public boolean accept(TaskBase task) {
                return task instanceof CallHTTP;
            }

            /** Inside all others. The time limit can hold back an answer for ever, and the ledger must get it. */
            @Override
            public int priority() {
                return Integer.MIN_VALUE / 2;
            }

            @Override
            public CallableTask build(CallableTask request) {
                return (workflow, step, input) -> service(workflow, step)
                        .map(service -> new Call(service, request, workflow, step, input).begin())
                        .orElseGet(() -> request.apply(workflow, step, input));
            }
        });
    }

    /** Whether this step goes through the effect ledger. */
    public boolean isApproved(WorkflowContext workflow, TaskContext step) {
        return approved(workflow, step).isPresent();
    }

    @Override
    public Map<String, String> of(String definition, String version) {
        return approved.of(definition, version);
    }

    /** How many calls the approved steps make at the same time, all together. */
    public int maxConcurrent() {
        return approved.maxConcurrent();
    }

    private Optional<ApprovedCalls.Call> approved(WorkflowContext workflow, TaskContext step) {
        var id = workflow.definition().id();
        return approved.find(id.namespace() + "/" + id.name(), id.version(), step.position().jsonPointer());
    }

    private Optional<Service> service(WorkflowContext workflow, TaskContext step) {
        return approved(workflow, step).map(call -> services.computeIfAbsent(call.name(), name -> service(call)));
    }

    private Service service(ApprovedCalls.Call call) {
        DurableEffects effects = new DurableEffects(ledger, Clock.systemUTC(), telemetry);
        effects.metrics = metrics;
        var threads = new ThreadPoolExecutor(call.maxConcurrent(), call.maxConcurrent(), 1, TimeUnit.MINUTES,
                new LinkedBlockingQueue<>(), work -> {
                    Thread thread = new Thread(work, "effect-" + call.name());
                    thread.setDaemon(true);
                    return thread;
                });
        threads.allowCoreThreadTimeOut(true);
        return new Service(call, effects, threads);
    }

    @Override
    public int running() {
        return services.values().stream().mapToInt(service -> service.threads().getActiveCount()).sum();
    }

    @PreDestroy
    void close() {
        services.values().forEach(service -> service.threads().shutdownNow());
    }

    /** Where the workflow stands in the registry. */
    private record Registered(EffectScope scope, String status, boolean overdue) {
    }

    private Optional<Registered> registered(String engineInstance) {
        try (var c = dataSource.getConnection(); var s = c.prepareStatement("""
                select tenant, id, owner_kind, owner_id, status, coalesce(wait_deadline <= clock_timestamp(), false)
                  from task.instance where engine_instance_id = ?""")) {
            s.setString(1, engineInstance);
            try (var r = s.executeQuery()) {
                return r.next() ? Optional.of(new Registered(new EffectScope(r.getString(1), Ulid.parse(r.getString(2)),
                        new Subject(SubjectKind.valueOf(r.getString(3)), r.getString(4))), r.getString(5), r.getBoolean(6)))
                        : Optional.empty();
            }
        } catch (SQLException unavailable) {
            throw new StoreUnavailableException("the registry is unavailable", unavailable);
        }
    }

    /** One run of an approved step. Only one of its threads works at a time. */
    private final class Call implements EffectTarget {
        private final Service service;
        private final CallableTask request;
        private final WorkflowContext workflow;
        private final TaskContext step;
        private final WorkflowModel input;
        private final Context trace = Context.current();
        private final CompletableFuture<WorkflowModel> answer = new CompletableFuture<>();
        private EffectCommand command;
        private EffectKey original; // The call that this one undoes.
        private Throwable failure; // of the latest request
        private boolean asked; // Whether an earlier request can have reached the service.
        private int unknown; // How often the outcome was not known.
        private long notBefore = System.nanoTime(); // When the service may be asked again.
        private int troubles; // How often in a row the ledger could not be used.

        Call(Service service, CallableTask request, WorkflowContext workflow, TaskContext step, WorkflowModel input) {
            this.service = service;
            this.request = request;
            this.workflow = workflow;
            this.step = step;
            this.input = input;
        }

        CompletableFuture<WorkflowModel> begin() {
            service.threads().execute(trace.wrap(this::goOn));
            return answer;
        }

        private void again(Duration pause) {
            CompletableFuture.delayedExecutor(pause.toMillis(), TimeUnit.MILLISECONDS, service.threads())
                    .execute(trace.wrap(this::goOn));
        }

        private String where() {
            return "workflow " + workflow.instanceData().id() + ", step " + step.position().jsonPointer();
        }

        private void goOn() {
            if (end.isStopping()) {
                return; // The next process goes on with the step.
            }
            try {
                if (limits.isTooLate(step)) {
                    WorkflowLog.aboutEngine(workflow.instanceData().id(), step.position().jsonPointer(),
                            () -> LOG.infof("%s: its time is over, so nothing more is sent", where()));
                    return;
                }
                Registered registered = registered(workflow.instanceData().id()).orElseThrow(() -> new IllegalArgumentException(
                        "a workflow that the platform has not started cannot call a service through the effect ledger"));
                switch (registered.status()) {
                    case "RUNNING", "WAITING" -> {
                        if (registered.overdue()) { // Another branch waited too long. The workflow is about to end or go on.
                            again(POLL);
                        } else {
                            call(registered.scope());
                        }
                    }
                    case "STARTING" -> again(SOON);
                    default -> WorkflowLog.aboutEngine(workflow.instanceData().id(), step.position().jsonPointer(),
                            () -> LOG.infof("%s: the workflow is %s, so nothing more is sent", where(), registered.status()));
                }
            } catch (EffectBusyException busy) {
                again(SOON); // An earlier attempt of the step still waits for the service.
            } catch (EffectConflictException conflict) {
                fail(error(CONFLICT, "This call was made before with another request", conflict.getMessage()));
            } catch (CancellationException stopping) {
                LOG.debugf("%s: interrupted", where());
            } catch (WorkflowException | IllegalArgumentException refused) {
                fail(refused);
            } catch (RuntimeException trouble) {
                Duration pause = pause(troubles++, Duration.ofMinutes(1));
                WorkflowLog.aboutEngine(workflow.instanceData().id(), step.position().jsonPointer(),
                        () -> LOG.warnf(trouble, "%s: the effect ledger cannot be used now, next try in %s", where(), pause));
                again(pause);
            }
        }

        private void call(EffectScope scope) {
            boolean undoes = service.call().undoes().isPresent();
            if (command == null) {
                command = undoes ? undo(scope).orElse(null) : command(scope);
                if (command == null) {
                    return;
                }
            }
            Duration rest = Duration.ofNanos(notBefore - System.nanoTime());
            if (rest.isPositive() && ledger.find(command.key()).orElseThrow().state() == EffectState.INTENDED
                    && !(undoes && isUndone())) {
                again(rest.compareTo(POLL) < 0 ? rest : POLL);
                return;
            }
            boolean left = !(undoes && isUndone()) && isLeftToSomebody();
            Effect effect;
            if (left) {
                effect = ledger.find(command.key()).orElseThrow();
            } else if (undoes) {
                Effect undone = service.effects().compensateScoped(scope, original, command, this, history);
                Optional<Effect> own = ledger.find(command.key());
                // Else somebody has recorded that it was undone in another way.
                effect = undone.state() == EffectState.COMPENSATED
                        ? own.filter(done -> done.state() == EffectState.CONFIRMED).orElse(undone) : own.orElseThrow();
            } else {
                effect = service.effects().executeScoped(scope, command, this, history);
            }
            troubles = 0;
            switch (effect.state()) {
                case CONFIRMED -> replies.find(command.key()).ifPresentOrElse(this::succeed, () -> fail(error(NO_ANSWER,
                        "The service has done what the call asked for, but its answer is not known", effect.detail())));
                case COMPENSATED -> fail(error(NO_ANSWER, "What the call did was undone", effect.detail()));
                case FAILED -> fail(failure != null ? failure
                        : error(NOT_DONE, "The service has not done what the call asked for", effect.detail()));
                case INTENDED -> {
                    unknown++;
                    Duration pause = left ? POLL : pause(unknown - 1, longestPause());
                    notBefore = System.nanoTime() + pause.toNanos();
                    again(pause.compareTo(POLL) < 0 ? pause : POLL); // Somebody can record the outcome during a long pause.
                }
            }
        }

        private boolean isUndone() {
            return ledger.find(original).orElseThrow().state() == EffectState.COMPENSATED;
        }

        /**
         * The call that undoes the latest one of the earlier step. Its key depends only on that one, because nothing can be
         * undone twice. Empty if there is nothing to undo, so that the step is over, or if that is not known yet.
         */
        private Optional<EffectCommand> undo(EffectScope scope) {
            var earlier = approved.undoneBy(service.call());
            String occurrence = occurrences.of(workflow, step, earlier);
            Optional<Effect> latest = Optional.empty();
            int number = 0;
            for (Optional<Effect> next; ; number++) {
                next = ledger.find(scope.command(node(earlier.position()), occurrence + "#" + number, "-", "").key());
                if (next.isEmpty()) {
                    break;
                }
                latest = next;
            }
            if (latest.isEmpty() || latest.get().state() == EffectState.FAILED) {
                WorkflowLog.aboutEngine(workflow.instanceData().id(), step.position().jsonPointer(),
                        () -> LOG.infof("%s: there is nothing to undo", where()));
                succeed(input);
                return Optional.empty();
            }
            if (latest.get().state() == EffectState.INTENDED) {
                again(unknown++ == 0 ? SOON : POLL);
                return Optional.empty();
            }
            original = latest.get().key();
            return Optional.of(command(scope, occurrence + "#" + (number - 1)));
        }

        /**
         * Whether the call is in the queue for somebody, and stays there: its answer is not known, and the service no longer
         * promises to recognize the key, or the call was repeated often enough. An earlier process can have put it there.
         */
        private boolean isLeftToSomebody() {
            try (var connection = dataSource.getConnection(); var select = connection.prepareStatement("""
                    select least(l.created_at + make_interval(secs => ?), coalesce(l.replay_until, l.created_at)) <= clock_timestamp()
                           or (select count(*) from effect.event e where e.thread_name = l.thread_name
                                  and e.node_id = l.node_id and e.idempotency_key = l.idempotency_key) > ?
                      from effect.ledger l join effect.manual_resolution m using (thread_name, node_id, idempotency_key)
                     where thread_name = ? and node_id = ? and idempotency_key = ? and m.closed_at is null
                       and not exists (select from effect.reply r where r.thread_name = l.thread_name
                                  and r.node_id = l.node_id and r.idempotency_key = l.idempotency_key)""")) {
                select.setLong(1, service.call().replayWindow().toSeconds());
                select.setInt(2, MOST_REPLAYS);
                select.setString(3, command.key().threadId().value());
                select.setString(4, command.key().nodeId());
                select.setString(5, command.key().idempotencyKey());
                try (var row = select.executeQuery()) {
                    return row.next() && row.getBoolean(1);
                }
            } catch (SQLException failed) {
                throw new IllegalStateException("the queue for unknown outcomes cannot be read", failed);
            }
        }

        private Duration longestPause() {
            Duration part = service.call().replayWindow().dividedBy(MOST_REPLAYS / 2);
            return part.compareTo(LONGEST_PAUSE) < 0 ? LONGEST_PAUSE : part;
        }

        private static Duration pause(int times, Duration longest) {
            Duration pause = FIRST_REPLAY.multipliedBy(1L << Math.min(times, 20));
            return pause.compareTo(longest) < 0 ? pause : longest;
        }

        /**
         * The key is the same for each repetition. Only if the service has certainly not done anything with it, or it was undone
         * by a step of the workflow, the next attempt has another one, because the ledger never changes a known outcome.
         */
        private EffectCommand command(EffectScope scope) {
            String occurrence = occurrences.of(workflow, step);
            boolean canBeUndone = approved.canBeUndone(service.call());
            for (int number = 0; ; number++) {
                EffectCommand next = command(scope, occurrence + "#" + number);
                EffectState known = ledger.find(next.key()).map(Effect::state).orElse(EffectState.INTENDED);
                if (known != EffectState.FAILED && !(known == EffectState.COMPENSATED && canBeUndone)) {
                    return next;
                }
            }
        }

        private static String node(String position) {
            return position.length() <= EffectKey.MAX_NODE_ID_LENGTH ? position
                    : "sp1-" + CanonicalEncoder.sha256Hex(new CanonicalEncoder("oa.effect.position.v1").text(position).toBytes());
        }

        private EffectCommand command(EffectScope scope, String run) {
            HTTPArguments with = ((CallHTTP) step.task()).getWith();
            URI address = workflow.definition().resourceLoader().uriSupplier(with.getEndpoint()).apply(workflow, step, input);
            String method = with.getMethod().toUpperCase(Locale.ROOT);
            String target = method + " " + address.getScheme() + "://" + address.getHost() + ":" + address.getPort();
            return scope.command(node(step.position().jsonPointer()), run, target, request(method, address, with));
        }

        /** What the call asks for, without its headers, because they can hold credentials. Only a hash of it is stored. */
        private String request(String method, URI address, HTTPArguments with) {
            WorkflowApplication application = workflow.definition().application();
            Map<String, Object> request = new TreeMap<>();
            request.put("method", method);
            request.put("address", address.toString());
            if (with.getQuery() != null) {
                var query = with.getQuery();
                request.put("query", WorkflowUtils.buildMapResolver(application, query.getRuntimeExpression(),
                        query.getHTTPQuery() == null ? null : query.getHTTPQuery().getAdditionalProperties())
                        .apply(workflow, step, input));
            }
            if (with.getBody() != null) {
                request.put("body", WorkflowUtils.buildWorkflowFilter(application, with.getBody())
                        .apply(workflow, step, input).asJavaObject());
            }
            try {
                return JSON.writeValueAsString(JSON.treeToValue(JSON.valueToTree(request), Object.class));
            } catch (JsonProcessingException invalid) {
                throw new IllegalArgumentException("the request of " + where() + " cannot be written as JSON", invalid);
            }
        }

        private void succeed(WorkflowModel output) {
            onTheEngine(() -> answer.complete(output));
        }

        private void fail(Throwable reason) {
            onTheEngine(() -> answer.completeExceptionally(reason));
        }

        /** The next steps of the workflow must not run on the threads that wait for the service. */
        private void onTheEngine(Runnable work) {
            headers.remove(step);
            workflow.definition().application().executorService().execute(trace.wrap(work));
        }

        private WorkflowException error(String type, String title, String detail) {
            return new WorkflowException(WorkflowError.error(type, 409).instance(step.position().jsonPointer()).title(title)
                    .details(detail).build());
        }

        @Override
        public String target() {
            return command.target();
        }

        @Override
        public Duration replayWindow() {
            return service.call().replayWindow();
        }

        /** An answer that was stored before the process stopped, or that came after the time limit of the call. */
        @Override
        public Reply lookup(String key) {
            asked = true;
            return new Reply(replies.find(command.key()).isPresent() ? Outcome.CONFIRMED : Outcome.UNKNOWN, null);
        }

        @Override
        public Reply execute(String key) throws InterruptedException {
            boolean first = !asked;
            asked = true;
            // The records of the call take time, and the workflow can have been cancelled since the check before them.
            String now = registered(workflow.instanceData().id()).map(Registered::status).orElse("unknown");
            if (!now.equals("RUNNING") && !now.equals("WAITING")) {
                WorkflowLog.aboutEngine(workflow.instanceData().id(), step.position().jsonPointer(),
                        () -> LOG.infof("%s: the workflow is %s, so the call is not sent", where(), now));
                failure = error(NOT_DONE, "The workflow has ended, so the call was not sent", "the workflow is " + now);
                // An earlier request can have reached the service, and a refused undo cannot be repeated.
                return first && original == null ? new Reply(Outcome.FAILED, "not sent") : new Reply(Outcome.UNKNOWN, null);
            }
            headers.put(step, new Header(service.call().keyHeader(), key));
            try {
                request.apply(workflow, step, input).thenAccept(output -> replies.store(command.key(), workflow, output))
                        .get(service.call().timeLimit().toMillis(), TimeUnit.MILLISECONDS);
                return new Reply(Outcome.CONFIRMED, null);
            } catch (TimeoutException late) {
                return unknown(late);
            } catch (ExecutionException | RuntimeException failed) {
                Throwable reason = reason(failed);
                int status = statusOfAnswer(reason);
                if (service.call().rejectedStatuses().contains(status)) {
                    failure = reason;
                    return new Reply(Outcome.FAILED, "status " + status);
                }
                // What is recorded as refused cannot be undone any more, so an undo is only repeated.
                if (first && isNeverSent(reason) && original == null) {
                    failure = reason;
                    return new Reply(Outcome.FAILED, "not sent");
                }
                return unknown(reason);
            }
        }

        private Reply unknown(Throwable reason) {
            // The text of an error can hold what the service answered, and that does not belong in a log.
            WorkflowLog.aboutEngine(workflow.instanceData().id(), step.position().jsonPointer(),
                    () -> LOG.warnf("%s: the outcome of the call is not known: %s", where(),
                            reason instanceof WorkflowException error ? "status " + error.getWorkflowError().status() : reason.getClass().getName()));
            return new Reply(Outcome.UNKNOWN, null);
        }

        private static Throwable reason(Throwable failure) {
            Throwable reason = failure;
            while ((reason instanceof ExecutionException || reason instanceof CompletionException) && reason.getCause() != null) {
                reason = reason.getCause();
            }
            return reason;
        }

        /** The engine gives a broken connection a status too. That is no answer of the service, so it does not count: 0. */
        private static int statusOfAnswer(Throwable reason) {
            return reason instanceof WorkflowException error && !has(error, ProcessingException.class)
                    && !has(error, IOException.class) && !has(error, TimeoutException.class)
                    ? error.getWorkflowError().status() : 0;
        }

        private static boolean isNeverSent(Throwable reason) {
            return has(reason, ConnectException.class) || has(reason, UnknownHostException.class)
                    || has(reason, CircuitBreakerOpenException.class);
        }

        private static boolean has(Throwable failure, Class<? extends Throwable> type) {
            for (Throwable next = failure; next != null; next = next.getCause()) {
                if (type.isInstance(next)) {
                    return true;
                }
            }
            return false;
        }
    }
}
