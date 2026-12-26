-- WP-106: durable human tasks, their history, and decisions whose wake-up stays blocked until it is delivered.
--
-- A human task belongs to one registered workflow wait. Its creation facts (who started the work, which agent acts for
-- them, the approved risk policy, the duty separation, the escalation path and the due time) never change. Every
-- change is one version with one history row and one audit event, checked again at commit, so a bug or a direct write
-- cannot move a task without a record. A committed decision is not permission to wake a workflow: its row in
-- human.pending starts BLOCKED, and only an audited, owned, live binding may stage it (docs/lifecycle.md).
--
-- Lock order for writers: task.instance, inbox.delivery, human.task, then the audit chain.

create schema human;

create table human.task (
    tenant           varchar(256) not null check (length(tenant) >= 1),
    task_id          text         not null check (task_id ~ '^[0-7][0-9A-HJKMNP-TV-Z]{25}$'),
    instance_id      text         not null,
    wait_key         varchar(256) not null,
    -- The listen occurrence that waits (contracts InboxTask). One occurrence never gets a second human task.
    occurrence       text         not null check (occurrence ~ '^[0-9a-f]{64}$'),
    version          bigint       not null check (version >= 0),
    status           text         not null
                                  check (status in ('OPEN', 'IN_PROGRESS', 'COMPLETED', 'CANCELLED', 'EXPIRED')),
    title            varchar(200) not null check (length(btrim(title)) >= 1),
    instructions     varchar(4000) not null check (length(btrim(instructions)) >= 1),
    -- Who started the work, from the instance registry. Never taken from a request.
    initiator_kind   text         not null check (initiator_kind in ('USER', 'AGENT', 'WORKFLOW', 'SERVICE')),
    initiator_id     varchar(256) not null check (length(initiator_id) >= 1),
    -- The agent, workflow or service that acts for the initiator under a delegation grant, when there is one.
    agent_kind       text         null check (agent_kind in ('AGENT', 'WORKFLOW', 'SERVICE')),
    agent_id         varchar(256) null check (length(agent_id) >= 1),
    -- Only a person is ever assigned, so the kind is not stored.
    assignee_id      varchar(256) null check (length(assignee_id) >= 1),
    risk_tier        text         not null check (risk_tier in ('LOW', 'MEDIUM', 'HIGH')),
    separation       text         not null check (separation in ('NONE', 'INITIATOR_MUST_NOT_ACT')),
    -- The approved policy that set the risk tier and the separation. Not the policy that decides a later action.
    policy_id        varchar(128) not null check (length(policy_id) >= 1),
    policy_version   varchar(64)  not null check (length(policy_version) >= 1),
    escalation_path  text[]       not null check (cardinality(escalation_path) <= 16
                                                  and array_position(escalation_path, null) is null),
    -- How much of the path is used up; the entry at this position is who the last escalation reached.
    escalation_level integer      not null,
    created_at       timestamptz  not null,
    due_at           timestamptz  not null,
    primary key (tenant, task_id),
    foreign key (tenant, instance_id) references task.instance (tenant, id),
    foreign key (tenant, instance_id, wait_key) references inbox.delivery (tenant, instance_id, wait_key),
    constraint human_task_wait_uk unique (tenant, instance_id, wait_key),
    constraint human_task_occurrence_uk unique (tenant, instance_id, occurrence),
    constraint human_task_due_after_creation check (due_at > created_at),
    constraint human_task_agent_shape check ((agent_kind is null) = (agent_id is null)),
    constraint human_task_escalation_shape check (escalation_level between 0 and cardinality(escalation_path)),
    constraint human_task_assignee_shape check (
        case status when 'OPEN' then assignee_id is null
                    when 'IN_PROGRESS' then assignee_id is not null
                    when 'COMPLETED' then assignee_id is not null
                    else true end),
    -- Whoever may not act on the task is not given it either.
    constraint human_task_separated_assignee check (
        separation <> 'INITIATOR_MUST_NOT_ACT' or assignee_id is null or assignee_id <> initiator_id)
);
create index human_task_assignee_idx on human.task (tenant, assignee_id, task_id);
create index human_task_active_idx on human.task (tenant, task_id) where status in ('OPEN', 'IN_PROGRESS');

