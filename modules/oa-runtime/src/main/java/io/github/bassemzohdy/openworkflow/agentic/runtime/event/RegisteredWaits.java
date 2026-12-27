package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.WorkflowLog;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import org.jboss.logging.Logger;

/**
 * Registers and locks the wait of a transaction that must not outlive it, for example a human decision. The locks are taken
 * in the inbox order: the instance row, then the wait's delivery row. They are held until the caller's transaction ends,
 * so a concurrent cancellation or dispatch waits. This says that the wait can still be answered. It is not a dispatch
 * lease, a checkpoint proof or permission to wake the workflow.
 */
public final class RegisteredWaits {

    /** A wait that can still be answered, and when that ends. */
    public record Live(InboxWait profile, Instant deadline) {
    }

    private static final Logger LOG = Logger.getLogger(RegisteredWaits.class);

    private RegisteredWaits() {
    }

    /**
     * Registers the wait in the caller's transaction. One that is registered keeps its first deadline.
     *
     * @throws IllegalStateException the instance has ended or its own wait is over, or the wait does not belong to it
     */
    public static void register(Connection connection, InboxWait wait) throws SQLException {
        if (connection.getAutoCommit()) {
            throw new IllegalArgumentException("an existing transaction is required");
        }
        try {
            JdbcInboxDispatch.register(connection, wait);
        } catch (NoSuchElementException absent) {
            throw new IllegalStateException("the instance of the wait does not exist", absent);
        }
    }

    /**
     * The wait, locked, if its instance still runs the same execution and the wait is registered and in time by the
     * database clock. Empty for anything else: unknown, changed, answered, cancelled, expired, or a stopped or replaced
     * run.
     */
    public static Optional<Live> lockLive(Connection connection, String tenant, Ulid instance, String waitKey)
            throws SQLException {
        if (connection.getAutoCommit()) {
            throw new IllegalArgumentException("an existing transaction is required");
        }
        Optional<InboxWait> profile;
        try {
            profile = WaitProfiles.load(connection, tenant, instance, waitKey);
        } catch (IllegalStateException changed) {
            WorkflowLog.about(instance, null,
                    () -> LOG.errorf(changed, "the retained wait of instance %s is not consistent and cannot be answered", instance.value()));
            return Optional.empty();
        }
        if (profile.isEmpty()) {
            return Optional.empty();
        }
        InboxWait wait = profile.get();
        try (PreparedStatement select = connection.prepareStatement("""
                select definition_id, definition_version, engine_instance_id, status,
                       (wait_deadline is null or wait_deadline > clock_timestamp())
                  from task.instance where tenant = ? and id = ? for update
                """)) {
            select.setString(1, tenant);
            select.setString(2, instance.value());
            try (ResultSet row = select.executeQuery()) {
                if (!row.next() || !(wait.namespace() + "/" + wait.definition()).equals(row.getString(1))
                        || !wait.version().equals(row.getString(2)) || !wait.engineInstanceId().equals(row.getString(3))
                        || !Set.of("RUNNING", "WAITING").contains(row.getString(4)) || !row.getBoolean(5)) {
                    return Optional.empty();
                }
            }
        }
        try (PreparedStatement select = connection.prepareStatement("""
                select identity_digest, state, deadline > clock_timestamp(), deadline
                  from inbox.delivery where tenant = ? and instance_id = ? and wait_key = ? for update
                """)) {
            select.setString(1, tenant);
            select.setString(2, instance.value());
            select.setString(3, waitKey);
            try (ResultSet row = select.executeQuery()) {
                if (!row.next() || !wait.digest().equals(row.getString(1)) || !"REGISTERED".equals(row.getString(2))
                        || !row.getBoolean(3)) {
                    return Optional.empty();
                }
                return Optional.of(new Live(wait, row.getTimestamp(4).toInstant()));
            }
        }
    }
}
