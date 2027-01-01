# Project status — 2026-12-27

The project remains in active implementation. This check started from
`c4e1bdb775980e3b99b1e48c8d0e44b58919823c`, which matched remote main after the merge of pull request 150.

| Tracking source | Current result |
| --- | --- |
| Work packages | 53 total: 11 completed, 19 partial, 23 not started |
| Acceptance scenarios | 8 of 39 automated: T01, T02, T03, T07, T12, T13, T17 and T28 |
| Applications | `app-runtime` runnable; `app-control` remains a skeleton |
| Pull requests | #151 brings the changes of this check. The draft #149 (another operator API for unknown effects, from November) stays open and is not part of it. #151 has a wider one. The [handoff of #151](handoffs/claude/PR-151.md) has what a deployment has to do, the open decisions and what is left |

## Human tasks (WP-106)

A running workflow can now ask a person. The runtime opens the human task by itself, people decide it over HTTP, and the workflow
goes on once with the answer or stops after a rejection. This also holds after a crash. The initiator and the agents that did the work
cannot decide. See [human tasks](human-tasks.md) and the [handoff](handoffs/claude/WP-106.md).

A question that nobody answers in time goes to the next person on the escalation path, if the approved step says so
([WP-109 handoff](handoffs/claude/WP-109-escalation-timers.md)). Nobody is notified: people see a task in their list.

All deliverables of WP-106 are implemented and T02 is automated. The package stays partial until the product owner confirms the rules
(decision D-10 in the [plan](plan/README.md)): who may take, read and withdraw a task, the scope names, and that a rejection stops the
workflow by default.

**Not active in the shipped configuration:** no human step is approved, so nobody is asked until a deployment names one. The example
`research-and-approve` still waits for its own approval event.

## External events (WP-107)

A running workflow can now go on with an event from outside. Producers were able to send events before, but these were only stored.
Now a step that listens for the event of an approved producer gets it from the inbox, once, also after a crash. Producers address the
step by its name. An event for a workflow that has ended is refused with 410. See [lifecycle, 12](lifecycle.md),
[ADR 0031](adr/0031-answer-listens-for-approved-producers-only-from-the-inbox.md) and the
[handoff](handoffs/claude/WP-107-event-delivery.md).

An event can also start a workflow. The deployment decides which event starts which version of a definition, and in the name of which
service it runs. One event starts one workflow, however often it is sent, also after a crash. See [lifecycle, 12.6](lifecycle.md),
[ADR 0033](adr/0033-start-one-workflow-per-approved-event-in-the-name-of-a-service.md) and the
[handoff](handoffs/claude/WP-107-event-starts.md).

This covers steps that listen to one, any or all of several events, or collect up to 128 of them until another one comes
or a condition holds ([ADR 0041](adr/0041-collect-events-until-another-one-comes.md)). A loop handles
events one by one; `foreach` is refused, because the engine does not run it reliably ([ADR 0043](adr/0043-handle-events-one-by-one-with-a-loop.md)).
With two replicas, 400 events for 200 workflows are each used once, also if one replica is lost meanwhile.
The package stays partial. T13 is automated for one replica. The owner still has to decide how long the content of used events is kept, and to
confirm rules 1, 2 and 8 of ADR 0031 and rules 3 and 4 of ADR 0033.

**Not active in the shipped configuration:** no producer is approved, neither for running workflows nor for new ones.

## The end of a workflow after a crash (WP-109)

A crash could cost a workflow its end: a cancelled one stayed in cancellation, and one that had already ended still counted as
running. The database now keeps the end together with the deletion of the engine's records, and the registry follows it after a
restart. A cancellation takes effect at once, also if the workflow has not gone on yet. If one repair fails, the others are still made.
See [lifecycle, 9.14](lifecycle.md) and [ADR 0030](adr/0030-record-the-end-of-a-workflow-with-the-deletion-of-its-engine-records.md).

A crash could also interrupt a start: the workflow then failed without having run a step, or counted as running for ever. The
registry now shows that the engine had not begun it, and the workflow is started again under the same id. See
[lifecycle, 9.15](lifecycle.md) and
[ADR 0032](adr/0032-start-an-interrupted-workflow-again-only-if-the-engine-had-not-begun-it.md).

