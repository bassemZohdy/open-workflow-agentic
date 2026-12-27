package io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller;

import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.ext.Provider;

/**
 * No resource runs without a caller (WP-103), also not one that forgets to ask for it or that a library brings along. The
 * caller is established before the body is read, so a request without one costs little and learns nothing from its errors.
 *
 * <p>What the caller may do is not decided here. Each resource asks for that.
 */
@Provider
@Priority(Priorities.AUTHENTICATION)
public class CallerGate implements ContainerRequestFilter {

    @Inject
    CallerContextResolver callers;

    @Context
    ResourceInfo resource;

    @Context
    HttpHeaders headers;

    @Override
    public void filter(ContainerRequestContext request) {
        if (!resource.getResourceClass().isAnnotationPresent(NoCallerGate.class)) {
            callers.resolveAuthority(headers);
        }
    }
}
