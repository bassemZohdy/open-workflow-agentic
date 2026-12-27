package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Typed;
import jakarta.inject.Inject;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The data source for work that ends the process if it fails, above all checkpoints (docs/lifecycle.md, 12.2). The pool gives
 * up after a few seconds if all connections are in use. That is right for a request, which can be sent again. Here it would
 * stop all workflows, although nothing is lost: without a connection nothing has been written. So this asks again, for at most
 * half of the time that a checkpoint has.
 */
@ApplicationScoped
@Typed(PatientDataSource.class)
public class PatientDataSource implements DataSource {
    private static final org.jboss.logging.Logger LOG = org.jboss.logging.Logger.getLogger(PatientDataSource.class);
    private static final long PAUSE_MILLIS = 200;

    private final DataSource pool;
    private final Duration patience;

    @Inject
    public PatientDataSource(DataSource pool,
                             @ConfigProperty(name = "agentic.persistence.commit-timeout", defaultValue = "PT30S") Duration checkpoint) {
        this.pool = pool;
        this.patience = checkpoint.dividedBy(2);
    }

    /** For the container's proxy. */
    protected PatientDataSource() {
        pool = null;
        patience = null;
    }

    @Override
    public Connection getConnection() throws SQLException {
        long end = System.nanoTime() + patience.toNanos();
        for (boolean told = false;; told = true) {
            try {
                return pool.getConnection();
            } catch (SQLException none) {
                if (System.nanoTime() - end >= 0 || Thread.currentThread().isInterrupted()) {
                    throw none;
                }
                if (!told) {
                    LOG.warnf("no database connection for a checkpoint yet: %s", none.getClass().getSimpleName());
                }
            }
            try {
                Thread.sleep(PAUSE_MILLIS); // The database can refuse at once.
            } catch (InterruptedException stopping) {
                Thread.currentThread().interrupt();
                throw new SQLException("interrupted while waiting for a database connection", stopping);
            }
        }
    }

    @Override
    public Connection getConnection(String user, String password) throws SQLException {
        throw new SQLFeatureNotSupportedException("the pool knows the user");
    }

    @Override
    public PrintWriter getLogWriter() throws SQLException {
        return pool.getLogWriter();
    }

    @Override
    public void setLogWriter(PrintWriter out) throws SQLException {
        pool.setLogWriter(out);
    }

    @Override
    public void setLoginTimeout(int seconds) throws SQLException {
        pool.setLoginTimeout(seconds);
    }

    @Override
    public int getLoginTimeout() throws SQLException {
        return pool.getLoginTimeout();
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        return pool.getParentLogger();
    }

    @Override
    public <T> T unwrap(Class<T> type) throws SQLException {
        return pool.unwrap(type);
    }

    @Override
    public boolean isWrapperFor(Class<?> type) throws SQLException {
        return pool.isWrapperFor(type);
    }
}
