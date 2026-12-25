package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.quarkus.vertx.core.runtime.context.VertxContextSafetyToggle;
import io.smallrye.common.vertx.VertxContext;
import io.vertx.core.Vertx;
import io.vertx.core.impl.ContextInternal;
import java.util.function.Supplier;

/**
 * Work whose current span and logging context no other thread changes.
 *
 * <p>Quarkus keeps both in the Vert.x context of the request, and hands that context on to all threads that go on with the work.
 * The steps of a workflow follow each other in such threads, and a thread that finishes a step can be later than the one that
 * begins the next. Then it would put back the span of its own step, and what the next step does would belong to the wrong one.
 */
public final class OwnContext {

    private OwnContext() { }

    /** With this span as the current one, also in threads that the work hands something to. */
    public static <T> T call(Context trace, Supplier<T> work) {
        if (Vertx.currentContext() == null) {
            try (Scope current = trace.makeCurrent()) {
                return work.get();
            }
        }
        return call(() -> {
            trace.makeCurrent(); // Not closed: threads that go on with this work need it, and nobody else has this context.
            return work.get();
        });
    }

    /** The same for work that begins later. */
    public static Runnable wrap(Context trace, Runnable work) {
        return trace == Context.root() ? work : () -> call(trace, () -> {
            work.run();
            return null;
        });
    }

    /** What the work puts into the logging context is not seen outside. Without a request it has to clean up itself. */
    static <T> T call(Supplier<T> work) {
        var shared = Vertx.currentContext();
        if (shared == null) {
            return work.get();
        }
        ContextInternal own = (ContextInternal) VertxContext.createNewDuplicatedContext(shared);
        VertxContextSafetyToggle.setContextSafe(own, true);
        ContextInternal before = own.beginDispatch();
        try {
            return work.get();
        } finally {
            own.endDispatch(before);
        }
    }
}
