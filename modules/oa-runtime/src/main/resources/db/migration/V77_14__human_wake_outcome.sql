-- WP-106: two changes to the rules for waking a workflow after a human decision (V77_12).
--
-- 1. The event now names the outcome, so that the workflow can tell an approval from a rejection. It is compared with
--    the retained decision here, as the rest of the event is.
-- 2. An instance can be RUNNING while one branch of a fork waits for a person: another branch goes on. Whether the wait
--    itself is still open is checked separately, by its registration and deadline.

create or replace function human.guard_pending() returns trigger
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
                    'decisionId', d.decision_id, 'outcome', d.outcome, 'taskId', d.task_id,
                    'waitDigest', split_part(w.wait_key, '~', 2)))
           and l.state = 'REGISTERED' and l.deadline > clock_timestamp()
           and l.identity_digest = split_part(w.wait_key, '~', 2)
           and i.status in ('RUNNING', 'WAITING') and (i.wait_deadline is null or i.wait_deadline > clock_timestamp())
           and k.state = 'ACTIVE' and k.owner = w.claim_owner and k.epoch = w.claim_epoch
           and k.expires_at > clock_timestamp()
           and t.status = 'COMPLETED' and t.instance_id = w.instance_id and t.wait_key = w.wait_key) then
        raise exception 'human wake is not an audited owned wait binding' using errcode = 'check_violation';
    end if;
    return new;
end $$;

create or replace function human.staged_wake_is_live() returns trigger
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
           and i.status in ('RUNNING', 'WAITING') and (i.wait_deadline is null or i.wait_deadline > clock_timestamp())) then
        raise exception 'human wake lost its task owner or wait' using errcode = 'check_violation';
    end if;
    return null;
end $$;
