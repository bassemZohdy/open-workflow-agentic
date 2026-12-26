package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.github.bassemzohdy.openworkflow.agentic.contracts.api.PageRequest;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanDecision;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTaskChange;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTaskStatus;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.PolicyRef;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerAuthority;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerContextResolver;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.problem.ProblemException;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.AuthorityLostException;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Human tasks over HTTP (WP-106, docs/human-tasks.md).
 *
 * <ul>
 *   <li>{@code GET /human-tasks}: the tasks the caller sees, narrowed by {@code mine} and {@code status}; cursor paging
 *       with {@code cursor} and {@code limit}. It shows neither instructions nor decisions.</li>
 *   <li>{@code GET /human-tasks/{id}}: one task with its instructions and its decision.</li>
 *   <li>{@code GET /human-tasks/{id}/history}: what happened to the task, one entry per version.</li>
 *   <li>{@code POST /human-tasks/{id}/decision}: the caller approves or rejects a task they hold.</li>
 *   <li>{@code POST /human-tasks/{id}/actions}: claim, assign, reassign, delegate, escalate or cancel.</li>
 * </ul>
 *
 * <p>Both changes take the id the caller gave the request and the task version they saw. Repeating a request with the same
 * id and content returns the first result with {@code replayed: true}. 400 is a request that is not valid, 401 no usable
 * credential, 403 a caller who may not do this, 404 a task that does not exist for this caller, 409 a task, wait or
 * request id that no longer fits, and 503 an answer that is not known now. {@link HumanTaskService} makes every
 * decision; this class only translates.
 */
