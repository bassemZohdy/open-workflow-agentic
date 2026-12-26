-- WP-112: where the trace of a workflow began. Its steps can run days later and in another process, and still belong to it.
-- There is a row only if tracing is on and the trace was chosen to be recorded. It holds two random numbers and no data of the
-- workflow or its caller.

create table task.instance_trace (
    instance_id text primary key references task.instance (id),
    traceparent text not null check (traceparent ~ '^00-[0-9a-f]{32}-[0-9a-f]{16}-01$')
);
