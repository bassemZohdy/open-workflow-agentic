package io.github.bassemzohdy.openworkflow.agentic.runtime.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.bassemzohdy.openworkflow.agentic.runtime.schedule.ScheduleStore.Key;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/** What is stored about schedules, in PostgreSQL. */
class ScheduleStoreTest {
    private static final Key REPORT = new Key("one", "report");
    private static final Key SAME_NAME = new Key("two", "report");
    private static final Key OTHER_NAME = new Key("one", "bill");
    private static final Instant EARLY = Instant.parse("2026-01-01T06:00:00Z");
    private static final Instant LATE = EARLY.plusSeconds(60);

    private final String database = "owa_schedule_" + UUID.randomUUID().toString().replace("-", "");
    private ScheduleStore store;

    private static PGSimpleDataSource source(String database) {
        var source = new PGSimpleDataSource();
        source.setUrl(System.getenv().getOrDefault("DB_URL", "jdbc:postgresql://localhost:5432/agentic"));
        source.setDatabaseName(database);
        source.setUser(System.getenv().getOrDefault("DB_USER", "postgres"));
        source.setPassword(System.getenv().getOrDefault("DB_PASSWORD", "postgres"));
        return source;
    }

    private static void administer(String command) throws SQLException {
        try (var connection = source("postgres").getConnection(); var statement = connection.createStatement()) {
            statement.execute(command);
        }
    }

    @BeforeEach
    void create() throws SQLException {
        administer("create database " + database);
        var source = source(database);
        Flyway.configure().dataSource(source).locations("classpath:db/migration").load().migrate();
        store = new ScheduleStore(source);
        for (Key schedule : new Key[] {REPORT, SAME_NAME, OTHER_NAME}) {
            store.begin(schedule, EARLY);
        }
    }

    @AfterEach
    void drop() throws SQLException {
        administer("drop database if exists " + database);
    }

    @Test
    void onlyTheScheduleThatIsNamedAndUnchangedIsForgotten() {
        store.checked(REPORT, EARLY, LATE);
        store.forget(REPORT, EARLY); // Another process has looked at it meanwhile.
        store.forget(REPORT, LATE.plusSeconds(60));
        assertEquals(Map.of(REPORT, LATE, SAME_NAME, EARLY, OTHER_NAME, EARLY), store.checkedUntil());
        store.forget(REPORT, LATE);
        assertEquals(Map.of(SAME_NAME, EARLY, OTHER_NAME, EARLY), store.checkedUntil());
    }

    @Test
    void aCheckMovesOnOnlyTheNoteThatItHasRead() {
        store.checked(REPORT, EARLY.plusSeconds(60), LATE); // It has read another one than there is now.
        assertEquals(Map.of(REPORT, EARLY, SAME_NAME, EARLY, OTHER_NAME, EARLY), store.checkedUntil());
        store.checked(REPORT, EARLY, LATE);
        store.checked(REPORT, EARLY, LATE.plusSeconds(60));
        assertEquals(Map.of(REPORT, LATE, SAME_NAME, EARLY, OTHER_NAME, EARLY), store.checkedUntil());
    }

    @Test
    void aKnownScheduleKeepsWhatItHasMissed() {
        store.begin(REPORT, LATE);
        store.checked(OTHER_NAME, EARLY, LATE);
        assertEquals(Map.of(REPORT, EARLY, SAME_NAME, EARLY, OTHER_NAME, LATE), store.checkedUntil());
    }
}