-- One row per task version: what happened, who did it, under which policy, and the audit event that records it.
create table human.transition (
    tenant              varchar(256) not null,
    task_id             text         not null,
    version             bigint       not null check (version >= 0),
    kind                text         not null check (kind in ('OPENED', 'CLAIMED', 'ASSIGNED', 'REASSIGNED', 'DELEGATED',
                                                              'ESCALATED', 'APPROVED', 'REJECTED', 'CANCELLED',
                                                              'EXPIRED')),
    from_status         text         null check (from_status in ('OPEN', 'IN_PROGRESS')),
    to_status           text         not null
                                     check (to_status in ('OPEN', 'IN_PROGRESS', 'COMPLETED', 'CANCELLED', 'EXPIRED')),
    from_assignee       varchar(256) null,
    to_assignee         varchar(256) null,
    escalation_level    integer      not null check (escalation_level >= 0),
    actor_kind          text         not null check (actor_kind in ('USER', 'SERVICE')),
    actor_id            varchar(256) not null check (length(actor_id) >= 1),
    -- The person's own words. Kept here and never copied to the audit trail, a log or an event.
    reason              varchar(1000) null,
    -- The caller's request, so that an exact repeat returns the first result. A platform change has none.
    request_id          text         null check (request_id ~ '^[0-7][0-9A-HJKMNP-TV-Z]{25}$'),
    request_fingerprint text         null check (request_fingerprint ~ '^[0-9a-f]{64}$'),
    -- The access policy that allowed this change.
    policy_id           varchar(128) null,
    policy_version      varchar(64)  null,
    audit_event_id      text         not null references audit.event (event_id),
    occurred_at         timestamptz  not null,
    primary key (tenant, task_id, version),
    foreign key (tenant, task_id) references human.task (tenant, task_id),
    constraint human_transition_request_uk unique (tenant, request_id),
    constraint human_transition_audit_uk unique (audit_event_id),
    constraint human_transition_opened check ((kind = 'OPENED') = (version = 0)
                                              and (kind = 'OPENED') = (from_status is null)),
    -- A person's change always names its request and the policy that allowed it; a platform change names neither.
    constraint human_transition_authority check (
        (actor_kind = 'USER') = (request_id is not null and request_fingerprint is not null
                                 and policy_id is not null and policy_version is not null)
        and (actor_kind = 'USER' or coalesce(request_id, request_fingerprint, policy_id, policy_version) is null)),
    -- Only a person decides or takes a task; only the platform opens or expires one.
    constraint human_transition_actor check (
        case when kind in ('OPENED', 'EXPIRED') then actor_kind = 'SERVICE'
             when kind = 'CANCELLED' then true
             else actor_kind = 'USER' end)
);

create table human.decision (
    tenant           varchar(256) not null,
    decision_id      text         not null check (decision_id ~ '^[0-7][0-9A-HJKMNP-TV-Z]{25}$'),
    task_id          text         not null,
    expected_version bigint       not null check (expected_version >= 0),
    actor_id         varchar(256) not null check (length(actor_id) >= 1),
    outcome          text         not null check (outcome in ('APPROVE', 'REJECT')),
    content          varchar(16384) null,
    fingerprint      text         not null check (fingerprint ~ '^[0-9a-f]{64}$'),
    instance_id      text         not null,
    wait_key         varchar(256) not null,
    primary key (tenant, decision_id),
    unique (tenant, task_id),
    foreign key (tenant, task_id) references human.task (tenant, task_id)
);

-- A decision is never deliverable merely because its database transaction committed.
create table human.pending (
    tenant            varchar(256) not null,
    decision_id       text         not null,
    audit_event_id    text         not null references audit.event (event_id),
    audit_occurred_at timestamptz  not null,
    audit_state       text         not null check (audit_state = 'RECORDED'),
    wake_state        text         not null check (wake_state in ('BLOCKED', 'STAGED')),
    primary key (tenant, decision_id),
    foreign key (tenant, decision_id) references human.decision (tenant, decision_id)
);

