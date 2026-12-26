# WP-105 handoff: workflows start at fixed times

Status: implemented and author-checked. No independent review. WP-105 and WP-109 stay partial. The behaviour is described in
[lifecycle, 13](../../lifecycle.md), the reasons in
[ADR 0034](../../adr/0034-start-workflows-at-fixed-times-only-from-approved-schedules.md).

## Changed

- New package `runtime.schedule`. `Schedules` holds what the deployment has approved (`agentic.schedule.starts`), `Timetable` calculates the
  planned times, `ScheduledStarts` starts what is due, `ScheduleStore` notes up to when that was done, and `ScheduleJob` runs it every minute.
- Migration V77.18: table `task.schedule`, one row for each schedule. The application writes it, so the role that has the rights for `task` needs
  no others.
- `quarkus.db-scheduler.heartbeat-interval` is 5 seconds instead of 5 minutes. `ScheduleRestartTest` showed that a job whose process dies was
  blocked for 30 to 40 minutes. That held for every timed job, also for the sweep of the human tasks. All of them bear a second run at the
  same time: they lock what they change and look at it again, or only read.
- `DefinitionCheck` also refuses a definition that has a `schedule`, whichever kind.
- `POST /instances` refuses the keys that the platform makes itself. `InstanceService.isOwnKey` knows them.
- An entry of `agentic.events.starts` that cannot be used is named in the message, like one of the schedules.

## Questions that the tests answer

| Question | Where |
|---|---|
| Does a planned time start two workflows if it is looked at twice, late, or by another process with other settings? | `ScheduledStartsTest.aStartThatWasNotNotedIsNotRepeated`, `aChangedEntryDoesNotStartATimeAgain`, `aClockThatWasAheadHoldsNothingUpAndRepeatsNothing` |
| Is a start lost if the process stops? | `ScheduleRestartTest`: the process halts after the start and before the note. `LifecycleRecoveryIT` has each point of the start itself |
| What happens after days without the application? | `ScheduledStartsTest.afterAnOutageOnlyTheLatestTimeStartsAWorkflow`, `ScheduleRestartTest`, `ScheduledWorkflowTest.theLatestTimeThatWasMissedStartsOneWorkflow` |
| Does one schedule that fails hold up the others? | `ScheduledStartsTest.aScheduleThatFailsKeepsItsTimeAndDoesNotHoldUpOthers`, `ScheduledWorkflowTest.aMissingDefinitionHoldsUpNoOtherSchedule` |
| What about the days when the clock changes? | `TimetableTest`, for Berlin, New York and Lord Howe Island (half an hour) |
| Can a definition start itself? | `UnusableDefinitionsTest` |
| Can a caller take the place of a planned start? | `InstanceApiTest.aCallerCannotUseTheKeysOfThePlatform` |

## For operators

- Search your definitions for `schedule:` before the upgrade. The application does not start with one.
- The job starts the workflows of all schedules one after the other. The start waits for the first record of the engine, not for the steps.
- With several processes stop the old ones before an entry changes. Otherwise the old and the new version may each start the workflow for some of
  the times, never both for the same one.

11 faults were put into copies of the code, one in each. The tests of the application notice 9 of them. The two others are in the way a
changed schedule is forgotten; `ScheduleStoreTest` was added for them and notices both.

## Not done

- Skipping a time while the workflow before still runs, a latest time for a late start, calendars with holidays (H14, WP-405).
- A check at the start of the process that the definitions of all entries are deployed. The first planned time shows it, and the log has an error.
- Tests with two replicas. That one planned time has one workflow does not depend on their number, because the key is unique in the database.
