package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;

/** A database of its own, prepared as deploy/runtime-role.md says: migrated by its owner, for an application with fewer rights. */
public final class RestrictedDatabase implements AutoCloseable {

    private static final String SERVER = System.getenv().getOrDefault("DB_URL", "jdbc:postgresql://localhost:5432/agentic");
    private static final String OWNER = System.getenv().getOrDefault("DB_USER", "postgres");
    private static final String OWNER_PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "postgres");
    private static final String PASSWORD = "restricted-role-of-a-test";

    private final String name = "owa_restricted_" + UUID.randomUUID().toString().replace("-", "");
    /** Of the database, and of the role. */
    public final String url = SERVER.substring(0, SERVER.lastIndexOf('/') + 1) + name;

    public RestrictedDatabase() throws Exception {
        admin("create database " + name, "create role " + name + " login password '" + PASSWORD + "'");
        Flyway.configure().dataSource(url, OWNER, OWNER_PASSWORD).load().migrate();
        grant();
    }

    /** The script of the deployment. */
    public void grant() throws Exception {
        Path folder = Path.of("").toAbsolutePath();
        while (!Files.isDirectory(folder.resolve("deploy/sql"))) {
            folder = folder.getParent();
        }
        try (var c = owner(); var s = c.createStatement()) {
            s.execute(Files.readString(folder.resolve("deploy/sql/runtime-role-grants.sql")).replace("__RUNTIME_ROLE__", name));
        }
    }

    public Connection owner() throws Exception {
        return DriverManager.getConnection(url, OWNER, OWNER_PASSWORD);
    }

    public Connection application() throws Exception {
        return DriverManager.getConnection(url, name, PASSWORD);
    }

    /** For an application that uses it. */
    public Map<String, String> settings() {
        return Map.of("quarkus.datasource.jdbc.url", url, "quarkus.datasource.username", name,
                "quarkus.datasource.password", PASSWORD, "quarkus.flyway.migrate-at-start", "false",
                "quarkus.flyway.validate-at-start", "true", "agentic.database.require-restricted-role", "true");
    }

    private static void admin(String... statements) throws Exception {
        try (var c = DriverManager.getConnection(SERVER, OWNER, OWNER_PASSWORD); var s = c.createStatement()) {
            for (String statement : statements) {
                s.execute(statement);
            }
        }
    }

    @Override
    public void close() throws Exception {
        admin("drop database if exists " + name + " with (force)", "drop role if exists " + name);
    }
}
