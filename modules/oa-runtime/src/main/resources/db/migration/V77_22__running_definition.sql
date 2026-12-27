-- WP-302: what the definition of a running workflow said when the workflow began. A new release can bring other content under
-- the same version. The workflow must not go on with that, because it would then do something else than it was started for.

create table task.definition_content (
    digest      char(64) primary key check (digest ~ '^[0-9a-f]{64}$'), -- SHA-256 of the content
    content     text not null, -- JSON with sorted keys. As text, because jsonb refuses some characters
    recorded_at timestamptz not null default clock_timestamp()
);

-- Like the engine's own records, a row exists until the workflow ends. Workflows that others run as a step have one too.
create table task.running_definition (
    application_id text not null,
    workflow_id    text not null, -- task.instance.engine_instance_id
    digest         char(64) not null references task.definition_content (digest),
    primary key (application_id, workflow_id)
);
