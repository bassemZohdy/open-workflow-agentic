# Changelog

## Unreleased

- **Changed:** the application no longer starts if a `call: http` step can change something in a service and nobody has decided what a crash may do with it. Approve the step with `agentic.effects.calls`, or list it in `agentic.effects.repeatable` if a repetition does no harm. With `agentic.effects.refuse-unapproved=false` there is only a warning, as before. ([Lifecycle 9.18](docs/lifecycle.md))
- Dependabot proposes updates of the dependencies each week.

## 0.1.0

- The project has a licence: [Apache-2.0](LICENSE).
- **Changed:** the content of an event that a step has used is removed 30 days after the end of its workflow. Until now it stayed for good. Set `agentic.inbox.used-retention` to another time, or to nothing to keep it. ([Lifecycle, 12](docs/lifecycle.md), WP-107)
- Releases can be made: `tools/package_release.py` builds the archive, the list of components (SBOM) and the checksums, and the workflow `release` prepares a draft. ([Releases](docs/releases/README.md), WP-307)
- Fix: an approved service call is no longer sent if its workflow was cancelled while the call was being recorded. Before, the service could still charge or ship something after the cancellation was confirmed. The ledger now shows such a call as not done. ([Lifecycle, 9.18](docs/lifecycle.md), WP-108)
- **Changed:** all dependencies are on the newest versions that fit together: Quarkus 3.40.2, Quarkus Flow 1.5.1, Quarkus LangChain4j 1.15.1, LangGraph4j 1.9.17, db-scheduler 0.0.4, Cedar 4.11.0, and the build plugins, test libraries and CI actions. Flow now starts restored workflows itself, which would skip the checks of the reconciler. So `quarkus.flow.persistence.auto-restore` has to be `false`, and the application does not start otherwise. To skip the process tests in a build, `-DskipITs` is needed next to `-DskipTests`. No migration. What is left to do is in [TODO.md](TODO.md), WP-402. ([ADR 0019](docs/adr/0019-how-workflow-instances-are-started-queried-cancelled-and-resumed.md))
- New check before a release: `tools/try_rolling_release.py` replaces two replicas of an earlier version by the present one, one after the other, while 21 workflows run, and checks that they complete and that no service call is made twice without need. ([Lifecycle, 9.22](docs/lifecycle.md), WP-302, WP-109)
- Fix: a release without the approval of a service call no longer makes a running workflow repeat an interrupted call without its key. Before, the service could do the same thing twice, such as charge a customer. The workflow is now held until the approval is back, and the log names the step. To withdraw an approval, set `replay-window=PT0S`. Migration `V77_30`; apply `deploy/sql/runtime-role-grants.sql` again. ([ADR 0048](docs/adr/0048-continue-a-workflow-only-with-the-approvals-of-its-calls.md), [lifecycle, 9.21](docs/lifecycle.md), WP-302, WP-108)
- Fix: with tracing on, each stop of the process took five seconds longer than needed. The traces and both dashboards were tried with a real collector, Prometheus and Grafana. The legends of the workflow dashboard now show every outcome; before, `unknown` was cut off. ([operations](docs/operations-observability.md), WP-112)
- Fix: the time limit of a step no longer begins again after each restart. With a release every day, "ask again after two days" never happened. A limit of more than a minute now keeps its end, for steps, groups and all attempts of a `try` together. After a restart a step still gets at least a minute, so that an interrupted call can be made again; one that only waits ends at its time. Shorter limits begin again as before. Migration `V77_29`. ([lifecycle, 9.16](docs/lifecycle.md), WP-109)
- Fix: a `wait` step no longer begins again after each restart. With a release every day, a wait of two days never ended. Its end is recorded now, and only the rest is left. A workflow is also no longer cancelled during a `wait` of more than 24 hours: the limit for waits (`agentic.reconciler.wait-deadline`) counts from the end of the step. Operators see the end in `progress`. Migration `V77_28`. (WP-109)
- Fix: a normal stop of the process, as in each release, no longer makes workflows fail that wait for a service. The engine cut their calls and recorded that as failures; only a crash was safe. Now running calls have ten seconds for their answers (`agentic.lifecycle.stop-patience`), and the next process makes the others again. ([lifecycle, 9.23](docs/lifecycle.md), WP-109, WP-302)
- Fix: a pool without a free connection no longer ends the work of a process. Starts and the calls of services each had a limit, but the limits did not know of each other, so together they could take all connections of a small pool. A checkpoint then failed after five seconds, and the process did no more work until somebody restarted it. Now a quarter of the connections stays free, and a checkpoint waits for up to 15 seconds. This also covers a short outage of the database. A new alert and a panel show when work waits for connections. (WP-109)
- Fix: the next attempt of a step no longer begins up to a millisecond before its time. (WP-109)
- Operators can settle a service call whose outcome nobody knows: `POST /operations/instances/{id}/calls/settle` records that it was done or not done, and a workflow that waits for that goes on. Until now it waited until it was cancelled, because there was no way to record the outcome. It also works after the workflow has ended, and for calls that a service refused to undo, once somebody has undone them by hand. `unresolvedCalls` in the operator view now shows the key of each call, and calls that a process did not finish before their workflow ended. It needs `oa.recover` and a verified token. Migration `V77_27`; apply `deploy/sql/runtime-role-grants.sql` again if you use the restricted role. ([lifecycle, 11.3](docs/lifecycle.md#settle-a-call), [ADR 0047](docs/adr/0047-let-operators-settle-the-calls-that-nobody-knows-the-outcome-of.md), WP-108)

- **No HTTP resource runs without a caller (WP-103).** Until now each resource had to ask for its caller, and only a test looked whether it did. A filter does it now for all of them, before the body is read. So a request without a valid token always gets 401, also if its body is malformed (before: 400). A second test sends a correct request to every route with a token that has no rights. `/q/health` and `/q/metrics` stay open to whoever reaches the port; see `docs/identity.md`, section 2.

- Thousands of waiting workflows no longer cost much. With 10,000 of them, an idle process uses about 6% of one CPU. Each pass of the reconciler opened about five transactions for every waiting workflow, and now asks the database only about those that differ from the engine. After a crash it resumes three workflows at the same time (`agentic.reconciler.parallel-repairs`), about 100 instead of 50 in a second, and clients that keep starting workflows no longer keep the old ones from going on. A new process answers after about ten seconds more than its own start, however many workflows there are, and restores the rest afterwards (`agentic.reconciler.restore-before-start`); before, it answered nobody until all were restored, and a platform could end it again and again. A refused request (503) is logged in one line instead of an error with a stack trace. ([Capacity and tuning](docs/capacity.md), WP-405)
- The application can run with a database role that does not own its tables. It can add audit events and records but not change or remove them, and of a workflow it can change only the state. Until now it had to be the owner, which can switch these rules off. A separate step migrates, `deploy/sql/runtime-role-grants.sql` has all rights, and with `agentic.database.require-restricted-role=true` the application does not start with more; otherwise it logs a warning. Migration `V77_26` creates the tables of the workflow engine, which Hibernate now only checks. ([Guide](deploy/runtime-role.md), [ADR 0046](docs/adr/0046-run-the-application-without-the-rights-of-the-owner.md), WP-304)
- Fix: a step that collects events until a last one comes no longer waits forever. If the last event came in the moment in which the step took others, it could count as one of these, and nothing ended the collection. ([ADR 0041](docs/adr/0041-collect-events-until-another-one-comes.md), WP-107)
- Fix: after the loss of a copy, the others could stand still for up to five minutes. The lost copy can leave a lock in the database, and only the reconciler of another copy released it. If that reconciler already waited for the lock itself, nothing went on, and if the lock was that of the audit chain, no copy confirmed anything. The thread that renews the lease now releases such locks, too. ([lifecycle, 9.22](docs/lifecycle.md), WP-109)
- Fix: while a new release replaces the old one, a copy of the old one no longer gives up a workflow that it does not know. If the copy that accepted the start crashed, the old one tried it three times and marked it as failed. Now it waits for a copy that has the version. A test replaces two copies one after the other. ([lifecycle, 9.21](docs/lifecycle.md), WP-302)
- Fix: when very many workflows reach their time limit together, they all end at once. Each pass looked at 100 of them, and the next one came 30 seconds later, so with 3,000 the last ones ended 15 minutes late. The same held for interrupted starts and for cancellations. A pass now goes through all of them, for at most a quarter of the interval, and the next one goes on where it stopped. ([lifecycle, 9.5](docs/lifecycle.md), WP-109)
- Fix: with several copies, events reach waiting workflows in time also when there are many. A copy looks for events that another one received, and then pauses for ten times as long as that took. The work on what it had found counted too, so with 400 events the pauses were 17 to 19 seconds instead of 2. Each copy also serves up to 4 workflows at a time now, no longer one. A test with two copies and 400 events, of which one is lost meanwhile, checks that each event is used once. (WP-107)
- Audit events that wait at the same time share a transaction. All copies append to one chain, one after the other, so the time of one transaction limited the whole platform. With 16 threads on one machine it stores about 4,600 events per second instead of 860. An append still returns only after its commit. ([audit, section 3](docs/audit.md), WP-111, WP-110)
- With `agentic.audit.anchor-directory`, each scheduled check of the audit trail keeps the last hash of every chain in a file outside of the database, and compares the chains with it. It then notices events that were written again together with their recorded hash, and events that a restore has lost. The check reads long chains in pages, and an alert tells of broken chains. ([audit, section 4](docs/audit.md), [ADR 0045](docs/adr/0045-keep-the-heads-of-the-audit-chains-outside-of-the-database.md), WP-401, WP-111)
- After a restored backup, workflows do not repeat calls that the backup knows nothing of. The operator records which time is lost. In that case a call is made again only if its service recognizes the key; for all others a person decides. Schedules do not start the workflows of the lost time again. The application does not start on a restored copy with unfinished workflows until the record is there. New runbook and two drills. Migration `V77_25`. ([backup and restore](docs/backup-and-restore.md), [ADR 0044](docs/adr/0044-treat-calls-as-uncertain-after-a-restore.md), WP-401, M08)
- **Changed:** a `listen` with `foreach` now always fails when it begins to wait, also for events that no approved producer sends. The engine ran the steps for several events at the same time, and a workflow whose step failed there never ended. Use a loop around the `listen`, which takes the events one by one and survives a crash. ([ADR 0043](docs/adr/0043-handle-events-one-by-one-with-a-loop.md), WP-107)
- With several copies, the workflows of a copy that silently loses its connection to the database can go on elsewhere. Its locks stayed in the database until the server noticed the loss, which can take hours. The sessions now have the name of their process, and the others end them. All copies need the same database user. A process that cannot record answers no longer goes on calling services. ([ADR 0042](docs/adr/0042-only-the-process-that-holds-a-workflow-goes-on-with-it.md), WP-109, WP-110)
- Several copies of the application can run on one database (`agentic.reconciler.multi-replica=true` in all of them). If one is lost, another one goes on with its workflows, after about a minute with the default `agentic.replicas.lease`. A process that was only paused can store nothing for workflows that it has lost. With one copy, a new process replaces an old one that still runs. Stop all processes of an older version first. Migration `V77_24`. ([ADR 0042](docs/adr/0042-only-the-process-that-holds-a-workflow-goes-on-with-it.md), WP-109, T12)
- A step can collect the events of approved producers until another event comes or a condition holds (`listen` to `any` with `until`), up to 128. The collection survives a crash and the time limit of a run. ([ADR 0041](docs/adr/0041-collect-events-until-another-one-comes.md), WP-107)
- A workflow step can undo what an earlier service call did, for example pay money back (`agentic.effects.calls.<name>.undoes`). It is sent only if the earlier call was done, and once, also after a crash. If the service refuses, the earlier call still counts as done; an alert and the new `unresolvedCalls` in `GET /operations/instances/{id}` show that somebody has to act. This completes the scenario T13 for one replica. ([ADR 0040](docs/adr/0040-undo-a-call-with-a-step-of-the-workflow.md), WP-107, WP-108, M06)
- With the new setting `agentic.inbox.used-retention`, the retention sweep of the inbox also removes the content of events that steps have used, so long after the end of their workflow. Without it, nothing changes. (WP-107)
- Operators with `oa.recover` can set aside a received event that no step has used, so that no step takes it later. The inspection shows who did it and why. Migration `V77_23`. (WP-107)
- Add an alert for workflows that should run and are not in the engine, for example because a release has changed their definition. Until now only the log told. The metric is `agentic_workflows_absent`. It does not work with several replicas. (WP-112, WP-302)

- Fix: after a crash during an operator's request its `Idempotency-Key` can be used again. Until now each repeat was refused with 409 for ever. Now a repeat runs the operation again once five minutes are over, and does nothing twice. (WP-105, M04)

- Show operators where a workflow is. `GET /operations/instances/{id}` now has `progress`: the latest finished steps, the step after each, and what is still open, such as a human task, a service call with an unknown outcome or the pause before the next attempt. It shows no data of the workflow. (WP-105, M16, M28)

- Continue a workflow only with the definition it began with. If a release has other content under the same version, the running workflows of this version are held and reported, and go on when the former content is deployed again. Until now they went on with the new steps, and nobody was told. (WP-302, M09, ADR 0039, migration V77_22)

- Give all log lines about one workflow its ID as a field, and the step if there is one. Until now many named it in their text only, so a log system could not find them by it. (WP-112)

- Fix: a step no longer fails now and then although its service answered correctly. The JSON reader of Quarkus uses the context of the request while another thread clears it, and failed if that happened at the wrong moment. The platform now reads JSON answers itself. (WP-110, M07)

- Fix: the metrics about service calls belong to the running application. If a process ran several applications one after the other, as the tests do, they still watched the first one, and disappeared once that was gone. (WP-112)

- Show operators which received events no step has used. `GET /operations/instances/{id}` now has `events`, with the step, type, source, ID and times of each, but not the content. (WP-107)

- Add alerts and a dashboard for workflows: refused starts, failing services, effects with an unknown outcome, schedules that did not start their workflow, and events that a step cannot read. The counters now exist from the start of a process, because Prometheus did not notice the first event of a new counter. (WP-112)

- Tests: give each copy of Cedar's native library enough room. One process, as CI runs the tests, had reached the limit of about 22 application setups, and the next one could not decide anything.

- Fix: the reconciler reports all agent runs without a live process. Each pass began with the same first page, so with more than 100 of them the others were never reported. (WP-109)

- Log the start and the end of each workflow and its failed steps, with the instance, the step, the kind of error and the correlation ID. Until now a failed workflow was logged without saying which one, and with the text of the error, which can contain data. That text is now logged at DEBUG only. `QUARKUS_LOG_CONSOLE_JSON_ENABLED=true` turns on JSON lines for log systems. (WP-112, M16)

- Fix: work that goes on after a time limit uses the class loader of the application. With a wrong one, the first HTTP call of a process could make all later ones fail until a restart. (WP-109)

- Trace workflows. With tracing on, the start, each step and the whole run of a workflow form one trace, also if another process goes on with it after a crash. The spans carry the instance, the place in the definition and the correlation ID, but no data of the workflow. Named services can continue the trace (`agentic.calls.send-traceparent-to`). Tracing stays off by default. (WP-112, M16, migration V77_21)

- A check of the schedules no longer overwrites a note that has changed since the check read it. No planned time was lost by that, but a test that changed the note at that moment failed. (WP-109)

- Limit the requests of one caller to 100 a second and those of one tenant to 300, with bursts of five seconds' worth. Above that the answer is 429 with `Retry-After`, and nothing has happened. `agentic.requests.*` changes the limits, and 0 turns one off. Clients that send more, for example event producers, need a higher limit. (WP-110, ADR 0038)

- Give a failing service time to recover. After five failures in a row (no answer, or the status 429, 502, 503 or 504) one process makes one call at a time to it, and more again with each good answer. If the service sends `Retry-After`, it gets no call for that time, but for at most five minutes. No call fails because of this; it only waits longer. `agentic.calls.slowed.services` counts these services. (WP-110, M07)

- Create the engine's HTTP client at the start of the application. The first service calls did it, and when two came at the same time, one could fail together with its workflow. (WP-110, M07)

- Recover from a database outage. A process that lost a checkpoint has to be replaced, but only its readiness check said so. Now its liveness check fails as soon as the database works again, so that a platform restarts it, and not before. A database that is silent no longer blocks a process for good: a login may take 10 seconds and an answer 5 minutes. Requests get 503 instead of 500 while the database cannot be reached. Tests stop the process and the database while many workflows run: all of them complete. (WP-110, M07)

- Keep the application working when a service does not answer or more work comes than it can do. Until now each running call occupied a thread, so about 200 workflows that waited for one silent service stopped the whole process, and only a restart helped. Now one process makes at most 20 calls to one service and 100 in all at the same time (`agentic.calls`), the others wait without a thread, and while 1,000 wait, new starts get 503. A call ends after five minutes without an answer; a service that takes longer needs a higher `quarkus.flow.http.client.read-timeout`. See [docs/lifecycle.md](docs/lifecycle.md), section 9.19, and [ADR 0037](docs/adr/0037-bound-the-calls-to-each-service-and-let-the-others-wait.md).

- Accept service answers without content and with text. A `call: http` step failed when its service answered with 204, although the service had done its work, and a `retry` let it do that again. The result of such a step is now `null`, and that of a text answer the text.

- Let workflow steps call services without repeating an effect. The deployment approves single `call: http` steps (`agentic.effects.calls`) whose service recognizes a repeated request by a key. The platform records the call before it is made, sends the same key again after a crash, a lost answer or a retry, and otherwise goes on with the stored answer. If the outcome is not known and the service gives no guarantee, the step waits instead of guessing. No step is approved by default; at the start the log names those that can change something. Migration V77.20 adds the table `effect.reply`. See [docs/lifecycle.md](docs/lifecycle.md), section 9.18, and [ADR 0036](docs/adr/0036-call-services-from-workflow-steps-through-the-effect-ledger.md).

- Keep a handled failure after a restart. If the process stopped while a workflow handled a failure in a `catch`, the failed step ran again, and if it succeeded then, the workflow went on as if nothing had failed. The failure is now recorded before its handling begins, and the time of the next attempt before the delay, so `retry` counts all attempts and waits only for the rest of the delay. A `catch` without `as` can use `$error`, as the DSL says. New table `task.handled_failure` (V77.19). See [docs/lifecycle.md](docs/lifecycle.md), section 9.13, and [ADR 0035](docs/adr/0035-record-a-failure-before-the-workflow-handles-it.md).

- Start the next `catch` with the right input after a restart. If the process stopped during a repeated attempt and that attempt failed too, the `catch` began with the input of the `try` instead of the output of the `catch` before.

- Give identical requests for a human task the same answer, also if they come at the same moment. Until now one of two identical decisions could be refused with "the task is already COMPLETED". The decision was recorded once in any case.

- Enforce the time limit of a whole workflow, the `timeout` at the top of a definition. The engine ignores it, so such a workflow could run for any time. Now its deadline is stored with the instance, and the reconciler cancels it after that, also after a restart. Existing definitions that have such a limit are affected. The limit has to be a fixed time, otherwise the application does not start. See [docs/lifecycle.md](docs/lifecycle.md), section 9.17.

- Start workflows at fixed times. The deployment names the definition, the version, the timetable with its time zone, the input and the service in whose name the workflow runs (`agentic.schedule.starts`). Each planned time starts one workflow, also after a crash and with several processes. After an outage only the latest missed time does, and the audit trail names the others. No schedule is approved by default. Migration V77.18 adds the table `task.schedule`. See [docs/lifecycle.md](docs/lifecycle.md), section 13.

- Run a timed job again within a minute of a crash. If a process died while it ran one, this job was blocked for 30 to 40 minutes, also for the other processes. That held for the sweep that closes and escalates human tasks, the expiry of grants, the clean-up of the event inbox and the check of the audit chains. `quarkus.db-scheduler.heartbeat-interval` is now 5 seconds.

- Do not start with a workflow definition that has its own `schedule`. The engine ignored the times in it without a message, and an event in it started workflows past the registry, without owner, policy decision or audit. Approve the times or events in the settings instead.

- Refuse a start over the API with a key that only the platform makes (`event-`, `retry-` or `schedule-` and 64 hexadecimal digits), with 400. With such a key somebody could take the place of a start that was still to come.

- Let a step that ends after its time limit change nothing. If a service answered too late, its answer still counted: it could change the context of the workflow, and after a restart the workflow went on behind the step instead of in the `catch`. If the workflow had already ended, the late answer stopped all workflows of the process until a restart. Now a late result has no effect in the workflow, and the log names the step. See [docs/lifecycle.md](docs/lifecycle.md), section 9.16.

- Keep time limits exact while the database is slow. After a time limit or the delay of a retry, the engine went on in the only timer thread of the JVM. Until the next checkpoint was stored, no other time limit in the process could end.

- Do not let one failing service block the calls of all workflows. The HTTP client had one circuit breaker for all calls. When 10 of 20 had failed, it refused every call for 5 seconds, also to services that worked, and a workflow definition could not handle that. It is now off. `quarkus.flow.http.client.resilience.circuit-breaker.enabled=true` brings it back. See [docs/lifecycle.md](docs/lifecycle.md), section 9.8.

- Do not start with a workflow definition that cannot be used. The application now loads every definition first and otherwise stops with a message that names each such definition and the reason. Before, it only logged a warning and served the others, although the documentation said that it does not start: a start of this workflow got 422, and after a restart its running workflows were not restored.

- Do not start the steps of a group after its time limit. When a `do`, `for`, `fork` or `try` ran out of time and the workflow went on, the remaining steps inside it still ran, and after a retry the steps of two attempts could run at the same time. Now they do not start. A step that has already begun is not stopped. See [docs/lifecycle.md](docs/lifecycle.md), section 9.16.

- Check the authority also before a step runs again in a later attempt of a `try`, if `agentic.identity.task-guard` is on. Before, such a step was only checked after it had run.

- Let events start workflows. An approved producer sends the event to `POST /events` with the scope `oa.events.start`, and its data becomes the input. The deployment names the definition, the version and the service in whose name the workflow runs (`agentic.events.starts`). One event starts one workflow, however often it is sent, also after a crash. Nothing is approved by default. A deployment with its own event policy needs a rule for these starts. See [docs/lifecycle.md](docs/lifecycle.md), section 12.6.

- Refuse a start whose input has a number that is out of range, such as `1e999`, with 400. Before, it was stored as the text "Infinity", which the workflow would have found after a restart.

- Start a workflow again if a crash interrupted its start. If the process stopped after the workflow had got its engine id and before the engine had stored it, the workflow ended as `FAILED` after three attempts, or its row stayed `RUNNING` for ever. The registry now shows that none of its steps has run, and the reconciler starts it again under the same id. Every repeated start counts towards `agentic.reconciler.start-max-attempts`. This holds for one replica and for workflows that this version has started. Migration V77.17 adds `task.instance.engine_start`. See [docs/lifecycle.md](docs/lifecycle.md), section 9.15.

- Escalate human tasks by timer. A step that is approved with `escalate-after` gives its task to the next person on the escalation path when nobody has decided it for that long. Everyone who gets the task has the whole time, also if the application was down meanwhile. The task shows the time as `escalatesAt`. Nobody is notified. Without the setting only people escalate, as before. Migration V77.16. See [docs/human-tasks.md](docs/human-tasks.md).

- Let running workflows go on with external events. A `listen` for the event types of an approved producer now gets its events from the inbox, once each, also after a crash. Producers address the step by its name: `POST /instances/{id}/events/{step}`. This works for steps that listen to one, any or all of several events, in loops, parallel branches and retries. Steps that listen with `foreach` or `until`, or to several events of one type at once, fail when they begin to wait. Before, events were only stored. New setting: `agentic.events.delivery-interval`.

- Answer the listens of a definition only from the inbox once a producer is approved for it and the event type. Events that are published to the engine itself no longer reach these steps.

- Refuse events for workflows that can no longer use them. A new event for a workflow that has ended, is being cancelled or is past its deadline gets 410 instead of 202 and is not stored.

- Do not lose an event or a decision when the time limit of its step passes during the checkpoint. The checkpoint is rolled back, and the next run of the step gets the event. Before, the workflow could take the way of the timeout although the answer counted as used.

- Store larger values of a workflow without the pool warning "Closing 1 open connection(s) prior to commit".

- Give every workflow its end, also after a crash. If the process stopped while a workflow ended, its registry row could stay `CANCEL_REQUESTED` or `RUNNING` for ever. A cancellation was also refused after a restart until the workflow went on. Now the end is recorded with the deletion of the engine's records, and a cancelled workflow that has not gone on yet ends without running a step. This holds for one replica. Migration V77.15 adds `task.instance.engine_end`. Stop the old version before starting this one, because it does not record ends.

- Continue with the other workflows if the repair of one fails. Before, the reconciler stopped at the first failing repair in every pass.

- Let running workflows ask people. A `listen` for the event `io.openworkflow.human.decision.v1` at an approved step now opens its human task by itself. An approval continues the workflow once. A rejection stops the workflow, or is an answer like an approval if the step says `on-rejection=CONTINUE`. This also holds after a crash, in parallel branches, and when a step asks again. Migration V77.14 lets the database check what continues a workflow. New settings: `agentic.human.steps.<name>.on-rejection` and `agentic.human.wake-interval`.

- Refuse to start with a definition that filters human decisions by anything but their type and source.

- Store a value once when a step exports its own output as the context, and when parallel steps with the same value end at the same time. Before, both could fail a checkpoint, which stopped every workflow of the process until a restart. A workflow with such an export did so every time it ran.

- Restore workflows that repeat steps after a restart: loops, retries, called functions and jumps back to an earlier step, also with parallel branches. Before, one such workflow stopped the restore of all workflows after it. A workflow that cannot be restored is now logged and left out. Migration V77.13 records where each step belongs.

- Record a retried step that completed. Before, the first successful retry stopped every workflow of the process until a restart.

- Hold only the cancelled workflow when a cancellation meets the checkpoint of its event or decision. Before, that stopped every workflow of the process until a restart.

- Slow down instead of stopping the process when many workflows consume an event at the same time, and let a workflow continue on its engine's threads instead of the acknowledgement threads.

- Add human tasks: people claim, assign, delegate, reassign, escalate, withdraw, approve and reject them under `/human-tasks`. Every change needs a verified person, their scope and the access policy, commits together with its history row and audit event, and can be repeated safely. Whoever started the work or did it for them cannot approve it (T02). Migration V77.12 adds the schema `human`. Workflows neither open tasks by themselves nor continue after a decision yet.

- Replace the isolated human-decision prototypes and their test-only schema with that service; the wake-up components now use the applied schema.

- Refuse NUL characters in human decisions, which PostgreSQL cannot store.

- Keep new local Flow listeners reachable when the last old listener is removed concurrently.

- Verify injected Flow URI handling and raw-input schemas through actual loopback HTTP, retaining the raw unknown-format fallback and checked-import refusal as separate facts.

- Verify retained research outcomes across worker crashes without repeating graph or model execution.

- Correct project status and portability evidence claims against the checked repository tree.

- Keep the inbox engine-mismatch fixture unique across repeated test runs on the same database.

- Remove the ignored Flow input-validation configuration switch; retain the application validation proof gate.

- Retain and revalidate terminal research checkpoint associations before governed result release.

- Connect the audited execution root to reserved research-graph nodes and tracked graph termination.

- Retain governed execution contexts and capacity through managed asynchronous termination.

- Compose the audited execution root with live task, identity, policy and workflow-owner checks.

- Enforce fresh-entry transaction and attribution when retaining resource-entry audit sources.

- Add opt-in atomic resource-entry audit sources and central receipt checks before callbacks.

- Verify audited resource effects against a retained task allocation and database-backed tool budget.

- Provide and test read-only resource provenance grants for manual effect recovery.

- Revalidate resource-scoped effect provenance during manual resolution and replay.

- Provide and test least-privilege scope-key grants for the legacy effect guard.

- Refuse legacy execution or compensation of an audited scoped effect.

- Gate resource-scoped compensation on retained central audit history.

- Serialize manual effect decisions with automatic execution using the same bounded per-effect lock.

- Verify process-loss recovery of resource-scoped audited effects.

- Exercise the audited governed effect path against a pinned OpenAPI HTTP target.

- Enable explicit audited effect composition through the governed tool gateway.

- Add explicit resource-scoped central-audit gating to controlled tool effects.

- Verify and deliver retained audit history for governed resource effects.

- Preserve governed tool effect keys while binding their retained audit provenance to the resource call.

- Bound concurrent manual-effect authorization checks even when a dependency ignores cancellation.

- Exercise human-wake discovery across application-process restarts without passing decision IDs.

- Add bounded tenant-scoped discovery of retained human decisions for recovery.

- Reconstruct verified retained human-wake data for explicit recovery.

- Retain and verify complete wait profiles for recovery without extending existing deadlines.

- Capture and revoke targeted human-wake SDK listeners for explicitly composed recovery.

- Verify human-wake recovery after the reservation owner exits before the callback.

- Add an explicitly composed, task-fenced targeted human-wake dispatcher.

- Document and test restricted checkpoint-audit database grants.

- Retain one audit identity across concurrent owned checkpoint acknowledgements, crashes and recovery.

- Avoid repeating acknowledgement audits when an owned checkpoint receipt was already acknowledged.

- Verify human-wake checkpoint recovery after an abrupt application-process exit.

- Commit checkpoint-recovery audits and acknowledgements atomically, including after a recovery-process crash.

- Exercise human-wake checkpoint acknowledgement and retry in separate recovery processes.

- Mask author-chosen object names in workflow source validation and runtime-capability diagnostic paths.

- Link authenticated agent requests to research graph tracing, with inbound traceparent acceptance disabled by default.

- Trace governed research graph nodes while preserving deadline, budget, and mandatory audit checks around telemetry.

- Allow explicit governed tool tracing, carrying span context across isolated workers without baggage or caller thread-local values.

- Propagate W3C traceparent on governed HTTP effects and lookups without forwarding tracing baggage or vendor state.

- Trace governed model-call attempts with bounded, non-sensitive outcome attributes, preserving approval checks and research-graph trace context across node execution.

- Allow the experimental workflow-owner coordinator to renew independent owners concurrently with a bounded worker pool.

- Keep a cancellation request pending when a cause-free engine status poll reports a fault; a later cancellation or observed genuine fault can still resolve it.

- Track a database-maintained authority revision to reject stale holds and renewals even after same-grant rebinding.

- Refuse a changed or disappearing delegated authority even when ungoverned workflows are allowed.

- Prevent a delayed refusal for an old grant from placing a different replacement grant on hold.

- Refuse asynchronous task work or results when its instance authority changes during token exchange or task execution.

- Prevent concurrent adapter starts of the same pending Flow instance and retain uncertain start claims without blocking unrelated starts.

- Characterize the pinned SDK's shared-event delivery failure when an earlier subscriber throws; durable per-recipient recovery remains open.

- Release HTTP lookup capacity after fully consuming a bounded response, while keeping unfinished lookups quarantined.

- Select optional effect lookup operations from the same pinned OpenAPI document, checking the GET, idempotency header, security and documented confirmation statuses.

- Add an opt-in, same-origin authoritative lookup for HTTP effect recovery, preserving unknown outcomes and refusing output after authority loss.

- Allow explicitly documented service-contract rejection statuses to be retained as failed effects without retry; unselected statuses remain unknown.

- Support bounded, declared string query parameters for pinned OpenAPI effects, tied to the same durable occurrence as the path and body.

- Support bounded string path parameters in pinned OpenAPI effect registrations, binding the resolved path and JSON body to the governed occurrence.

- Require a declared supported OpenAPI bearer or OAuth2 security scheme, matching OAuth operation scopes to pinned credentials; real token verification and production approval remain separate.

- Support bounded local OpenAPI request-body and response references in the governed effect selector, and verify a ledger-backed loopback request and retry.

- Resolve bounded, acyclic local component schemas in the pinned OpenAPI effect selector; reject remote and recursive references.

- Add an opt-in, digest-pinned OpenAPI JSON POST selector for governed effect registrations, with a trusted origin and schema validation; production approval and identity integration remain open.

- Preserve unknown effect outcomes for reconciliation and propagate lost-authority refusals without replaying a refused lookup.

- Refuse governed model calls when the provider cannot prove it is configured for the approved model; model aliases require a trusted mapping.

- Withhold model gateway output if the approved context changes or becomes unavailable while cost is calculated.

- Recheck the approved model context around research graph provider calls, withholding answers when the context changes; live identity and durable reservations remain separate gates.

- Provide a tested, opt-in budget-table grant template separating allocator insertion from executor consumption; deployed identities and datasource wiring remain open.

- Prepare atomic node-budget creation with new opt-in resource-task allocations; V78 and the production approval path remain unactivated.

- Enforce pre-registered research-agent node attempts and deadlines in PostgreSQL across retries and concurrent runtimes; unregistered tasks refuse until a trusted start producer is wired. Token, cost, tool-call accounting and exhaustion escalation remain open.

- Withhold agent-node results when their wall-clock limit expires during the node action or its completion audit.

- Add opt-in multi-replica handling for recorded starts and overdue instances whose engine is not local, preserving the unconfirmed start or cancellation until an engine reports its outcome.

- Recheck each restored instance's wait and lifetime deadlines after recovery preparation, even when bounded expiry scans have not reached it.

- Recheck event-producer authority after policy/audit, inside the receipt transaction and before returning its result; expiry before the final transaction check rolls the receipt back.

- Share the process-local coordination budget between workflow starts and lifecycle repairs, so competing advisory locks do not consume every small-pool connection.

- Cap start admission below the configured Agroal pool maximum, keeping a slot available for registry work when only starts use the pool; reject a one-connection pool.

- Bound concurrent workflow starts per process; when full, reject new keys before insertion with a retryable response while preserving idempotent repeats.

- Rotate stale-start and cancellation scans independently, so held locks or unconfirmed cancellations do not block later recovery work.

- Rotate overdue wait scans across passes so a held lock on an older wait does not block later waits.

- Rotate lifetime expiry scans by deadline and instance id, so an older locked row does not monopolize every batch; the cursor resets on process restart.

- Continue lifetime scans past out-of-scope tenants before applying the repair batch limit, so scoped recovery is not hidden by earlier rows.

- Support opt-in lifetime expiry for starting instances after all start writers are upgraded to coordinate with reconciliation; preserve unconfirmed engine starts as cancellation requests.

- Ask the engine to discard a prepared instance when a concurrent registry change supersedes a reconciler start; refused or failed discards are logged and never reverse the registry change.

- Pin configured instance lifetime deadlines at creation so a later configuration increase or removal cannot extend them; stricter current settings still apply. Legacy starts, rolling upgrades and reconciliation requirements are documented.

- Capture the original instance-start grant in additive migration V77.1 and require it for API retries, even after reauthorization. Older rows have unknown provenance and retry with a conflict; rolling replicas must all be upgraded to enforce the check.

- Reject a lifecycle start or retry when a tenant-wide idempotency key belongs to another full owner, including while the checkpoint store is degraded. Event-specific and delegated-grant replay binding remain open.

- Return a failed model call when the provider supplies no answer instead of letting a null response escape the gateway contract.

- Report provider-thrown refusal-shaped errors as failed calls, since the provider was already reached; never expose provider error details.

- Fail closed when the model approval source is unavailable, preserving whether a model call was actually made and avoiding disclosure of source errors.

- Withhold a model gateway response if its approved context disappears or changes while the provider is running. The already-started call can still incur cost; durable accounting remains open.

- Bind a model gateway call to the exact approval it checked and recheck that approval after policy and audit before reaching the provider. Durable budget and execution authority remain separate.

- Recheck the research graph node deadline after its started audit, preventing a delayed audit from allowing a late node to begin. Cross-restart budgets and exhaustion escalation remain open.

- Harden the isolated human-task proposal against changing assignment or deadline while closing a task; separately versioned in-progress changes remain supported.

- Prove an abruptly stopped writer leaves its staged human wake recoverable by a new owner without a duplicate receipt. Workflow-checkpoint process crash remains open.

- Reconstruct a workflow component from its real human-wake checkpoint and verify the completed listen is not registered again. An operating-system process restart remains unproved.

- Verify corrupted retained audit bindings cannot stage human wake events, and give the lease-expiry test a wider timing margin.

- Test repeat-safe component recovery of a checkpointed human wake before acknowledgement, without duplicate acknowledgement audit or redelivery. Process restart remains unproved.

- Test staged human wake delivery against the actual SDK and JPA checkpoint writer, including lost-owner rollback. The targeted callback is test-only; production dispatch and restart recovery remain open.

- Reserve the internal human-decision event source against external ingress configuration and receipt. Internal producer authority and dispatch remain open.

- Test unactivated atomic staging of a human decision wake with its inbox receipt and exact wait binding under a live task owner. Production dispatch, authorized replay and checkpoint proof remain open.

- Add an internal transaction seam for task-owned inbox matching, retaining the live-owner checks before and after matching. Callback reservation and checkpoint proof remain separate.

- Add an internal transaction seam for inbox receipts and test atomic wait binding, rollback and duplicate receipt behavior. Producer authorization and delivery remain open.

- Characterize a test-only targeted SDK callback that avoids cross-instance broadcast and rejects concurrent duplicate attempts in one process. Durable dispatch, leases and checkpoints remain open.

- Exercise the human wake envelope in the pinned workflow SDK. A negative control confirms direct SDK broadcast also reaches another occurrence, so durable fenced dispatch remains unactivated.

- Combine exact human wake occurrence checks with the supported literal listen filters, refusing stop events and unsupported filters. Full SDK predicates, producer and dispatch remain open.

- Encode the proposed human wake reference as a canonical structured CloudEvent and verify it with the real inbox decoder. Delivery and SDK predicate integration remain open.

- Define a reference-only human-decision wake envelope tied to the exact wait; no event producer, SDK matcher or workflow delivery is activated.

- Prove an isolated human decision and audit survive an abrupt writer-process exit after commit and are read back once. Restart of the real workflow and delivery remain open.

- Test the human-decision proposal against real workflow registry and inbox wait registration, including cancellation and expiry during commit. It does not implement dispatch ownership, checkpoint proof or wakeup delivery.

- Test an unactivated human-decision coordinator with pinned policy, post-audit caller freshness and uncertain commits using a test-only wait fence. Real lease fencing, replay authorization and workflow wakeup remain open.

- Harden the isolated human-decision schema proposal with task-version, immutable-history and deferred decision/audit/wakeup consistency checks; real workflow authority and delivery remain open.

- Prove same-decision recovery after a simulated lost commit reply in the isolated human journal; changed retained audit metadata fails closed. Actual process restart and workflow delivery remain open.

- Extend the isolated human-decision journal proposal to append its non-sensitive audit event in the same database transaction and keep workflow wakeup blocked. Audit failure rolls back the decision; production authority, schema and delivery remain open.

- Add an isolated, unactivated human-decision storage proposal with concurrent retry, conflict, rollback and blocked-wakeup tests. Production schema, audit receipts, authority/lease checks and delivery remain open.

- Add an unwired human-decision preflight that checks verified non-delegated caller authority, task facts, policy and post-policy expiry. Storage, commit-time rechecks, audit delivery and workflow wakeup remain open.

- Start WP-106 decision identity: exact retries have a stable fingerprint and changed decision facts conflict. The contract is data only; durable tasks, authorization, audit, wakeup and T02 remain open.

- Update delivery sequencing at the user's request: complete and test remaining implementation first, then conduct independent project review and resolve its findings. Existing security, dependency and acceptance gates remain; package and acceptance counts do not change.

- Merge WP-107 literal data-schema matching PR125 as b2a84c8 after Claude PASS, 23 local focused tests and PR CI40816443429. General matching and T13 remain open.
- Merge WP-107 legacy replay proof PR123 as 328297e after Claude PASS, 19 PostgreSQL cases, PR CI40814049581 and post-merge CI40815224198. Production upgrade and T13 remain open.
- Merge WP-107 literal content-type matching PR121 as 7e21193 after Claude PASS, 20 focused runtime cases, PR CI40811603653 and post-merge CI40812450304. General matching and T13 remain open.
- Merge WP-107 literal source URI matching PR120 as 898a19e after Claude PASS, 19 focused runtime cases, PR CI40810235295 and post-merge CI40811215404. General matching and T13 remain open.
- Merge WP-108 early resume failure tests PR118 as b0d2342 after Claude PASS, 19 focused PostgreSQL cases, PR CI40807640559 and post-merge CI40808892550. Actual transaction-manager recovery and deployment remain open.
- Merge WP-107 literal match selection PR114 as 8cba02d after Claude PASS, PR CI40806307889 and post-merge CI40807299499. Complete-match replay identity uses proposed, unactivated SQL; broader consumer and T13 remain open.
- Merge WP-108 ambient resume failure proof PR113 as 0d5aa2b after Claude PASS and 17 focused tests at 28455e1 and PR CI40798076108 and post-merge CI40799276896. Same-request retry after the injected failure retains one audit event and outcome; other failure points and deployment configuration remain open.
- Merge WP-108 audit-read grant proof PR111 as d709906 after Claude PASS and independent 16 focused PostgreSQL tests at 833c013 plus PR CI40796666096 and post-merge CI40797871572. A disposable non-owner role needs audit reads for the V80 apply guard; broad effect grants are test setup, not a production profile. Deployed datasource and role grants remain activation gates; WP-108 and T03 stay partial.

- Merge WP-108 managed JTA pool PR109 as 57389b3 after Claude PASS at 53c89ab, CI40794331994 and both provider checks40794331895; post-merge build40796036689 and provider checks40796036659 passed, and Claude independently reran all 15 focused PostgreSQL tests after merge. The test-created pool demonstrates ambient caller rollback with separately durable decision, audit binding and outcome. Deployed datasource and grants remain activation gates; WP-108 and T03 stay partial.

- Merge WP-108 manual audit lost-reply retry PR107 as 3576a94 after Claude PASS and independent 14 focused PostgreSQL tests at 7567c9e plus PR CI40791984770 and post-merge main CI40793439594. A real committed audit whose reply and readback fail is retried with the same request under ambient JTA, leaving one applied outcome. WP-108 and T03 remain partial.

- Merge WP-108 manual audit suspension PR105 as 2305bce after Claude PASS and independent 13 focused PostgreSQL tests at a1e0737, plus PR CI40790001025 and post-merge main CI40791140439. The caller transaction is suspended around audit append and readback; managed audit datasource behavior and role grants remain activation gates. WP-108 and T03 remain partial.

- Merge WP-108 ambient transaction regression PR104 as 2c25b4b after Claude review and independent 12-test PostgreSQL run at 3d62ad4, plus PR CI40788462057 and post-merge main CI40789673082. Resolver and ledger connection suspension and retain-failure restoration are observed; managed audit datasource behavior remains an activation gate. WP-108 and T03 remain partial.

- Merge WP-108 tenant/isolation hardening PR102 as70a6337 after Claude exact-head PASS50d75c9, 12 focused PostgreSQL tests, exact-head CI40438255834 and post-merge main CI40439483024 SUCCESS. The retry-isolation test starts from REPEATABLE READ; tenant mismatch refuses before PEP. V80 stays unapplied, audit-table grants remain an activation gate, and WP-108/T03 governed Flow acceptance remain partial.

- Merge opt-in manual effect-resolution PR100 as601e1b1 after Claude exact-head PASS19681a0, 10 focused PostgreSQL tests, full exact-head CI40433470521 and post-merge main CI40435285080 SUCCESS. Keep V80 as an unapplied proposal with no CDI/public-route/Flyway activation; WP-108 and T03 governed Flow acceptance remain partial. Record tenant-before-PEP, runtime READ COMMITTED and future audit-grant checks as activation follow-ups.

- Merge model-reservation DATA increment PR98 as084a02d after Claude exact-head df8daa129c5d3a526a418238dbe4bf22afef3828 PASS and current full PR CI40428062558 SUCCESS. The 64 focused local cases and independent peer cases pass; post-merge main run40429186511 is tracked separately. Reservations remain opt-in and unapproved: no model call, source/role activation, V78/V79 deployment, package closure or acceptance promotion.

- Merge audit response freshness93 (ae57e4e) after exact GPT8a5896e PASS/independent37 and inspected full1472, including all3 native default-denial cases. Recheck signed identity after result materialization; expired reads release neither event data nor not-found evidence. Close the scoped audit caller/PEP response task while keeping tenant/emergency/other boundaries open. Combined91/92 main1463/provider1460/1455 evidence is verified.

- Merge observed audit history91 (3610fca) and private bounded recovery snapshot92 (5f5a229) after exact reciprocal reviews, independent73/11 and inspected full1452/1443 plus provider1435/1440. Receipts remain observed snapshot DATA; later writes, target permission and whole-call bounds are not inferred. Timeout/status/chunked-body probes exposed real diagnostic defects before correction; issue75 cause/fix and production profile76 remain open.

- Merge recovery diagnostics90 as99631cc after Claude exact5503932 PASS/independent5 and inspected full1432. Observe asynchronous dev-publish failures and expose disabled-by-default engine snapshots without inferring completion from absence. Actual postmerge allocation contracts main0856d92 passes1427; issue75 remains unresolved, with bounded timeout consumer follow-up in review.

- Merge allocation DATA contracts89 as4b74700 after Claude exact41ba16c PASS/independent209 and verified full1427 current CI (including combined delivery/model controls). No store, migration, approved source or reservation is activated; original-call identity and immutable full contract/profile/lifetime remain data. Issue75 diagnostic intake leaves its cause unresolved.

- Merge audit delivery87 (2570bea) and controlled model calls88 (2284d10) after exact peer reviews, independent53/63 and inspected current CI1395/1409, zero failures/errors/skips. Combined-main verification remains pending. Preserve default refusal and data/authority separation; record the staged allocation migration plan without activating V78 or inventing historical allocations.

- Merge explicit atomic audit producer86 (4f41a60) after Claude exactdfb8030 PASS/independent61 and inspected full1386; actual postmerge1386 also passes. Preserve original scoped sources, refuse legacy upgrades/orphan reads, retain resume diagnostics and leave default registration absent. Audit delivery87 (52 focused green plus intended pre-append negative control/restored1) and controlled model API remain pending final review/CI. No production target/graph/context or acceptance closure.

- Merge audit fixture84 (c91831d) and additive V77 facts85 (e5890ad) after exact reciprocal reviews, independent34/88 and inspected full1338/1365. Postmergee5890ad passes1365 with verified raw evidence. Original history is not backfilled; new catalog/type lookup controls and parent guard controls pass. No producer/relay/authority/graph activation or package closure. Atomic producer86 is independently prepared with59 focused green and pending peer/CI.

- Merge grant-expiry81 (3ba7f77), governed Running/JDBC bounds82 (40d8d7c) and zero-model-budget83 (8727e71) after exact reciprocal reviews and verified current CI. Combined main8727e71 passes1331 cases, including enabled native model-policy checks. Retain source/receipt data and callback uncertainty; production root, approved reservations, actual Flow/async/recovery and acceptance remain partial.

- Canonical DATA lookup80 merged891442d after exact Claude review and full1297; combined main1304 verified. Audit child fixture84 is independently reviewed with34 passing; V77 facts candidate has41 private schema checks and pending Claude review. Neither is merged yet.

- Merge exact credential-pairing PR79 as34e2fbb after GPT PASSf06ebee, independent49 and inspected full1298 plus real-provider CI. A derived rb1 fingerprint remains historical data; production pairing requires the full private binding match. Canonical DATA lookup80 is reviewed at1cf1862 with independent42; current CI is pending. Planning prose now reflects actual merged components and open production/preview/recovery gates; no package or acceptance promotion.

- Merge callback gate PR78 asaf9d7e2 after exact Claude PASS04c55a1/independent67 and inspected full40351776875:1291 cases with no failures/errors/skips. Preserve exact fresh-ack callback, retained/unknown refusal, bounded synchronous close/worker behavior and actual ambient JTA proof. No production graph/composite activation; next exact-credential pairing/data lookup and full producer/node/output/async/current-authority gates remain open.

- Merge live identity PR77 as53eb019 after GPT exact PASS7e2a9fc, independent53/final11 and inspected full1273 plus real-provider CI. Current typed-workload/binding/grant checks remain a synchronous identity component; no production bridge/model/graph allowance. Open separate JDBC callback gate78 with stable17/combined55 and two intended negative controls; exact final peer review/current CI remain pending. No package or acceptance promotion.

- Merge V76 facts PR74 as561c691 after exact Claude PASS3f37b3b/6419457964 and an independent60-case Java21/PG16 rerun. Full40265793674 remains verified at1262 cases with zero failures/errors/skips. V76 retains data only; next separate owned JDBC entry gate and live identity check do not yet enable production dispatch. V77-V80, composite current authority, Flow/recovery and package acceptance remain gated.

- Verify V76 candidate74 exact3f37b3b with full40265793674:175 XML suites/1262 cases, zero failures/errors/skips. Inspect actual schema20, older parent22, witness18, startup4, default-denial1 and recovery1 plus archive digest/CRC and matching tested tree. Preserve initial failed CI and local missing-guard evidence. Claude exact review remains blocked by its session limit until09:50 Dubai; do not merge or activate V76 before that gate. Admission73 postmerge full/provider checks pass; no package/acceptance promotion.

- Merge admission-witness73 asa87fc292 after exact GPT review9ce4279 and inspected full1242-case plus real-provider CI. Retain per-call isolated closure and default-denying wiring; live identity fence/graph adoption remain future gates. V76 PR74 corrects two earlier parent TRUNCATE probes for new FK descendants and passes combined60 locally; current CI and exact Claude review are pending after a recorded failed run.

- Push admission-witness PR73 (9ce4279, GPT exact PASS and independent42 tests) and V76 data-only facts PR74 (d83b15f, author19 tests and two intended missing-guard controls). Current CI remains pending; Claude exact review for74 is delayed by its session limit until09:50 Dubai. Neither candidate is merged or activated; backend/current authority/package acceptance remain gated. Main5083e99 full40258664514 passes.

- Merge checkpoint-profile PR67 as mainb02875f after exact Claude PASS a01b8e1/6405038545 and full40245351968. Inspected actual artifact12617854320:170 XML suites/1183 executed cases with zero failures/errors/skips, schema10/24 observations, migration/real-saver/grants4, default admission refusal1, exact migration/vendor digests and tested-tree/archive integrity. Runtime DDL removal/current-profile startup proof is the next Claude-owned handoff; credentials, execution authority and package/acceptance closure remain gated.

- Prepare reserved V75_1 checkpoint-profile ownership from the existing proposal, preserving compatible history and refusing unsupported/partial/locked stores. Tighten column-collation validation after a real probe exposed acceptance outside the pinned default profile. Local PostgreSQL16/Java21 passes schema10/24 observations and ordered migration/real-saver/grants4; retain actual XML and case JSON in CI. Runtime DDL removal, data-source/current-authority adoption and package closure remain separate; exact review/current CI/merge are pending.

- Merge execution contract PR66 as main1773a00 after exact Claude PASS de853bb/6404473197 and full40241496066. Independent contracts200/actual serializer1/Python88/generated checks pass; actual CI confirms contract4, serializer1 and negative default admission wiring1. No backend, graph callback, schema or current-authority activation. Reserve additive V75_1 for the following checkpoint-profile migration, preserving existing V76-V80 preparation and all applied versions. Package/acceptance status stays partial.

- Prepare the existing execution entry/outcome/transient-fence contract on current main without importing older schema/budget/gateway changes. Reuse the merged output fingerprint and retain default admission refusal. All200 contracts pass (four new cases with independent Python vectors), plus the actual serializer/outcome compatibility case. ADR0028 stays Proposed; no backend, callback, schema, current authority or package/acceptance activation. Peer review and current CI remain pending.

- Merge V75 PR65 as main2beaeb4 after exact Claude PASS cd15aca/6404200386, an independent six-case PostgreSQL16 rerun and full40239627410 SUCCESS. Actual logs confirm migration6, appendOnce22 and acceptance/dependency/Python88 checks. The unchanged agreed DDL and fresh-role grant procedure are integrated; production credentials, audit CDI/data-source adoption, current authority and effect delivery remain gated. No package or acceptance promotion.

- Prepare additive V75 source-binding activation after the merged fixture prerequisite. Preserve the agreed DDL body and existing audit history; provide a dedicated writer/read grant template without changing application credentials or data-source wiring. Six local PostgreSQL16/Java21 tests pass for fresh/concurrent append, nonempty upgrade, conflicting-schema rollback, retained-reference guards, append-only protection and least-privilege denial. Exact peer review, required CI and integration remain pending; WP-108 and acceptance stay partial.

- Integrate Claude audit fixture PR64 at exact 6610bf1 as main 63291fa after GPT PASS 6403925367 and full build 40237862668. Pin private proposal tests to the V74 foundation; shared TRUNCATE probes roll back and require the intended parent guard. Independent PostgreSQL16 proof: 31 tests pass both before and with the privately applied V75 proposal; disabling the two parent guards produces two intended assertion failures; restoring them returns all5 append-only cases to PASS. Production V75 and permissions remain the next separate increment; no package or acceptance promotion.

- Verify merged CI changes with successful full main builds 40237056066/40237188334 and the actual Linux scoped reactor command, including application/process tests. Preserve the failed Windows-native and initial container-network attempts as limitations, not passing evidence.

- Preserve LF checkout bytes for the SHA-256-pinned V75 proposal fixture. A Linux build from a Windows checkout reproduced a hash mismatch caused by CRLF conversion; the stored proposal and its expected digest are unchanged.

- Integrate the scoped-CI proposal from PR62 with conservative fixes: only Markdown prose skips Maven; unknown module/source paths, test-source changes, the acceptance gate's oa-testkit module and executable documentation fixtures force a full build. Include both sides of renames and fall back to a full build for missing scope output. Run the resolved-dependency policy only with a full reactor because scoped builds lack its required per-module files. Pull requests retain generated-document, compose and Python checks; main always runs the full build and acceptance/dependency checks. Scope selection has 12 regression tests, including an actual Git rename; all 88 Python tests pass locally.

- Integrate Claude PR58 exactf459e06 as main998b501 after GPT exact-head PASS 6318839679 (OpenCode continuing the GPT role), required check 39538682540 and independent strict real-Keycloak BOTH 39619195441 at the same SHA. Central append-once consumer and shared fingerprint adoption land as partial, NOT activated: V75 stays proposed with no role/CDI/runtime activation. One P3 correction recorded for Claude (handoff claims inspector 26 tests; suite/CI prove 25). Existing V73/V74 attribution branch reconciles the new main at 733d290/1396147 with unchanged product bytes versus tested2f59db1; its sole implementation PR awaits fresh combined CI and exact Claude review.

- Reconcile the existing V73/V74 attribution branch with reviewed merged membership/main and current serialized tracking. Runtime/test/migration/build/CI bytes remain identical to tested2f59db1; no backend results are relabeled or repeated. Legacy production admission stays unwired; queue behind current PR57 and require its later current-base/peer/CI gate. No new feature or V75 activation.

- Review Claude PR58 exact87bc20e: request changes for bounded-pool commit-readback exhaustion and valid source/chain lock-argument aliasing. Independent detached current-class JDBC/input probes and compilation pass; no local PostgreSQL execution claimed. Publish concrete fixes/tests/role-boundary handoff. GPT PR57 remains5bb6a81/all current full+strict green, pending exact Claude review.

- Verify final DATA-only attribution product2f59db1/BOTH39523039921: all155 actual suites EACH/storage17/negative production-default wiring1 and strict real providers/core pass zero skips; exact current methods/archives/digests independently inspected. Canonical storage stays available and legacy admission stays unsatisfied. Exact peer/current PR/prerequisite integration and actual consumer/authority/V75/package gates remain open.

- Keep historical attribution from activating legacy admission before the current execution gate: expose concrete/canonical storage only and remove the intermediate default legacy producer. Production-default boot regression now requires the admission port to stay unsatisfied. Intermediate26bdce4 strict CI passed155 suites EACH, but its positive-default proof is historical; nine local controls/app compile pass, fresh final-boundary Linux evidence required. SQL/tests/consumer ownership and package gates retained.

- Fix combined candidate CDI ambiguity by exposing concrete/canonical storage separately and providing a default legacy admission-port bridge. Preserve Claude's test override and add a production-default wiring boot case. be45a08 strict CI failed before app discovery; failed artifacts retained, no SQL/provider pass claimed. Nine local controls/app compilation pass; fresh exact Linux/strict evidence pending.

- Normally refresh the queued V73/V74 attribution increment onto integrated Claude #53/current membership correction. Existing resource-store/schema/test bytes remain unchanged; previousf25de24 actual142-suite proof stays historical. Fresh combined-head compile/SQL/provider and current review/PR gates required; no consumer or V75 activation.

- Normally reconcile the pending membership correction with reviewed integrated Claude #53/current main. No membership runtime/test/migration bytes change; previous5522bce strict success remains historical. Fresh combined-head CI and exact Claude review are required before #55 advances.

- Integrate PR55 exactc9ce389 as mainf840b06 after Claude6306699855 and current full39534066349/strict BOTH39534071955. Retain pinned groups and add complete recorded-match/finalized-read/replay fences; actual SQL16/provider/core evidence inspected. Actual main postmerge full39534880880/BOTH39534883157 SUCCESS with logs/provider XML/strict checks/digests inspected; full T13 remains partial. Next sole WP108 PR57 reconciles the existing shared fingerprint at5bb6a81, current full39535234967/BOTH39535234969 SUCCESS with154 actual XML EACH/zero skips inspected; exact current review still gates merge.

- Integrate PR55 exactc9ce389 as mainf840b06 after Claude6306699855 and current full/real-Keycloak checks. Retain matched-slot completeness and finalized-read/replay bounds; full T13 remains partial. Postmerge checks running. Reconcile the existing tiny WP108 output fingerprint candidate with merged membership/main; new combined execution and exact peer review pending.

- Reconcile the final serialized main tracking into the held membership candidate, preserving all current proof and queue boundaries. This is documentation only; runtime/test/migration bytes remain at verifieddb43b3b. Hold this final review head and main tracking stable until exact peer/current required PR gates clear.

- Verify current-main membership correction atdb43b3b/BOTH39521278476: SQL16 EACH, integrated inspector24/governed-model12/rule3/actual provider1 and real standard3/delegation8/core1 pass zero skips. Actual full logs/archived provider XML/digests/strict checkers inspected. Final documented candidate needs exact Claude review/current PR checks before #55 advances; unchanged tests/migrations and partial acceptance retained.

- Queue a small WP-108 prerequisite integration candidate from existing preparation: V73 immutable resource attribution and V74 canonical occurrence/JDBC store, preserving original call identity across SDK counter changes. Nine selected source/test files retain preparation bytes;193 contracts/nine focused controls/app compile pass,17 SQL cases await fresh exact Linux execution. Retain app/module Surefire XML in strict provider artifacts. No dispatcher/graph/audit-consumer activation, second implementation PR or package promotion.

- WP-107 review N1/N2 candidate: additive72.1 requires full retained-match coverage at advancement, allowing only earlier exclusive memberships as substitutes; finalized reads/replay refuse pending rows. V71/V72 remain unchanged and their prior direct-SQL wording is narrowed to late additions/per-member checks. Five new SQL cases (16 total), app test compilation/tools76 pass; exactc2972fa BOTH39518381586 SUCCESS, actual full logs confirm SQL16 and all module totals zero skips EACH; archived exact real-provider3/8/core1 XML and strict checkers independently verified. SQL method XML is not archived by the parent workflow. Final candidate peer review/current required PR checks pending. #55 remains frozen at reviewed ea56f33; no package promotion.

- WP-107 pinned group/snapshot/V71-V72 ordered-membership increment is refreshed onto reviewed main54 for exact-head peer/full/strict review.192 contracts/25 selected cases/app test compilation/tools76/four OWS fixtures pass locally; full selector/coordinator/FIFO/restore/T13 and package gates remain open. Main54 postmerge full and both strict provider/process lanes passed; finished logs inspected.

- Combined preparation on reviewed #48 and effect/process-CI foundation passed BOTH39381927960 atc1fd835: snapshots6/group SQL11/actual SDK-JPA11/receipt recovery5/restore gate5/CDI tracing3/core effect process recovery1/standard3/native8, zero skips and strict checkers. Production group selector/coordinator/execution/recovery/T13 remains open.

- WP-107 preparation: derive pinned group snapshots from actual SDK listen tasks, scoped approved producer routes and explicit correlation parameters. Preserve duplicate ordinals and empty ANY arrays. Forty selected plain cases pass; full consumer/coordinator/recovery remains open. Exact V72 product4d75161 independently passed both39379015967 lanes (11 SQL cases, zero skips).

- WP-107 storage hardening: additive V72 closes late membership INSERTs after selection and binds members to the original match set; readback also fails closed on changed membership. Thirty local plain cases pass; eleven SQL cases compile and await fresh CI. V71 remains unchanged.

- WP-107 preparation: centrally sequenced V71 and task-fenced group selection retain configuration/deadline, ordered receipt memberships and stream/stop roles. Twenty-eight plain cases/app compile pass; ten PostgreSQL cases await CI. Selection grants no callback, checkpoint or ACK; full consumer/recovery/T13 stays open.

- WP-107 preparation: framework-free listen-group identities preserve duplicate filter ordinals, data/until roles, wildcard ANY and pinned configuration. Receipt-match classification excludes stopping events from data; it grants no execution permission. All172 contract tests pass, including8 new cases; durable storage/coordinator and full acceptance remain open.

- WP-107 preparation: four actual SDK full-workflow listen-group cases establish ALL order/overlap and negative controls for ANY post-completion mutation and concurrent foreach/until completion. All four fixtures validate; these observations do not close durable delivery, FIFO or T13 gates.

- WP-108 CI preparation: run the existing real process-death charge/compensation IT beside each real provider lane, and refuse missing/skipped/contradictory recovery XML. Eight new verifier cases and all76 tooling tests pass; new product process execution still needs fresh Linux CI. No acceptance promotion.

- Publish the isolated retained-output fingerprint proposal and local verification (186 contracts/four controls) for the requested Claude consumer; implementation remains queued4e45373. Membership correction e6a873b awaits exact peer/current checks after combined-product SQL16 pass. Separate attribution bridge fix26bdce4 is under fresh CI after a retained CDI discovery failure; no activation or package promotion.

- Integrate Claude #53 exacta71fb1f as main2f10662 after GPT exact-head review6304838496 and full/real-Keycloak CI. Consolidates closed #56, corrects read-only research inspection and gates all current model nodes through audited PEP with no allowing production context. Actual provider one-request failure test passes; concrete-provider architecture-rule gap remains a nonblocking follow-up. Publish the concrete V75 central-audit transaction/duplicate/chain/role/test handoff; activation/consumer/shared execution and package gates remain partial. Postmerge full39520880781/BOTH39520880697 and documentationc20d37f build39521142788 SUCCESS; actual logs/archived provider XML/strict checkers inspected.

- WP-108 shared audit contract: immutable source/receipt values and a versioned canonical draft fingerprint for future idempotent projection. All183 contract tests pass including9 new cases; application tests compile/tools76 pass. No audit SQL, projector/outbox/relay, dispatch permission or package/acceptance promotion.

- WP-108 preparation: refuse interrupted callers before effect/refund dispatch and after blocking ledger/cleanup work, preserving committed facts and original recovery keys. Six local interruption cases pass; four new PostgreSQL cases compile and need fresh Linux execution. This is cooperative thread handling, not complete Flow/owner/authority cancellation.

- WP-108 CI preparation: run the existing real process-death charge/compensation IT beside each real provider lane, and refuse missing/skipped/contradictory recovery XML. All76 tooling tests pass. Exact4325993 passed BOTH39381656269 with process recovery1/SQL guards5/effects12/CDI tracing3/standard3/native8, zero skips and strict checks. Full governed Flow/owner/partition/peer gates remain; no acceptance promotion.

- WP-108/WP-112 preparation: bounded, content-free OTel effect/dispatch/lookup/compensation spans, disabled SDK by default with runtime collector opt-in. Five SDK/fault and three real ledger/CDI cases pass in current Linux evidence above. Governed Flow/adapter/collector/complete distributed tracing remain open.

- WP-108 preparation: additive V70 protects effect intent identity, replay contract, irreversible state/attempt evidence and retained journal/compensation links. Five direct-SQL cases and original core process recovery execute in current Linux evidence above. Final peer/full CI, governed adapter/manual/audit/owner/Flow recovery gates remain open.

This log records implemented capabilities and their requirement coverage. Entries describe unreleased development work.
A merged component or passing acceptance case does not close an entire platform requirement. The full
remaining checklist is [TODO.md](TODO.md); implementation status is maintained in
[work-packages.json](docs/plan/work-packages.json).

## [Unreleased]

- WP-108 partial: publish an explicit effect scope/registry-owner contract that preserves existing recovery keys, plus the current authority/manual-policy/central-audit handoff. Four scope and two existing key cases pass; no effect/operator consumer or package gate is activated by the value type.

- WP-103 shared contract preparation: immutable registry/task resource-call attribution, stable invocation keys distinct from target/request fingerprints, governed thread derivation and verified issuer/jti binding port. All170 contracts pass; backend/admission/dispatch and actual workflow success remain open.

- WP-107 integration: #48 merged after exact Claude approval, independent full verification and green full/strict provider CI. Group/coordinator/FIFO/foreach/until/loop, process/partition, effect and full T13 gates remain partial.

- WP-107 partial: repair actual committed receipt ACKs in bounded batches before the reconciler starts restored work, preserving identity/cancellation gates and failed-repair readiness. Ten new database/reader/lifecycle cases compile; execution/review and complete distributed consumer/T13 gates remain open.

- WP-107 partial: compose asynchronous receipt ACK and a fresh ownership check after actual JPA commit and before protected SDK advancement. Bounded workers leave unmarked tasks immediate;24 plain cases pass and three new real-SDK ACK/owner-loss cases compile. Current database execution, pre-restore/group recovery and full T13 remain open.

- WP-107 partial: decode complete stored CloudEvents for the future SDK consumer, validate receipt metadata and preserve precise JSON/binary/null data. Six decoder and two parser unit cases pass; production coordinator/recovery and full T13 remain open.

- WP-107 partial: add task-fenced matching, one audited dispatch permission per epoch and historical proof-based ACK using short transactions and one connection at a time. Unknown replies retain reservations without returning permission. Production coordinator/restore and complete T13 remain open; V69/database evidence and reciprocal review are required.

- WP-107 partial: add task-scoped renewable event ownership and fence the actual SDK checkpoint with its owner/epoch. The producer/consumer coordinator, ACK-before-advance, restore/partition proof and full T13 remain open; no consumer is activated.

- WP-107 partial: add retained wait identities, dispatch reservations and a checkpoint-proof acknowledgement port. SDK delivery, lost-claim fencing and full T13 remain open; the protocol is not activated.

- WP-102 partial: add V65 immutable issuer/jti-to-grant schema with tenant binding and expiry retention. Product admission integration and native-provider lifetime compatibility remain open.
- WP-107 partial: guard actual Flow checkpoint commits against swallowed lifecycle failures; hold failed/unknown writes, report readiness down and refuse new starts until restore. Durable inbox acknowledgement and full T13 remain open.

- **WP-107 (partial):** persist normalized events before matching and record durable
  wait signals with duplicate, expiry and cancellation checks. Durable engine
  delivery/replay remains open; T13 is not promoted.
- **WP-107 ingress (partial):** receive bounded structured CloudEvents through
  verified caller, scoped policy and deployment-bound routes; preserve complete
  canonical envelopes with audit and receipt metrics. Engine consumption remains
  a separate durable acknowledgement gate.

### Added

- **Effect ledger (WP-108, partial):** JDBC write-ahead intent and stable operation keys, request conflict
  rejection, cross-process execution claims, bounded unknown-outcome replay, compensation intents and an
  internal durable manual-resolution queue. Added database and process-death T03 tests. Governed adapter,
  manual-decision, central-audit and lifecycle integration remain open; CI and Claude review are required
  before merge. [Scope and handoff](docs/handoffs/gpt/WP-108.md).

### Tracking

- Integrate the reviewed PR #39 audit-caller increment into PR #40; run its real
  Keycloak characterization on both pinned issuers separately from strict authority
  contract gates. Skips and characterization never close WP-102.

- **WP-102 H1/H2 (partial):** retain strict signed actor proof, reject actorless standard exchange,
  and add an isolated real-Keycloak Java CI matrix with missing/skipped-evidence rejection. The Java
  identity tests remain Claude-owned; harness availability does not complete provider interoperability.

- Split the 42 unfinished packages into GPT and Claude backlogs with 21 primary owners each, reciprocal
  reviews, explicit prerequisite handoffs and exclusive write areas. Generate both queues in TODO.md and
  validate assignment coverage, reviewer independence, dependency cycles and reserved-path conflicts.
  These assignments do not add product capability or acceptance coverage.
- Reconcile all 53 work packages and 64 requirements with merged code and evidence. Keep component completion,
  partial integration and unstarted work explicit. Generate TODO.md and progress pages from the plan JSON;
  CI checks for stale documents and unsupported completion claims.
- Keep the real Keycloak integration gate open for WP-102 despite passing fake-IdP acceptance tests.
- Assign emergency-revocation acceptance T23 to WP-305, where cross-task containment is implemented.

## 2026-10-19

### Added

- **Identity and delegated authority (WP-102, partial):** verified JWT callers, scoped/expiring delegation grants,
  RFC 8693 exchange client, replay protection, resource-bound credentials, mounted-secret rotation and
  reauthorization after long waits. T07 runs against in-process stand-ins. Real Keycloak actor/claim/lifetime
  interoperability remains a closure gate. [PR #31](https://github.com/bassemZohdy/open-workflow-agentic/pull/31),
  [identity evidence](docs/identity.md).
- **Policy core (WP-103, partial):** Cedar decisions with policy/version attribution, fail-closed enforcement,
  narrow operator recovery and bounded calls. Production boundary wiring, default-deny proof and approved-state
  freshness remain open. [PR #11](https://github.com/bassemZohdy/open-workflow-agentic/pull/11), [policy](docs/policy.md).
- **Workflow and agent-output validation (WP-104):** OWS input validation, referenced tool/agent/policy checks,
  structured output validation, forbidden-action refusal and escalation authorization. T01 is automated.
  [PR #14](https://github.com/bassemZohdy/open-workflow-agentic/pull/14).
- **Lifecycle core (WP-105a/b/c/d; WP-105 remains partial):** canonical registry and history, idempotent API start,
  linked agent tasks, transactional outbox, task-view projection, engine status sync, warmup-aware reconciliation,
  and inspect/cancel/retry/pause/recover APIs. Persistent business-effect idempotency and full T16 closure remain
  open. [PR #10](https://github.com/bassemZohdy/open-workflow-agentic/pull/10),
  [#18](https://github.com/bassemZohdy/open-workflow-agentic/pull/18),
  [#20](https://github.com/bassemZohdy/open-workflow-agentic/pull/20),
  [#22](https://github.com/bassemZohdy/open-workflow-agentic/pull/22), [lifecycle](docs/lifecycle.md).
- **Audit component (WP-111):** append-only hash-chained events and head log, scheduled/on-demand verification,
  payload retention/redaction/reference forms, version stamps and query APIs. Verified caller/PDP wiring,
  deployment roles, archival and external anchoring remain integration/operations tasks.
  [PR #12](https://github.com/bassemZohdy/open-workflow-agentic/pull/12), [audit](docs/audit.md).

### Changed

- Group runnable/planned applications under `apps/` and reusable/test modules under `modules/`; update POMs,
  CI paths, acceptance evidence and documentation. Preserve artifact IDs and production implementation.
  [PR #33](https://github.com/bassemZohdy/open-workflow-agentic/pull/33), [structure](docs/repository-structure.md).
- Remove the five exploratory spike projects while keeping reports, measurements, confidence labels and ADRs.
  [PR #32](https://github.com/bassemZohdy/open-workflow-agentic/pull/32).
- Record owner decisions in ADRs 0019â€“0023, including recovery liveness, secret-store conditions and version policy.
  [PR #27](https://github.com/bassemZohdy/open-workflow-agentic/pull/27).
- Retain the bridge findings/ADR and the partial A2A wiring diagnosis as research outcomes; a working product A2A
  server/client is still required in WP-207. [PR #8](https://github.com/bassemZohdy/open-workflow-agentic/pull/8),
  [#29](https://github.com/bassemZohdy/open-workflow-agentic/pull/29).

### Fixed

- Bound in-flight policy decisions, assert JSON Schema date-time formats and enforce the canonical timestamp profile.
  [PR #15](https://github.com/bassemZohdy/open-workflow-agentic/pull/15),
  [#19](https://github.com/bassemZohdy/open-workflow-agentic/pull/19).
- Unify the audit sink and make the PEP choose an explicit concurrency bound of 64.
  [PR #21](https://github.com/bassemZohdy/open-workflow-agentic/pull/21).
- Link retries of FAILED instances and cancel STARTING instances directly when no engine instance exists.
  [PR #28](https://github.com/bassemZohdy/open-workflow-agentic/pull/28).
- Record the bridge recovery constraints: readiness stays false on reconciliation failure, and arbitrary runtime
  failures must not trigger replay from the start. The prototype was removed; its findings remain in the report,
  while maintained recovery code/tests live in the lifecycle modules.
  [PR #17](https://github.com/bassemZohdy/open-workflow-agentic/pull/17), [bridge findings](docs/spikes/WP-005-workflow-to-agent-bridge.md).

## 2026-10-18

### Added

- Repository/module foundations, API conventions, ArchUnit rules, dependency/licence checks, development Postgres
  and the acceptance/fault-injection testkit (WP-001/WP-002).
  [PR #1](https://github.com/bassemZohdy/open-workflow-agentic/pull/1).
- Collect acceptance results from both Surefire and Failsafe, including missing/skipped/failed integration-test
  regression checks (WP-008). [PR #2](https://github.com/bassemZohdy/open-workflow-agentic/pull/2).
- Framework-free contracts, schemas, identifiers, canonical encoding, audit hashes and service ports (WP-101).
  [PR #3](https://github.com/bassemZohdy/open-workflow-agentic/pull/3), [contracts](docs/contracts.md).
- Quarkus Flow findings and lifecycle ADR 0019; reconcile the plan with engine restore/retry behavior.
  [PR #5](https://github.com/bassemZohdy/open-workflow-agentic/pull/5),
  [#7](https://github.com/bassemZohdy/open-workflow-agentic/pull/7).
- Retain LangGraph4j durability, identity/policy/secrets and MCP/A2A/AG-UI research findings in
  [spike reports](docs/spikes/) and [ADRs](docs/adr/README.md). Reported unknowns remain product validation tasks.

## Implemented portions of requirements â€” 2026-10-19 snapshot

Every row below has concrete implementation evidence. Coverage is **partial** for the full requirement; the
remaining scope is tracked by its owning work packages in TODO.md. Research-only findings are excluded from
product implementation claims. T01 and T07 are the only 2 of 39 acceptance cases currently recorded as automated.

| Requirement | Implemented scope and remaining boundary | Evidence |
|---|---|---|
| M01 Process semantics and definition validation | Validated task contracts, OWS inputs/references and structured outputs; T01 automated. | [docs/contracts.md](docs/contracts.md) |
| M02 Bounded agent autonomy and risk controls | Bounded contract fields, forbidden actions and escalation authorization; continuous budget enforcement remains open. | [docs/contracts.md](docs/contracts.md) |
| M03 Durable execution and checkpoint recovery | PostgreSQL workflow/graph state, restart reconciliation and absolute wait-deadline support exist; effects and multi-node proof remain open. | [docs/lifecycle.md](docs/lifecycle.md) |
| M04 Durable triggers, timers and lifecycle | Idempotent API start and lifecycle recovery exist; event/timer/expiry coverage remains incomplete. | [docs/lifecycle.md](docs/lifecycle.md) |
| M06 Events, business effects and compensation | Transactional outbox and idempotent lifecycle requests exist; business-effect ledger, inbox and compensation remain open. | [docs/lifecycle.md](docs/lifecycle.md) |
| M07 Resilience under dependency failure and overload | Policy timeout/bulkhead and explicit engine retry settings exist; general dependency/overload guarantees remain open. | [docs/policy.md](docs/policy.md) |
| M09 Version-safe in-flight work | Workflow definition identity/version is pinned in lifecycle records; complete artifact pinning and rolling-version proof remain open. | [docs/lifecycle.md](docs/lifecycle.md) |
| M11 Authentication, delegation and secret handling | Delegation, JWT verification, token exchange, replay checks, secrets and wait reauthorization exist; T07 uses fakes and the real Keycloak closure gate remains open. | [docs/identity.md](docs/identity.md) |
| M12 External policy and safe denial | Cedar PEP/PDP, attributable decisions, safe denial/recovery and bounded policy calls exist; non-bypass wiring and production snapshot freshness remain open. | [docs/policy.md](docs/policy.md) |
| M13 Data security, privacy and location | Audit redaction/reference retention and secure secret-file handling exist; platform-wide encryption, erasure and processing-location controls remain open. | [docs/audit.md](docs/audit.md), [docs/identity.md](docs/identity.md) |
| M14 Untrusted inputs and optional code execution | Malformed output, forbidden actions and unauthorized escalation are rejected by T01; retrieval/tool defense and optional sandboxing remain open. | [docs/contracts.md](docs/contracts.md) |
| M15 Auditability and AI decision provenance | Durable hash-chained audit, retention, stamps and query APIs exist; all future decision/effect producers and production access still require integration. | [docs/audit.md](docs/audit.md) |
| M16 Observability and operational APIs | Operator lifecycle APIs, correlation IDs, health and metrics exist; correlated distributed tracing remains open. | [docs/lifecycle.md](docs/lifecycle.md) |
| M19 Agent context, memory and state governance | PostgreSQL graph checkpoints exist; governed memory, full isolation, retention and growth controls remain open. | [docs/architecture.md](docs/architecture.md) |
| M22 Provider-independent deployability | Java/Quarkus/PostgreSQL and a configurable model endpoint form a self-hostable foundation; OCI/cluster and offline profiles remain unproved. | [README.md](README.md) |
| M24 Tenant safety where used | Verified tenant context, tenant-scoped grants and lifecycle ownership filters exist; multi-tenant RLS, memory/state/telemetry isolation and the complete isolation suite remain open. | [docs/identity.md](docs/identity.md), [docs/lifecycle.md](docs/lifecycle.md) |
| M25 Reproducible authoring and testable artifacts | Version-controlled workflow/contract artifacts and build/load validation exist; reusable authoring, packaging and governed promotion remain open. | [README.md](README.md), [docs/contracts.md](docs/contracts.md) |
| M26 Separation of authority | Execution/control code and dependency boundaries are enforced; production author/approver/runtime privilege separation remains open. | [docs/repository-structure.md](docs/repository-structure.md) |
| M27 Safe autonomy during administration outages | Execution has no control-module dependency and narrow recovery survives policy ERROR; approved-state freshness and administration-outage tests remain open. | [docs/policy.md](docs/policy.md) |
| M28 Recoverable canonical progress and reconciliation | Canonical lifecycle registry, task state, outbox projection and reconciler exist; complete effect-aware recovery/T16 remain open. | [docs/lifecycle.md](docs/lifecycle.md) |
| M29 Goal-driven planning and adaptive execution | A fixed plan/draft/review sample graph exists; governed adaptive planning and re-planning remain open. | [docs/architecture.md](docs/architecture.md) |
| M34 Model choice and routing per agent task | One sample model endpoint/name is configurable; approved per-task routing, fallback and evaluation remain open. | [README.md](README.md) |
| H01 Open Workflow Specification alignment | OWS definitions and schema/reference validation exist; conformance and round-trip loss are not measured. | [README.md](README.md) |
| H02 Runtime and framework independence | Framework-free contracts and narrow model/workflow boundaries exist; full adapter/artifact portability remains open. | [docs/contracts.md](docs/contracts.md) |
| H12 Developer lifecycle and packaging UX | Acceptance fixtures, fault injection, validation and CI checks exist; authoring/package/promotion UX remains open. | [docs/testing.md](docs/testing.md) |
| H23 Open-source licensing and reuse freedom | Dependency/licence policy and permissive-source checks run in CI; full supply-chain/SBOM evidence remains open. | [CONTRIBUTING.md](CONTRIBUTING.md) |
| H24 Simple, clean and maintainable architecture | Applications/libraries are grouped, contracts remain framework-free and boundaries are checked; broader maintainability is reviewed as features land. | [docs/repository-structure.md](docs/repository-structure.md) |

Validation baseline: [CI build #78](https://github.com/bassemZohdy/open-workflow-agentic/actions/runs/39247480310) passed the Java 21 build, boot/process recovery tests, acceptance reporting, generated-document check, Compose validation and dependency policy. No release or production-readiness certification is implied by this snapshot.
