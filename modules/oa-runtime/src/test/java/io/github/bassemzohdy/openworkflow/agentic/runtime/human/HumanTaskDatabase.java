package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.agroal.api.AgroalDataSource;
import io.agroal.api.configuration.supplier.AgroalDataSourceConfigurationSupplier;
import io.agroal.api.security.NamePrincipal;
import io.agroal.api.security.SimplePassword;
import io.github.bassemzohdy.openworkflow.agentic.contracts.agent.RiskTier;
import io.github.bassemzohdy.openworkflow.agentic.contracts.common.CanonicalEncoder;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.HumanDecisionWake;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanActionFacts.SeparationObligation;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.UlidGenerator;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.contracts.port.PolicyDecisionPoint;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerAuthority;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditSink;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditTrail;
import io.github.bassemzohdy.openworkflow.agentic.runtime.event.JdbcInboxDispatch;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.DelegationGrantStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.DelegationGrants;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.IdentityAudit;
import io.github.bassemzohdy.openworkflow.agentic.runtime.identity.VerifiedToken;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.DefinitionRef;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceRecord;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.JdbcInstanceStore;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StartRequest;
import io.github.bassemzohdy.openworkflow.agentic.runtime.policy.CedarPolicyDecisionPoint;
import io.github.bassemzohdy.openworkflow.agentic.runtime.policy.ManifestPolicySnapshotSource;
import io.github.bassemzohdy.openworkflow.agentic.runtime.policy.Pep;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * A database of its own with the applied migrations, dropped on close. It prepares what a human task needs the way the
 * runtime does: a started instance, an optional delegation grant, and a registered wait for a human decision.
 */
final class HumanTaskDatabase implements AutoCloseable {

    static final String TENANT = "tenant";
    static final Subject ALICE = person("alice");
    static final Subject BOB = person("bob");
    static final Subject CAROL = person("carol");
    static final Subject DAVE = person("dave");
    static final String DECIDE = "human-task:decide";
    static final String ROUTE = "human-task:route";
    static final String CANCEL = "human-task:cancel";

    /** The one filter a human wait listens with, and the listen snapshot that holds it. */
    static final String FILTER = "{\"with\":{\"source\":\"" + HumanDecisionWake.SOURCE + "\",\"type\":\""
            + HumanDecisionWake.TYPE + "\"}}";
    static final String SNAPSHOT = "{\"format\":\"oa.inbox.listen-snapshot.v1\",\"task\":{\"listen\":{\"to\":{\"one\":"
            + FILTER + "}}}}";
    static final String FILTER_HASH = CanonicalEncoder.sha256Hex(
            new CanonicalEncoder("oa.inbox.event-filter.v1").text(FILTER).toBytes());

    /** An approved step with the settings a test changes. */
    record Step(String tenant, String definition, String definitionVersion, String position, String title,
                String instructions, RiskTier riskTier, SeparationObligation separation, String policyId,
                String policyVersion, Optional<String> assignee, Optional<List<String>> escalationPath,
                Optional<Duration> escalateAfter, Duration dueIn, HumanTaskSettings.Rejection onRejection)
            implements HumanTaskSettings.Step {

        /** For the waits of this fixture: high risk, the initiator stays away, nobody assigned, due in an hour. */
        static Step approved() {
            return new Step(TENANT, "agentic/human-test", "1", "do/0/human", "Approve the report",
                    "private instructions", RiskTier.HIGH, SeparationObligation.INITIATOR_MUST_NOT_ACT, "risk-policy", "7",
                    Optional.empty(), Optional.empty(), Optional.empty(), Duration.ofHours(1),
                    HumanTaskSettings.Rejection.STOP);
        }

        /** The same step for another wait. */
        Step at(String tenant, String definition, String definitionVersion, String position) {
            return new Step(tenant, definition, definitionVersion, position, title, instructions, riskTier, separation,
                    policyId, policyVersion, assignee, escalationPath, escalateAfter, dueIn, onRejection);
        }

        Step assignedTo(Subject person) {
            return new Step(tenant, definition, definitionVersion, position, title, instructions, riskTier, separation,
                    policyId, policyVersion, Optional.of(person.id()), escalationPath, escalateAfter, dueIn, onRejection);
        }

        Step separated(SeparationObligation obligation) {
            return new Step(tenant, definition, definitionVersion, position, title, instructions, riskTier, obligation,
                    policyId, policyVersion, assignee, escalationPath, escalateAfter, dueIn, onRejection);
        }

        Step escalatingTo(String... people) {
            return new Step(tenant, definition, definitionVersion, position, title, instructions, riskTier, separation,
                    policyId, policyVersion, assignee, Optional.of(List.of(people)), escalateAfter, dueIn, onRejection);
        }

        Step escalatingAfter(Duration time) {
            return new Step(tenant, definition, definitionVersion, position, title, instructions, riskTier, separation,
                    policyId, policyVersion, assignee, escalationPath, Optional.of(time), dueIn, onRejection);
        }

        Step dueIn(Duration time) {
            return new Step(tenant, definition, definitionVersion, position, title, instructions, riskTier, separation,
                    policyId, policyVersion, assignee, escalationPath, escalateAfter, time, onRejection);
        }

        Step onRejection(HumanTaskSettings.Rejection rejection) {
            return new Step(tenant, definition, definitionVersion, position, title, instructions, riskTier, separation,
                    policyId, policyVersion, assignee, escalationPath, escalateAfter, dueIn, rejection);
        }
    }

