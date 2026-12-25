package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import java.sql.SQLException;
import javax.sql.DataSource;

/** An empty database of its own with all migrations, for a test without the application. */
public final class MigratedDatabase implements AutoCloseable {

    private final ResourceExecutionMigrationTest.Database database;

    public MigratedDatabase() throws SQLException {
        database = new ResourceExecutionMigrationTest.Database();
        database.migrate(null);
    }

    public DataSource dataSource() {
        return database.owner;
    }

    @Override
    public void close() throws SQLException {
        database.close();
    }
}
