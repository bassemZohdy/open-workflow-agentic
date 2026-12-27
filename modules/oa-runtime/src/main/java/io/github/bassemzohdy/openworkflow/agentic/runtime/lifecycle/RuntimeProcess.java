package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.agroal.api.AgroalPoolInterceptor;
import jakarta.inject.Singleton;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/**
 * Identifies this process, and gives its name to its sessions in the database. The server can keep a session, with its locks,
 * long after the process or the network has gone; {@link WorkflowHolders#endLostSessions()} finds it by this name.
 */
@Singleton
public class RuntimeProcess implements AgroalPoolInterceptor {

    static final String SESSION_PREFIX = "open-workflow ";

    private final UUID id = UUID.randomUUID();

    public UUID id() {
        return id;
    }

    /** What {@code pg_stat_activity} shows as the application of a session. */
    public static String sessionName(UUID process) {
        return SESSION_PREFIX + process;
    }

    @Override
    public void onConnectionCreate(Connection connection) {
        try {
            connection.setClientInfo("ApplicationName", sessionName(id));
        } catch (SQLException failed) {
            throw new IllegalStateException("the session cannot be named", failed);
        }
    }
}
