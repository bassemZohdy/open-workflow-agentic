package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import io.agroal.api.AgroalDataSource;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/** Process-local budget for starts and reconciler repairs that can hold a registry coordination connection. */
@Singleton
public class StartAdmission {
    private final Semaphore slots;
    private final int capacity;

    @Inject
    public StartAdmission(@ConfigProperty(name = "agentic.lifecycle.max-concurrent-starts", defaultValue = "4") int limit,
                          DataSource source, @Any Instance<HeldConnections> others) {
        this(limit, source, others.stream().mapToInt(HeldConnections::most).sum());
    }

    /** @param held how many connections other work can hold for longer than a transaction */
    StartAdmission(int limit, DataSource source, int held) {
        if (limit < 1) throw new IllegalArgumentException("agentic.lifecycle.max-concurrent-starts must be at least 1");
        this.capacity = poolBound(limit, source, held);
        slots = new Semaphore(capacity);
    }

    /** Explicit callers without a known pooled datasource retain the requested bound. */
    public StartAdmission(int limit) { this(limit, null, 0); }

    /**
     * Each place holds a connection and needs another one now and then, and so does the other work. If all of them together
     * could take the whole pool, they would wait for each other, and nobody else would get a connection. So a quarter of it
     * stays free.
     */
    private static int poolBound(int limit, DataSource source, int held) {
        if (source == null) return limit;
        try {
            AgroalDataSource pool = source instanceof AgroalDataSource agroal ? agroal
                    : source.isWrapperFor(AgroalDataSource.class) ? source.unwrap(AgroalDataSource.class) : null;
            if (pool == null) return limit;
            int maximum = pool.getConfiguration().connectionPoolConfiguration().maxSize();
            if (maximum < 2) throw new IllegalArgumentException("the registry pool needs at least two connections for coordinated starts");
            int free = maximum - Math.max(1, maximum / 4) - held;
            if (free < 1) throw new IllegalArgumentException("the pool of " + maximum + " database connections is too small: the calls of "
                    + "agentic.effects.calls can hold " + held + " of them, a quarter has to stay free, and starts need some as well");
            return Math.min(limit, free);
        } catch (SQLException e) {
            throw new IllegalStateException("cannot inspect registry pool capacity", e);
        }
    }

    int capacity() { return capacity; }

    boolean tryAcquire() { return slots.tryAcquire(); }

    /** Waits for a place. New workflows do not wait, so they take one that is free at that moment. */
    boolean tryAcquire(Duration most) {
        try {
            return slots.tryAcquire(most.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    void release() { slots.release(); }
}