With several replicas this holds for the one that runs the workflow (see below). The old version must be stopped before the new one
starts. The owner still has to confirm rules 3 and 4 of ADR 0030 and rule 2 of ADR 0032.

## Several copies side by side (WP-109)

Several processes can share the workflows of one database, and each workflow runs in one of them. If a process is lost, another one goes
on with its workflows, after about a minute with the default settings. A process that was only paused can store nothing for the workflows
that it has lost. This is off by default. See [lifecycle, 9.22](lifecycle.md),
[ADR 0042](adr/0042-only-the-process-that-holds-a-workflow-goes-on-with-it.md) and the
[handoff](handoffs/claude/WP-109-several-replicas.md).

T12 is automated with two real processes on one database: one is killed while its workflows wait for a person and for a time limit.
`ReplicaLoadTest` does it
with 200 workflows, also with a copy that loses its connection to the database. On Kubernetes the loss of a pod and of a node is tested in
[an experiment](../experiments/wp109-kubernetes/README.md), and so is a rolling update from the version before. The CI does not run it. The owner still has to decide how fast a takeover must be.

## Starts at fixed times (WP-105)

The deployment can now have workflows started at fixed times, with a time zone for each timetable. Each planned time starts one workflow,
also after a crash. If the application was down, only the latest missed time does. A definition that brings its own `schedule` keeps the
application from starting: the engine ignored the times in it without a message, and an event in it started workflows that nobody was
responsible for. See [lifecycle, 13](lifecycle.md),
[ADR 0034](adr/0034-start-workflows-at-fixed-times-only-from-approved-schedules.md) and the
[handoff](handoffs/claude/WP-105-scheduled-starts.md).

A timed job whose process dies now runs again within a minute. Before, it was blocked for 30 to 40 minutes, for example the sweep that
escalates human tasks.

With this, workflows start by API, event and schedule. WP-105 stays partial: T16 is not automated. The owner still has to confirm rules 1 and 4 of ADR 0034.

**Not active in the shipped configuration:** no schedule is approved.

## Calls to services without repeated effects (WP-105, WP-108)

A restart repeats the step that was running, and a retry repeats all steps of an attempt. If such a step had called a service, the
service was asked twice. The deployment can now approve single `call: http` steps whose service recognizes a repeated request by a key.
The platform records the call first, sends the same key again after a crash or a lost answer, and goes on with the stored answer if it
has one. If nobody can know the outcome, the step waits until an operator records it. See
[lifecycle, 9.18](lifecycle.md), [ADR 0036](adr/0036-call-services-from-workflow-steps-through-the-effect-ledger.md) and the
[handoff](handoffs/claude/WP-105-effect-calls.md). OpenAPI and other kinds of calls are repeated as before.

A step can also undo an earlier call, for example pay money back. It is sent only if that call was done. If the service refuses, the
earlier call still counts as done, and operators see that somebody has to settle it. See
[ADR 0040](adr/0040-undo-a-call-with-a-step-of-the-workflow.md).

Operators settle such calls with `POST /operations/instances/{id}/calls/settle`, also after the workflow has ended. Every decision is
kept with its author and reason. See [ADR 0047](adr/0047-let-operators-settle-the-calls-that-nobody-knows-the-outcome-of.md).

**Not active in the shipped configuration:** no step is approved. The log names the steps that can change something.

## Time limits of steps and groups (WP-109)

When a group of steps ran out of time and the workflow went another way, the engine still ran the rest of the group. After a retry
the steps of two attempts could run at the same time. These steps no longer start. A step that has already begun is not stopped, and
neither is a sub-workflow. But if such a step ends too late, its result no longer counts. Before, it could send the workflow another
way after a restart. See [lifecycle, 9.16](lifecycle.md) and the [handoff](handoffs/claude/WP-109-late-steps.md).

The time limit that a definition sets for a whole workflow had no effect: the engine ignores it. Now the registry keeps it as the
deadline of each new workflow, and the reconciler cancels a workflow that is late, also after a restart. See
[lifecycle, 9.17](lifecycle.md).

## Handled failures after a restart (WP-109)

