package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/** A process can have thousands of workflows, most of which wait for days (WP-405). */
class ReconcilerManyWorkflowsTest {

    private static final DefinitionRef DEFINITION = new DefinitionRef("agentic/many-test", "1");

    /** The engine that holds the workflows of the test. */
    private static class Engine implements WorkflowEngine {
        final Map<String, EngineStatus> held = new ConcurrentHashMap<>();

        @Override
        public boolean hasDefinition(DefinitionRef definition) {
            return true;
        }

        @Override
        public Optional<Duration> timeLimit(DefinitionRef definition) {
            return Optional.empty();
        }

        @Override
        public EngineLaunch prepare(DefinitionRef definition, Map<String, Object> input) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<DefinitionRef> definitions() {
            return List.of(DEFINITION);
        }

        @Override
        public List<String> activeInstanceIds(DefinitionRef definition) {
            return List.copyOf(held.keySet());
        }

        @Override
        public Optional<ActiveInstance> activeInstance(DefinitionRef definition, String id) {
            return Optional.ofNullable(held.get(id)).map(status -> new ActiveInstance(id, status));
        }

        @Override
        public boolean startRestored(DefinitionRef definition, String id) {
            return held.replace(id, EngineStatus.PENDING, EngineStatus.RUNNING);
        }
    }

    private final AtomicInteger connections = new AtomicInteger();
    private PGSimpleDataSource admin;
    private String name;
    private DataSource database;
    private JdbcInstanceStore store;

    private static PGSimpleDataSource source(String database) {
        var source = new PGSimpleDataSource();
        source.setUrl(System.getenv().getOrDefault("DB_URL", "jdbc:postgresql://localhost:5432/agentic"));
        source.setDatabaseName(database);
        source.setUser(System.getenv().getOrDefault("DB_USER", "postgres"));
        source.setPassword(System.getenv().getOrDefault("DB_PASSWORD", "postgres"));
        return source;
    }

    @BeforeEach
    void create() throws Exception {
        admin = source("postgres");
        name = "owa_many_" + UUID.randomUUID().toString().replace("-", "");
        try (var c = admin.getConnection(); var s = c.createStatement()) {
            s.execute("create database " + name);
        }
        var real = source(name);
        Flyway.configure().dataSource(real).locations("classpath:db/migration").load().migrate();
        database = (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("getConnection")) connections.incrementAndGet();
                    return method.invoke(real, arguments);
                });
        store = new JdbcInstanceStore(database);
    }

    @AfterEach
    void drop() throws Exception {
        try (var c = admin.getConnection(); var s = c.createStatement()) {
            s.execute("drop database " + name);
        }
    }

    private Reconciler reconciler(Engine engine, StartAdmission places, int parallel) {
        var settings = new LifecycleSettings(false, Duration.ofSeconds(30), Duration.ofSeconds(120), Duration.ofSeconds(60), 3,
                Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofHours(24), 100, Optional.empty());
        var scan = new RegistryScan(database);
        var reconciler = new Reconciler(store, engine, new EngineStatusSync(store, scan, settings), scan, new RepairStore(database),
                settings, database, Clock.systemUTC(), tenant -> true, ResumeGate.ALLOW, RestoreCheckpointGate.ALLOW, places);
        reconciler.parallelRepairs = parallel;
        reconciler.armWatchdog();
        return reconciler;
    }

    private void workflows(Engine engine, int number, InstanceStatus registry, EngineStatus status) {
        for (int i = 0; i < number; i++) {
            Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
            String engineId = "many-" + UUID.randomUUID();
            InstanceRecord row = store.insertIfAbsent(InstanceRecord.starting(UlidGenerator.shared().next(),
                    new StartRequest("many", new Subject(SubjectKind.USER, "alice"), DEFINITION, Map.of(), engineId), now), "test").record();
            row = store.replace(row.successor(now, InstanceStatus.RUNNING, engineId, 0, null, null), row.version(), "test",
                    InstanceService.RUNTIME_ACTOR);
            if (registry == InstanceStatus.WAITING) {
                store.replace(row.successor(now, registry, engineId, 0, null, now.plusSeconds(3600)), row.version(), "test",
                        InstanceService.RUNTIME_ACTOR);
            }
            engine.held.put(engineId, status);
        }
    }

    private int connectionsOfAPass(Reconciler reconciler, int examined) {
        connections.set(0);
        assertEquals(examined, reconciler.reconcileOnce().count("running.examined"));
        return connections.get();
    }

    @Test
    void aPassAsksTheDatabaseNothingAboutSingleWorkflowsThatGoOnAsRecorded() {
        var engine = new Engine();
        workflows(engine, 1, InstanceStatus.RUNNING, EngineStatus.RUNNING);
        workflows(engine, 1, InstanceStatus.WAITING, EngineStatus.WAITING);
        Reconciler reconciler = reconciler(engine, new StartAdmission(4), 1);
        int few = connectionsOfAPass(reconciler, 2);
        workflows(engine, 20, InstanceStatus.RUNNING, EngineStatus.RUNNING);
        workflows(engine, 20, InstanceStatus.WAITING, EngineStatus.WAITING);
        assertEquals(few, connectionsOfAPass(reconciler, 42));

        workflows(engine, 1, InstanceStatus.RUNNING, EngineStatus.WAITING);
        assertTrue(connectionsOfAPass(reconciler, 43) > few, "only one that differs is examined");
        assertEquals(few, connectionsOfAPass(reconciler, 43), "and recorded");
    }

    @Test
    void severalWorkflowsAreResumedAtTheSameTime() {
        var together = new CyclicBarrier(3);
        var engine = new Engine() {
            @Override
            public boolean startRestored(DefinitionRef definition, String id) {
                try {
                    together.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException | BrokenBarrierException | TimeoutException alone) {
                    throw new IllegalStateException("nobody else is resumed meanwhile", alone);
                }
                return super.startRestored(definition, id);
            }
        };
        workflows(engine, 9, InstanceStatus.WAITING, EngineStatus.PENDING);
        // It must not take all places: one is left for new workflows.
        Reconciler reconciler = reconciler(engine, new StartAdmission(4), 10);
        try {
            Reconciler.ReconcileReport report = reconciler.reconcileOnce();
            assertEquals(Map.of("running.examined", 9), report.counts());
            assertTrue(engine.held.values().stream().allMatch(EngineStatus.RUNNING::equals));
        } finally {
            reconciler.stop();
        }
    }

    /** Clients that keep starting workflows would otherwise keep the ones of the last process from going on. */
    @Test
    void aPassWaitsForAPlaceNextToTheStartsOfNewWorkflows() throws Exception {
        var engine = new Engine();
        workflows(engine, 3, InstanceStatus.WAITING, EngineStatus.PENDING);
        var places = new StartAdmission(1);
        Reconciler reconciler = reconciler(engine, places, 1);
        assertTrue(places.tryAcquire());
        long begin = System.nanoTime();
        assertEquals(Map.of("busy", 3), reconciler.reconcileOnce().counts());
        assertTrue(System.nanoTime() - begin < Duration.ofSeconds(9).toNanos(), "it waits once, not for each workflow");

        try (var later = Executors.newSingleThreadScheduledExecutor()) {
            later.schedule(places::release, 1, TimeUnit.SECONDS);
            assertEquals(Map.of("running.examined", 3), reconciler.reconcileOnce().counts());
        }
        assertTrue(places.tryAcquire(), "the place is free again");
    }
}
