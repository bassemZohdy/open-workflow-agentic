// Producer role checks. EventIngress and EventStarts independently require an exact approval in the deployment for the
// verified tenant and subject, the source and the type (and for the waiting step, or the workflow to start).
// This private PEP cannot bypass it.
@id("events.receive-scoped-producer")
permit (principal, action == Action::"data_access", resource)
when { context.scopes.contains("oa.events.receive") };

// An event that starts a workflow needs another scope than one that a waiting workflow gets.
@id("events.start-scoped-producer")
permit (principal, action == Action::"operation", resource)
when { context.scopes.contains("oa.events.start") };
