package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.github.bassemzohdy.openworkflow.agentic.contracts.api.PageRequest;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.Decision;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.DecisionOutcome;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanDecision;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTaskChange;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTaskStatus;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.PolicyRef;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerAuthority;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerContext;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.RegisteredWaits;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskException.Reason;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskTransition.Kind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.AuthorityLostException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.Transactions;
import io.github.bassemzohdy.openworkflow.agentic.runtime.policy.HumanAction;
import io.github.bassemzohdy.openworkflow.agentic.runtime.policy.Pep;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * What people do with human tasks: decide, route, withdraw and read them (WP-106, ADR 0029, docs/human-tasks.md).
 *
 * <p>Every change takes the same steps, and nothing is written before the last one:
 * <ol>
 *   <li>The caller must be verified and act for themselves. The actor and the tenant are the caller's, never the
 *       request's.</li>
 *   <li>An exact repeat of a recorded request returns the first result. The same id with other content conflicts.</li>
 *   <li>The policy enforcement point judges the retained facts of the task and records its decision. No database lock is
 *       held meanwhile.</li>
 *   <li>One transaction locks the instance, the wait and the task, and refuses if any fact differs from the ones that
 *       were judged. It writes the new version with its history row and audit event, and a decision with its wake-up,
 *       which stays blocked.</li>
 *   <li>The caller's authority and the due time are checked again before the commit. The database checks the wait and
 *       the due time of a decision once more during it.</li>
 * </ol>
 *
 * <p>A database failure, a lost commit reply included, is {@link Reason#UNAVAILABLE}: the outcome is not known. Repeating
 * the same request is safe and tells it. Authority that ended is an {@link AuthorityLostException}.
 */
@ApplicationScoped
@Transactional(Transactional.TxType.NOT_SUPPORTED)
public class HumanTaskService {

    /**
     * What a request did.
     *
     * @param version    the task version it produced
     * @param assignee   who holds the task at that version, or null
     * @param occurredAt when it was recorded
     * @param replayed   true when an earlier identical request did it and this one changed nothing
     */
    public record Receipt(Ulid taskId, Ulid requestId, long version, Kind kind, HumanTaskStatus status, Subject assignee,
                          Instant occurredAt, boolean replayed) {
    }

    /** One task with its decision, when it has one. */
    public record Detail(RetainedHumanTask task, HumanDecision decision, Instant decidedAt) {
    }

    /** One page. {@code next} is the position after the last item, or null on the last page. */
    public record Page<T>(List<T> items, String next) {
    }

    /** A request completed with its verified actor. Exactly one of the two contracts is set. */
    private record Request(Ulid id, Ulid task, long expectedVersion, String fingerprint, HumanDecision decision,
                           HumanTaskChange change) {

        static Request of(HumanDecision decision) {
            return new Request(decision.id(), decision.taskId(), decision.expectedVersion(), decision.fingerprint(),
                    decision, null);
        }

        static Request of(HumanTaskChange change) {
            return new Request(change.id(), change.taskId(), change.expectedVersion(), change.fingerprint(), null, change);
        }
    }

    /** What is judged: the task at one version, and who the caller is to it. Compared again under the lock. */
    private record Facts(RetainedHumanTask task, Subject actor) {
    }

    /** Where a change takes the task. */
    private record Move(Kind kind, HumanTaskStatus to, Subject assignee, int level) {
    }

    private static final Logger LOG = Logger.getLogger(HumanTaskService.class);

    private final DataSource dataSource;
    private final Pep pep;
    private final HumanTaskTelemetry telemetry;
    private final Clock clock;
    private final Runnable decided;
    private final HumanTaskStore store = new HumanTaskStore();

    @Inject
    public HumanTaskService(DataSource dataSource, @HumanTaskPolicy Pep pep, HumanTaskTelemetry telemetry,
                            HumanTaskWaits waits) {
        this(dataSource, pep, telemetry, Clock.systemUTC(), waits::look);
    }

    /** Without the waits: a decision is recorded, and nothing wakes the workflow. */
    public HumanTaskService(DataSource dataSource, Pep pep, HumanTaskTelemetry telemetry, Clock clock) {
        this(dataSource, pep, telemetry, clock, () -> { });
    }

    private HumanTaskService(DataSource dataSource, Pep pep, HumanTaskTelemetry telemetry, Clock clock,
                             Runnable decided) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.pep = Objects.requireNonNull(pep, "pep");
        this.telemetry = Objects.requireNonNull(telemetry, "telemetry");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.decided = Objects.requireNonNull(decided, "decided");
    }

    // ---- changes ---------------------------------------------------------------------------------------------------

    /**
     * Records the caller's decision on a task they hold. The workflow learns of it afterwards ({@link HumanTaskWaits}), so
     * the receipt says nothing about the workflow.
     */
    public Receipt decide(CallerAuthority authority, Ulid task, Ulid id, long expectedVersion,
                          HumanDecision.Outcome outcome, String content) {
        return act(authority, task, HumanAction.DECIDE, "decide", person -> Request.of(new HumanDecision(id,
                authority.caller().tenant(), task, expectedVersion, person, outcome, content)));
    }

    /** Routes a task to a person or withdraws it. {@code assignee} is a user id, for the kinds that name one. */
    public Receipt change(CallerAuthority authority, Ulid task, Ulid id, long expectedVersion, HumanTaskChange.Kind kind,
                          String assignee, String reason) {
        return act(authority, task, kind == HumanTaskChange.Kind.CANCEL ? HumanAction.CANCEL : HumanAction.ROUTE,
                kind.name().toLowerCase(Locale.ROOT), person -> Request.of(new HumanTaskChange(id,
                        authority.caller().tenant(), task, expectedVersion, person, kind,
                        assignee == null ? null : new Subject(SubjectKind.USER, assignee), reason)));
    }

    private Receipt act(CallerAuthority authority, Ulid task, HumanAction action, String name,
                        Function<Subject, Request> complete) {
        return telemetry.observe(name, receipt -> receipt.replayed() ? "replayed" : "recorded", () -> {
            CallerContext caller = verified(authority);
            Set<String> scope = Set.of(action.requiredScope());
            // Only a person makes a request. Anyone else goes on to the policy check, which refuses and records it.
            Request request = caller.subject().kind() == SubjectKind.USER
                    ? valid(() -> complete.apply(caller.subject())) : null;
            if (request != null && caller.scopes().containsAll(scope)) {
                Optional<Receipt> repeated = read(connection -> repeated(connection, caller.tenant(), request));
                if (repeated.isPresent()) {
                    authority.requireCurrent(scope);
                    return repeated.get();
                }
            }
            Facts judged = read(connection -> {
                Optional<RetainedHumanTask> found = store.find(connection, caller.tenant(), task);
                return found.isPresent() ? facts(connection, found.get(), caller.subject()) : null;
            });
            authority.requireCurrent(Set.of());
            if (judged == null) {
                throw missing();
            }
            PolicyRef policy = authorize(authority, action, judged);
            Objects.requireNonNull(request, "only a person is allowed");
            if (request.expectedVersion() != judged.task().version()) {
                throw conflict("the task has changed since version " + request.expectedVersion() + "; read it again");
            }
            Receipt receipt = HumanTaskStore.write(dataSource, connection -> record(connection, authority, action,
                    request, judged, policy));
            if (action == HumanAction.DECIDE) {
                decided.run();
            }
            // As for every private answer. The change stays recorded, and repeating the request returns this receipt.
            authority.requireCurrent(scope);
            return receipt;
        });
    }

    /** Asks the enforcement point about the judged facts. Returns the policy that allowed the action. */
    private PolicyRef authorize(CallerAuthority authority, HumanAction action, Facts judged) {
        CallerContext caller = authority.caller();
        RetainedHumanTask task = judged.task();
        Decision decision = decided(() -> pep.humanTaskAction(judged.actor(), caller.tenant(), caller.scopes(),
                task.facts(), action));
        authority.requireCurrent(Set.of());
        if (decision.allows()) {
            return decision.policy();
        }
        // Someone who could have acted a moment ago is told that the task ended, not that they lack permission.
        if (caller.scopes().contains(action.requiredScope()) && judged.actor().kind() == SubjectKind.USER
                && (action != HumanAction.DECIDE || judged.actor().equals(task.assignee()))) {
            requireActive(task);
        }
        throw new HumanTaskException(Reason.DENIED, "the caller may not do this with the task");
    }

    private Receipt record(Connection connection, CallerAuthority authority, HumanAction action, Request request,
                           Facts judged, PolicyRef policy) throws SQLException {
        RetainedHumanTask task = judged.task();
        // The instance and the wait are locked before the task, in the inbox order. A withdrawal needs neither.
        boolean waited = action == HumanAction.CANCEL || RegisteredWaits.lockLive(connection, task.tenant(),
                task.instanceId(), task.waitKey()).isPresent();
        RetainedHumanTask locked = store.lock(connection, task.tenant(), task.id())
                .orElseThrow(HumanTaskService::missing);
        // An identical request can have been recorded while this one waited for the lock.
        Optional<Receipt> repeated = repeated(connection, task.tenant(), request);
        if (repeated.isPresent()) {
            return repeated.get();
        }
        if (!facts(connection, locked, authority.caller().subject()).equals(judged)) {
            throw conflict("the task changed while the request was being authorized; read it again");
        }
        if (!waited) {
            throw conflict("the workflow no longer waits for this task");
        }
        Move move = request.decision() != null
                ? new Move(request.decision().outcome() == HumanDecision.Outcome.APPROVE ? Kind.APPROVED : Kind.REJECTED,
                        HumanTaskStatus.COMPLETED, locked.assignee(), locked.escalationLevel())
                : move(connection, locked, request.change());
        // The decision id is also the id of its audit event; any other change gets an event id of its own.
        Ulid event = request.decision() != null ? request.id() : UlidGenerator.shared().next();
        HumanTaskTransition next = new HumanTaskTransition(locked.tenant(), locked.id(), locked.version() + 1,
                move.kind(), locked.status(), move.to(), locked.assignee(), move.assignee(), move.level(), judged.actor(),
                request.change() == null ? null : request.change().reason(), request.id(), request.fingerprint(), policy,
                event, clock.instant().truncatedTo(ChronoUnit.MICROS));
        if (!store.advance(connection, locked, next)) {
            throw conflict("the task changed; read it again");
        }
        if (request.decision() != null) {
            store.record(connection, next, request.decision(), locked);
        } else {
            store.record(connection, next, locked.instanceId());
        }
        // Appending to the audit chain can wait for other writers, so what can end by itself is checked again.
        authority.requireCurrent(Set.of(action.requiredScope()));
        requireActive(locked);
        return receipt(next, false);
    }

    /** What a routing request does to a locked task that it was allowed for. */
    private Move move(Connection connection, RetainedHumanTask task, HumanTaskChange change) throws SQLException {
        int level = task.escalationLevel();
        return switch (change.kind()) {
            case CLAIM -> {
                requireStatus(task, HumanTaskStatus.OPEN);
                yield new Move(Kind.CLAIMED, HumanTaskStatus.IN_PROGRESS, change.actor(), level);
            }
            case ASSIGN -> {
                requireStatus(task, HumanTaskStatus.OPEN);
                yield new Move(Kind.ASSIGNED, HumanTaskStatus.IN_PROGRESS, target(connection, task, change), level);
            }
            case REASSIGN -> {
                requireStatus(task, HumanTaskStatus.IN_PROGRESS);
                yield new Move(Kind.REASSIGNED, HumanTaskStatus.IN_PROGRESS, target(connection, task, change), level);
            }
            case DELEGATE -> {
                requireStatus(task, HumanTaskStatus.IN_PROGRESS);
                if (!change.actor().equals(task.assignee())) {
                    throw new HumanTaskException(Reason.DENIED, "only the person who holds the task can delegate it");
                }
                yield new Move(Kind.DELEGATED, HumanTaskStatus.IN_PROGRESS, target(connection, task, change), level);
            }
            case ESCALATE -> escalation(connection, task);
            case CANCEL -> new Move(Kind.CANCELLED, HumanTaskStatus.CANCELLED, task.assignee(), level);
        };
    }

    /** The next person on the approved path who may hold the task. Entries that may not are used up, not asked. */
    private Move escalation(Connection connection, RetainedHumanTask task) throws SQLException {
        List<String> path = task.escalationPath();
        for (int level = task.escalationLevel(); level < path.size(); level++) {
            Subject next = new Subject(SubjectKind.USER, path.get(level));
            if (!next.equals(task.assignee()) && store.mayHold(connection, task, next)) {
                return new Move(Kind.ESCALATED, HumanTaskStatus.IN_PROGRESS, next, level + 1);
            }
        }
        throw conflict("there is nobody left on the task's escalation path");
    }

    private Subject target(Connection connection, RetainedHumanTask task, HumanTaskChange change) throws SQLException {
        if (change.assignee().equals(task.assignee())) {
            throw conflict("that person already holds the task");
        }
        if (!store.mayHold(connection, task, change.assignee())) {
            throw new HumanTaskException(Reason.DENIED, "that person may not hold this task");
        }
        return change.assignee();
    }

    /** The first result of an identical request, or empty for a new id. */
    private Optional<Receipt> repeated(Connection connection, String tenant, Request request) throws SQLException {
        Optional<HumanTaskTransition> found = store.byRequest(connection, tenant, request.id());
        if (found.isEmpty()) {
            return Optional.empty();
        }
        HumanTaskTransition first = found.get();
        if (!request.fingerprint().equals(first.requestFingerprint())) {
            throw conflict("this request id was already used for a different request");
        }
        if (!(request.decision() == null ? store.intact(connection, first)
                : store.intact(connection, first, request.decision()))) {
            LOG.errorf("human task request %s does not agree with its retained rows and audit event", request.id().value());
            throw conflict("the retained result of this request cannot be confirmed");
        }
        return Optional.of(receipt(first, true));
    }

    // ---- reads -----------------------------------------------------------------------------------------------------

    /**
     * Tasks of the caller's tenant in creation order. Someone who can route or withdraw tasks sees all of them, anyone else
     * only the ones they hold.
     *
     * @param mine   true to see only the tasks the caller holds
     * @param status the only status to list, or null for all
     */
    public Page<RetainedHumanTask> list(CallerAuthority authority, boolean mine, HumanTaskStatus status,
                                        PageRequest paging) {
        return telemetry.observe("list", page -> "read", () -> {
            CallerContext caller = readable(authority, null);
            Ulid after = valid(() -> paging.cursor() == null ? null : Ulid.parse(paging.cursor()));
            String assignee = mine || !seesAll(caller) ? caller.subject().id() : null;
            List<RetainedHumanTask> found = read(connection -> store.list(connection, caller.tenant(), assignee, status,
                    after, paging.limit() + 1));
            authority.requireCurrent(Set.of());
            return page(found, paging.limit(), task -> task.id().value());
        });
    }

    /** One task the caller holds, or any task of their tenant for someone who can route or withdraw tasks. */
    public Detail get(CallerAuthority authority, Ulid task) {
        return telemetry.observe("get", detail -> "read", () -> {
            CallerContext caller = readable(authority, task);
            Detail detail = read(connection -> {
                Optional<RetainedHumanTask> found = visible(connection, caller, task);
                if (found.isEmpty()) {
                    return null;
                }
                var decision = store.decision(connection, found.get());
                return new Detail(found.get(), decision.map(HumanTaskStore.RetainedDecision::decision).orElse(null),
                        decision.map(HumanTaskStore.RetainedDecision::decidedAt).orElse(null));
            });
            authority.requireCurrent(Set.of());
            return Optional.ofNullable(detail).orElseThrow(HumanTaskService::missing);
        });
    }

    /** The history of a task the caller can read, oldest first. */
    public Page<HumanTaskTransition> history(CallerAuthority authority, Ulid task, PageRequest paging) {
        return telemetry.observe("history", page -> "read", () -> {
            CallerContext caller = readable(authority, task);
            long after = valid(() -> paging.cursor() == null ? -1 : Long.parseLong(paging.cursor()));
            List<HumanTaskTransition> found = read(connection -> visible(connection, caller, task).isEmpty() ? null
                    : store.history(connection, caller.tenant(), task, after, paging.limit() + 1));
            authority.requireCurrent(Set.of());
            if (found == null) {
                throw missing();
            }
            return page(found, paging.limit(), row -> Long.toString(row.version()));
        });
    }

    /** Verifies the caller and asks the enforcement point whether they may read human tasks at all. */
    private CallerContext readable(CallerAuthority authority, Ulid task) {
        CallerContext caller = verified(authority);
        Decision decision = decided(() -> pep.humanTaskRead(caller.subject(), caller.scopes(), task));
        authority.requireCurrent(Set.of());
        if (!decision.allows()) {
            throw new HumanTaskException(Reason.DENIED, "the caller may not read human tasks");
        }
        return caller;
    }

    /** The task, if this caller may see it. A task they may not see is the same as none. */
    private Optional<RetainedHumanTask> visible(Connection connection, CallerContext caller, Ulid task)
            throws SQLException {
        return store.find(connection, caller.tenant(), task)
                .filter(found -> seesAll(caller) || caller.subject().equals(found.assignee()));
    }

    /** Whoever can move or withdraw any task has to be able to read its current version. */
    private static boolean seesAll(CallerContext caller) {
        return caller.scopes().contains(HumanAction.ROUTE.requiredScope())
                || caller.scopes().contains(HumanAction.CANCEL.requiredScope());
    }

    private static <T> Page<T> page(List<T> found, int limit, Function<T, String> position) {
        boolean more = found.size() > limit;
        List<T> items = more ? List.copyOf(found.subList(0, limit)) : found;
        return new Page<>(items, more ? position.apply(items.getLast()) : null);
    }

    // ---- shared ----------------------------------------------------------------------------------------------------

    /** Development headers and delegated tokens are not a person acting for themselves, so they stop here. */
    private static CallerContext verified(CallerAuthority authority) {
        CallerContext caller = Objects.requireNonNull(authority, "authority").caller();
        if (!caller.verified() || authority.delegated() || caller.subject() == null) {
            throw new HumanTaskException(Reason.DENIED, "human tasks need a verified caller who acts for themselves");
        }
        authority.requireCurrent(Set.of());
        return caller;
    }

    /**
     * The caller's id can also work in this very workflow without being a person, for example a service account whose token
     * does not say what it is. Such a caller is judged as what it is there, so it cannot approve its own work.
     */
    private Facts facts(Connection connection, RetainedHumanTask task, Subject caller) throws SQLException {
        return new Facts(task, store.workerKind(connection, task, caller.id())
                .map(kind -> new Subject(kind, caller.id())).orElse(caller));
    }

    private Decision decided(Supplier<Decision> question) {
        Decision decision;
        try {
            decision = question.get();
        } catch (IllegalArgumentException scopes) {
            throw new HumanTaskException(Reason.DENIED, "the caller's scopes are not acceptable");
        }
        if (decision.outcome() == DecisionOutcome.ERROR) {
            throw new HumanTaskException(Reason.UNAVAILABLE, "the policy decision is unavailable; nothing was done");
        }
        return decision;
    }

    private void requireActive(RetainedHumanTask task) {
        if (!task.active()) {
            throw conflict("the task is already " + task.status());
        }
        if (!clock.instant().isBefore(task.dueAt())) {
            throw conflict("the task is past its due time");
        }
    }

    private static void requireStatus(RetainedHumanTask task, HumanTaskStatus status) {
        if (task.status() != status) {
            throw conflict("this needs a task that is " + status + ", and it is " + task.status());
        }
    }

    private <T> T read(Transactions.Work<T> work) {
        return HumanTaskStore.read(dataSource, work);
    }

    private static <T> T valid(Supplier<T> input) {
        try {
            return input.get();
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new HumanTaskException(Reason.INVALID, "the request is not valid: " + invalid.getMessage());
        }
    }

    private static Receipt receipt(HumanTaskTransition row, boolean replayed) {
        return new Receipt(row.taskId(), row.requestId(), row.version(), row.kind(), row.to(), row.toAssignee(),
                row.occurredAt(), replayed);
    }

    private static HumanTaskException conflict(String message) {
        return new HumanTaskException(Reason.CONFLICT, message);
    }

    private static HumanTaskException missing() {
        return new HumanTaskException(Reason.NOT_FOUND, "no such human task");
    }
}