If the process stopped while a workflow handled a failure in a `catch`, the failed step ran again. If it succeeded then, the workflow
went on as if nothing had failed. The failure is now recorded before its handling begins, and a retry waits only for the rest of its
delay. See [lifecycle, 9.13](lifecycle.md), [ADR 0035](adr/0035-record-a-failure-before-the-workflow-handles-it.md) and the
[handoff](handoffs/claude/WP-109-handled-failures.md).

## One failing service blocked all workflows (WP-110)

The engine's HTTP client had one circuit breaker for all calls of all workflows. When 10 of 20 calls had failed, every call of every
workflow was refused for 5 seconds, also to services that worked. It is now off. See [lifecycle, 9.8](lifecycle.md).

A service that did not answer was worse. Each call occupied a thread, and about 210 waiting workflows stopped the whole process until a
restart. Now one process makes a limited number of calls at the same time, for each service and in all. The others wait without a thread,
new starts are refused when too many wait, and a call ends after five minutes without an answer. T17 shows this with the delivered
settings. See [lifecycle, 9.19](lifecycle.md) and the [handoff](handoffs/claude/WP-110-overload.md).

A service that fails again and again gets one call at a time until it works, and if it says how long to wait (`Retry-After`), it is left
alone for up to five minutes. No call fails because of that. One caller can send 100 requests a second to one process and one tenant 300;
above that the answer is 429 with the time to wait ([lifecycle, 9.20](lifecycle.md),
[ADR 0038](adr/0038-limit-the-requests-of-each-caller-and-tenant.md)). These numbers are defaults that the owner still has to confirm.

WP-110 stays partial: shared retry budgets for models and agents are open.

Tests also stop the process and the database while many workflows run, and all workflows complete. After a lost checkpoint a process must
be replaced. Its liveness check asks for that as soon as the database works again. This helps only where a platform watches the check.

## Traces and logs of workflows (WP-112)

If a deployment turns tracing on, each sampled workflow has one trace with its start, its steps and its end, also if another process goes
on with it. The spans contain no data of the workflow. Services that the deployment names can continue the trace. Tracing stays off by
default. It was tried by hand with a real collector.

The log names the instance, the step and the kind of error when a workflow starts, ends or fails, also as JSON if a deployment asks for
it. The text of an error can contain data, so it appears only at the level DEBUG.

Nine alerts for workflows and a dashboard for Prometheus and Grafana are ready as files, and were tried with both. Nobody has
approved the thresholds yet. See [observability](operations-observability.md) and the
[handoff](handoffs/claude/WP-112-workflow-tracing.md).

All other log lines about one workflow now have its ID and step as fields, too.

Operators can ask where a workflow is: which steps are finished, which one follows, and what is still open, such as a human task or a
service call with an unknown outcome. See [lifecycle, 11.1](lifecycle.md).

## Releases and running workflows (WP-302)

A workflow goes on with the definition it began with. If a release has other content under the same version, the running workflows of
this version are held and reported, and go on when the former content is deployed again. Until now they went on with the new steps. T28
shows this, a rollout and a rollback with five releases one after the other. A new release can also replace the
old one replica by replica. Replicas of two versions can run at the same time (`tools/try_rolling_release.py`). Models, prompts and settings are not pinned. See [lifecycle, 9.21](lifecycle.md),
[ADR 0039](adr/0039-continue-a-workflow-only-with-the-definition-it-began-with.md) and the
[handoff](handoffs/claude/WP-302-definition-content.md).

## Backup and restore (WP-401)

After a restore, workflows do not repeat calls that the backup knows nothing of: a service that recognizes the key is asked again, and for
all others a person decides. A drill loses the database of a working application and goes on with its backup, another one restores a
PostgreSQL server from a base backup and its log. Open: agreed objectives for RPO and RTO, so T18 is not marked as automated, a drill with
much data, and archiving old audit chains. The last hashes of the audit chains can be kept outside of the database, so that neither a restore
nor an owner of the tables can hide missing events ([ADR 0045](adr/0045-keep-the-heads-of-the-audit-chains-outside-of-the-database.md)). See the [runbook](backup-and-restore.md),
[ADR 0044](adr/0044-treat-calls-as-uncertain-after-a-restore.md) and the [handoff](handoffs/claude/WP-401-backup-and-restore.md).

