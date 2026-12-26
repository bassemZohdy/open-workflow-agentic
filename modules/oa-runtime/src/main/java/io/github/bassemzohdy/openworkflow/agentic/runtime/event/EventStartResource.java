package io.github.bassemzohdy.openworkflow.agentic.runtime.event;

import io.github.bassemzohdy.openworkflow.agentic.runtime.api.InstanceResource;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerAuthority;
import io.github.bassemzohdy.openworkflow.agentic.runtime.api.caller.CallerContextResolver;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import java.io.InputStream;
import java.util.Map;

/**
 * Receives structured CloudEvents that start a workflow: 202 for a new instance, 200 if the event had started it before. The
 * deployment decides which workflow it is, never the event.
 */
@Path("/events")
@Produces(MediaType.APPLICATION_JSON)
public class EventStartResource {

    @Inject
    CallerContextResolver callers;

    @Inject
    EventStarts starts;

    @POST
    @Consumes(StructuredEvent.CONTENT_TYPE)
    public Response start(@Context HttpHeaders headers, @Context UriInfo uri, InputStream body) {
        CallerAuthority caller = callers.resolveAuthority(headers);
        StructuredEvent event = StructuredEvent.read(body);
        EventStarts.Started started = starts.start(caller, event);
        String instance = started.instance().value();
        return Response.status(started.created() ? Response.Status.ACCEPTED : Response.Status.OK)
                .location(uri.getBaseUriBuilder().path(InstanceResource.class).path(instance).build())
                .entity(Map.of("id", event.id(), "instanceId", instance, "outcome", "started")).build();
    }
}