-- The one receipt, wait and task owner a decision was bound to when its wake-up was staged.
create table human.wake_stage (
    tenant              varchar(256) not null,
    decision_id         text         not null,
    instance_id         text         not null,
    wait_key            varchar(256) not null,
    source              text         not null check (source = 'urn:openworkflow:human-decision'),
    event_id            text         not null,
    receipt_fingerprint text         not null check (receipt_fingerprint ~ '^[0-9a-f]{64}$'),
    task_digest         text         not null check (task_digest ~ '^[0-9a-f]{64}$'),
    claim_owner         text         not null,
    claim_epoch         bigint       not null check (claim_epoch > 0),
    primary key (tenant, decision_id),
    foreign key (tenant, decision_id) references human.pending (tenant, decision_id),
    foreign key (tenant, instance_id, wait_key) references inbox.signal (tenant, instance_id, wait_key),
    foreign key (tenant, source, event_id) references inbox.message (tenant, source, event_id),
    foreign key (tenant, instance_id, task_digest) references inbox.task_claim (tenant, instance_id, task_digest),
    check (event_id = decision_id)
);

-- Rows that record what happened are only ever added.
create function human.reject_history_change() returns trigger
    language plpgsql set search_path = pg_catalog, pg_temp as $$
begin
    raise exception 'human task history is retained: % is refused', tg_op using errcode = 'insufficient_privilege';
end $$;
create trigger human_transition_no_change before update or delete on human.transition
    for each row execute function human.reject_history_change();
create trigger human_transition_no_truncate before truncate on human.transition
    for each statement execute function human.reject_history_change();
create trigger human_decision_no_change before update or delete on human.decision
    for each row execute function human.reject_history_change();
create trigger human_decision_no_truncate before truncate on human.decision
    for each statement execute function human.reject_history_change();
create trigger human_pending_no_truncate before truncate on human.pending
    for each statement execute function human.reject_history_change();
create trigger human_wake_stage_no_change before update or delete on human.wake_stage
    for each row execute function human.reject_history_change();
create trigger human_wake_stage_no_truncate before truncate on human.wake_stage
    for each statement execute function human.reject_history_change();

create function human.guard_task() returns trigger
    language plpgsql set search_path = pg_catalog, pg_temp as $$
begin
    if tg_op = 'INSERT' then
        -- The facts a later decision is judged by must be the platform's own, not the writer's: who started the
        -- instance, which grant it runs under, and a wait that names this task and outlives it.
        if new.version <> 0 or new.status not in ('OPEN', 'IN_PROGRESS') or new.escalation_level <> 0
           or not exists (
                select 1 from task.instance i
                  join inbox.delivery l on l.tenant = i.tenant and l.instance_id = i.id and l.wait_key = new.wait_key
                  join inbox.wait_profile p on p.tenant = l.tenant and p.instance_id = l.instance_id
                                           and p.wait_key = l.wait_key
                  left join identity.instance_authority a on a.tenant = i.tenant and a.instance_id = i.id
                  left join identity.delegation_grant g on g.tenant = a.tenant and g.id = a.grant_id
                 where i.tenant = new.tenant and i.id = new.instance_id
                   and i.owner_kind = new.initiator_kind and i.owner_id = new.initiator_id
                   and g.agent_kind is not distinct from new.agent_kind
                   and g.agent_id is not distinct from new.agent_id
                   and l.state = 'REGISTERED' and l.deadline >= new.due_at
                   and p.route = 'human:' || new.task_id and p.event_type = 'io.openworkflow.human.decision.v1') then
            raise exception 'a human task must start from its registered wait and retained initiator'
                using errcode = 'check_violation';
        end if;
        return new;
    end if;
    if tg_op <> 'UPDATE' then
        raise exception 'human task history is retained: % is refused', tg_op using errcode = 'insufficient_privilege';
    end if;
    if row(new.tenant, new.task_id, new.instance_id, new.wait_key, new.occurrence, new.title, new.instructions,
           new.initiator_kind, new.initiator_id, new.agent_kind, new.agent_id, new.risk_tier, new.separation,
           new.policy_id, new.policy_version, new.escalation_path, new.created_at, new.due_at)
       is distinct from
       row(old.tenant, old.task_id, old.instance_id, old.wait_key, old.occurrence, old.title, old.instructions,
           old.initiator_kind, old.initiator_id, old.agent_kind, old.agent_id, old.risk_tier, old.separation,
           old.policy_id, old.policy_version, old.escalation_path, old.created_at, old.due_at) then
        raise exception 'the creation facts of a human task do not change' using errcode = 'check_violation';
    end if;
    if new.version <> old.version + 1 or old.status not in ('OPEN', 'IN_PROGRESS') or new.status = 'OPEN'
       or (old.status = 'OPEN' and new.status = 'COMPLETED') then
        raise exception 'invalid human task transition' using errcode = 'check_violation';
    end if;
    if new.status = 'EXPIRED' and old.due_at > clock_timestamp() then
        raise exception 'a human task does not expire before its due time' using errcode = 'check_violation';
    end if;
    if new.status <> 'IN_PROGRESS' then
        if row(new.assignee_id, new.escalation_level) is distinct from row(old.assignee_id, old.escalation_level) then
            raise exception 'closing a human task does not change who held it' using errcode = 'check_violation';
        end if;
    elsif new.assignee_id is not distinct from old.assignee_id then
        raise exception 'routing a human task changes its assignee' using errcode = 'check_violation';
    elsif new.escalation_level <> old.escalation_level
          and (new.escalation_level < old.escalation_level
               or new.assignee_id is distinct from new.escalation_path[new.escalation_level]) then
        raise exception 'an escalation follows the approved path' using errcode = 'check_violation';
    end if;
    return new;