## Database role (WP-304)

The application can run with a role that does not own its tables: it adds audit events and records, but cannot change or remove them, and
a separate step migrates as the owner ([guide](../deploy/runtime-role.md),
[ADR 0046](adr/0046-run-the-application-without-the-rights-of-the-owner.md)). Tests run whole workflows and all cases with several replicas
with it. By default the application still accepts to be the owner, and warns. Open: roles for authors, approvers and operators, approved-state
snapshots, and the drill without the administration.

## Many waiting workflows (WP-405)

One process was measured with 10,000 waiting workflows. The measurement found four faults, which are corrected: each pass of the reconciler
asked the database about every waiting workflow, workflows went on one after the other after a restart, clients that kept starting new ones
kept them from going on, and a new process answered nobody until the engine had restored all. Open: separate machines, realistic payloads, a
soak test and agreed target numbers. Measured again with Flow 1.5.1: not slower, and 10,000 timers that are due at once complete in 94 seconds. See [capacity and tuning](capacity.md).

## Faults that stopped the whole process

While connecting the workflows, author tests found six faults in the checkpoint path. Each could stop every workflow of a process, and
some did so again after a restart: a cancellation during a checkpoint, many events at the same time, a repeated step, a completed retry,
a value that two records share, and a service that answers after its workflow has ended. All are fixed, each with a test that failed before. See the section on the checkpoint path in the
[handoff](handoffs/claude/WP-106.md).

## Verification on 2026-12-26

| Check | Result |
| --- | --- |
| Full build and every test, Linux, Java 21, PostgreSQL 16 | 3,060 tests for `9ea76ca`: one failed because of a test that was too tight, see below. Corrected, its class passes |
| By part | Contracts 240, runtime 1,394, test support 204, application 1,201, packaged process 21 |
| Earlier commits, built the same way | Pass: 3,054 tests (`c6c47d5`), 3,028 tests (`49d3dbd`; its library modules ran a second time, see below), 2,996 tests (`d0f0256`), 2,994 tests (the log of workflows), 2,951 tests (`a7f1024`), 2,908 tests (`50a37db`), 2,903 tests (`f681427`), 2,873 tests (`b562492`), 2,837 tests (`40bf529`), 2,748 tests (`60a5c77`) and 2,672 tests (`fbd240a`) |
| An earlier commit (`dab1e90`) in one process, as CI builds it | Pass: 2,508 tests |
| The build before the first of these changes, for comparison | Pass: 2,345 tests |
| T02 test against a copy without the agent rule, and one without the initiator rule | Fails in both, as it must |
| Acceptance status consistency | 17 annotated methods pass; T01, T02, T03, T07, T13, T17 and T28 are recorded as automated |
| Generated requirement and progress documents | Pass |
| Dependency boundaries and licence policy | Pass |
| Python tooling suite | 91 tests pass |
| Development compose validation | Pass |

The full build ran in parts on one machine, several at the same time, each of the application parts with its own copy of the tree,
network and database. During the run of `40bf529` the memory ran out, so 16 application classes and one class of the packaged process
ran again by themselves. The two real-Keycloak classes report no tests in this run, because their profile is opt-in. The T02 comparison
with the two copies ran on 2026-12-24.

CI passed for `d0f0256` on 2026-12-25: the whole suite in one process, both checks against a real Keycloak, the monitoring check and the
Windows check. On 2026-12-26 it ran again for `013082e`, where only this document had changed, and one check failed in two tests. Both faults depend
on the timing. A step could fail although its service had answered, and the metrics about service calls could be missing in the tests.
Both are fixed, with seven new tests. After that all checks passed for `82923cb`, which was merged as `c4e1bdb`, and for `8edcb74` and `7841b8c`. No independent review is claimed.

In the full build of `49d3dbd` one test failed at first: it names the version of the bundled operator policy, which has a new rule. With the
new version in the test, all library modules passed. The application parts had passed before, and were not repeated.

In the full build of `9ea76ca` one test of `EffectCallsTest` failed. It expects a second call within a time limit of 1.5 seconds, and the first answer took
496 milliseconds, so the second call was due when the limit ended. The product was right to send nothing. The test now has several seconds of
room. With a service that needs 600 milliseconds for each answer the old test fails, and the new one passes.

