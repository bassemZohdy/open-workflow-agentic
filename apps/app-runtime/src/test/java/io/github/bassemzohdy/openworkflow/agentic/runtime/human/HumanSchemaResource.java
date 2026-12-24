package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;

/** Own migrated database and one approved human step; nothing is applied to the developer's existing database. */
public final class HumanSchemaResource implements QuarkusTestResourceLifecycleManager {
    private final String database = "owa_hcheckpoint_" + UUID.randomUUID().toString().replace("-", "");
    private boolean created;
    private static PGSimpleDataSource data(String database) {
        var ds = new PGSimpleDataSource();
        ds.setUrl(System.getenv().getOrDefault("DB_URL", "jdbc:postgresql://localhost:5432/agentic"));
        ds.setDatabaseName(database);
        ds.setUser(System.getenv().getOrDefault("DB_USER", "postgres"));
        ds.setPassword(System.getenv().getOrDefault("DB_PASSWORD", "postgres"));
        return ds;
    }
    /** The approved human step of {@code human/decision-checkpoint.yaml}: alice decides. */
    private static Map<String, String> settings(PGSimpleDataSource ds) {
        var settings = new HashMap<String, String>();
        settings.put("quarkus.datasource.jdbc.url", ds.getURL());
        Map.of("tenant", "tenant", "definition", "agentic/human-checkpoint-test", "definition-version", "1.0.0",
                "position", "do/0/awaitDecision", "title", "Approve the checkpoint", "instructions", "Approve it.",
                "risk-tier", "HIGH", "policy-id", "test-policy", "policy-version", "1", "assignee", "alice")
                .forEach((name, value) -> settings.put("agentic.human.steps.checkpoint." + name, value));
        return settings;
    }
    @Override public Map<String, String> start() {
        try {
            String shared = System.getenv("HUMAN_CHECKPOINT_SHARED_URL");
            if (shared != null) {
                var ds = new PGSimpleDataSource();
                ds.setURL(shared);
                ds.setUser(System.getenv().getOrDefault("DB_USER", "postgres"));
                ds.setPassword(System.getenv().getOrDefault("DB_PASSWORD", "postgres"));
                try (var c = ds.getConnection(); var s = c.createStatement(); var r = s.executeQuery("select current_database()")) {
                    if (!r.next() || !r.getString(1).matches("owa_hcheckpoint_[0-9a-f]{32}"))
                        throw new IllegalStateException("shared database is not an isolated human checkpoint test database");
                }
                return settings(ds);
            }
            if (!database.matches("owa_hcheckpoint_[0-9a-f]{32}")) throw new IllegalStateException("invalid test database name");
            try (var c = data("postgres").getConnection(); var s = c.createStatement()) { s.execute("create database " + database); created = true; }
            var ds = data(database);
            Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
            return settings(ds);
        } catch (Exception failure) {
            try { stop(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw new IllegalStateException("isolated human checkpoint database could not start", failure);
        }
    }
    @Override public void stop() {
        if (!created) return;
        if (!database.matches("owa_hcheckpoint_[0-9a-f]{32}")) throw new IllegalStateException("invalid test database name");
        try (var c = data("postgres").getConnection(); var s = c.createStatement()) { s.execute("drop database " + database); created = false; }
        catch (Exception e) { throw new IllegalStateException("isolated human checkpoint database could not be removed", e); }
    }
}
