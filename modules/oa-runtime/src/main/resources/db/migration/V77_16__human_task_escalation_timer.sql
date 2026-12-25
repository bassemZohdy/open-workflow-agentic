-- WP-109: the platform may give a human task to the next person on its escalation path when nobody decided it in time.
--
-- That time comes from the approved step and is kept with the task, like the other facts it was opened with. It counts from
-- the last change of the task, so everyone who gets the task has all of it. Nothing else is stored about the timer. The
-- history says when it began, so a restart, a late timer or two at once lead to the same result.

alter table human.task
    add column escalate_after_ms bigint null,
    add constraint human_task_escalate_after check (escalate_after_ms is null
        or escalate_after_ms between 1000 and 2592000000 and cardinality(escalation_path) > 0);

-- Only a person decides or takes a task; only the platform opens or expires one; both withdraw and escalate one.
alter table human.transition
    drop constraint human_transition_actor,
    add constraint human_transition_actor check (
        case when kind in ('OPENED', 'EXPIRED') then actor_kind = 'SERVICE'
             when kind in ('CANCELLED', 'ESCALATED') then true
             else actor_kind = 'USER' end);

-- As in V77_12, with the new fact among those that do not change.
create or replace function human.guard_task() returns trigger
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
           new.policy_id, new.policy_version, new.escalation_path, new.escalate_after_ms, new.created_at, new.due_at)
       is distinct from
       row(old.tenant, old.task_id, old.instance_id, old.wait_key, old.occurrence, old.title, old.instructions,
           old.initiator_kind, old.initiator_id, old.agent_kind, old.agent_id, old.risk_tier, old.separation,
           old.policy_id, old.policy_version, old.escalation_path, old.escalate_after_ms, old.created_at, old.due_at) then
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

-- As in V77_12, with the last rule.
create or replace function human.require_task_version() returns trigger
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
    if new.kind = 'ESCALATED' and new.actor_kind = 'SERVICE' and not exists (
        select 1 from human.task t
          join human.transition p on p.tenant = t.tenant and p.task_id = t.task_id and p.version = new.version - 1
         where t.tenant = new.tenant and t.task_id = new.task_id and t.due_at > clock_timestamp()
           and p.escalation_level < new.escalation_level
           and p.occurred_at + t.escalate_after_ms * interval '1 millisecond' <= clock_timestamp()) then
        raise exception 'the platform escalates a human task only after the approved time' using errcode = 'check_violation';
    end if;
    return null;
end $$;