    record Settings(Map<String, HumanTaskSettings.Step> steps, Duration wakeInterval) implements HumanTaskSettings {

        static Settings of(HumanTaskSettings.Step... steps) {
            Map<String, HumanTaskSettings.Step> named = new HashMap<>();
            for (HumanTaskSettings.Step step : steps) {
                named.put("step-" + named.size(), step);
            }
            return new Settings(named, Duration.ofSeconds(2));
        }

        @Override
        public String policyFolder() {
            return "policy/human-tasks";
        }

        @Override
        public String sweepCron() {
            return "off";
        }
    }

    /** One migrated database per test process. Copying it takes far less time than migrating again. */
    private static final class Migrated {

        static final String NAME = newName();

        static {
            try {
                administer("create database " + NAME);
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    try {
                        administer("drop database " + NAME + " with (force)");
                    } catch (SQLException left) {
                        System.err.println("the test database " + NAME + " was not dropped: " + left.getMessage());
                    }
                }));
                Flyway.configure().dataSource(connectTo(NAME)).locations("classpath:db/migration").load().migrate();
            } catch (SQLException failure) {
                throw new IllegalStateException("the test database cannot be prepared", failure);
            }
        }
    }

    private final String name = newName();
    private final AgroalDataSource dataSource;

    HumanTaskDatabase() throws SQLException {
        administer("create database " + name + " template " + Migrated.NAME);
        // Logging in takes longer than most of the statements here, so connections are reused.
        PGSimpleDataSource source = connectTo(name);
        this.dataSource = AgroalDataSource.from(new AgroalDataSourceConfigurationSupplier().connectionPoolConfiguration(
                pool -> pool.maxSize(20).acquisitionTimeout(Duration.ofSeconds(10)).connectionFactoryConfiguration(
                        factory -> factory.jdbcUrl(source.getUrl()).principal(new NamePrincipal(source.getUser()))
                                .credential(new SimplePassword(source.getPassword())))));
    }

    private static String newName() {
        return "owa_human_" + UUID.randomUUID().toString().replace("-", "");
    }

    /** For a process of its own that a test starts. Only a database made by this class is accepted. */
    static PGSimpleDataSource connectTo(String database) {
        if (!database.matches("owa_human_[0-9a-f]{32}")) {
            throw new IllegalArgumentException("not a human task test database");
        }
        PGSimpleDataSource source = server();
        source.setDatabaseName(database);
        return source;
    }

    private static PGSimpleDataSource server() {
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setUrl(System.getenv().getOrDefault("DB_URL", "jdbc:postgresql://localhost:5432/agentic"));
        source.setUser(System.getenv().getOrDefault("DB_USER", "postgres"));
        source.setPassword(System.getenv().getOrDefault("DB_PASSWORD", "postgres"));
        source.setConnectTimeout(5);
        source.setSocketTimeout(30);
        return source;
    }

    private static void administer(String sql) throws SQLException {
        try (Connection connection = server().getConnection(); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    @Override
    public void close() throws SQLException {
        dataSource.close();
        administer("drop database " + name + " with (force)");
    }

    String name() {
        return name;
    }

    DataSource dataSource() {
        return dataSource;
    }

    // ---- what the runtime would have set up ------------------------------------------------------------------------

    /** An instance started by {@code initiator} that waits for a human decision. */
    InboxWait waiting(Subject initiator, Duration maxWait) throws SQLException {
        return waiting(initiator, null, maxWait);
    }

    InboxWait waiting(Subject initiator) throws SQLException {
        return waiting(initiator, null, Duration.ofHours(2));
    }

    /** As above for an instance that runs under a delegation grant. */
    InboxWait waiting(Subject initiator, Ulid grant, Duration maxWait) throws SQLException {
        return listen(instance(initiator, grant), UlidGenerator.shared().next(), maxWait);
    }

    /** An instance started by {@code initiator} that waits, without a registered wait. */
    Ulid instance(Subject initiator, Ulid grant) throws SQLException {
        Instant now = now();
        var registry = new JdbcInstanceStore(dataSource);
        var request = new StartRequest(TENANT, initiator, new DefinitionRef("agentic/human-test", "1"), Map.of(),
                UUID.randomUUID().toString());
        InstanceRecord started = registry.insertIfAbsent(InstanceRecord.starting(UlidGenerator.shared().next(), request,
                now), "test.start").record();
        String engine = "engine-" + started.id().value();
        move(started, InstanceStatus.RUNNING, engine);
        move(started.id(), InstanceStatus.WAITING);
        if (grant != null) {
            update("insert into identity.instance_authority (instance_id, tenant, subject_kind, subject_id, grant_id, state, "
                    + "state_since, created_at, updated_at) values (?, ?, ?, ?, ?, 'AUTHORIZED', clock_timestamp(), "
                    + "clock_timestamp(), clock_timestamp())", started.id().value(), TENANT, initiator.kind().name(),
                    initiator.id(), grant.value());
        }
        return started.id();
    }

    /** A wait of the instance for a new task id, as each start of a listener has one. It is not registered. */
    static InboxWait wait(Ulid instance, Ulid task, Duration maxWait) {
        return new InboxWait(TENANT, instance, "app", "engine-" + instance.value(), "agentic", "human-test", "1",
                "do/0/human", 1, HumanDecisionWake.route(task), HumanDecisionWake.TYPE, FILTER_HASH, maxWait);
    }

    /** As above, registered. */
    InboxWait listen(Ulid instance, Ulid task, Duration maxWait) {
        InboxWait wait = wait(instance, task, maxWait);
        new JdbcInboxDispatch(dataSource, (AuditSink) event -> { }).register(wait);
        return wait;
    }

    void move(Ulid instance, InstanceStatus status) {
        InstanceRecord row = new JdbcInstanceStore(dataSource).find(TENANT, instance).orElseThrow();
        move(row, status, row.engineInstanceId());
    }

    private void move(InstanceRecord row, InstanceStatus status, String engine) {
        new JdbcInstanceStore(dataSource).replace(row.successor(now(), status, engine, row.startAttempts(), null, null),
                row.version(), "test.move", row.owner());
    }

    void cancel(InboxWait wait) throws SQLException {
        update("update inbox.delivery set state = 'CANCELLED' where tenant = ? and instance_id = ? and wait_key = ?",
                wait.tenant(), wait.instanceId().value(), wait.key());
    }

    DelegationGrants grants() {
        Clock clock = Clock.systemUTC();
        return new DelegationGrants(new DelegationGrantStore(dataSource), new IdentityAudit(new AuditTrail(dataSource), clock,
                UlidGenerator.shared()), clock, UlidGenerator.shared(), Duration.ofHours(1));
    }

    /** A grant that lets {@code agent} act for {@code user}. */
    Ulid grant(Subject user, Subject agent) {
        return grants().grant(TENANT, user, user, agent, Set.of("tasks"), now().plus(Duration.ofMinutes(30)), null).id();
    }

    /** Lets an instance go on under another grant, as its re-authorization does. */
    void renew(InboxWait wait, Ulid grant) throws SQLException {
        update("update identity.instance_authority set grant_id = ? where tenant = ? and instance_id = ?", grant.value(),
                wait.tenant(), wait.instanceId().value());
    }

    // ---- human tasks -----------------------------------------------------------------------------------------------

    static HumanTaskTelemetry telemetry() {
        return new HumanTaskTelemetry(new SimpleMeterRegistry(), OpenTelemetry.noop());
    }

    HumanTaskLifecycle lifecycle(HumanTaskSettings.Step... steps) {
        return new HumanTaskLifecycle(dataSource, Settings.of(steps), telemetry());
    }

    /** Opens the approved task of a new instance started by {@code initiator}. */
    RetainedHumanTask open(Subject initiator, HumanTaskSettings.Step step) throws SQLException {
        return lifecycle(step).open(waiting(initiator));
    }

    /** Moves the last change of a task into the past, as if its holder had already had it for this long. */
    void age(RetainedHumanTask task, Duration time) throws SQLException {
        damage("update human.transition h set occurred_at = h.occurred_at - ?::interval from human.task t "
                + "where h.tenant = t.tenant and h.task_id = t.task_id and h.version = t.version and t.task_id = ?",
                time.toString(), task.id().value());
    }

    /** The service with the policy that ships and the real audit trail. */
    HumanTaskService service() {
        return service(dataSource, shippedPolicy(), new AuditTrail(dataSource), Clock.systemUTC());
    }

    HumanTaskService service(PolicyDecisionPoint engine) {
        return service(dataSource, engine, new AuditTrail(dataSource), Clock.systemUTC());
    }

    static HumanTaskService service(DataSource source, PolicyDecisionPoint engine, AuditSink audit, Clock clock) {
        return new HumanTaskService(source, new Pep(engine, audit, Duration.ofSeconds(5), Clock.systemUTC()), telemetry(),
                clock);
    }

    static PolicyDecisionPoint shippedPolicy() {
        CedarPolicyDecisionPoint engine = new CedarPolicyDecisionPoint();
        engine.refresh(ManifestPolicySnapshotSource.ofClasspath(HumanTaskDatabase.class.getClassLoader(),
                "policy/human-tasks"));
        return engine;
    }

    // ---- callers ---------------------------------------------------------------------------------------------------

    static Subject person(String id) {
        return new Subject(SubjectKind.USER, id);
    }

    /** A verified caller of the fixture's tenant whose token lasts two minutes. */
    static CallerAuthority caller(Subject subject, String... scopes) {
        return caller(TENANT, subject, Clock.systemUTC(), now().plusSeconds(120), scopes);
    }

    static CallerAuthority caller(String tenant, Subject subject, Clock clock, Instant expiry, String... scopes) {
        return CallerAuthority.ofUserToken(new VerifiedToken("issuer", subject, Set.of("api"), Set.of(scopes), tenant,
                clock.instant().minusSeconds(1), expiry, "id", List.of()), clock);
    }

    static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    static Ulid id() {
        return UlidGenerator.shared().next();
    }

    // ---- plain SQL -------------------------------------------------------------------------------------------------

    int update(String sql, Object... values) throws SQLException {
        try (Connection connection = dataSource.getConnection(); PreparedStatement update = prepared(connection, sql,
                values)) {
            return update.executeUpdate();
        }
    }

    /** The first column of the first row as text, or null without a row. */
    String text(String sql, Object... values) throws SQLException {
        try (Connection connection = dataSource.getConnection(); PreparedStatement select = prepared(connection, sql,
                values); ResultSet row = select.executeQuery()) {
            return row.next() ? row.getString(1) : null;
        }
    }

    long count(String sql, Object... values) throws SQLException {
        return Long.parseLong(text("select count(*) from " + sql, values));
    }

    private static PreparedStatement prepared(Connection connection, String sql, Object... values) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        for (int i = 0; i < values.length; i++) {
            statement.setObject(i + 1, values[i]);
        }
        return statement;
    }

    /** Runs {@code sql} with every trigger off, to model damaged retained data. */
    void damage(String sql, Object... values) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (var statement = connection.createStatement()) {
                statement.execute("set local session_replication_role = replica");
            }
            try (PreparedStatement update = prepared(connection, sql, values)) {
                if (update.executeUpdate() != 1) {
                    throw new IllegalStateException("the damage did not hit one row");
                }
            }
            connection.commit();
        }
    }

    // ---- faults ----------------------------------------------------------------------------------------------------

    /** Work that runs after a commit really happened and can fail in place of its reply. */
    interface AfterCommit {
        void run() throws SQLException;
    }

    /** The same database, with {@code action} between each real commit and its reply. */
    static DataSource afterCommit(DataSource source, AfterCommit action) {
        return (DataSource) Proxy.newProxyInstance(HumanTaskDatabase.class.getClassLoader(),
                new Class<?>[] {DataSource.class}, (proxy, method, arguments) -> {
                    Object result = invoke(source, method, arguments);
                    return result instanceof Connection connection ? watched(connection, action) : result;
                });
    }

    /** The same database, with {@code action} before each prepared statement. It gets the SQL. */
    static DataSource beforeStatement(DataSource source, Consumer<String> action) {
        return (DataSource) Proxy.newProxyInstance(HumanTaskDatabase.class.getClassLoader(),
                new Class<?>[] {DataSource.class}, (proxy, method, arguments) -> {
                    Object result = invoke(source, method, arguments);
                    return !(result instanceof Connection connection) ? result
                            : Proxy.newProxyInstance(HumanTaskDatabase.class.getClassLoader(), new Class<?>[] {Connection.class},
                                    (same, called, values) -> {
                                        if (called.getName().equals("prepareStatement")) {
                                            action.accept((String) values[0]);
                                        }
                                        return invoke(connection, called, values);
                                    });
                });
    }

    private static Connection watched(Connection connection, AfterCommit action) {
        return (Connection) Proxy.newProxyInstance(HumanTaskDatabase.class.getClassLoader(),
                new Class<?>[] {Connection.class}, (proxy, method, arguments) -> {
                    Object result = invoke(connection, method, arguments);
                    if (method.getName().equals("commit")) {
                        action.run();
                    }
                    return result;
                });
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] arguments) throws Throwable {
        try {
            return method.invoke(target, arguments);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }
}
