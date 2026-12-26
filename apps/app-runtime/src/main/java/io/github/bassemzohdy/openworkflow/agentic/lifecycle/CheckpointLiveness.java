package io.github.bassemzohdy.openworkflow.agentic.lifecycle;

import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.PersistenceCommitGate;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Liveness;

/**
 * After a lost checkpoint only a new process can go on with the workflows (docs/lifecycle.md, 12.1). This asks for it, as soon
 * as the database works again. Before that a new process could not do more than this one.
 */
@Liveness
@ApplicationScoped
public class CheckpointLiveness implements HealthCheck {

    /** For all attempts together. The first ones can get connections from before the outage. */
    private static final Duration PATIENCE = Duration.ofSeconds(5);
    private static final int ANSWER_MILLIS = 2_000;

    private final PersistenceCommitGate gate;
    private final DataSource dataSource;
    private final AtomicBoolean asking = new AtomicBoolean();
    private volatile boolean restart;

    @Inject
    public CheckpointLiveness(PersistenceCommitGate gate, DataSource dataSource) {
        this.gate = gate;
        this.dataSource = dataSource;
    }

    /** Never waits for the database: a late answer counts as a dead process. So it can tell what the last question showed. */
    @Override
    public HealthCheckResponse call() {
        boolean broken = !gate.status().healthy();
        if (broken && !restart && asking.compareAndSet(false, true)) {
            Thread.ofVirtual().name("checkpoint-liveness").start(this::ask);
        }
        var response = HealthCheckResponse.named("workflow-checkpoints-can-go-on").status(!restart);
        if (broken) {
            response.withData("restart", restart ? "needed" : "needed when the database works again");
        }
        return response.build();
    }

    private void ask() {
        try {
            restart = databaseWorks();
        } finally {
            asking.set(false);
        }
    }

    private boolean databaseWorks() {
        long end = System.nanoTime() + PATIENCE.toNanos();
        do {
            try (Connection connection = dataSource.getConnection()) {
                int usual = connection.getNetworkTimeout();
                connection.setNetworkTimeout(Runnable::run, ANSWER_MILLIS);
                try (var statement = connection.createStatement()) {
                    statement.execute("select 1");
                }
                connection.setNetworkTimeout(Runnable::run, usual);
                return true;
            } catch (SQLException | RuntimeException stillBroken) {
                pause();
            }
        } while (System.nanoTime() < end);
        return false;
    }

    private static void pause() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
        }
    }
}
