package io.github.bassemzohdy.openworkflow.agentic.runtime.effect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.StepOccurrences;
import io.serverlessworkflow.api.WorkflowFormat;
import io.serverlessworkflow.api.WorkflowReader;
import io.serverlessworkflow.api.types.Workflow;
import java.io.IOException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Which approvals of calls are accepted, and which steps are reported as not approved. */
class ApprovedCallsTest {

    private record Entry(String definition, String definitionVersion, String position, String keyHeader, Duration replayWindow,
                         Optional<List<Integer>> rejectedStatuses, Duration timeLimit, int maxConcurrent, Optional<String> undoes)
            implements EffectCallSettings.Call {
        static Entry at(String position) {
            return new Entry("test/order", "1.0.0", position, "Idempotency-Key", Duration.ZERO, Optional.empty(),
                    Duration.ofMinutes(1), 2, Optional.empty());
        }

        /** The names of the entries are call-0, call-1 and so on. */
        Entry undoing(String name) {
            return new Entry(definition, definitionVersion, position, keyHeader, replayWindow, rejectedStatuses, timeLimit,
                    maxConcurrent, Optional.of(name));
        }
    }

    private static final String STEP = "do/0/charge";
    private static final String CHARGE = """
            {"charge": {"call": "http", "with": {"method": "post", "endpoint": "http://localhost/", "headers": {"X-One": "1"}}}}""";

    private static ApprovedCalls approved(EffectCallSettings.Call... entries) {
        Map<String, EffectCallSettings.Call> calls = new LinkedHashMap<>();
        for (EffectCallSettings.Call entry : entries) {
            calls.put("call-" + calls.size(), entry);
        }
        return new ApprovedCalls(() -> calls);
    }

    private static Workflow order(String steps) {
        try {
            return WorkflowReader.readWorkflowFromString("""
                    {"document": {"dsl": "1.0.0", "namespace": "test", "name": "order", "version": "1.0.0"}, "do": [%s]}"""
                    .formatted(steps), WorkflowFormat.JSON);
        } catch (IOException invalid) {
            throw new IllegalStateException(invalid);
        }
    }

    private static String refusal(Entry entry, String steps) {
        return assertThrows(IllegalArgumentException.class, () -> approved(entry).check(List.of(order(steps)))).getMessage();
    }

    @Test
    void onlyTheStepAndTheVersionThatAreNamedAreApproved() {
        ApprovedCalls calls = approved(Entry.at(STEP));
        assertEquals(List.of(), calls.check(List.of(order(CHARGE), order(CHARGE))), "the engine has each definition twice");
        assertEquals("Idempotency-Key", calls.find("test/order", "1.0.0", STEP).orElseThrow().keyHeader());
        assertTrue(calls.find("test/order", "1.0.1", STEP).isEmpty());
        assertTrue(calls.find("test/order", "1.0.0", "do/1/charge").isEmpty());
        assertTrue(calls.find("test/other", "1.0.0", STEP).isEmpty());
    }

    @Test
    void stepsThatCanChangeSomethingAreReported() {
        String all = """
                %s,
                {"look": {"call": "http", "with": {"method": "get", "endpoint": "http://localhost/"}}},
                {"both": {"fork": {"branches": [{"left": %s}]}}},
                {"attempt": {"try": [%s], "catch": {"do": [%s]}}}""".formatted(CHARGE,
                "{\"do\": [" + CHARGE + "]}", CHARGE, CHARGE);
        assertEquals(List.of("test/order:1.0.0 do/2/both/fork/branches/0/left/do/0/charge",
                        "test/order:1.0.0 do/3/attempt/catch/do/0/charge", "test/order:1.0.0 do/3/attempt/try/0/charge"),
                approved(Entry.at(STEP)).check(List.of(order(all))));
    }

    @Test
    void onlyTheStepsThatNobodyHasDecidedAboutAreLeft() {
        String two = CHARGE + ", " + CHARGE.replace("\"charge\"", "\"remind\"");
        List<String> unapproved = approved().check(List.of(order(two)));
        assertEquals(List.of("test/order:1.0.0 do/0/charge", "test/order:1.0.0 do/1/remind"), unapproved);
        assertEquals(unapproved, ApprovedCalls.undecided(unapproved, List.of()));
        assertEquals(List.of("test/order:1.0.0 do/0/charge"), ApprovedCalls.undecided(unapproved,
                List.of(" test/order:1.0.0 do/1/remind ", "test/gone:1.0.0 do/0/step")), "an entry without a definition is ignored");
        assertEquals(unapproved, ApprovedCalls.undecided(unapproved,
                List.of("test/order:1.0.1 do/1/remind", "test/order:1.0.0 do/0/remind")), "version and position have to fit");
    }

