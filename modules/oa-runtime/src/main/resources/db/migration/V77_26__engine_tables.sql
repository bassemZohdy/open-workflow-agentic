-- The tables of the workflow engine (quarkus-flow-jpa 1.2.0), as Hibernate created them at the start of the application until
-- now. With them here, only the owner of the schema needs the right to create tables (WP-304, ADR 0046). Existing ones stay.

create table if not exists public.workflowinstanceentity (
    applicationid      varchar(255) not null,
    instanceid         varchar(255) not null,
    input              bytea,
    startedat          timestamp(6) with time zone not null,
    status             smallint check (status between 0 and 6),
    workflowname       varchar(255) not null,
    workflownamespace  varchar(255) not null,
    workflowversion    varchar(255) not null,
    primary key (applicationid, instanceid)
);

create table if not exists public.workflowmetadataentity (
    metaname            varchar(255) not null,
    applicationid       varchar(255) not null,
    instanceid          varchar(255) not null,
    hashindex           bytea,
    hashkey             bytea,
    rawvalue            bytea,
    workflowinstanceid  varchar(255),
    primary key (metaname, applicationid, instanceid),
    constraint fkayqw07fv0sk0v8d9yp79b08es foreign key (applicationid, workflowinstanceid)
        references public.workflowinstanceentity (applicationid, instanceid)
);

create table if not exists public.taskinfoentity (
    task_type           integer not null check (task_type in (1, 2)),
    applicationid       varchar(255) not null,
    iteration           integer not null,
    jsonpointer         varchar(255) not null,
    workflowinstanceid  varchar(255) not null,
    context             bytea,
    context_hashindex   bytea,
    context_hashkey     bytea,
    instant             timestamp(6) with time zone,
    isendnode           boolean,
    model               bytea,
    model_hashindex     bytea,
    model_hashkey       bytea,
    nextposition        varchar(255),
    retryattempt        integer,
    check (task_type <> 1 or isendnode is not null),
    check (task_type <> 2 or retryattempt is not null),
    primary key (applicationid, iteration, jsonpointer, workflowinstanceid),
    constraint fkkbdfmbsbl221dlok3vn5mte0h foreign key (applicationid, workflowinstanceid)
        references public.workflowinstanceentity (applicationid, instanceid)
);

create table if not exists public.taskmetadataentity (
    metaname            varchar(255) not null,
    applicationid       varchar(255) not null,
    iteration           integer not null,
    jsonpointer         varchar(255) not null,
    workflowinstanceid  varchar(255) not null,
    hashindex           bytea,
    hashkey             bytea,
    rawvalue            bytea,
    primary key (metaname, applicationid, iteration, jsonpointer, workflowinstanceid),
    constraint fkpxh25saqu30tkg9cbr3nchets foreign key (applicationid, iteration, jsonpointer, workflowinstanceid)
        references public.taskinfoentity (applicationid, iteration, jsonpointer, workflowinstanceid)
);

create table if not exists public.hashmappinginfoentity (
    id        varchar(255) primary key,
    data      bytea,
    instance  varchar(255),
    key       bytea
);
create index if not exists hashkey_idx on public.hashmappinginfoentity (key);
create index if not exists instance_idx on public.hashmappinginfoentity (instance);

create table if not exists public.cloudevententity (
    id               varchar(255) primary key,
    data             bytea,
    datacontenttype  varchar(255),
    dataschema       varchar(255),
    extensions       bytea,
    processedflag    boolean,
    regid            varchar(255) not null,
    source           varchar(255) not null,
    subject          varchar(255),
    "time"           timestamp(6) with time zone,
    type             varchar(255) not null,
    version          smallint not null check (version between 0 and 1)
);
