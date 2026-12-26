-- WP-107: an operator sets aside a received event that no step has used, so that no step takes it later either.
-- inbox.message.retain_until ends at the same moment, and every query that gives events to steps respects that.

create table inbox.set_aside (
    tenant        varchar(256) not null,
    source        varchar(1024) not null,
    event_id      varchar(256) not null,
    operator_kind text not null check (operator_kind in ('USER', 'AGENT', 'WORKFLOW', 'SERVICE')),
    operator_id   text not null check (length(operator_id) between 1 and 256),
    reason        varchar(500) not null check (length(trim(reason)) > 0),
    set_aside_at  timestamptz not null default clock_timestamp(),
    primary key (tenant, source, event_id),
    -- The audit trail keeps who did it after the message is deleted.
    foreign key (tenant, source, event_id) references inbox.message (tenant, source, event_id) on delete cascade
);

alter table task.operation_request drop constraint operation_request_operation_check;
alter table task.operation_request add constraint operation_request_operation_check
    check (operation in ('CANCEL', 'RETRY', 'RECOVER', 'SET_ASIDE_EVENT'));
