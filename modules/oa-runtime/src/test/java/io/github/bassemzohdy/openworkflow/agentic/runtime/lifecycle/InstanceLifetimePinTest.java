package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import static org.junit.jupiter.api.Assertions.*;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import java.sql.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.postgresql.ds.PGSimpleDataSource;

/** Original lifetime is durable with instance creation; current settings can tighten, not extend it. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class InstanceLifetimePinTest {
    private PGSimpleDataSource db, admin;
    private String name;
    private boolean created;
    private final Instant start = Instant.now().truncatedTo(ChronoUnit.MICROS);
    private final Subject owner = new Subject(SubjectKind.USER, "alice");
    private final DefinitionRef definition = new DefinitionRef("agentic/lifetime-test", "1");
    private JdbcInstanceStore store;
    private RegistryScan scan;

    private static PGSimpleDataSource source(String database) {
        var ds = new PGSimpleDataSource();
        ds.setUrl(System.getenv().getOrDefault("DB_URL", "jdbc:postgresql://localhost:5432/agentic"));
        if (database != null) ds.setDatabaseName(database);
        ds.setUser(System.getenv().getOrDefault("DB_USER", "postgres"));
        ds.setPassword(System.getenv().getOrDefault("DB_PASSWORD", "postgres")); return ds;
    }
    @BeforeAll void setup() throws Exception {
        admin = source("postgres"); name = "owa_lifetime_" + UUID.randomUUID().toString().replace("-", "");
        assertTrue(name.matches("owa_lifetime_[0-9a-f]{32}"));
        try (var c = admin.getConnection(); var s = c.createStatement()) { s.execute("create database " + name); created = true; }
        db = source(name); Flyway.configure().dataSource(db).locations("classpath:db/migration").load().migrate();
        store = new JdbcInstanceStore(db); scan = new RegistryScan(db);
    }
    @AfterAll void cleanup() throws Exception {
        if (!created) return;
        assertTrue(name.matches("owa_lifetime_[0-9a-f]{32}"));
        try (var c = admin.getConnection(); var s = c.createStatement()) { s.execute("drop database " + name); }
    }
    private static LifecycleSettings settings(Optional<Duration> max) {
        return settings(max, true);
    }
    private static LifecycleSettings settings(Optional<Duration> max, boolean beforeTheStart) {
        return new LifecycleSettings(false, Duration.ofSeconds(30), Duration.ofSeconds(120), Duration.ofSeconds(60), 3,
                Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofHours(24), 100, Optional.empty(), max, beforeTheStart);
    }
    /** An engine whose definitions set no time limit. */
    private interface Unlimited extends WorkflowEngine {
        @Override default Optional<Duration> timeLimit(DefinitionRef definition) { return Optional.empty(); }
    }
    private static final class Engine implements WorkflowEngine {
        final AtomicInteger starts = new AtomicInteger(), cancels = new AtomicInteger();
        EngineStatus status = EngineStatus.RUNNING;
        Optional<Duration> timeLimit = Optional.empty();
        final Set<String> invisible = new HashSet<>();
        @Override public boolean hasDefinition(DefinitionRef definition) { return true; }
        @Override public Optional<Duration> timeLimit(DefinitionRef definition) { return timeLimit; }
        @Override public EngineLaunch prepare(DefinitionRef definition, Map<String,Object> input) {
            String id = "engine-" + UUID.randomUUID();
            return new EngineLaunch() {
                public String engineInstanceId() { return id; }
                public void start() { starts.incrementAndGet(); }
            };
        }
        @Override public Optional<ActiveInstance> activeInstance(DefinitionRef definition, String id) {
            return invisible.contains(id) ? Optional.empty() : Optional.of(new ActiveInstance(id, status));
        }
        @Override public boolean cancel(DefinitionRef definition, String id) { cancels.incrementAndGet(); return true; }
    }
    private InstanceService service(Engine engine, Optional<Duration> max) {
        return new InstanceService(store, engine, LifecycleFaults.none(), Clock.fixed(start, ZoneOffset.UTC),
                UlidGenerator.shared(), settings(max), db);
    }
    private StartRequest request() {
        return new StartRequest("tenant-" + UUID.randomUUID(), owner, definition, Map.of(), "key");
    }
    private Reconciler reconciler(WorkflowEngine engine, StartRequest request, Instant now) {
        var config = settings(Optional.empty());
        var sync = new EngineStatusSync(store, scan, config, Clock.fixed(now, ZoneOffset.UTC));
        return new Reconciler(store, engine, sync, scan, new RepairStore(db), config, db,
                Clock.fixed(now, ZoneOffset.UTC), request.tenant()::equals);
    }

    private Clock controlledClock(AtomicReference<Instant> current) {
        return new Clock() {
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return this; }
            public Instant instant() { return current.get(); }
        };
    }

    @Test void authorityDelayPastStartingLifetimePreventsPreparation() {
        var instant=new AtomicReference<>(start);var clock=controlledClock(instant);var prepares=new AtomicInteger();
        WorkflowEngine engine=new Unlimited() {
            public boolean hasDefinition(DefinitionRef ignored) {return true;}
            public EngineLaunch prepare(DefinitionRef ignored,Map<String,Object> input) {
                prepares.incrementAndGet();throw new AssertionError("expired start must not prepare");
            }
        };
        var service=new InstanceService(store,engine,LifecycleFaults.none(),clock,UlidGenerator.shared(),settings(Optional.of(Duration.ofSeconds(1))),db);
        service.startAuthority=row->{instant.set(start.plusSeconds(1));return ResumeGate.Decision.proceed();};
        var result=service.start(request());
        assertEquals(0,prepares.get());assertEquals(InstanceStatus.STARTING,result.record().status());
        assertNull(result.record().engineInstanceId());
    }

    @Test void enginePreparationPastStartingLifetimePreventsExecution() {
        var instant=new AtomicReference<>(start);var clock=controlledClock(instant);var starts=new AtomicInteger();
        WorkflowEngine engine=new Unlimited() {
            public boolean hasDefinition(DefinitionRef ignored) {return true;}
            public EngineLaunch prepare(DefinitionRef ignored,Map<String,Object> input) {
                instant.set(start.plusSeconds(1));
                return new EngineLaunch() {
                    public String engineInstanceId() {return "expiry-"+UUID.randomUUID();}
                    public void start() {starts.incrementAndGet();}
                };
            }
        };
        var service=new InstanceService(store,engine,LifecycleFaults.none(),clock,UlidGenerator.shared(),settings(Optional.of(Duration.ofSeconds(1))),db);
        var result=service.start(request());
        assertEquals(0,starts.get());assertEquals(InstanceStatus.STARTING,result.record().status());
        assertNotNull(result.record().engineInstanceId());
    }

    @Test void unavailableStartAuthorityKeepsTheCommittedStartPending() {
        var engine=new Engine();var service=service(engine,Optional.empty());
        service.startAuthority=row->{throw new IllegalStateException("identity unavailable");};
        var result=service.start(request());
        assertEquals(0,engine.starts.get());assertEquals(InstanceStatus.STARTING,result.record().status());
        assertNull(result.record().engineInstanceId());
    }

    @Test void cancellationDuringAuthorityRecheckPreventsInitialExecution() {
        var engine=new Engine();var service=service(engine,Optional.empty());
        service.startAuthority=row->{
            if(row.engineInstanceId()!=null) store.replace(row.successor(start,InstanceStatus.CANCEL_REQUESTED,
                    row.engineInstanceId(),row.startAttempts(),null,null),row.version(),"test.cancel",owner);
            return ResumeGate.Decision.proceed();
        };
        var result=service.start(request());
        assertEquals(0,engine.starts.get());assertEquals(InstanceStatus.CANCEL_REQUESTED,result.record().status());
    }

    @Test void admissionBoundsStartsAndStillRecognizesDuplicates() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new StartAdmission(0));
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var starts = new AtomicInteger(); var request = request(); var other = request();
        WorkflowEngine engine = new Unlimited() {
            public boolean hasDefinition(DefinitionRef ignored) { return true; }
            public EngineLaunch prepare(DefinitionRef ignored, Map<String, Object> input) {
                return new EngineLaunch() {
                    public String engineInstanceId() { return "admission-" + UUID.randomUUID(); }
                    public void start() {
                        starts.incrementAndGet(); entered.countDown();
                        try { if (!release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("timed out"); }
                        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                    }
                };
            }
        };
        var service = new InstanceService(store, engine, LifecycleFaults.none(), Clock.fixed(start, ZoneOffset.UTC),
                UlidGenerator.shared(), settings(Optional.empty()), db, new StartAdmission(1));
        var executor = Executors.newSingleThreadExecutor();
        try {
            var first = executor.submit(() -> service.start(request));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            var duplicate = service.start(request);
            assertFalse(duplicate.created());
            assertEquals(InstanceStatus.STARTING, duplicate.record().status());
            var impostor = new StartRequest(request.tenant(), new Subject(SubjectKind.USER, "mallory"), definition, Map.of(), "key");
            assertThrows(IdempotencyKeyReusedException.class, () -> service.start(impostor));
            assertThrows(StartCapacityException.class, () -> service.start(other));
            assertTrue(store.findByKey(other.tenant(), other.idempotencyKey()).isEmpty());
            release.countDown();
            assertTrue(first.get(10, TimeUnit.SECONDS).created());
            assertTrue(service.start(other).created());
            var failed = request();
            assertThrows(StoreUnavailableException.class, () -> service.start(failed,
                    (connection, instance) -> { throw new SQLException("injected failure"); }));
            assertTrue(service.start(failed).created());
            assertEquals(3, starts.get());
        } finally { release.countDown(); executor.shutdownNow(); }
    }

    @Test void smallAgroalPoolKeepsOneConnectionAvailableForRegistryWork() throws Exception {
        var configuration = new io.agroal.api.configuration.supplier.AgroalDataSourceConfigurationSupplier();
        var poolConfig = configuration.connectionPoolConfiguration();
        poolConfig.maxSize(2).acquisitionTimeout(Duration.ofSeconds(3));
        poolConfig.connectionFactoryConfiguration().connectionProviderClass(org.postgresql.Driver.class)
                .jdbcUrl(db.getURL()).principal(new io.agroal.api.security.NamePrincipal(db.getUser()))
                .credential(new io.agroal.api.security.SimplePassword(db.getPassword()));
        try (var pool = io.agroal.api.AgroalDataSource.from(configuration)) {
            var admission = new StartAdmission(4, pool, 0);
            assertEquals(1, admission.capacity());
            var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
            WorkflowEngine engine = new Unlimited() {
                public boolean hasDefinition(DefinitionRef ignored) { return true; }
                public EngineLaunch prepare(DefinitionRef ignored, Map<String, Object> input) {
                    return new EngineLaunch() {
                        public String engineInstanceId() { return "pooled-" + UUID.randomUUID(); }
                        public void start() {
                            entered.countDown();
                            try { if (!release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("timed out"); }
                            catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                        }
                    };
                }
            };
            var service = new InstanceService(new JdbcInstanceStore(pool), engine, LifecycleFaults.none(),
                    Clock.fixed(start, ZoneOffset.UTC), UlidGenerator.shared(), settings(Optional.empty()), pool, admission);
            var firstRequest = request(); var other = request(); var executor = Executors.newSingleThreadExecutor();
            try {
                var first = executor.submit(() -> service.start(firstRequest));
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                var duplicate = service.start(firstRequest);
                assertFalse(duplicate.created());
                assertThrows(StartCapacityException.class, () -> service.start(other));
                var config = settings(Optional.empty());
                var pooledScan = new RegistryScan(pool);
                var repair = new Reconciler(new JdbcInstanceStore(pool), engine,
                        new EngineStatusSync(new JdbcInstanceStore(pool), pooledScan, config, Clock.fixed(start, ZoneOffset.UTC)),
                        pooledScan, new RepairStore(pool), config, pool, Clock.fixed(start, ZoneOffset.UTC),
                        firstRequest.tenant()::equals, ResumeGate.ALLOW, RestoreCheckpointGate.ALLOW, admission);
                assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                        assertEquals(1, repair.retry(firstRequest.tenant(), duplicate.record().id().value()).count("busy")));
                release.countDown(); assertTrue(first.get(10, TimeUnit.SECONDS).created());
                assertTrue(service.start(other).created());
            } finally { release.countDown(); executor.shutdownNow(); }
        }
        var one = new io.agroal.api.configuration.supplier.AgroalDataSourceConfigurationSupplier();
        one.connectionPoolConfiguration().maxSize(1).connectionFactoryConfiguration()
                .connectionProviderClass(org.postgresql.Driver.class).jdbcUrl(db.getURL())
                .principal(new io.agroal.api.security.NamePrincipal(db.getUser()))
                .credential(new io.agroal.api.security.SimplePassword(db.getPassword()));
        try (var pool = io.agroal.api.AgroalDataSource.from(one)) {
            assertThrows(IllegalArgumentException.class, () -> new StartAdmission(4, pool, 0));
        }
    }

    @Test void activeRepairSharesItsCoordinationBudgetWithNewStarts() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var initial = request(); var other = request(); var admission = new StartAdmission(1);
        var row = InstanceRecord.starting(UlidGenerator.shared().next(), initial, start);
        store.insertIfAbsent(row, "test.start");
        WorkflowEngine engine = new Unlimited() {
            public boolean hasDefinition(DefinitionRef ignored) { return true; }
            public EngineLaunch prepare(DefinitionRef ignored, Map<String, Object> input) {
                entered.countDown();
                try { if (!release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("timed out"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                return new EngineLaunch() {
                    public String engineInstanceId() { return "repair-budget-" + UUID.randomUUID(); }
                    public void start() { }
                };
            }
        };
        var config = settings(Optional.empty());
        var repair = new Reconciler(store, engine, new EngineStatusSync(store, scan, config, Clock.fixed(start, ZoneOffset.UTC)),
                scan, new RepairStore(db), config, db, Clock.fixed(start, ZoneOffset.UTC), initial.tenant()::equals,
                ResumeGate.ALLOW, RestoreCheckpointGate.ALLOW, admission);
        var service = new InstanceService(store, engine, LifecycleFaults.none(), Clock.fixed(start, ZoneOffset.UTC),
                UlidGenerator.shared(), config, db, admission);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var pending = executor.submit(() -> repair.retry(initial.tenant(), row.id().value()));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            assertThrows(StartCapacityException.class, () -> service.start(other));
            assertTrue(store.findByKey(other.tenant(), other.idempotencyKey()).isEmpty());
            release.countDown(); pending.get(10, TimeUnit.SECONDS);
            assertTrue(service.start(other).created());
            try (var held = Reconciler.AdvisoryLock.tryAcquire(db, "instance:" + row.id().value()).orElseThrow()) {
                assertEquals(1, repair.retry(initial.tenant(), row.id().value()).count("busy"));
                assertTrue(service.start(request()).created(), "a failed lock attempt must release the budget");
            }
        } finally { release.countDown(); executor.shutdownNow(); }
    }

    @Test void simultaneousSameKeyWaitsForTheCreatingTransactionEvenWhenCapacityIsFull() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var engine = new Engine(); var request = request();
        var service = new InstanceService(store, engine, LifecycleFaults.none(), Clock.fixed(start, ZoneOffset.UTC),
                UlidGenerator.shared(), settings(Optional.empty()), db, new StartAdmission(1));
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> service.start(request, (connection, instance) -> {
                entered.countDown();
                try { if (!release.await(15, TimeUnit.SECONDS)) throw new SQLException("timed out"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new SQLException(e); }
            }));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            var duplicate = executor.submit(() -> service.start(request));
            assertThrows(TimeoutException.class, () -> duplicate.get(150, TimeUnit.MILLISECONDS));
            release.countDown();
            var original = first.get(10, TimeUnit.SECONDS); var repeated = duplicate.get(10, TimeUnit.SECONDS);
            assertTrue(original.created()); assertFalse(repeated.created());
            assertEquals(original.record().id(), repeated.record().id());
            assertEquals(1, engine.starts.get());
        } finally { release.countDown(); executor.shutdownNow(); }
    }

    @Test void lockedStaleStartDoesNotStarveLaterStarts() throws Exception {
        var engine = new Engine(); var firstRequest = request();
        var secondRequest = new StartRequest(firstRequest.tenant(), owner, definition, Map.of(), "second");
        var first = InstanceRecord.starting(UlidGenerator.shared().next(), firstRequest, start.minusSeconds(120));
        var second = InstanceRecord.starting(UlidGenerator.shared().next(), secondRequest, start.minusSeconds(119));
        store.insertIfAbsent(first, "test.start"); store.insertIfAbsent(second, "test.start");
        var config = new LifecycleSettings(false, Duration.ofSeconds(30), Duration.ofSeconds(120), Duration.ofSeconds(60),
                3, Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofHours(24), 1, Optional.empty());
        var repair = new Reconciler(store, engine, new EngineStatusSync(store, scan, config, Clock.fixed(start, ZoneOffset.UTC)),
                scan, new RepairStore(db), config, db, Clock.fixed(start, ZoneOffset.UTC), firstRequest.tenant()::equals);
        try (var held = Reconciler.AdvisoryLock.tryAcquire(db, "instance:" + first.id().value()).orElseThrow()) {
            assertTrue(repair.reconcileOnce().count("busy") >= 1);
            repair.reconcileOnce();
            assertEquals(InstanceStatus.RUNNING, store.find(firstRequest.tenant(), second.id()).orElseThrow().status());
        }
        repair.reconcileOnce();
        assertEquals(InstanceStatus.RUNNING, store.find(firstRequest.tenant(), first.id()).orElseThrow().status());
        assertEquals(2, engine.starts.get());
    }

    @Test void lockedOrUnconfirmedCancelsDoNotStarveLaterCancels() throws Exception {
        for (boolean lockFirst : List.of(false, true)) {
            var engine = new Engine(); var firstRequest = request();
            var secondRequest = new StartRequest(firstRequest.tenant(), owner, definition, Map.of(), "second");
            var first = new InstanceService(store, engine, LifecycleFaults.none(), Clock.fixed(start.minusSeconds(120), ZoneOffset.UTC),
                    UlidGenerator.shared(), settings(Optional.empty()), db).start(firstRequest).record();
            var second = new InstanceService(store, engine, LifecycleFaults.none(), Clock.fixed(start.minusSeconds(119), ZoneOffset.UTC),
                    UlidGenerator.shared(), settings(Optional.empty()), db).start(secondRequest).record();
            first = store.replace(first.successor(start.minusSeconds(120), InstanceStatus.CANCEL_REQUESTED,
                    first.engineInstanceId(), 0, null, null), first.version(), "test.cancel", owner);
            second = store.replace(second.successor(start.minusSeconds(119), InstanceStatus.CANCEL_REQUESTED,
                    second.engineInstanceId(), 0, null, null), second.version(), "test.cancel", owner);
            if (!lockFirst) engine.invisible.add(first.engineInstanceId());
            // Without time for more than one batch in each pass.
            var config = new LifecycleSettings(false, Duration.ofNanos(1), Duration.ofSeconds(120), Duration.ofSeconds(60),
                    3, Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofHours(24), 1, Optional.empty());
            var repair = new Reconciler(store, engine, new EngineStatusSync(store, scan, config, Clock.fixed(start, ZoneOffset.UTC)),
                    scan, new RepairStore(db), config, db, Clock.fixed(start, ZoneOffset.UTC), firstRequest.tenant()::equals);
            var held = lockFirst ? Reconciler.AdvisoryLock.tryAcquire(db, "instance:" + first.id().value()).orElseThrow() : null;
            try {
                repair.reconcileOnce();
                assertEquals(0, engine.cancels.get());
                repair.reconcileOnce();
                assertEquals(1, engine.cancels.get());
            } finally { if (held != null) held.close(); }
            engine.invisible.clear();
            repair.reconcileOnce();
            assertEquals(2, engine.cancels.get());
        }
    }

    @Test void aLockedOldestLifetimeDoesNotStarveLaterRows() throws Exception {
        for (boolean pinned : List.of(false, true)) {
            var engine = new Engine(); var firstRequest = request();
            var secondRequest = new StartRequest(firstRequest.tenant(), owner, definition, Map.of(), "second");
            var limit = Optional.of(Duration.ofMinutes(10));
            var original = new InstanceService(store, engine, LifecycleFaults.none(),
                    Clock.fixed(start.minusSeconds(2), ZoneOffset.UTC), UlidGenerator.shared(),
                    settings(pinned ? limit : Optional.empty()), db).start(firstRequest).record();
            var later = service(engine, pinned ? limit : Optional.empty()).start(secondRequest).record();
            var now = start.plus(Duration.ofMinutes(11));
            var config = new LifecycleSettings(false, Duration.ofSeconds(30), Duration.ofSeconds(120), Duration.ofSeconds(60),
                    3, Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofHours(24), 1, Optional.empty(),
                    pinned ? Optional.empty() : limit, true);
            var repair = new Reconciler(store, engine, new EngineStatusSync(store, scan, config, Clock.fixed(now, ZoneOffset.UTC)),
                    scan, new RepairStore(db), config, db, Clock.fixed(now, ZoneOffset.UTC), firstRequest.tenant()::equals);
            try (var held = Reconciler.AdvisoryLock.tryAcquire(db, "instance:" + original.id().value()).orElseThrow()) {
                assertTrue(repair.reconcileOnce().count("busy") >= 1);
                assertEquals(InstanceStatus.RUNNING, store.find(firstRequest.tenant(), original.id()).orElseThrow().status());
                repair.reconcileOnce();
                assertEquals(InstanceStatus.CANCEL_REQUESTED, store.find(firstRequest.tenant(), later.id()).orElseThrow().status());
            }
            repair.reconcileOnce();
            assertEquals(InstanceStatus.CANCEL_REQUESTED, store.find(firstRequest.tenant(), original.id()).orElseThrow().status());
            assertEquals(2, engine.cancels.get());
        }
    }

    @Test void aLockedOverdueWaitDoesNotStarveLaterWaits() throws Exception {
        var engine = new Engine(); var firstRequest = request();
        var secondRequest = new StartRequest(firstRequest.tenant(), owner, definition, Map.of(), "second");
        var first = service(engine, Optional.empty()).start(firstRequest).record();
        var second = service(engine, Optional.empty()).start(secondRequest).record();
        var earlier = start.minus(Duration.ofMinutes(2));
        first = store.replace(first.successor(start, InstanceStatus.WAITING, first.engineInstanceId(), 0, null, earlier),
                first.version(), "test.wait", owner);
        second = store.replace(second.successor(start, InstanceStatus.WAITING, second.engineInstanceId(), 0, null, earlier.plusSeconds(1)),
                second.version(), "test.wait", owner);
        engine.status = EngineStatus.WAITING;
        var now = start.plus(Duration.ofMinutes(1));
        var config = new LifecycleSettings(false, Duration.ofSeconds(30), Duration.ofSeconds(120), Duration.ofSeconds(60),
                3, Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofHours(24), 1, Optional.empty());
        var repair = new Reconciler(store, engine, new EngineStatusSync(store, scan, config, Clock.fixed(now, ZoneOffset.UTC)),
                scan, new RepairStore(db), config, db, Clock.fixed(now, ZoneOffset.UTC), firstRequest.tenant()::equals);
        try (var held = Reconciler.AdvisoryLock.tryAcquire(db, "instance:" + first.id().value()).orElseThrow()) {
            assertTrue(repair.reconcileOnce().count("busy") >= 1);
            repair.reconcileOnce();
            assertEquals(InstanceStatus.CANCEL_REQUESTED, store.find(firstRequest.tenant(), second.id()).orElseThrow().status());
        }
        repair.reconcileOnce();
        assertEquals(InstanceStatus.CANCEL_REQUESTED, store.find(firstRequest.tenant(), first.id()).orElseThrow().status());
        assertEquals(2, engine.cancels.get());
    }

    @Test void expiredStartWithoutEngineIdIsCancelledBeforeRecoveryCanPrepareIt() {
        var request = request(); var attempts = new AtomicInteger();
        WorkflowEngine engine = new Unlimited() {
            public boolean hasDefinition(DefinitionRef ignored) { return true; }
            public EngineLaunch prepare(DefinitionRef ignored, Map<String, Object> input) {
                attempts.incrementAndGet(); throw new IllegalStateException("unavailable");
            }
        };
        var service = new InstanceService(store, engine, LifecycleFaults.none(), Clock.fixed(start, ZoneOffset.UTC),
                UlidGenerator.shared(), settings(Optional.of(Duration.ofMinutes(10))), db);
        var row = service.start(request).record();
        assertEquals(InstanceStatus.STARTING, row.status());
        var repair = reconciler(engine, request, start.plus(Duration.ofMinutes(11)));
        repair.reconcileOnce();
        assertEquals(InstanceStatus.CANCELLED, store.find(request.tenant(), row.id()).orElseThrow().status());
        repair.retry(request.tenant(), row.id().value());
        assertEquals(1, attempts.get());
    }

    @Test void expiredStartWithAnEngineIdRequestsCancellation() {
        var request = request(); var cancels = new AtomicInteger();
        WorkflowEngine engine = new Unlimited() {
            public boolean hasDefinition(DefinitionRef ignored) { return true; }
            public EngineLaunch prepare(DefinitionRef ignored, Map<String, Object> input) {
                return new EngineLaunch() {
                    public String engineInstanceId() { return "engine-" + request.tenant(); }
                    public void start() { throw new IllegalStateException("unconfirmed"); }
                };
            }
            public Optional<ActiveInstance> activeInstance(DefinitionRef ignored, String id) {
                return Optional.of(new ActiveInstance(id, EngineStatus.RUNNING));
            }
            public boolean cancel(DefinitionRef ignored, String id) { cancels.incrementAndGet(); return true; }
        };
        var service = new InstanceService(store, engine, LifecycleFaults.none(), Clock.fixed(start, ZoneOffset.UTC),
                UlidGenerator.shared(), settings(Optional.of(Duration.ofMinutes(10))), db);
        var row = service.start(request).record();
        assertEquals(InstanceStatus.STARTING, row.status());
        reconciler(engine, request, start.plus(Duration.ofMinutes(11))).recover(request.tenant(), row.id().value());
        assertEquals(InstanceStatus.CANCEL_REQUESTED, store.find(request.tenant(), row.id()).orElseThrow().status());
        assertEquals(1, cancels.get());
    }

    @Test void rolloutFlagExcludesStartingRowsFromBothLifetimeScans() {
        var request = request();
        WorkflowEngine engine = new Unlimited() {
            public boolean hasDefinition(DefinitionRef ignored) { return true; }
            public EngineLaunch prepare(DefinitionRef ignored, Map<String, Object> input) { throw new IllegalStateException(); }
        };
        var service = new InstanceService(store, engine, LifecycleFaults.none(), Clock.fixed(start, ZoneOffset.UTC),
                UlidGenerator.shared(), settings(Optional.of(Duration.ofMinutes(10))), db);
        var row = service.start(request).record();
        var now = start.plus(Duration.ofMinutes(11));
        for (var cutoff : List.of(Optional.<Instant>empty(), Optional.of(now.minus(Duration.ofMinutes(10))))) {
            assertFalse(scan.livePastLifetime(now, cutoff, 100, false).stream().anyMatch(ref -> ref.id().equals(row.id().value())));
            assertTrue(scan.livePastLifetime(now, cutoff, 100, true).stream().anyMatch(ref -> ref.id().equals(row.id().value())));
        }
        var config = new LifecycleSettings(false, Duration.ofSeconds(30), Duration.ofSeconds(120), Duration.ofSeconds(60),
                3, Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofHours(24), 100, Optional.empty(), Optional.empty());
        var repair = new Reconciler(store, engine, new EngineStatusSync(store, scan, config, Clock.fixed(now, ZoneOffset.UTC)),
                scan, new RepairStore(db), config, db, Clock.fixed(now, ZoneOffset.UTC), request.tenant()::equals);
        repair.recover(request.tenant(), row.id().value());
        assertEquals(InstanceStatus.STARTING, store.find(request.tenant(), row.id()).orElseThrow().status());
    }

    @Test void expiredStartMissingFromLocalEngineRemainsAwaitingCancellation() {
        var request = request(); var cancelAttempts = new AtomicInteger();
        WorkflowEngine engine = new Unlimited() {
            public boolean hasDefinition(DefinitionRef ignored) { return true; }
            public EngineLaunch prepare(DefinitionRef ignored, Map<String, Object> input) {
                return new EngineLaunch() {
                    public String engineInstanceId() { return "engine-" + request.tenant(); }
                    public void start() { throw new IllegalStateException("unconfirmed"); }
                };
            }
            public boolean cancel(DefinitionRef ignored, String id) { cancelAttempts.incrementAndGet(); return false; }
        };
        var service = new InstanceService(store, engine, LifecycleFaults.none(), Clock.fixed(start, ZoneOffset.UTC),
                UlidGenerator.shared(), settings(Optional.of(Duration.ofMinutes(10))), db);
        var row = service.start(request).record();
        reconciler(engine, request, start.plus(Duration.ofMinutes(11))).recover(request.tenant(), row.id().value());
        assertEquals(InstanceStatus.CANCEL_REQUESTED, store.find(request.tenant(), row.id()).orElseThrow().status());
        assertEquals(1, cancelAttempts.get());
    }

    @Test void expiryWaitsForInFlightStartAndCancelsItOnTheNextPass() throws Exception {
        var request = request(); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var cancels = new AtomicInteger();
        WorkflowEngine engine = new Unlimited() {
            public boolean hasDefinition(DefinitionRef ignored) { return true; }
            public EngineLaunch prepare(DefinitionRef ignored, Map<String, Object> input) {
                return new EngineLaunch() {
                    public String engineInstanceId() { return "engine-" + request.tenant(); }
                    public void start() {
                        entered.countDown();
                        try { if (!release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("timed out"); }
                        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
                    }
                };
            }
            public Optional<ActiveInstance> activeInstance(DefinitionRef ignored, String id) {
                return Optional.of(new ActiveInstance(id, EngineStatus.RUNNING));
            }
            public boolean cancel(DefinitionRef ignored, String id) { cancels.incrementAndGet(); return true; }
        };
        var service = new InstanceService(store, engine, LifecycleFaults.none(), Clock.fixed(start, ZoneOffset.UTC),
                UlidGenerator.shared(), settings(Optional.of(Duration.ofMinutes(10))), db);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var future = executor.submit(() -> service.start(request));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            var row = store.findByKey(request.tenant(), request.idempotencyKey()).orElseThrow();
            var repair = reconciler(engine, request, start.plus(Duration.ofMinutes(11)));
            assertTrue(repair.reconcileOnce().count("busy") >= 1);
            assertEquals(0, cancels.get());
            release.countDown(); future.get(10, TimeUnit.SECONDS);
            repair.reconcileOnce();
            assertEquals(InstanceStatus.CANCEL_REQUESTED, store.find(request.tenant(), row.id()).orElseThrow().status());
            assertEquals(1, cancels.get());
        } finally { release.countDown(); executor.shutdownNow(); }
    }

    @Test void expiryWinningBeforeTheStartLockPreventsPreparation() throws Exception {
        var request = request(); var inserted = new CountDownLatch(1); var release = new CountDownLatch(1);
        var engine = new Engine();
        var faults = new LifecycleFaults((String) null) {
            @Override public void hit(String point) {
                if (!AFTER_INSERT.equals(point)) return;
                inserted.countDown();
                try { if (!release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("timed out"); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IllegalStateException(e); }
            }
        };
        var service = new InstanceService(store, engine, faults, Clock.fixed(start, ZoneOffset.UTC),
                UlidGenerator.shared(), settings(Optional.of(Duration.ofMinutes(10))), db);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var future = executor.submit(() -> service.start(request));
            assertTrue(inserted.await(10, TimeUnit.SECONDS));
            var row = store.findByKey(request.tenant(), request.idempotencyKey()).orElseThrow();
            reconciler(engine, request, start.plus(Duration.ofMinutes(11))).reconcileOnce();
            release.countDown();
            assertEquals(InstanceStatus.CANCELLED, future.get(10, TimeUnit.SECONDS).record().status());
            assertEquals(InstanceStatus.CANCELLED, store.find(request.tenant(), row.id()).orElseThrow().status());
            assertEquals(0, engine.starts.get());
        } finally { release.countDown(); executor.shutdownNow(); }
    }
    @Test void cancelledDuringRecoveryPreparationDiscardsTheUnregisteredEngineInstance() {
        for (int discardOutcome = 0; discardOutcome < 3; discardOutcome++) {
            var request = request();
            var initial = InstanceRecord.starting(UlidGenerator.shared().next(), request, start);
            store.insertIfAbsent(initial, "test.start");
            var starts = new AtomicInteger(); var discards = new AtomicInteger();
            final int outcome = discardOutcome;
            WorkflowEngine engine = new Unlimited() {
                public boolean hasDefinition(DefinitionRef ignored) { return true; }
                public EngineLaunch prepare(DefinitionRef ignored, Map<String, Object> input) {
                    store.replace(initial.successor(start, InstanceStatus.CANCELLED, null, 0, null, null),
                            initial.version(), "test.cancel", owner);
                    return new EngineLaunch() {
                        public String engineInstanceId() { return "unregistered-engine"; }
                        public void start() { starts.incrementAndGet(); }
                        public boolean discard() {
                            discards.incrementAndGet();
                            if (outcome == 2) throw new IllegalStateException("discard unavailable");
                            return outcome == 0;
                        }
                    };
                }
            };
            var config = settings(Optional.empty());
            var sync = new EngineStatusSync(store, scan, config, Clock.fixed(start, ZoneOffset.UTC));
            var reconciler = new Reconciler(store, engine, sync, scan, new RepairStore(db), config, db,
                    Clock.fixed(start, ZoneOffset.UTC), request.tenant()::equals);
            reconciler.recover(request.tenant(), initial.id().value());
            assertEquals(InstanceStatus.CANCELLED, store.find(request.tenant(), initial.id()).orElseThrow().status());
            assertEquals(0, starts.get());
            assertEquals(1, discards.get());
        }
    }
    @Test void startPinsOnceAndAChangedSettingCannotExtendIt() throws Exception {
        var engine = new Engine(); var request = request();
        var first = service(engine, Optional.of(Duration.ofMinutes(10))).start(request);
        assertTrue(first.created()); assertEquals(1, engine.starts.get());
        var originalDeadline = start.plus(Duration.ofMinutes(10));
        assertEquals(Optional.of(originalDeadline), scan.pinnedLifetime(first.record().id().value()));
        var duplicate = service(engine, Optional.of(Duration.ofHours(3))).start(request);
        assertFalse(duplicate.created()); assertEquals(first.record().id(), duplicate.record().id());
        assertEquals(Optional.of(originalDeadline), scan.pinnedLifetime(first.record().id().value()));
        assertEquals(1, engine.starts.get());
        var after = start.plus(Duration.ofMinutes(11));
        assertTrue(scan.livePastLifetime(after, Optional.empty(), 100).stream().anyMatch(r -> r.id().equals(first.record().id().value())));
        var config = settings(Optional.empty());
        var sync = new EngineStatusSync(store, scan, config, Clock.fixed(after, ZoneOffset.UTC));
        var reconciler = new Reconciler(store, engine, sync, scan, new RepairStore(db), config, db,
                Clock.fixed(after, ZoneOffset.UTC), request.tenant()::equals);
        assertEquals(1, reconciler.reconcileOnce().count("lifetime.examined"));
        assertEquals(InstanceStatus.CANCEL_REQUESTED, store.find(request.tenant(), first.record().id()).orElseThrow().status());
        assertEquals(1, engine.cancels.get());
    }
    @Test void theShorterOneOfTheTwoLimitsIsPinned() {
        var minute = Optional.of(Duration.ofMinutes(1)); var hour = Optional.of(Duration.ofHours(1));
        for (var limits : List.of(List.of(minute, hour), List.of(hour, minute), List.of(minute, Optional.<Duration>empty()))) {
            var engine = new Engine(); engine.timeLimit = limits.get(0);
            var row = service(engine, limits.get(1)).start(request()).record();
            assertEquals(Optional.of(start.plusSeconds(60)), scan.pinnedLifetime(row.id().value()), limits.toString());
        }
    }

    @Test void theLimitOfTheDefinitionCountsBeforeTheStartToo() {
        var instant = new AtomicReference<>(start); var engine = new Engine(); engine.timeLimit = Optional.of(Duration.ofSeconds(1));
        var service = new InstanceService(store, engine, LifecycleFaults.none(), controlledClock(instant), UlidGenerator.shared(),
                settings(Optional.empty()), db);
        service.startAuthority = row -> { instant.set(start.plusSeconds(1)); return ResumeGate.Decision.proceed(); };
        assertEquals(InstanceStatus.STARTING, service.start(request()).record().status());
        assertEquals(0, engine.starts.get());
    }

    /** Several processes must not disagree about a start, so the check has to be turned on. The reconciler then ends the workflow. */
    @Test void withoutTheCheckALateStartGoesOn() {
        var instant = new AtomicReference<>(start); var engine = new Engine(); engine.timeLimit = Optional.of(Duration.ofSeconds(1));
        var service = new InstanceService(store, engine, LifecycleFaults.none(), controlledClock(instant), UlidGenerator.shared(),
                settings(Optional.empty(), false), db);
        service.startAuthority = row -> { instant.set(start.plusSeconds(1)); return ResumeGate.Decision.proceed(); };
        assertEquals(InstanceStatus.RUNNING, service.start(request()).record().status());
        assertEquals(1, engine.starts.get());
    }

    @Test void aStricterCurrentLimitStillAppliesAndPinsCannotBeMutated() throws Exception {
        var engine = new Engine(); var request = request();
        var first = service(engine, Optional.of(Duration.ofHours(1))).start(request);
        var now = start.plus(Duration.ofMinutes(11));
        assertTrue(scan.livePastLifetime(now, Optional.of(now.minus(Duration.ofMinutes(10))), 100)
                .stream().anyMatch(r -> r.id().equals(first.record().id().value())));
        for (String statement : List.of("update task.instance_lifetime set deadline=deadline+interval '1 hour' where instance_id=?",
                "delete from task.instance_lifetime where instance_id=?")) {
            try (var c = db.getConnection(); var q = c.prepareStatement(statement)) {
                q.setString(1, first.record().id().value()); assertThrows(SQLException.class, q::executeUpdate);
            }
        }
        try (var c = db.getConnection(); var q = c.prepareStatement("truncate task.instance_lifetime")) {
            assertThrows(SQLException.class, q::executeUpdate);
        }
        assertEquals(Optional.of(start.plus(Duration.ofHours(1))), scan.pinnedLifetime(first.record().id().value()));
        var config = settings(Optional.of(Duration.ofMinutes(10)));
        var sync = new EngineStatusSync(store, scan, config, Clock.fixed(now, ZoneOffset.UTC));
        var reconciler = new Reconciler(store, engine, sync, scan, new RepairStore(db), config, db,
                Clock.fixed(now, ZoneOffset.UTC), request.tenant()::equals);
        reconciler.recover(request.tenant(), first.record().id().value());
        assertEquals(InstanceStatus.CANCEL_REQUESTED, store.find(request.tenant(), first.record().id()).orElseThrow().status());
        assertEquals(1, engine.cancels.get());
    }
    @Test void aFractionalMicrosecondNeverRoundsTheStoredDeadlineUp() {
        var request = request(); var duration = Duration.ofSeconds(10).plusNanos(1_999);
        var first = service(new Engine(), Optional.of(duration)).start(request);
        assertEquals(Optional.of(start.plusSeconds(10).plusNanos(1_000)), scan.pinnedLifetime(first.record().id().value()));
    }

    @Test void lifetimeBatchFindsScopedRowsBehindEarlierOtherTenants() {
        var other = request();
        var older = InstanceRecord.starting(UlidGenerator.shared().next(), other, start.minus(Duration.ofHours(2)));
        store.insertIfAbsent(older, "test.start");
        store.replace(older.successor(older.createdAt(), InstanceStatus.RUNNING, "old-engine-" + other.tenant(), 0, null, null),
                older.version(), "test.running", owner);
        var request = request(); var engine = new Engine();
        var target = service(engine, Optional.empty()).start(request).record();
        var now = start.plus(Duration.ofMinutes(11));
        var config = new LifecycleSettings(false, Duration.ofSeconds(30), Duration.ofSeconds(120), Duration.ofSeconds(60),
                3, Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofHours(24), 1, Optional.empty(),
                Optional.of(Duration.ofMinutes(10)), true);
        var repair = new Reconciler(store, engine, new EngineStatusSync(store, scan, config, Clock.fixed(now, ZoneOffset.UTC)),
                scan, new RepairStore(db), config, db, Clock.fixed(now, ZoneOffset.UTC), request.tenant()::equals);
        repair.reconcileOnce();
        assertEquals(InstanceStatus.CANCEL_REQUESTED, store.find(request.tenant(), target.id()).orElseThrow().status());
        assertEquals(InstanceStatus.RUNNING, store.find(other.tenant(), older.id()).orElseThrow().status());
    }

    @Test void pinnedLifetimeBatchAlsoFindsScopedRowsBehindOtherTenants() {
        var other = request(); var engine = new Engine();
        var olderService = new InstanceService(store, engine, LifecycleFaults.none(),
                Clock.fixed(start.minus(Duration.ofHours(2)), ZoneOffset.UTC), UlidGenerator.shared(),
                settings(Optional.of(Duration.ofMinutes(10))), db);
        olderService.start(other);
        var request = request(); var target = service(engine, Optional.of(Duration.ofMinutes(10))).start(request).record();
        var now = start.plus(Duration.ofMinutes(11));
        var config = new LifecycleSettings(false, Duration.ofSeconds(30), Duration.ofSeconds(120), Duration.ofSeconds(60),
                3, Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofHours(24), 1, Optional.empty(), Optional.empty(), true);
        var repair = new Reconciler(store, engine, new EngineStatusSync(store, scan, config, Clock.fixed(now, ZoneOffset.UTC)),
                scan, new RepairStore(db), config, db, Clock.fixed(now, ZoneOffset.UTC), request.tenant()::equals);
        repair.reconcileOnce();
        assertEquals(InstanceStatus.CANCEL_REQUESTED, store.find(request.tenant(), target.id()).orElseThrow().status());
    }

    @Test void failedAuthorityHookRollsBackTheInstanceAndItsLifetimePin() {
        var engine = new Engine(); var request = request();
        assertThrows(StoreUnavailableException.class, () -> service(engine, Optional.of(Duration.ofMinutes(10))).start(request,
                (connection, instance) -> { throw new SQLException("injected failure"); }));
        assertTrue(store.findByKey(request.tenant(), request.idempotencyKey()).isEmpty());
        assertEquals(0, engine.starts.get());
    }
    @Test void upgradingAnExistingDatabaseKeepsLegacyInstancesOnTheCurrentLimit() throws Exception {
        String legacyName = "owa_lifetime_" + UUID.randomUUID().toString().replace("-", "");
        assertTrue(legacyName.matches("owa_lifetime_[0-9a-f]{32}"));
        boolean made = false;
        try {
            try (var c = admin.getConnection(); var s = c.createStatement()) { s.execute("create database " + legacyName); made = true; }
            var legacy = source(legacyName);
            Flyway.configure().dataSource(legacy).locations("classpath:db/migration").target("77.1").load().migrate();
            var legacyStore = new JdbcInstanceStore(legacy); var request = request();
            var initial = InstanceRecord.starting(UlidGenerator.shared().next(), request, start);
            legacyStore.insertIfAbsent(initial, "test.start");
            legacyStore.replace(initial.successor(start, InstanceStatus.RUNNING, "legacy-engine", 0, null, null),
                    initial.version(), "test.running", owner);
            Flyway.configure().dataSource(legacy).locations("classpath:db/migration").target("77.2").load().migrate();
            var upgradedScan = new RegistryScan(legacy); var now = start.plus(Duration.ofMinutes(11));
            assertTrue(upgradedScan.pinnedLifetime(initial.id().value()).isEmpty());
            assertTrue(upgradedScan.livePastLifetime(now, Optional.of(now.minus(Duration.ofMinutes(10))), 100)
                    .stream().anyMatch(ref -> ref.id().equals(initial.id().value())));
        } finally {
            if (made) try (var c = admin.getConnection(); var s = c.createStatement()) { s.execute("drop database " + legacyName); }
        }
    }

    @Test void anExistingUnpinnedInstanceUsesTheCurrentSetting() throws Exception {
        var engine = new Engine(); var request = request();
        var first = service(engine, Optional.empty()).start(request);
        assertTrue(scan.pinnedLifetime(first.record().id().value()).isEmpty());
        try (var c = db.getConnection(); var q = c.prepareStatement("insert into task.instance_lifetime(instance_id,deadline) values (?,?)")) {
            q.setString(1, first.record().id().value()); q.setTimestamp(2, Timestamp.from(start.plus(Duration.ofHours(1))));
            assertEquals("23514", assertThrows(SQLException.class, q::executeUpdate).getSQLState());
        }
        var now = start.plus(Duration.ofMinutes(11));
        assertTrue(scan.livePastLifetime(now, Optional.of(now.minus(Duration.ofMinutes(10))), 100)
                .stream().anyMatch(r -> r.id().equals(first.record().id().value())));
        assertFalse(scan.livePastLifetime(now, Optional.empty(), 100)
                .stream().anyMatch(r -> r.id().equals(first.record().id().value())));
    }
}