An earlier full build, of `fd694fe`, had one failure in 3,025 tests, in `RequestLimitsApiTest`. The test took for granted that of two requests in a row the second one is
refused. If the next share of the caller comes between the two, it is the first one. The old test failed in 1 of 20 runs in the same way,
the corrected one in none of 20.

## Check of 2026-11-19

The sections below are that check, as it was recorded. The initial inventory used baseline
`403fce08ab84b2eb637231b2c6c3393d33e9014d`, which matched local and remote main at the start of this check.
The recovery/status increment subsequently merged as `d476aa8d379ce3766b2d5c64ff1dea4e62ee7ea1`
after a full CI pass. The injected Flow validation proof then merged on 2026-11-20 (Dubai)
as `1a8716d320284d9849adf777ee24911968323b26` after its full CI pass.
The following increment corrects a deterministic local-listener registration race; its author checks
and remaining verification limits are recorded separately.

| Tracking source | Result on 2026-11-19 |
| --- | --- |
| Work packages | 53 total: 11 completed, 19 partial, 23 not started |
| Acceptance scenarios | 3 of 39 automated; no status promoted in this change |
| Applications | `app-runtime` runnable; `app-control` remains a skeleton |
| Pull requests at the start of the check | None open; PR #99 is merged |

The authoritative backlog remains [TODO.md](../TODO.md), generated from
[work-packages.json](plan/work-packages.json). Implemented components and passing component tests do not
complete packages whose production integration and acceptance gates remain open.

## Completed during this status check

- Added [research outcome crash recovery](handoffs/gpt/WP-108-research-outcome-recovery.md): an actual
  graph worker completes three reserved model calls and halts before outcome association. Fresh workers
  recover the same historical outcome after cancellation, survive a second halt, and refuse changed
  checkpoint bytes. Counts remain one entry, one outcome and three provider calls.
- Refreshed the plan's review date/baseline and replaced the obsolete open-PR summary with the checked
  repository state. Preserved every package and acceptance status.
- Aligned the contributor guide with the existing delivery agreement: active implementation may cross
  domain areas, required author checks remain mandatory, and independent project review follows implementation.
- Corrected portability documentation that claimed absent injected application tests and linked missing
  handoffs. Retained the standalone CTK evidence and made the remaining application checks explicit.
- Removed the ignored Flow input-validation setting and its unsupported enforcement claim. This
  configuration cleanup does not establish the missing application-level validation behavior.
- Fixed an inbox test's reused engine ID, which caused repeated test runs on the same development
  database to fail before reaching the engine-mismatch assertion.
- Added actual injected Flow checks for URI components and explicit/default JSON schemas, including
  inline/external resources and transformation order. The checked import refuses unknown formats before
  resource access; the raw SDK's JSON fallback remains a measured gap. See the
  [runtime proof](handoffs/gpt/WP-605-flow-runtime-proof.md).
- Corrected a default local-broker race that could detach a new listener while the last old listener
  of the same event type was removed. The raw SDK ordering is reproduced deterministically and the
  replacement keeps the new listener reachable. Configured transports retain their selection path;
  this local broadcast fix does not complete durable governed event delivery. See the
  [listener-race handoff](handoffs/gpt/WP-107-local-listener-race.md).

## Verification