end $$;
create trigger human_task_guard before insert or update or delete on human.task
    for each row execute function human.guard_task();
create trigger human_task_no_truncate before truncate on human.task
    for each statement execute function human.reject_history_change();

-- At commit every task version has its history row, that row agrees with the task, and its audit event exists.
create function human.require_transition() returns trigger
    language plpgsql set search_path = pg_catalog, pg_temp as $$
begin
    if not exists (
        select 1 from human.transition h
          join audit.event e on e.event_id = h.audit_event_id
         where h.tenant = new.tenant and h.task_id = new.task_id and h.version = new.version
           and h.to_status = new.status and h.to_assignee is not distinct from new.assignee_id
           and h.escalation_level = new.escalation_level
           and h.kind = any (case new.status
                 when 'COMPLETED' then array['APPROVED', 'REJECTED']
                 when 'CANCELLED' then array['CANCELLED']
                 when 'EXPIRED' then array['EXPIRED']
                 when 'OPEN' then array['OPENED']
                 else array['OPENED', 'CLAIMED', 'ASSIGNED', 'REASSIGNED', 'DELEGATED', 'ESCALATED'] end)
           and e.actor_kind = h.actor_kind and e.actor_id = h.actor_id and e.occurred_at = h.occurred_at
           and e.resource_type = 'human-task' and e.resource_id = h.task_id
           and e.attributes ->> 'oa.chain' = 'human' and e.attributes ->> 'oa.tenant' = h.tenant
           and e.attributes ->> 'oa.instance' = new.instance_id) then
        raise exception 'a human task version needs its history row and audit event' using errcode = 'check_violation';
    end if;
    return null;
end $$;
create constraint trigger human_task_transition after insert or update on human.task
    deferrable initially deferred for each row execute function human.require_transition();

create function human.require_task_version() returns trigger
    language plpgsql set search_path = pg_catalog, pg_temp as $$
begin
    if not exists (select 1 from human.task t where t.tenant = new.tenant and t.task_id = new.task_id
                      and t.version >= new.version) then
        raise exception 'human task history is ahead of its task' using errcode = 'check_violation';
    end if;
    if new.version > 0 and not exists (
        select 1 from human.transition p where p.tenant = new.tenant and p.task_id = new.task_id
           and p.version = new.version - 1 and p.to_status = new.from_status
           and p.to_assignee is not distinct from new.from_assignee) then
        raise exception 'human task history does not follow its previous version' using errcode = 'check_violation';
    end if;
    return null;
end $$;
create constraint trigger human_transition_follows after insert on human.transition
    deferrable initially deferred for each row execute function human.require_task_version();

create function human.guard_pending() returns trigger
    language plpgsql set search_path = pg_catalog, pg_temp as $$
