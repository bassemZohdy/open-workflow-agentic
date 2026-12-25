package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxMessage;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.MigratedDatabase;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.TakenEvents.Outcome;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.TakenEvents.Taken;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DefinitionRef;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.JdbcInstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartRequest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Which run of a step gets which received event, directly on the database. */
class TakenEventsTest {

    private static final String PAID = "order.paid";
    private static final String DELIVERED = "order.delivered";

    private static MigratedDatabase database;
    private static InstanceStore instances;
    private static JdbcEventInbox inbox;
    private static TakenEvents taken;

    private InstanceRecord instance;

    @BeforeAll
    static void create() throws SQLException {
        database = new MigratedDatabase();
        instances = new JdbcInstanceStore(database.dataSource());
        inbox = new JdbcEventInbox(database.dataSource());
        taken = new TakenEvents(database.dataSource(), inbox);
    }

    @AfterAll
    static void drop() throws SQLException {
        database.close();
    }

    @BeforeEach
    void start() {
        instance = instances.insertIfAbsent(InstanceRecord.starting(UlidGenerator.shared().next(),
                new StartRequest("taken-" + UUID.randomUUID(), new Subject(SubjectKind.USER, "alice"),
                        new DefinitionRef("event-test/order", "1.0.0"), Map.of(), "start"), now()), "test.start").record();
        move(InstanceStatus.STARTING, null);
        move(InstanceStatus.RUNNING, null);
    }