@Path("/human-tasks")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class HumanTaskResource {

    /** {@code outcome} is APPROVE or REJECT. {@code comment} is optional and stays with the decision. */
    public record DecisionBody(String decisionId, Long expectedVersion, String outcome, String comment) {
    }

    /** {@code action} is a {@link HumanTaskChange.Kind}; {@code assignee} is a user id, for the kinds that need one. */
    public record ActionBody(String requestId, Long expectedVersion, String action, String assignee, String reason) {
    }

    public record SubjectView(String kind, String id) {

        static SubjectView of(Subject subject) {
            return subject == null ? null : new SubjectView(subject.kind().name(), subject.id());
        }
    }

    public record PolicyView(String id, String version) {

        static PolicyView of(PolicyRef policy) {
            return policy == null ? null : new PolicyView(policy.policyId(), policy.policySetVersion());
        }
    }

    /**
     * The task as a list shows it. {@code agent} acts for the initiator; {@code assignee} is a user id or null. At
     * {@code escalatesAt} the platform gives the task to somebody else if nobody decides before; null if it never does.
     */
    public record TaskView(String id, String instanceId, long version, String status, String title, SubjectView initiator,
                           SubjectView agent, String assignee, String riskTier, String separation, Instant createdAt,
                           Instant escalatesAt, Instant dueAt) {

        static TaskView of(RetainedHumanTask task) {
            return new TaskView(task.id().value(), task.instanceId().value(), task.version(), task.status().name(),
                    task.title(), SubjectView.of(task.initiator()), SubjectView.of(task.agent()), person(task.assignee()),
                    task.riskTier().name(), task.separation().name(), task.createdAt(), task.escalatesAt(), task.dueAt());
        }
    }

    public record DecisionView(String id, String outcome, String comment, String actor, Instant decidedAt) {
    }

    /** One task in full. {@code riskPolicy} is what set its risk tier and separation; {@code decision} is null until then. */
    public record TaskDetail(TaskView task, String instructions, PolicyView riskPolicy, List<String> escalationPath,
                             int escalationLevel, DecisionView decision) {

        static TaskDetail of(HumanTaskService.Detail detail) {
            RetainedHumanTask task = detail.task();
            HumanDecision decision = detail.decision();
            return new TaskDetail(TaskView.of(task), task.instructions(), PolicyView.of(task.riskPolicy()),
                    task.escalationPath(), task.escalationLevel(), decision == null ? null : new DecisionView(
                            decision.id().value(), decision.outcome().name(), decision.content(), decision.actor().id(),
                            detail.decidedAt()));
        }
    }

    /** One version of a task. {@code policy} allowed it; a change by the platform has no policy and no request. */
    public record HistoryEntry(long version, String kind, String from, String to, String fromAssignee, String toAssignee,
                               int escalationLevel, SubjectView actor, String reason, String requestId, PolicyView policy,
                               String auditEventId, Instant occurredAt) {

        static HistoryEntry of(HumanTaskTransition row) {
            return new HistoryEntry(row.version(), row.kind().name(), row.from() == null ? null : row.from().name(),
                    row.to().name(), person(row.fromAssignee()), person(row.toAssignee()), row.escalationLevel(),
                    SubjectView.of(row.actor()), row.reason(), row.requestId() == null ? null : row.requestId().value(),
                    PolicyView.of(row.policy()), row.auditEventId().value(), row.occurredAt());
        }
    }

    /** One page. {@code nextCursor} is null on the last one. */
    public record PageView<T>(List<T> items, String nextCursor) {
    }

    /** What a change did. {@code replayed} is true when an earlier identical request did it. */
    public record ReceiptView(String taskId, String requestId, long version, String result, String status,
                              String assignee, Instant recordedAt, boolean replayed) {

        static ReceiptView of(HumanTaskService.Receipt receipt) {
            return new ReceiptView(receipt.taskId().value(), receipt.requestId().value(), receipt.version(),
                    receipt.kind().name(), receipt.status().name(), person(receipt.assignee()), receipt.occurredAt(),
                    receipt.replayed());
        }
    }

    @Inject
    CallerContextResolver callers;

    @Inject
    HumanTaskService tasks;

    @GET
    public PageView<TaskView> list(@Context HttpHeaders headers, @QueryParam("mine") @DefaultValue("false") boolean mine,
                                   @QueryParam("status") String status, @QueryParam("cursor") String cursor,
                                   @QueryParam("limit") Integer limit) {
        CallerAuthority who = callers.resolveAuthority(headers);
        HumanTaskStatus only = status == null ? null : named("status", HumanTaskStatus.class, status);
        PageRequest paging = paging(cursor, limit);
        return view(answered(() -> tasks.list(who, mine, only, paging)), TaskView::of);
    }

    @GET
    @Path("/{id}")
    public TaskDetail get(@Context HttpHeaders headers, @PathParam("id") String id) {
        CallerAuthority who = callers.resolveAuthority(headers);
        Ulid task = task(id);
        return TaskDetail.of(answered(() -> tasks.get(who, task)));
    }

    @GET
    @Path("/{id}/history")
    public PageView<HistoryEntry> history(@Context HttpHeaders headers, @PathParam("id") String id,
                                          @QueryParam("cursor") String cursor, @QueryParam("limit") Integer limit) {
        CallerAuthority who = callers.resolveAuthority(headers);
        Ulid task = task(id);
        PageRequest paging = paging(cursor, limit);
        return view(answered(() -> tasks.history(who, task, paging)), HistoryEntry::of);
    }

    @POST
    @Path("/{id}/decision")
    public ReceiptView decide(@Context HttpHeaders headers, @PathParam("id") String id, DecisionBody body) {
        CallerAuthority who = callers.resolveAuthority(headers);
        Ulid task = task(id);
        DecisionBody request = present("the request body", body);
        Ulid decision = id("decisionId", request.decisionId());
        long version = present("expectedVersion", request.expectedVersion());
        HumanDecision.Outcome outcome = named("outcome", HumanDecision.Outcome.class, request.outcome());
        return ReceiptView.of(answered(() -> tasks.decide(who, task, decision, version, outcome, request.comment())));
    }

    @POST
    @Path("/{id}/actions")
    public ReceiptView act(@Context HttpHeaders headers, @PathParam("id") String id, ActionBody body) {
        CallerAuthority who = callers.resolveAuthority(headers);
        Ulid task = task(id);
        ActionBody request = present("the request body", body);
        Ulid change = id("requestId", request.requestId());
        long version = present("expectedVersion", request.expectedVersion());
        HumanTaskChange.Kind action = named("action", HumanTaskChange.Kind.class, request.action());
        return ReceiptView.of(answered(() -> tasks.change(who, task, change, version, action, request.assignee(),
                request.reason())));
    }

    // ---- translation -----------------------------------------------------------------------------------------------

    private static <T> T answered(Supplier<T> work) {
        try {
            return work.get();
        } catch (HumanTaskException refused) {
            ProblemException problem = new ProblemException(switch (refused.reason()) {
                case INVALID -> Response.Status.BAD_REQUEST;
                case DENIED -> Response.Status.FORBIDDEN;
                case NOT_FOUND -> Response.Status.NOT_FOUND;
                case CONFLICT -> Response.Status.CONFLICT;
                case UNAVAILABLE -> Response.Status.SERVICE_UNAVAILABLE;
            }, refused.getMessage());
            problem.addSuppressed(refused);
            throw problem;
        } catch (AuthorityLostException lost) {
            String detail = "the caller's authority ended; repeat a change with a new token to learn if it was recorded";
            throw switch (lost.reason()) {
                case UNAVAILABLE -> new ProblemException(Response.Status.SERVICE_UNAVAILABLE,
                        "the caller's authority could not be checked");
                case SCOPE -> new ProblemException(Response.Status.FORBIDDEN, "the caller may not do this with the task");
                default -> new WebApplicationException(detail, Response.status(Response.Status.UNAUTHORIZED)
                        .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer error=\"invalid_token\"").build());
            };
        }
    }

    private static <T, V> PageView<V> view(HumanTaskService.Page<T> page, Function<T, V> item) {
        return new PageView<>(page.items().stream().map(item).toList(), page.next() == null ? null
                : Base64.getUrlEncoder().withoutPadding().encodeToString(page.next().getBytes(StandardCharsets.UTF_8)));
    }

    private static PageRequest paging(String cursor, Integer limit) {
        try {
            PageRequest page = PageRequest.of(cursor, limit);
            return page.cursor() == null ? page : new PageRequest(new String(Base64.getUrlDecoder().decode(page.cursor()),
                    StandardCharsets.UTF_8), page.limit());
        } catch (IllegalArgumentException invalid) {
            throw invalid("cursor or limit is not valid");
        }
    }

    /** A path segment that is no id names no task. */
    private static Ulid task(String text) {
        try {
            return Ulid.parse(text);
        } catch (IllegalArgumentException notAnId) {
            throw new ProblemException(Response.Status.NOT_FOUND, "no such human task");
        }
    }

    private static Ulid id(String name, String text) {
        try {
            return Ulid.parse(present(name, text));
        } catch (IllegalArgumentException notAnId) {
            throw invalid(name + " must be a ULID");
        }
    }

    private static <E extends Enum<E>> E named(String name, Class<E> type, String text) {
        try {
            return Enum.valueOf(type, present(name, text));
        } catch (IllegalArgumentException unknown) {
            throw invalid(name + " must be one of " + List.of(type.getEnumConstants()));
        }
    }

    private static <T> T present(String name, T value) {
        if (value == null) {
            throw invalid(name + " is required");
        }
        return value;
    }

    private static ProblemException invalid(String detail) {
        return new ProblemException(Response.Status.BAD_REQUEST, detail);
    }

    private static String person(Subject person) {
        return person == null ? null : person.id();
    }
}