| Check | Result |
| --- | --- |
| Generated requirement and progress documents | Pass |
| Python tooling suite | 91 tests pass |
| Development compose validation | Pass |
| Native Windows process-family cleanup | Four cases pass, including live/exited leaders and unrelated sentinels |
| New recovery IT, Windows Java 25 / PostgreSQL 16.15 | One test, zero failures/errors/skips; compilation targets Java 21 |
| New recovery IT, Linux Java 21 / PostgreSQL 16.15 | One test, zero failures/errors/skips |
| Linux contract/runtime/test-support suites | 1,413 tests pass; zero failures/errors/skips |
| Linux application unit sweep | 905 tests; one reused-ID fixture error, corrected and verified separately; no other failures/errors/skips |
| Corrected inbox suite, same database | 14 tests pass on each of two successive runs |
| Default Linux packaged-process suite | 19 tests pass; zero failures/errors/skips |
| Package after ignored-setting cleanup | Pass; no unrecognized configuration warnings |
| Acceptance status consistency | 12 annotated methods pass; all three recorded automated scenarios remain consistent |
| Dependency boundaries and license policy | Pass |
| Full CI for PR #146 | 2,337 tests in 286 XML suites; zero failures/errors/skips; merged tree equals tested tree |
| Injected Flow validation proof | Three tests, seven measured cases; zero failures/errors/skips on Linux Java 21 |
| New workflow fixture | Valid against pinned development 1.0.3 schema; no validation errors or lint warnings |
| Full CI for PR #147 | 2,340 tests in 287 XML suites; zero failures/errors/skips; merged tree equals tested tree |
| Final local-broker checks, Linux Java 21 | 15 selected tests pass; five compiled source copies match after line-ending normalization |
| Packaged identity and lifecycle recovery | Seven tests pass before the final transport-provider discovery guard; final boot checks rerun afterward |

The native Windows full build stopped in `oa-runtime`: 45 errors arise from the unavailable Cedar native
binding or its failed class initialization, and two filesystem tests cannot create symbolic links with the
current Windows privileges. The new standalone recovery test passes on Windows. These results do not
establish that the full application suite supports native Windows; Linux remains the CI verification environment.

The selected recovery command is in its handoff. The broad `mvn -B clean verify` run exited with the
single inbox fixture error. The corrected suite passed twice on the same database, and the default
packaged-process suite completed separately. The subsequent package build verified removal of the
ignored configuration setting. Those local author checks combined several runs. The subsequent
[full CI run](https://github.com/bassemZohdy/open-workflow-agentic/actions/runs/44440610397) passed
the complete reactor before PR #146 merged. Its [retained proof](handoffs/gpt/evidence/WP-108-research-outcome-recovery/ci-verification.json)
includes the exact checked tree and parsed report totals. The Flow validation increment also passed
its [full CI build](https://github.com/bassemZohdy/open-workflow-agentic/actions/runs/44541334921)
before merge; its [retained evidence](handoffs/gpt/evidence/WP-605-flow-runtime-proof/ci-verification.json)
records the parsed reports and tree match. The local-listener correction has passed selected author checks;
its own full combined-tree CI remains required. Its
[manifest](handoffs/gpt/evidence/WP-107-local-listener-race/local-verification.json) preserves the packaged-run
source difference and does not claim the historical intermittent identity failure is explained or closed.

The [verification manifest](handoffs/gpt/evidence/WP-108-research-outcome-recovery/local-verification.json)
records commands, counts, source and log digests, the original local failure and verification limits. Original
XML and process logs remain under `target/project-status-linux*`. The opt-in real-Keycloak profiles
were not executed: their two classes report zero tests in the default process run. No provider proof
or production-readiness claim follows from the passing default suite.

## Remaining delivery gates

Continue WP-108's governed adapter and effect-aware Flow recovery, including production authority,
approved target/provider sources, effective database grants, current output authorization and end-to-end
failure tests. The new recovery proof reconstructs historical facts with fixture authority; it does not
activate an automatic recovery dispatcher or authorize private output release.

The open repository issues remain:

- [#75: intermittent identity recovery](https://github.com/bassemZohdy/open-workflow-agentic/issues/75):
  the race in the listener registration of the SDK gives exactly this failure, and `AtomicInMemoryEvents` prevents it
  ([handoff](handoffs/gpt/WP-107-local-listener-race.md)). The log of the failing run is lost. The owner decides about closing it.
- [#76: supported-only production identity profile](https://github.com/bassemZohdy/open-workflow-agentic/issues/76):
  the owner selected supported features only; implementation, threat-model and live Flow proof remain open.
- [#26: framework upgrade assessment](https://github.com/bassemZohdy/open-workflow-agentic/issues/26):
  everything is on the newest 3.x line since January 2027. Quarkus 4 waits for the final Quarkus Flow 2 (decision D-8).

The rest of the 42 unfinished packages, their dependencies and decisions remain visible in the generated
backlog. No deployment, production identity-profile approval or independent final project review is claimed.
