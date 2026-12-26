# ADR-0044: Treat calls as uncertain after a restore

**Status:** Proposed; implemented

**Date:** 2026-12-26

**Owners:** WP-401 (backup and restore); extends [ADR 0036](0036-call-services-from-workflow-steps-through-the-effect-ledger.md)

## Context and observed evidence

The effect ledger prevents that a workflow makes a call twice, also after a crash. It is in the same database as the workflow. If a backup is restored, both go back to an earlier moment, and the ledger knows nothing of the calls since then. The workflow makes them again:

1. The key of a call depends only on the workflow and the step, so a service that recognizes keys does nothing twice.
2. A service that does not (`replay-window` zero) does. In a drill with a real dump and restore it was asked for a payment a second time.

A schedule has the same problem: the time that has started a workflow in the lost period starts another one, with other keys.

## Decision

1. **The operator records which time is lost** (`task.restore_point`, migration V77.25). Only they can know it.
2. **A new call of a workflow that began before the record counts as one that may have been made.** The existing rule for unknown outcomes then holds: the same key again within the replay window, otherwise a person decides. The window counts from the begin of the lost time. This holds until the end of the workflow, because it may have come to any step.
3. **Planned times in the lost period start nothing.**
4. **The application does not start on a copy of its database without such a record**, if there are unfinished workflows. It compares the identifier of the server and of the database with those it used last.
5. **On another timeline of the same database it only warns.** A failover to a standby and a restore to a point in time look the same.

## Consequences

- After a restore, people have to look up more calls than were really made: also a call that comes days later is uncertain if its service does not recognize keys.
- Workflows and events of the lost time are unknown. Nothing can prevent that a repeated start does everything again ([runbook, section 4](../backup-and-restore.md)).
- A restore to a point in time without a record is not noticed, except for a warning in the log.
- A copy for tests does not start by accident with the unfinished workflows of production.

## Alternatives not taken

| Alternative | Why not |
|---|---|
| Hold all workflows after a restore until somebody releases them | Most of them can go on safely, and somebody would have to check each |
| Keep the ledger in a second database | It would need two transactions for each call, and its own backup |
| Refuse to start on another timeline | Each failover of a managed database would stop the application |
| Compare the lost calls with the services automatically | Each service would need an operation for it. An adapter that has one can answer in `lookup` |
