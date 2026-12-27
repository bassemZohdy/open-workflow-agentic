# Backup and restore

Status: a runbook with two automated drills (WP-401, [ADR 0044](adr/0044-treat-calls-as-uncertain-after-a-restore.md)). Not done in a production environment. Nobody has agreed on objectives for RPO and RTO yet.

## 1. What has to be backed up

| What | Where | How |
|---|---|---|
| Workflows, their history, human tasks, events, effect ledger, audit trail, delegation grants | The PostgreSQL database, all schemas | Sections 2 and 3 |
| Workflow definitions, policies, approved calls, producers and schedules, other settings | The release and its configuration | Keep them with the release. A restored workflow goes on only with the definition it began with ([lifecycle, 9.21](lifecycle.md)) |
| Identity provider, secrets, called services | Outside the platform | Their own backups |

Back up the whole database at one point in time. Never restore single schemas or tables: a workflow, its ledger and its audit events belong together.

## 2. Which backup

| Way | What is lost at most | Use |
|---|---|---|
| Synchronous standby | Nothing that was committed, if the standby is intact | Loss of a server |
| Base backup and continuous archive of the write-ahead log | What was not archived yet: up to `archive_timeout`, and the time that the archive needs | Production. Also restores a moment before a mistake |
| `pg_dump` | Everything since the dump | Small installations and tests |

A standby copies mistakes too, so it does not replace the archive. Watch `pg_stat_archiver`: if archiving fails, the time that can be lost grows without a word. Keep the archive on another storage, encrypted, because it has the data of the workflows.

Use `pg_dump` and `pg_restore` of the server's version. `pg_restore` 17 or newer writes a setting (`transaction_timeout`) that a server 16 refuses.

## 3. Restore

1. **Stop all processes of the application**, also those that still use the old database, and make sure that nothing starts them again. An old process that goes on makes calls that the new database does not know.
2. **Restore the database**, for example with the last base backup, `restore_command` and `recovery.signal`, or with `pg_restore` in an empty database. A dump does not contain roles: on another server, create the [role of the application](../deploy/runtime-role.md) first, and apply its script again afterwards.
3. **Find out which time is lost.** `lost_from` is the moment that was restored: `recovery_target_time`, the time of the last transaction (`pg_last_xact_replay_timestamp()` before the end of the recovery, or in the log of the server), or the *begin* of the `pg_dump`. `lost_until` is when the last process stopped. If in doubt, take an earlier `lost_from` and a later `lost_until`.
4. **Record it, before the application starts:**

   ```sql
   insert into task.restore_point (lost_from, lost_until, note)
   values ('2026-12-26T10:00:00Z', '2026-12-26T10:04:30Z', 'server lost, restored from the archive');
   ```

   If nothing is lost, record the same time twice.
5. **Repeat what took rights away in the lost time**: revoked delegation grants, and cancelled workflows. The restored database shows them as valid or running.
6. **Find out which audit events are missing**, if their heads are kept outside of the database (`agentic.audit.anchor-directory`, [audit, section 4](audit.md)). Compare the latest file there with `select chain_id, max(seq) from audit.head_log group by chain_id`. Write the difference down, keep the directory, and set a new, empty one. With the old one the check reports the chains as broken for ever.
7. **Start the application**, with the release and otherwise the settings of before.
8. **Work through the calls with an unknown outcome** (section 4), and ask those who send events and start workflows to repeat what they sent in the lost time.

**The application checks step 4** when it starts. It keeps the identity of its database (`task.database_identity`).

| What it finds | What it does |
|---|---|
| Another database with the same rows, for example after `pg_restore`, with unfinished workflows and without a record | It does not start, and says what to record |
| The same database on another timeline, after a restore to a point in time or a failover to a standby | It starts, and warns in the log. A normal failover looks the same, so **here only the operator can know that something is lost** |
| The database user may not call `pg_control_system()` | It starts and warns that it notices nothing |

A copy for tests is another database too. Such a copy has real workflows that would call real services. Give it other addresses, or end its workflows first.

**A failover to an asynchronous standby** can lose the last transactions as well. Then the same steps are necessary: stop the application, record the time, start it.

## 4. What happens with the workflows

A restored workflow goes on where it was at `lost_from`. It may have gone further before the loss.

| | After the restore |
|---|---|
| Finished before the backup | Stays finished |
| Approved call (`agentic.effects.calls`), the service recognizes keys (`replay-window`) | It is made again with the same key, so the service does nothing twice. The window counts from `lost_from` |
| Approved call, the service does not, or the window is over | **It is not made.** It is listed with `effect.outcome.unknown`, also if it was never made before, because nobody can know that. The workflow waits until somebody has asked the service and [recorded the outcome](lifecycle.md#settle-a-call) ([alert](operations-observability.md#effect-unknown)) |
| Call that is not approved | It is made again. The application warns about such steps at each start |
| Human task that was decided in the lost time | It is open again, and has to be decided again |
| Event that was received in the lost time | The sender has to send it again. With the same ID it does no harm if it is known |
| Workflow that was started in the lost time | It is unknown (404), and **what it did cannot be recognized**. A repeated start gets other keys, and does everything again. Compare with the called services before you repeat such a start |
| Planned time of a schedule in the lost time | It starts nothing, for the same reason. The log names it. Start the workflow by hand if it is missing |
| Audit trail | Intact, but without the events of the lost time. The heads outside of the database show how many are missing (section 3, step 6) |

These rules hold for all workflows that began before the record of step 4, until their end. Workflows that begin later are not affected.

## 5. Drills

| Drill | What it does |
|---|---|
| `RestoreDrillTest` | Two application processes. The first one works while `pg_dump` runs, goes on, and is lost with its database. The backup is restored in a new database, and the second process goes on. Checks finished and waiting workflows, their history, a human decision, events, the audit chain, and what each service really did |
| `tools/pitr_drill.sh` | A PostgreSQL server of its own is lost while it is written to, and restored from a base backup and its archive. Prints what is lost and the times. Runs in CI with a small database |

**Measured** on one machine with 4 processors and local disk. This says little about a real installation, so do both drills there with real data and storage:

| | |
|---|---|
| Lost with `archive_timeout = 5s` | The last 2.2 and 3.1 seconds in two runs |
| Base backup of 3 GB | 4.3 s |
| Start of the restored server with some seconds of log | 0.2 s. Copying the base backup back comes on top, and replaying the log takes longer the older the base backup is |
| `pg_restore` of the drill's small database | 0.7 s |
| Start of the application until it takes requests | 14 s, in the test environment |

## 6. Open

- Objectives for RPO and RTO (product owner). Without them T18 is not complete.
- A drill with a large database and with several replicas.
- Archiving old audit chains ([audit, section 10](audit.md)).
