package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * The lock of one workflow in the database. Every checkpoint holds it until the end of its transaction, and so does a process
 * that takes the workflow over (WP-109). It comes before the registry row in the order of all locks.
 */
public final class CheckpointLock {

    private static final int LOCK_CLASS = 0x4f414350; // OACP, distinct two-int namespace from effects/inbox.

    private CheckpointLock() {
    }

    /** Waits until the lock is free. */
    static void take(Connection connection, String applicationId, String engineInstanceId) throws SQLException {
        try (var lock = connection.prepareStatement("select pg_advisory_xact_lock(?,?)")) {
            lock.setInt(1, LOCK_CLASS);
            lock.setInt(2, key(applicationId, engineInstanceId));
            lock.execute();
        }
    }

    /** @return false if somebody holds the lock */
    public static boolean tryToTake(Connection connection, String applicationId, String engineInstanceId) throws SQLException {
        try (var lock = connection.prepareStatement("select pg_try_advisory_xact_lock(?,?)")) {
            lock.setInt(1, LOCK_CLASS);
            lock.setInt(2, key(applicationId, engineInstanceId));
            try (var row = lock.executeQuery()) {
                row.next();
                return row.getBoolean(1);
            }
        }
    }

    /** Two workflows with the same key only wait for each other. */
    private static int key(String app, String id) {
        try {
            return ByteBuffer.wrap(MessageDigest.getInstance("SHA-256")
                    .digest((app.length() + ":" + app + id.length() + ":" + id).getBytes(StandardCharsets.UTF_8))).getInt();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
