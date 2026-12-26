# WP-401 handoff: backup and restore

Status: implemented and author-checked. No independent review. WP-401 stays partial: nobody has agreed on objectives for RPO and RTO. The behaviour is in the [runbook](../../backup-and-restore.md), the decisions in [ADR 0044](../../adr/0044-treat-calls-as-uncertain-after-a-restore.md) and [ADR 0045](../../adr/0045-keep-the-heads-of-the-audit-chains-outside-of-the-database.md).

## Changed

- `V77_25`: `task.restore_point` (what the operator records) and `task.database_identity` (which databases the application has used).
- `RestoredDatabase` runs before the engine restores anything, and refuses a copy without a record.
- `JdbcEffectLedger.insert` marks new calls of restored workflows as possibly attempted, and counts the replay window from the begin of the lost time. This holds for calls, undo calls and the governed adapters. In the audit trail such a call has no `effect.dispatch` before `effect.outcome.unknown`, because this database did not send it.
- `ScheduledStarts` passes over the lost planned times.
- `AuditAnchors` keeps the last hash of each audit chain in files, and `ChainVerifier` compares with them and reads in pages.

## Tests

| Test | What it shows |
|---|---|
| `RestoreDrillTest` | A real dump of a working application, the loss of its database, the restore in a new one. What the services did is kept apart from the backup. No service does anything twice |
| `RestoredDatabaseTest` | When the application refuses a database, and that a record counts for one restore only |
| `RestoredEffectTest` | The replay window after a restore, calls that the backup knows, and workflows that begin later |
| `ScheduledWorkflowTest#timesThatARestoredDatabaseHasLostStartNothing` | Schedules |
| `AuditAnchorsTest`, `AuditApiTest` | A chain that was written again with correct hashes, and chains that lost events. The database alone calls them intact |

Without the change in the ledger the drill fails: the service that does not recognize keys is asked for the payment again. CI has the client programs of PostgreSQL 18 and a server 16. The drill was run with both versions of the programs, and found that `pg_restore` 18 cannot restore into a server 16 without a detour.

T18 is not marked as automated, because it asks for agreed objectives.

## Not tested

A failover to a real standby, a large database, several replicas during a restore, and managed PostgreSQL services, where `pg_control_system()` may not be allowed.