    @Test
    void anApprovalThatFitsNoStepIsRefused() {
        assertTrue(refusal(Entry.at("do/1/charge"), CHARGE).contains("call-0: there is no step \"call: http\" at do/1/charge"));
        assertTrue(refusal(Entry.at("do/0"), CHARGE).contains("there is no step"));
        assertTrue(refusal(Entry.at(STEP), "{\"charge\": {\"set\": {\"a\": 1}}}").contains("there is no step"));
        var other = new Entry("test/order", "2.0.0", STEP, "Key", Duration.ZERO, Optional.empty(), Duration.ofMinutes(1), 1,
                Optional.empty());
        assertTrue(refusal(other, CHARGE).contains("there is no definition test/order with the version 2.0.0"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> approved(Entry.at(STEP), Entry.at(STEP))).getMessage()
                .contains("another entry approves the same step"));
    }

    @Test
    void theStepMustNotSetTheKeyItself() {
        var entry = new Entry("test/order", "1.0.0", STEP, "x-one", Duration.ZERO, Optional.empty(), Duration.ofMinutes(1), 1,
                Optional.empty());
        assertTrue(refusal(entry, CHARGE).contains("sets the header x-one itself"));
    }

    /** The steps in the catch can undo the call, or not. Only its author knows whether the next attempt has to repeat it. */
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "true;  true;  false", "true;  false; true", "false; true;  true"})
    void aRetryWithStepsInItsCatchIsRefused(boolean retry, boolean steps, boolean accepted) {
        String step = """
                {"attempt": {"try": [{"group": {"do": [%s]}}], "catch": {%s %s "as": "error"}}}""".formatted(CHARGE,
                retry ? "\"retry\": {\"delay\": {\"seconds\": 1}}," : "", steps ? "\"do\": [" + CHARGE + "]," : "");
        Entry inside = Entry.at("do/0/attempt/try/0/group/do/0/charge");
        if (accepted) {
            approved(inside).check(List.of(order(step)));
        } else {
            assertTrue(refusal(inside, step).contains("has a retry, and steps in its \"catch\""));
        }
        if (steps) { // Each failure that is handled is another one.
            approved(Entry.at("do/0/attempt/catch/do/0/charge")).check(List.of(order(step)));
        }
    }

    @Test
    void theStepsForEachEventAreRefused() {
        String step = """
                {"events": {"listen": {"to": {"any": []}}, "foreach": {"item": "event", "do": [%s]}}}""".formatted(CHARGE);
        assertTrue(refusal(Entry.at("do/0/events/foreach/do/0/charge"), step).contains("for each event"));
    }

    @Test
    void theClientMustNotRepeatARequestByItself() {
        ApprovedCalls some = approved(Entry.at(STEP));
        some.requireNoRetries(Map.of("", 0, "bank", 0));
        approved().requireNoRetries(Map.of("", 3)); // Nothing is approved, so nothing is promised.
        assertTrue(assertThrows(IllegalArgumentException.class, () -> some.requireNoRetries(Map.of("", 1))).getMessage()
                .contains("quarkus.flow.http.client.resilience.retry.max-retries=0, it is 1"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> some.requireNoRetries(Map.of("", 0, "bank", 3))).getMessage()
                .contains("quarkus.flow.http.client.named.bank.resilience.retry.max-retries=0, it is 3"));
    }

    @ParameterizedTest
    @CsvSource({"Idempotency-Key, PT0S, 422, PT1M, 2, ''", "Key, P30D, 400, PT1S, 1, ''", "K, PT1H, 599, PT1H, 4, ''",
            "Authorization, PT0S, 422, PT1M, 2, key-header", "'a b', PT0S, 422, PT1M, 2, key-header",
            "Key, PT-1S, 422, PT1M, 2, replay-window", "Key, P31D, 422, PT1M, 2, replay-window",
            "Key, PT0S, 399, PT1M, 2, rejected-statuses", "Key, PT0S, 600, PT1M, 2, rejected-statuses",
            "Key, PT0S, 422, PT0.9S, 2, time-limit", "Key, PT0S, 422, PT61M, 2, time-limit",
            "Key, PT0S, 422, PT1M, 0, max-concurrent", "Key, PT0S, 422, PT1M, 5, max-concurrent"})
    void eachSettingHasLimits(String header, Duration window, int status, Duration time, int concurrent, String wrong) {
        var entry = new Entry("test/order", "1.0.0", STEP, header, window, Optional.of(List.of(status)), time, concurrent,
                Optional.empty());
        if (wrong.isEmpty()) {
            assertEquals(concurrent, approved(entry).maxConcurrent());
        } else {
            String message = assertThrows(IllegalArgumentException.class, () -> approved(entry)).getMessage();
            assertTrue(message.startsWith("agentic.effects.calls.call-0: " + wrong), message);
        }
    }

    private static final String REFUND = CHARGE.replace("charge", "refund");

    @Test
    void aStepCanUndoOneThatRunsBeforeIt() {
        String attempt = "{\"order\": {\"try\": [%s, %s], \"catch\": {\"retry\": {\"limit\": {\"attempt\": {\"count\": 2}}}, \"do\": [%s]}}}"
                .formatted(CHARGE, CHARGE.replace("charge", "ship"), REFUND);
        ApprovedCalls calls = approved(Entry.at("do/0/order/try/0/charge"), Entry.at("do/0/order/catch/do/0/refund").undoing("call-0"));
        calls.check(List.of(order(attempt)));
        var refund = calls.find("test/order", "1.0.0", "do/0/order/catch/do/0/refund").orElseThrow();
        assertEquals(new StepOccurrences.Earlier("do/0/order/try/0/charge", 0, true, List.of()), calls.undoneBy(refund));
        assertEquals(List.of(4, 6), List.of(calls.maxConcurrent(), calls.maxConnections()));
        assertTrue(calls.canBeUndone(calls.find("test/order", "1.0.0", "do/0/order/try/0/charge").orElseThrow()));
        assertTrue(refusal(Entry.at("do/0/order/try/0/charge"), attempt).contains("Approve the step that undoes it"));
    }

    @Test
    void oneStepUndoesOneOther() {
        Entry charge = Entry.at(STEP);
        Entry refund = Entry.at("do/1/refund").undoing("call-0");
        assertTrue(refusal(() -> approved(charge, Entry.at("do/1/refund").undoing("other"))).contains("no entry other"));
        assertTrue(refusal(() -> approved(charge, refund, Entry.at("do/2/refund").undoing("call-0"))).contains("as well"));
        assertTrue(refusal(() -> approved(charge, refund, Entry.at("do/2/again").undoing("call-1"))).contains("itself"));
        assertTrue(refusal(() -> approved(charge.undoing("call-0"))).contains("itself"));
        var other = new Entry("test/order", "2.0.0", STEP, "Key", Duration.ZERO, Optional.empty(), Duration.ofMinutes(1), 1,
                Optional.of("call-0"));
        assertTrue(refusal(() -> approved(charge, other)).contains("its own definition"));
        assertTrue(refusal(() -> approved(refund.undoing("call-1"), Entry.at("do/2/charge"))
                .check(List.of(order(CHARGE + "," + REFUND + "," + CHARGE)))).contains("does not run after"));
    }

    /** A running workflow is held if this changes, so it contains nothing else. */
    @Test
    void aWorkflowReliesOnTheKeyAndOnWhatIsUndone() {
        Entry refund = Entry.at("do/1/refund").undoing("call-0");
        assertEquals(Map.of(STEP, "with the key in idempotency-key", "do/1/refund", "with the key in idempotency-key, undoes " + STEP),
                approved(Entry.at(STEP), refund).of("test/order", "1.0.0"));
        var slower = new Entry("test/order", "1.0.0", STEP, "IDEMPOTENCY-KEY", Duration.ofDays(1), Optional.of(List.of(422)),
                Duration.ofMinutes(5), 4, Optional.empty());
        assertEquals(approved(Entry.at(STEP)).of("test/order", "1.0.0"), approved(slower).of("test/order", "1.0.0"));
        assertEquals(Map.of(), approved(Entry.at(STEP)).of("test/order", "2.0.0"));
        assertEquals(Map.of(), approved(Entry.at(STEP)).of("test/other", "1.0.0"));
    }

    private static String refusal(Executable approval) {
        return assertThrows(IllegalArgumentException.class, approval).getMessage();
    }
}
