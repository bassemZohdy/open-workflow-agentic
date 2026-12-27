package io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * {@link CallerGate} lets every request to this resource pass, also without a caller. The resource checks its callers itself,
 * or it is for tests only. {@code HttpRouteDefaultDenyTest} names all product classes that may have this.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface NoCallerGate {

    /** Why the gate is not for this resource. */
    String value();
}