    private void move(InstanceStatus status, Instant deadline) {
        String engine = "engine-" + instance.id().value();
        instance = instances.replace(instance.successor(now(), status, engine, 0, null, deadline), instance.version(),
                "test.move", instance.owner());
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private InboxWait payment(int run) {
        return wait("payment", run, PAID, "a");
    }

    private InboxWait wait(String step, int run, String type, String filter) {
        return wait("do/0/" + step, step, run, type, filter);
    }

    private InboxWait wait(String position, String step, int run, String type, String filter) {
        return new InboxWait(instance.tenant(), instance.id(), "application", instance.engineInstanceId(), "event-test",
                "order", "1.0.0", position, run, step, type, filter.repeat(64), EventWaits.LONGEST_WAIT);
    }

    private InboxMessage receive(String step, String type) {
        return receive(step, type, now().plusSeconds(600));
    }

    private InboxMessage receive(String step, String type, Instant until) {
        InboxMessage event = new InboxMessage(instance.tenant(), "urn:test:shop", UUID.randomUUID().toString(), type,
                instance.id(), step, "{}");
        return inbox.receive(event, until).message();
    }

    private List<InboxMessage> free(InboxWait wait) {
        return inbox.candidates(wait, 0, 100).stream().map(JdbcEventInbox.Candidate::message).toList();
    }

    private static List<String> waits(List<Taken> events) {
        return events.stream().map(Taken::waitKey).toList();
    }

    private static List<InboxMessage> messages(List<Taken> events) {
        return events.stream().map(Taken::message).toList();
    }

    private String value(String select, Object... parameters) throws SQLException {
        try (Connection connection = database.dataSource().getConnection()) {
            return value(connection, select, parameters);
        }
    }

    private static String value(Connection connection, String select, Object... parameters) throws SQLException {
        try (var statement = connection.prepareStatement(select)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            try (var row = statement.executeQuery()) {
                return row.next() ? row.getString(1) : "none";
            }
        }
    }

    private String count(String table) throws SQLException {
        return value("select count(*) from " + table + " where instance_id = ?", instance.id().value());
    }

    private String state(InboxWait wait) throws SQLException {
        return value("select state from inbox.delivery where wait_key = ?", wait.key());
    }

    private void dispatch(InboxWait wait) throws SQLException {
        value("update inbox.delivery set state = 'DISPATCHED', attempts = attempts + 1, reserved_at = clock_timestamp() "
                + "where wait_key = ? returning state", wait.key());
    }

    /** As the checkpoint does: under the lock of the instance, and only if the wait still has its event. */
    private boolean checkpoint(InboxWait wait, InboxMessage event) throws SQLException {
        try (Connection connection = database.dataSource().getConnection()) {
            connection.setAutoCommit(false);
            value(connection, "select status from task.instance where id = ? for update", wait.instanceId().value());
            boolean current = value(connection, "select state from inbox.delivery where wait_key = ? for update", wait.key())
                    .equals("DISPATCHED");
            if (current) {
                value(connection, """
                        insert into inbox.checkpoint_receipt (tenant, instance_id, wait_key, identity_digest, receipt_fingerprint,
                               dispatch_attempt, application_id, engine_instance_id, task_position, iteration)
                        values (?, ?, ?, ?, ?, 1, ?, ?, ?, ?) returning wait_key
                        """, wait.tenant(), wait.instanceId().value(), wait.key(), wait.digest(), event.fingerprint(),
                        wait.applicationId(), wait.engineInstanceId(), wait.taskPosition(), wait.iteration());
            }
            connection.commit();
            return current;
        }
    }

    /** Runs all at once, and returns their results in the same order. */
    private static <T> List<T> together(List<Callable<T>> calls) throws Exception {
        try (ExecutorService threads = Executors.newFixedThreadPool(calls.size())) {
            CyclicBarrier begin = new CyclicBarrier(calls.size());
            List<Future<T>> running = new ArrayList<>();
            for (Callable<T> call : calls) {
                running.add(threads.submit(() -> {
                    begin.await();
                    return call.call();
                }));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> one : running) {
                results.add(one.get());
            }
            return results;
        }
    }

    @Test
    void anEventBelongsToOneWait() throws Exception {
        InboxMessage event = receive("payment", PAID);
        assertEquals(Outcome.TAKEN, taken.take(payment(1), event));
        assertEquals(Outcome.TAKEN, taken.take(payment(1), event), "again, for example because the answer got lost");
        assertEquals(Outcome.GONE, taken.take(wait("payment", 1, PAID, "b"), event));
        assertEquals("1", count("inbox.delivery"), "a wait without an event is not recorded");
        assertEquals("1", count("inbox.wait_profile"));
        assertEquals("1", count("inbox.signal"));
    }

    @Test
    void aWaitTakesOneEvent() {
        InboxMessage first = receive("payment", PAID);
        InboxMessage second = receive("payment", PAID);
        assertEquals(Outcome.TAKEN, taken.take(payment(1), first));
        assertEquals(Outcome.GONE, taken.take(payment(1), second));
        assertEquals(List.of(second), free(payment(1)));
        assertEquals(List.of(first), messages(taken.of(payment(1).task(), "payment")));
    }

    @Test
    void oneOfManyGetsTheEvent() throws Exception {
        InboxMessage event = receive("payment", PAID);
        List<Callable<Outcome>> takers = new ArrayList<>();
        for (char filter = 'a'; filter <= 'f'; filter++) {
            InboxWait wait = wait("payment", 1, PAID, String.valueOf(filter));
            takers.add(() -> taken.take(wait, event));
        }
        List<Outcome> outcomes = together(takers);
        assertEquals(1, outcomes.stream().filter(Outcome.TAKEN::equals).count(), outcomes.toString());
        assertEquals(5, outcomes.stream().filter(Outcome.GONE::equals).count(), outcomes.toString());
        assertEquals("1", count("inbox.delivery"));
    }

    @ParameterizedTest
    @CsvSource({"RUNNING, TAKEN", "WAITING, TAKEN", "CANCEL_REQUESTED, NOT_NOW", "COMPLETED, NOT_NOW", "FAILED, NOT_NOW"})
    void onlyAWorkflowThatRunsTakesEvents(InstanceStatus status, Outcome expected) throws Exception {
        InboxMessage first = receive("payment", PAID);
        InboxMessage second = receive("delivery", DELIVERED);
        taken.take(payment(1), first);
        List<Taken> earlier = taken.of(payment(2).task(), "payment");
        if (status != InstanceStatus.RUNNING) {
            move(status, null);
        }
        assertEquals(expected, taken.take(wait("delivery", 1, DELIVERED, "a"), second));
        assertEquals(expected, taken.takeOver(payment(2), earlier.getFirst()));
        boolean runs = expected == Outcome.TAKEN;
        assertEquals(runs ? "EXPIRED" : "REGISTERED", state(payment(1)));
        assertEquals(runs ? "3" : "1", count("inbox.delivery"));
    }

    @Test
    void anInstanceThatIsStillBeingStartedTakesNothingYet() throws Exception {
        value("update task.instance set status = 'STARTING' where id = ? returning id", instance.id().value());
        InboxMessage event = receive("payment", PAID);
        assertEquals(Outcome.NOT_NOW, taken.take(payment(1), event));
        value("update task.instance set status = 'RUNNING' where id = ? returning id", instance.id().value());
        assertEquals(Outcome.TAKEN, taken.take(payment(1), event));
    }

    @Test
    void nothingIsTakenAfterTheDeadlineOfTheWorkflow() throws Exception {
        InboxMessage first = receive("payment", PAID);
        InboxMessage second = receive("payment", PAID);
        taken.take(payment(1), first);
        List<Taken> earlier = taken.of(payment(2).task(), "payment");
        move(InstanceStatus.WAITING, now().plusMillis(200));
        Thread.sleep(250);
        assertEquals(Outcome.NOT_NOW, taken.take(payment(2), second));
        assertEquals(Outcome.NOT_NOW, taken.takeOver(payment(2), earlier.getFirst()));
        assertEquals("REGISTERED", state(payment(1)));
    }

    /** The time for which an event is kept ends for one that nobody took. One that was taken stays as long as it is needed. */
    @Test
    void onlyAnEventThatNobodyTookExpires() throws Exception {
        InboxMessage first = receive("payment", PAID, now().plusMillis(500));
        InboxMessage second = receive("payment", PAID, now().plusMillis(500));
        assertEquals(Outcome.TAKEN, taken.take(payment(1), first));
        Thread.sleep(550);
        assertEquals(Outcome.GONE, taken.take(wait("payment", 1, PAID, "b"), second));
        assertEquals("1", count("inbox.delivery"));
        Taken kept = taken.of(payment(2).task(), "payment").getFirst();
        assertEquals(Outcome.TAKEN, taken.takeOver(payment(2), kept));
    }

    /** That deadline moves when another branch of the workflow goes on. The time for the delivery must not end before. */
    @Test
    void aTakenEventIsNotBoundToThePresentDeadlineOfTheWorkflow() throws Exception {
        move(InstanceStatus.WAITING, now().plusSeconds(60));
        taken.take(payment(1), receive("payment", PAID));
        assertEquals("30 days", timeLeft(payment(1)));
        taken.takeOver(payment(2), taken.of(payment(2).task(), "payment").getFirst());
        assertEquals("30 days", timeLeft(payment(2)));
    }

    private String timeLeft(InboxWait wait) throws SQLException {
        return value("select (deadline - registered_at)::text from inbox.delivery where wait_key = ?", wait.key());
    }

    /** The delivery ends 30 days after an event was taken, for example because the workflow was not allowed to go on. */
    @Test
    void anEventThatWasNotDeliveredInTimeIsNotFoundAgain() throws Exception {
        taken.take(payment(1), receive("payment", PAID));
        value("update inbox.delivery set state = 'EXPIRED' where wait_key = ? returning state", payment(1).key());
        assertEquals(List.of(), taken.of(payment(1).task(), "payment"));
        assertEquals(List.of(), taken.of(payment(2).task(), "payment"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theNextRunTakesOverWhatHadNoEffect(boolean dispatched) throws Exception {
        InboxMessage event = receive("payment", PAID);
        taken.take(payment(1), event);
        if (dispatched) {
            dispatch(payment(1));
        }
        List<Taken> earlier = taken.of(payment(2).task(), "payment");
        assertEquals(List.of(payment(1).key()), waits(earlier));
        assertEquals("a".repeat(64), earlier.getFirst().filterDigest());
        assertEquals(event, earlier.getFirst().message());

        assertEquals(Outcome.TAKEN, taken.takeOver(payment(2), earlier.getFirst()));
        assertEquals("EXPIRED", state(payment(1)));
        assertEquals("REGISTERED", state(payment(2)));
        assertEquals(List.of(payment(2).key()), waits(taken.of(payment(2).task(), "payment")));
        assertEquals(List.of(), taken.of(payment(1).task(), "payment"), "the first run cannot use it any more");
        assertEquals(false, checkpoint(payment(1), event));

        assertEquals(Outcome.GONE, taken.takeOver(payment(3), earlier.getFirst()), "this view is too old");
        assertEquals("none", state(payment(3)));
        assertEquals("1", count("inbox.signal"));
    }

    @Test
    void aUsedEventIsNeitherTakenOverNorGivenBack() throws Exception {
        InboxMessage event = receive("payment", PAID);
        taken.take(payment(1), event);
        dispatch(payment(1));
        List<Taken> before = taken.of(payment(2).task(), "payment");
        checkpoint(payment(1), event);

        assertEquals(List.of(), taken.of(payment(2).task(), "payment"));
        assertEquals(Outcome.GONE, taken.takeOver(payment(2), before.getFirst()));
        taken.giveBack(payment(1), event);
        assertEquals(List.of(), free(payment(2)));
        assertEquals("DISPATCHED", state(payment(1)));
        assertEquals("1", count("inbox.delivery"));
    }

    @Test
    void anEventIsUsedOnceEvenIfTheNextRunComesDuringTheCheckpoint() throws Exception {
        for (int round = 0; round < 40; round++) {
            start();
            InboxMessage event = receive("payment", PAID);
            taken.take(payment(1), event);
            dispatch(payment(1));
            Taken earlier = taken.of(payment(2).task(), "payment").getFirst();
            List<Object> results = together(List.of(() -> checkpoint(payment(1), event),
                    () -> taken.takeOver(payment(2), earlier)));
            boolean first = (boolean) results.getFirst();
            assertEquals(first ? Outcome.GONE : Outcome.TAKEN, results.getLast());
            assertEquals(first ? "1" : "0", count("inbox.checkpoint_receipt"));
            assertEquals(first ? payment(1).key() : payment(2).key(), value(
                    "select wait_key from inbox.signal where instance_id = ?", instance.id().value()));
        }
    }

    @Test
    void aRunSeesOnlyWhatItsOwnStepTook() {
        taken.take(payment(1), receive("payment", PAID));
        taken.take(payment(3), receive("payment", PAID));
        taken.take(wait("delivery", 1, DELIVERED, "a"), receive("delivery", DELIVERED));
        taken.take(wait("do/1/payment", "payment", 1, PAID, "a"), receive("payment", PAID));
        assertEquals(List.of(payment(1).key()), waits(taken.of(payment(2).task(), "payment")));
        assertEquals(List.of(payment(1).key(), payment(3).key()), waits(taken.of(payment(3).task(), "payment")));
        assertEquals(List.of(), taken.of(payment(2).task(), "delivery"));
        InboxWait old = payment(1);
        start();
        assertEquals(List.of(), taken.of(payment(1).task(), "payment"));
        assertEquals(1, taken.of(old.task(), "payment").size());
    }

    @Test
    void takenEventsKeepTheOrderOfTheirReceipt() {
        InboxMessage first = receive("order", DELIVERED);
        InboxMessage second = receive("order", PAID);
        taken.take(wait("order", 1, PAID, "a"), second);
        taken.take(wait("order", 1, DELIVERED, "b"), first);
        List<Taken> both = taken.of(payment(1).task(), "order");
        assertEquals(List.of(), both, "they belong to another step");
        both = taken.of(wait("order", 1, PAID, "a").task(), "order");
        assertEquals(List.of(first, second), messages(both));
        assertEquals(List.of("b".repeat(64), "a".repeat(64)), both.stream().map(Taken::filterDigest).toList());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void whatIsGivenBackIsFreeAndTheWaitTakesAnotherEvent(boolean dispatched) throws Exception {
        InboxMessage first = receive("payment", PAID);
        InboxMessage second = receive("payment", PAID);
        taken.take(payment(1), first);
        if (dispatched) {
            dispatch(payment(1));
        }
        taken.giveBack(payment(1), second);
        assertEquals(List.of(second), free(payment(1)), "it has only the first one to give back");
        taken.giveBack(payment(1), first);
        assertEquals(List.of(first, second), free(payment(1)));
        assertEquals(List.of(), taken.of(payment(1).task(), "payment"));
        assertEquals(Outcome.TAKEN, taken.take(payment(1), second));
        assertEquals(List.of(second), messages(taken.of(payment(1).task(), "payment")));
    }

    @Test
    void theNewestEventIsFoundForEachWait() throws Exception {
        receive("payment", PAID);
        InboxMessage paid = receive("payment", PAID);
        InboxMessage delivered = receive("delivery", DELIVERED);
        taken.take(payment(1), paid);
        List<InboxWait> waits = List.of(wait("delivery", 1, DELIVERED, "a"), payment(1), wait("payment", 1, PAID, "b"),
                wait("payment", 1, DELIVERED, "a"), wait("delivery", 1, PAID, "a"));
        start();
        receive("payment", PAID);
        assertArrayEquals(new long[] {sequence(delivered), sequence(paid), sequence(paid), 0, 0}, taken.newest(waits));
        assertArrayEquals(new long[0], taken.newest(List.of()));
    }

    private long sequence(InboxMessage event) throws SQLException {
        return Long.parseLong(value("select sequence from inbox.message where event_id = ?", event.eventId()));
    }
}
