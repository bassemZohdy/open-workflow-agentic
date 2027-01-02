package io.github.bassemzohdy.openworkflow.agentic.runtime.effect;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.bassemzohdy.openworkflow.agentic.contracts.common.Checks;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.StepOccurrences.Earlier;
import io.serverlessworkflow.api.WorkflowFormat;
import io.serverlessworkflow.api.types.Workflow;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** The approved calls, checked against the definitions. It is read once, so it holds for the life of the process. */
final class ApprovedCalls {

    static final int MOST = 256;
    static final int MOST_CONCURRENT = 4; // As many as one DurableEffects allows.
    static final Duration LONGEST_WINDOW = Duration.ofDays(30);
    static final Duration LONGEST_CALL = Duration.ofHours(1);
    private static final Pattern HEADER = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,64}");
    /** Headers that the client or the engine sets itself. */
    private static final Set<String> TAKEN = Set.of("authorization", "connection", "content-length", "content-type", "cookie",
            "host", "transfer-encoding");
    private static final Set<String> READING = Set.of("GET", "HEAD", "OPTIONS");

    private record Step(String definition, String version, String position) {
    }

    /** @param undoes the name of the call that this one takes back */
    record Call(String name, String keyHeader, Duration replayWindow, Set<Integer> rejectedStatuses, Duration timeLimit,
                int maxConcurrent, Optional<String> undoes) {
    }

    private final Map<Step, Call> calls = new HashMap<>();
    private final Map<String, Step> undone = new HashMap<>(); // By the name of the call that does it.
    private final Map<String, Earlier> places = new ConcurrentHashMap<>(); // The same steps, as seen from that call.

    /** @throws IllegalArgumentException naming the entry that cannot be used */
    ApprovedCalls(EffectCallSettings settings) {
        if (settings.calls().size() > MOST) {
            throw new IllegalArgumentException("at most " + MOST + " calls can be approved with agentic.effects.calls");
        }
        settings.calls().forEach((name, call) -> {
            try {
                Step step = new Step(Checks.requireText("definition", call.definition(), 256),
                        Checks.requireText("definition-version", call.definitionVersion(), 64),
                        Checks.requireText("position", call.position(), 255));
                if (calls.putIfAbsent(step, call(name, call)) != null) {
                    throw new IllegalArgumentException("another entry approves the same step");
                }
            } catch (IllegalArgumentException | NullPointerException invalid) {
                throw new IllegalArgumentException("agentic.effects.calls." + name + ": " + invalid.getMessage(), invalid);
            }
        });
        calls.forEach((step, call) -> call.undoes().ifPresent(name -> {
            var original = calls.entrySet().stream().filter(entry -> entry.getValue().name().equals(name)).findAny()
                    .orElseThrow(() -> refused(call, "there is no entry " + name + " that it could undo"));
            Step other = original.getKey();
            if (!other.definition().equals(step.definition()) || !other.version().equals(step.version())) {
                throw refused(call, "it can only undo a step of its own definition");
            }
            if (original.getValue().undoes().isPresent()) {
                throw refused(call, "the step " + name + " undoes another one itself");
            }
            if (undone.containsValue(other)) {
                throw refused(call, "another entry undoes " + name + " as well");
            }
            undone.put(call.name(), other);
        }));
    }

    private static Call call(String name, EffectCallSettings.Call call) {
        String header = call.keyHeader();
        if (!HEADER.matcher(header).matches() || TAKEN.contains(header.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("key-header is not usable: " + header);
        }
        if (call.replayWindow().isNegative() || call.replayWindow().compareTo(LONGEST_WINDOW) > 0) {
            throw new IllegalArgumentException("replay-window must be from zero to " + LONGEST_WINDOW.toDays() + " days");
        }
        if (call.timeLimit().compareTo(Duration.ofSeconds(1)) < 0 || call.timeLimit().compareTo(LONGEST_CALL) > 0) {
            throw new IllegalArgumentException("time-limit must be from 1 second to " + LONGEST_CALL.toHours() + " hour");
        }
        if (call.maxConcurrent() < 1 || call.maxConcurrent() > MOST_CONCURRENT) {
            throw new IllegalArgumentException("max-concurrent must be from 1 to " + MOST_CONCURRENT);
        }
        Set<Integer> rejected = Set.copyOf(new TreeSet<>(call.rejectedStatuses().orElse(List.of())));
        if (rejected.stream().anyMatch(status -> status < 400 || status > 599)) {
            throw new IllegalArgumentException("rejected-statuses are error statuses, from 400 to 599");
        }
        return new Call(name, header, call.replayWindow(), rejected, call.timeLimit(), call.maxConcurrent(),
                call.undoes());
    }

    boolean isEmpty() {
        return calls.isEmpty();
    }

    int maxConcurrent() {
        return calls.values().stream().mapToInt(Call::maxConcurrent).sum();
    }

    /** How many database connections the calls can hold at the same time: one for each effect that they change. */
    int maxConnections() {
        return calls.values().stream().mapToInt(call -> call.maxConcurrent() * (call.undoes().isPresent() ? 2 : 1)).sum();
    }

    /** The step that this call undoes. Known when the definitions have been checked. */
    Earlier undoneBy(Call call) {
        return Optional.ofNullable(places.get(call.name()))
                .orElseThrow(() -> new IllegalStateException("the definitions have not been checked yet"));
    }

    boolean canBeUndone(Call call) {
        return calls.values().stream().anyMatch(other -> other.undoes().filter(call.name()::equals).isPresent());
    }

    /**
     * The HTTP client must not repeat a request by itself: the ledger would not know of it, and a service that gives no
     * guarantee would be asked twice.
     *
     * @param retries how often each client repeats a request; the name of the default one is empty
     */
    void requireNoRetries(Map<String, Integer> retries) {
        retries.forEach((client, times) -> {
            if (!isEmpty() && times != 0) {
                throw new IllegalArgumentException("agentic.effects.calls needs quarkus.flow.http.client."
                        + (client.isEmpty() ? "" : "named." + client + ".") + "resilience.retry.max-retries=0, it is " + times);
            }
        });
    }

    /**
     * What a workflow relies on until it ends: that a call goes through the ledger, how the service learns the key, and which
     * call it takes back. The other settings may change at any time.
     */
    Map<String, String> of(String definition, String version) {
        Map<String, String> steps = new TreeMap<>();
        calls.forEach((step, call) -> {
            if (step.definition().equals(definition) && step.version().equals(version)) {
                steps.put(step.position(), "with the key in " + call.keyHeader().toLowerCase(Locale.ROOT)
                        + call.undoes().map(name -> ", undoes " + undone.get(call.name()).position()).orElse(""));
            }
        });
        return steps;
    }

    Optional<Call> find(String definition, String version, String position) {
        return Optional.ofNullable(calls.get(new Step(definition, version, position)));
    }

    /**
     * Checks the entries against these definitions.
     *
     * @return the steps that can change something in a service and are not approved
     * @throws IllegalArgumentException naming the entry that cannot be used
     */
    List<String> check(Iterable<Workflow> definitions) {
        ObjectMapper json = WorkflowFormat.JSON.mapper();
        Map<Step, Call> unseen = new HashMap<>(calls);
        List<String> unapproved = new ArrayList<>();
        for (Workflow workflow : definitions) {
            var document = workflow.getDocument();
            String definition = document.getNamespace() + "/" + document.getName();
            JsonNode tree = json.valueToTree(workflow);
            unseen.entrySet().removeIf(entry -> {
                Step step = entry.getKey();
                if (!step.definition().equals(definition) || !step.version().equals(document.getVersion())) {
                    return false;
                }
                requireUsable(entry.getValue(), tree, step.position());
                Step original = undone.get(entry.getValue().name());
                if (original != null) {
                    try {
                        places.put(entry.getValue().name(), StepPlaces.earlier(tree, original.position(), step.position()));
                    } catch (IllegalArgumentException unusable) {
                        throw refused(entry.getValue(), "it cannot undo " + entry.getValue().undoes().orElseThrow() + ": "
                                + unusable.getMessage());
                    }
                }
                return true;
            });
            changes(tree, "", position -> {
                if (find(definition, document.getVersion(), position).isEmpty()) {
                    unapproved.add(definition + ":" + document.getVersion() + " " + position);
                }
            });
        }
        unseen.forEach((step, call) -> {
            throw refused(call, "there is no definition " + step.definition() + " with the version " + step.version());
        });
        return unapproved.stream().distinct().sorted().toList();
    }

    /**
     * The steps that nobody has decided about: neither are they approved, nor is a repetition declared as harmless.
     *
     * @param unapproved as {@link #check} reports them
     * @param repeatable the harmless ones, in the same form. An entry for a definition that the application does not have
     *                   is ignored, because the delivered list names the examples, and a deployment can leave those out
     */
    static List<String> undecided(List<String> unapproved, List<String> repeatable) {
        Set<String> harmless = new TreeSet<>();
        repeatable.forEach(step -> harmless.add(step.strip()));
        return unapproved.stream().filter(step -> !harmless.contains(step)).toList();
    }

    /** The position of a step is also the place of the step in the definition. */
    private void requireUsable(Call call, JsonNode definition, String position) {
        JsonNode node = definition;
        String[] names = position.split("/");
        for (int i = 0; i < names.length; i++) {
            String next = names[i];
            if (next.equals("try") && node.has("catch") && !node.path("catch").path("retry").isMissingNode()
                    && !node.path("catch").path("do").isEmpty()
                    && !isUndoneIn(call, String.join("/", List.of(names).subList(0, i)) + "/catch/do/")) {
                throw refused(call, "the \"try\" around the step has a retry, and steps in its \"catch\" that run before the next "
                        + "attempt. If they undo the call, the next attempt has to repeat it, and otherwise it must not. Approve the "
                        + "step that undoes it with \"undoes\", or give the retry and these steps a \"try\" of their own each");
            }
            if (next.equals("foreach")) {
                throw refused(call, "the steps that a listen runs for each event cannot be approved");
            }
            node = node.isArray() && next.matches("\\d{1,6}") ? node.path(Integer.parseInt(next)) : node.path(next);
        }
        if (!node.path("call").asText().equals("http")) {
            throw refused(call, "there is no step \"call: http\" at " + position);
        }
        JsonNode headers = node.path("with").path("headers");
        for (Iterator<String> fields = headers.fieldNames(); fields.hasNext(); ) {
            if (fields.next().equalsIgnoreCase(call.keyHeader())) {
                throw refused(call, "the step sets the header " + call.keyHeader() + " itself");
            }
        }
    }

    /** Then the ledger knows whether the next attempt has to repeat the call. */
    private boolean isUndoneIn(Call call, String list) {
        return calls.entrySet().stream().anyMatch(entry -> entry.getValue().undoes().filter(call.name()::equals).isPresent()
                && entry.getKey().position().startsWith(list));
    }

    private static IllegalArgumentException refused(Call call, String reason) {
        return new IllegalArgumentException("agentic.effects.calls." + call.name() + ": " + reason);
    }

    private static void changes(JsonNode node, String position, Consumer<String> found) {
        if (node.isObject() && node.path("call").asText().equals("http") && node.path("with").has("endpoint")) {
            if (!READING.contains(node.path("with").path("method").asText().toUpperCase(Locale.ROOT))) {
                found.accept(position);
            }
            return;
        }
        String prefix = position.isEmpty() ? "" : position + "/";
        if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                changes(node.get(i), prefix + i, found);
            }
        } else {
            node.fields().forEachRemaining(field -> changes(field.getValue(), prefix + field.getKey(), found));
        }
    }
}