begin
    if tg_op = 'INSERT' then
        if new.wake_state <> 'BLOCKED' then
            raise exception 'a human wake must start blocked' using errcode = 'check_violation';
        end if;
        return new;
    end if;
    if tg_op <> 'UPDATE' or row(new.tenant, new.decision_id, new.audit_event_id, new.audit_occurred_at, new.audit_state)
           is distinct from row(old.tenant, old.decision_id, old.audit_event_id, old.audit_occurred_at, old.audit_state)
       or old.wake_state <> 'BLOCKED' or new.wake_state <> 'STAGED' then
        raise exception 'invalid human wake transition' using errcode = 'insufficient_privilege';
    end if;
    if not exists (
        select 1 from human.wake_stage w
          join human.decision d on d.tenant = w.tenant and d.decision_id = w.decision_id
          join human.task t on t.tenant = d.tenant and t.task_id = d.task_id
          join inbox.signal s on s.tenant = w.tenant and s.instance_id = w.instance_id and s.wait_key = w.wait_key
          join inbox.message m on m.tenant = w.tenant and m.source = w.source and m.event_id = w.event_id
          join inbox.delivery l on l.tenant = w.tenant and l.instance_id = w.instance_id and l.wait_key = w.wait_key
          join inbox.task_claim k on k.tenant = w.tenant and k.instance_id = w.instance_id
                                 and k.task_digest = w.task_digest
          join task.instance i on i.tenant = w.tenant and i.id = w.instance_id
         where w.tenant = new.tenant and w.decision_id = new.decision_id
           and w.instance_id = d.instance_id and w.wait_key = d.wait_key
           and s.source = w.source and s.event_id = w.event_id
           and m.fingerprint = w.receipt_fingerprint and m.instance_id = w.instance_id
           and m.retain_until > clock_timestamp()
           and m.correlation_key = 'human:' || d.task_id and m.type = 'io.openworkflow.human.decision.v1'
           and m.data_json::jsonb = jsonb_build_object('specversion', '1.0', 'id', d.decision_id, 'source', w.source,
                 'type', m.type, 'datacontenttype', 'application/json', 'data', jsonb_build_object(
                    'decisionId', d.decision_id, 'taskId', d.task_id, 'waitDigest', split_part(w.wait_key, '~', 2)))
           and l.state = 'REGISTERED' and l.deadline > clock_timestamp()
           and l.identity_digest = split_part(w.wait_key, '~', 2)
           and i.status = 'WAITING' and (i.wait_deadline is null or i.wait_deadline > clock_timestamp())
           and k.state = 'ACTIVE' and k.owner = w.claim_owner and k.epoch = w.claim_epoch
           and k.expires_at > clock_timestamp()
           and t.status = 'COMPLETED' and t.instance_id = w.instance_id and t.wait_key = w.wait_key) then
        raise exception 'human wake is not an audited owned wait binding' using errcode = 'check_violation';
    end if;
    return new;
end $$;
create trigger human_pending_no_change before insert or update or delete on human.pending
    for each row execute function human.guard_pending();

-- At commit a completed task, its one decision, that decision's audit event and its blocked wake-up all agree.
create function human.require_complete_decision() returns trigger
    language plpgsql set search_path = pg_catalog, pg_temp as $$
declare
    task_identifier text;
    task_status     text;
