# ADR-0034: Start workflows at fixed times only from approved schedules

**Status:** Accepted by the owner on 2027-01-02; implemented

**Date:** 2026-12-25

**Owners:** WP-105 (lifecycle) with WP-109 (timers); uses [ADR 0013](0013-use-db-scheduler-for-time-based-triggers.md), [ADR 0019](0019-how-workflow-instances-are-started-queried-cancelled-and-resumed.md), [ADR 0032](0032-start-an-interrupted-workflow-again-only-if-the-engine-had-not-begun-it.md) and [ADR 0033](0033-start-one-workflow-per-approved-event-in-the-name-of-a-service.md)

## Context and observed evidence

Requirement M04 asks for starts by API, event and schedule that survive an outage, without a second outcome if a timer comes twice. Starts by schedule were missing.

A workflow definition can have a `schedule` of its own. An experiment in the application with the pinned versions showed:

1. The times in it (`every`, `cron`, `after`) are ignored. The extension brings a scheduler that does nothing, and there is no message.
2. An event in it (`on`) does start workflows, in memory only and past the registry (ADR 0033).

db-scheduler runs a job once per moment across replicas (ADR 0013). The extension does not tell the job which moment it was planned for, and it cannot add jobs while the application runs.

## Decision

1. **The deployment approves each schedule**: tenant, definition, version, owner, timetable, time zone and input. A definition cannot start itself. The application does not start with a definition that has a `schedule`.
2. **One planned time starts one workflow.** The idempotency key of the instance is made from the tenant, the name of the schedule and the planned time, and from nothing else. The timer may come late, twice or in several processes.
3. **One job looks for the times that have come**, every minute by default. The table `task.schedule` says for each schedule up to when that was done. The note is written after the start. After a crash in between the start is repeated, and the key makes it harmless.
4. **After an outage only the latest missed time starts a workflow.** The number of the others and the first of them are in the audit trail, in the log and in a counter.
5. **A new schedule counts from the first start of the application with it.** It does not make up for times before its approval.
6. **What cannot be started stays due.** Each check tries again, until a later time takes its place. Other schedules go on.
7. **The workflow runs in the name of a service** that the approval names, as with events. The history names `system:schedule` as the one who started it.
8. **Nobody else can use the keys that the platform makes.** A start over the API with such a key is refused.

## Consequences

- A workflow starts up to one check interval after its time. If it needs the planned time, the schedule passes it as a field of the input.
- The same schedule under a new name starts again: it is another schedule.
- Workflows of one schedule can overlap. The platform does not look whether the one before still runs.
- The entries are read at the start of the process, so a change needs a restart.
- A schedule whose definition is not deployed writes an error at every check until it is deployed or removed.
- Definitions that have a `schedule` have to be changed before an upgrade. Without that the application does not start. None of the shipped ones has one.

## Alternatives not taken

| Alternative | Why not |
|---|---|
| Install a scheduler in the engine, so that the `schedule` of a definition works | The definition would decide when it runs, and for whom. The engine starts such a workflow past the registry |
| Take the timetable from the definition and only approve it | Two places would have to agree. The same definition could not run at different times for different tenants |
| One db-scheduler job for each schedule | The extension cannot add jobs at run time and does not tell the planned time. A late job could not say which start it makes up for |
| Make up for every missed time | After a weekend, a schedule that comes every minute would start thousands of workflows at once. Most reports are only useful for the latest time |
| Leave out all missed times | A daily report would be missing without a word because the application was restarted at six |
| Note the time first and then start | A crash in between would lose the start |
| Tables for schedules and an API to change them | Nobody has asked for it yet. The approval belongs to the deployment, like those of producers and human steps |

## Open

For the product owner: confirm that only the latest missed time is made up for (rule 4), and that a definition with its own `schedule` keeps the application from starting (rule 1).

Not decided here: skipping a start while the workflow before still runs, a latest time for late starts, and calendars with holidays (requirement H14).