begin
    if tg_table_name = 'pending' then
        select d.task_id into task_identifier from human.decision d
         where d.tenant = new.tenant and d.decision_id = new.decision_id;
    else
        task_identifier := new.task_id;
    end if;
    select t.status into task_status from human.task t where t.tenant = new.tenant and t.task_id = task_identifier;
    if task_status is null then
        raise exception 'human task is missing' using errcode = 'check_violation';
    end if;
    if task_status <> 'COMPLETED' then
        if exists (select 1 from human.decision d where d.tenant = new.tenant and d.task_id = task_identifier) then
            raise exception 'decision requires a completed task' using errcode = 'check_violation';
        end if;
        return null;
    end if;
    if not exists (
        select 1 from human.task t
          join human.decision d on d.tenant = t.tenant and d.task_id = t.task_id
          join human.pending p on p.tenant = d.tenant and p.decision_id = d.decision_id
          join human.transition h on h.tenant = t.tenant and h.task_id = t.task_id and h.version = t.version
          join audit.event e on e.event_id = p.audit_event_id
         where t.tenant = new.tenant and t.task_id = task_identifier
           and t.version = d.expected_version + 1 and t.instance_id = d.instance_id and t.wait_key = d.wait_key
           and t.assignee_id = d.actor_id
           and h.kind = case d.outcome when 'APPROVE' then 'APPROVED' else 'REJECTED' end
           and h.request_id = d.decision_id and h.request_fingerprint = d.fingerprint
           and h.actor_kind = 'USER' and h.actor_id = d.actor_id and h.audit_event_id = d.decision_id
           and h.occurred_at = p.audit_occurred_at
           and p.audit_event_id = d.decision_id and p.audit_occurred_at = e.occurred_at
           and p.audit_state = 'RECORDED' and p.wake_state in ('BLOCKED', 'STAGED')
           and e.actor_kind = 'USER' and e.actor_id = d.actor_id and e.event_type = 'human.decision.recorded'
           and e.resource_type = 'human-task' and e.resource_id = d.task_id
           and e.attributes ->> 'oa.chain' = 'human' and e.attributes ->> 'oa.tenant' = t.tenant
           and e.attributes ->> 'oa.instance' = t.instance_id and e.attributes ->> 'human.outcome' = d.outcome
           and e.attributes ->> 'human.expected-version' = d.expected_version::text) then
        raise exception 'human decision, audit or wakeup is incomplete' using errcode = 'check_violation';
    end if;
    return null;
end $$;
create constraint trigger human_task_complete after insert or update on human.task
    deferrable initially deferred for each row execute function human.require_complete_decision();
create constraint trigger human_decision_complete after insert on human.decision
    deferrable initially deferred for each row execute function human.require_complete_decision();
create constraint trigger human_pending_complete after insert on human.pending
    deferrable initially deferred for each row execute function human.require_complete_decision();
create constraint trigger human_pending_update_complete after update on human.pending
    deferrable initially deferred for each row execute function human.require_complete_decision();

-- The wait, the instance and the due time must still hold when a decision commits, by the database clock: an audit
-- append or a slow commit can take longer than the time that was left.
create function human.decision_is_timely() returns trigger
    language plpgsql set search_path = pg_catalog, pg_temp as $$
begin
    if not exists (
        select 1 from task.instance i
          join inbox.delivery l on l.tenant = i.tenant and l.instance_id = i.id
          join human.task t on t.tenant = i.tenant and t.task_id = new.task_id and t.due_at > clock_timestamp()
         where i.tenant = new.tenant and i.id = new.instance_id and i.status in ('RUNNING', 'WAITING')
           and (i.wait_deadline is null or i.wait_deadline > clock_timestamp())
           and l.wait_key = new.wait_key and l.identity_digest = split_part(new.wait_key, '~', 2)
           and l.state = 'REGISTERED' and l.deadline > clock_timestamp()) then
        raise exception 'the human task or its registered wait is no longer active' using errcode = 'check_violation';
    end if;
    return null;
end $$;
create constraint trigger human_registered_wait_live after insert on human.decision
    deferrable initially deferred for each row execute function human.decision_is_timely();

create function human.staged_wake_is_live() returns trigger
    language plpgsql set search_path = pg_catalog, pg_temp as $$
begin
    if not exists (
        select 1 from human.pending p
          join inbox.task_claim k on k.tenant = new.tenant and k.instance_id = new.instance_id
                                 and k.task_digest = new.task_digest
          join inbox.delivery l on l.tenant = new.tenant and l.instance_id = new.instance_id
                               and l.wait_key = new.wait_key
          join task.instance i on i.tenant = new.tenant and i.id = new.instance_id
         where p.tenant = new.tenant and p.decision_id = new.decision_id and p.wake_state = 'STAGED'
           and k.state = 'ACTIVE' and k.owner = new.claim_owner and k.epoch = new.claim_epoch
           and k.expires_at > clock_timestamp()
           and l.state = 'REGISTERED' and l.deadline > clock_timestamp()
           and i.status = 'WAITING' and (i.wait_deadline is null or i.wait_deadline > clock_timestamp())) then
        raise exception 'human wake lost its task owner or wait' using errcode = 'check_violation';
    end if;
    return null;
end $$;
create constraint trigger human_staged_wake_live after insert on human.wake_stage
    deferrable initially deferred for each row execute function human.staged_wake_is_live();
