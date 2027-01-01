# Outbox operational observations (WP-112)

This increment supports M16 with truthful outbox observations and a dashboard/
warning proposal. It does not establish a deployed monitoring service, a user
availability/latency SLO, full correlated Flow/graph/tool/model tracing or complete
WP-112. GPT owns these artifacts; `owner=runtime-operations` is a proposed warning
routing label, not an installed receiver or approved human on-call assignment.

## Signal contract v1

| Prometheus metric | Meaning |
| --- | --- |
| `agentic_outbox_unpublished` | Last successfully observed unpublished rows, including failed rows |
| `agentic_outbox_failed` | Last successfully observed retained poison rows |
| `agentic_outbox_unpublished_oldest_age_seconds` | Oldest unpublished age at that observation, zero for a successfully observed empty queue |
| `agentic_outbox_observation_healthy` | Latest completed database observation succeeded (1), failed or never succeeded (0) |
| `agentic_outbox_observation_age_seconds` | Monotonic elapsed seconds since last successful observation; NaN before the first success |

Before any successful observation the three lag gauges are NaN. A failed read
retains the last successful lag values, marks them unhealthy and lets observation
age increase. It does not claim an empty queue. A successful read restores health
and resets age. A process restart begins unknown; freshness is not durable state.

All five meters have no application labels: no tenant, subject, task, instance,
effect key, payload, credential or exception message. Prometheus adds controlled
job/target `instance` labels. Budget is five application series per scrape target for the outbox,
plus Prometheus infrastructure signals; deployments must bound their target list
and access. The example collector keeps these five application metrics and those of the
workflow alerts and dashboard below.
These are custom Micrometer names/version1, not new OpenTelemetry semantic
convention attributes; existing effect span schema1 and its tracing defaults are
unchanged. Private queue contents are never exported here.

Scrapes return the last completed observation without waiting for the database.
The first scrape can therefore show unknown values even when the database is
healthy. One background worker performs at most one observation at a time; a
stuck read holds that worker rather than blocking the scrape or spawning more
reads. The one-second cache bounds completed read-attempt frequency, including
failures. A stale success remains marked healthy until a failure completes, so
consumers must also check observation age. The query requests JDBC cancellation
after two seconds; a PostgreSQL lock test exercises timeout and recovery.
Connection acquisition and network failure can still hold the worker. Observations
do not make a whole scrape an atomic snapshot or certify business delivery.
Deployment connection timeouts and load budgets still need evidence.

## Collection and dashboard proposal

`deploy/observability/prometheus.example.json` is valid Prometheus configuration
(JSON is a YAML subset). It targets an example local runtime at127.0.0.1:8080 on
`/q/metrics`, every15s, job `open-workflow-agentic`. Change the approved private
target/security/retention settings for a real deployment. No service is started
by this repository change. Protect these operational counts with the deployment's
network/access controls; no collection endpoint is made public by this increment.

Import `outbox-dashboard.json` into a separately governed Grafana instance and
select its approved Prometheus datasource. The six time-series panels show up,
observation health/age and three lag values. Lag panels require a reachable target
AND a healthy observation no older than the candidate120s freshness window.
Missing/failed/stale telemetry remains missing, not a green
zero. Multiple replicas can report the SAME database-wide outbox: display by
target, never sum replica observations into a fictional queue total. This also
does not prove isolation across independently configured databases/tenants.

Promtool validates all six substituted query expressions. Actual Grafana import,
rendering, datasource permissions, deployed scrape/export loss, workload scale
and operator access are separate open rollout checks.

## Candidate warning policy and runbooks

The five warning delays below are engineering proposals for evaluation. They are
not an approved SLO, error budget, incident response time or paging policy. A
deployment owner must approve thresholds/routing/retention and exercise the
runbooks before enabling notifications. Queue age/count thresholds are deliberately
not fabricated without a delivery/recovery objective.

<a id="exporter-unavailable"></a>
### Exporter unavailable

`up=0` for2m. Check target discovery, private connectivity and process health;
separate a bad scrape path/auth configuration from an application outage. Inspect
readiness/checkpoint health through the authorized operations path. Do not reset
ledger/checkpoint state or restart from a workflow's first step. A target removed
from discovery has no `up` series: this rule cannot replace external monitoring
of target inventory or the monitoring service itself.

<a id="observation-missing"></a>
### Observation missing

Reachable `up=1` but no health series for2m. Check deployed version, registry,
metric filtering and scrape configuration. A missing observation is not proof
of zero queued rows. The dashboard does not fill it with zero.

<a id="observation-unavailable"></a>
### Observation unavailable

Reachable target, observation health0 for2m. Check authorized database availability,
pool exhaustion, schema/access and backend error class. Retained lag values are
historical. Recover storage/access first and verify a fresh successful sample;
do not delete/requeue rows merely because the observer failed.

<a id="observation-stale"></a>
### Observation stale

Last successful observation older than120s for1m while target remains reachable
and the last completed read was successful. Completed read failures use the
observation-unavailable warning instead of an additional stale warning.
Check a blocked/slow observation and scrape timing. Cached success is not fresh
success. Read-attempt caching does not cancel an executing database operation.
This threshold is an example, not an inferred maximum recovery time.

<a id="poison-rows"></a>
### Poison rows

A healthy observation within the candidate120s freshness window reports failed
rows for5m. Use authorized failure
inspection to identify the fixed error class and cause, preserve original rows,
repair the cause, then use the reviewed requeue operation if authorized. Relays
are at-least-once: verify consumer idempotency. A failed observer suppresses this
historical count warning in favor of observation failure; it does not clear rows.

## Alerts and dashboard for workflows

`workflow-dashboard.json` shows the service calls and their waiting time, failing services, refused starts and requests, the
outcomes of effects, what schedules and events have started, workflows that are not in the engine, and the database connections. `workflow-rules.json` has nine
warnings. Like those above they are proposals: a deployment owner has to approve the thresholds and who gets them.

The counters belong to one process each, so the panels add them up. They exist with the value 0 from the start of the process.
Otherwise Prometheus would first see a counter with the value 1 and not notice the first event, which can be the only one.
The labels contain fixed words only. The log names the workflow or the service, see [Logs of workflows](#logs-of-workflows).

On 2026-12-27 both dashboards were imported into Grafana 12.3.0, with Prometheus 3.7.3 and `prometheus.example.json` (other targets,
and a scrape each second). Prometheus read two processes of the packaged application, one after the other. It accepted all 14 alert
rules, and all panels showed data. That does not replace the approval of the thresholds.

<a id="starts-refused"></a>
### New workflows are refused

More than `agentic.calls.max-waiting` service calls wait for their turn, so a new start gets the status 503. Running workflows go
on. Look for a service that is slow or fails: in the panels, and in the log. The refusals end by themselves when fewer calls wait.
A higher limit helps only if the services can take the calls.

<a id="service-failing"></a>
### A service has been failing for a while

The service did not answer, or answered with 429, 502, 503 or 504, and has been getting one call at a time for ten minutes. The log
names it. The calls wait and go on when it answers again, but their steps can reach their time limit until then. Repair the
service. The runtime needs no restart.

<a id="effect-unknown"></a>
### Nobody knows whether a call has taken effect

The connection broke or the process stopped during a call through the effect ledger. If the service recognizes a repeated key, the
step repeats the call by itself, and the outcome `confirmed` follows. Otherwise the step waits until somebody has found out at the
service what happened. Look up the key of the call under `unresolvedCalls` in the operator view, ask the service about it, and
[record the outcome](lifecycle.md#settle-a-call). This also works after the workflow has ended. Do not start the workflow again: that
would make the call with another key.

<a id="effect-not-undone"></a>
### A service refused to undo a call

A workflow had to take back what an earlier call did, for example to pay money back, and the service answered with one of its
`rejected-statuses`. The platform does not try again. The earlier call still counts as done. The log names the workflow, and the operator
view of the workflow lists the call under `unresolvedCalls`, also after the workflow has ended. Somebody has to settle it with
the service, and then [record](lifecycle.md#settle-a-call) that it is `undone`.

<a id="scheduled-start-failed"></a>
### A schedule did not start its workflow

`failed`: the definition was missing, too many workflows wait, or the database did not answer. The next check tries again. `missed`:
planned times passed while no process ran, and only the latest one starts a workflow; or a restored database has lost them, and none does. The log and the audit event name the schedule and
the first missed time. Decide whether the others have to be made up for.

<a id="event-unusable"></a>
### A waiting step cannot read an event

The event was accepted and belongs to the workflow, but the step cannot read it, so the workflow goes on waiting. The log names the
workflow and the step. The producer has to send a correct event with a new ID.

<a id="audit-check-failed"></a>
### An audit chain is broken, or could not be checked

`broken`: events were changed, removed or added, or the chain no longer fits the head that is kept outside of the database. The log
names the chain and the first event that does not fit. If the database was restored, compare with the
[runbook for restores](backup-and-restore.md). Otherwise treat it as a security incident: keep the database, its backups and
the files with the heads as they are, and find out who had the rights of the owner. `failed`: the database or the directory for the
heads could not be used. The next check tries again.

<a id="workflow-absent"></a>
### Workflows are not in the engine

For ten minutes, workflows have been in the registry as running or waiting, but the engine does not have them, so they do not go on. The
log names each one after a start of the process, with the reason if its records could not be used. The audit events `instance.absent` name them
as well.

- "its definition has other content now": deploy the former content under this version again, and the new one under a new version
  ([lifecycle, 9.21](lifecycle.md)). The workflows go on after that.
- "its steps do not have the approval that they had when it began": approve these calls again in `agentic.effects.calls`, with the same
  header. With `replay-window=PT0S` no call is repeated ([lifecycle, 9.21](lifecycle.md)).
- The release does not have this version of the definition any more: deploy one that has it.
- The records are damaged, or gone without a recorded end: nobody can tell automatically how far the workflow was. Look at it with
  `GET /operations/instances/{id}`, and cancel it if it is not to go on.

`agentic_workflows_absent` is counted in each full pass of the reconciler. It is `NaN` before the first one. With several
replicas each one counts all workflows that no replica runs, so take the maximum and not the sum.

<a id="connections-exhausted"></a>
### Work waits for database connections

At each look for five minutes, something in this process waited for a connection of its pool. New starts and requests get 503, and a
checkpoint that waits for longer than half of `agentic.persistence.commit-timeout` stops the process. Compare the connections in use
with `quarkus.datasource.jdbc.max-size`:

- All are in use, and the database answers slowly: look there first, for locks and for statements that take long.
- All are in use, and the database is fast: more work comes than the pool can carry. Raise it, if PostgreSQL allows more connections
  ([capacity](capacity.md)), or start another replica.
- Few are in use: the database refuses new connections, or cannot be reached.

## Verification and remaining gates

Run the five actual OutboxMetricsTest methods, then:

```text
python tools/check_observability.py --promtool <verified-promtool3.17.0>
```

The checker requires actual non-skipped method XML, evaluates eight rule scenarios
against ALL five firing/non-firing alerts, evaluates the poison-panel values in
all eight healthy/unhealthy/stale/missing/recovery scenarios, tests NaN comparison
behavior and checks all dashboard query syntax. For the workflow alerts it evaluates each scenario against every alert, and
`WorkflowMetricsTest` proves that the running application exports each metric and outcome that an alert or a panel uses. The real Micrometer Prometheus registry test covers
the exact initial-failure NaN/export/recovery names; promtool's input fixture
format does not accept literal NaN samples, so the rule fixture separately checks
unavailable initial observation and evaluates `vector(0/0) > 0` to an empty vector.

The manual/PR `observability-contract` workflow verifies the upstream release
archive digest before using promtool3.17.0. Upstream release metadata observed
2027-01-01 is https://github.com/prometheus/prometheus/releases/tag/v3.17.0;
Linux archive SHA2569a73a05033c76ccec9dba2285eabdd897d347186908fa79417356f915fdb9427,
Windows archive SHA256855e5b8faef5b332da9ee49dd18cb14eaa8e215cdccf0a7e54c3f24cec39f3d9.
This is verification tooling, not a deployed Prometheus upgrade or recommendation.

Actual artifact results belong in the GPT handoff at their exact tested SHA.
The [dashboard render handoff](handoffs/gpt/WP-112-dashboard-render.md) records
actual isolated Grafana/Prometheus import, six synthetic failure/recovery states
and Windows process-family cleanup, with original screenshots and exact-source
CI evidence. Binary health uses red0/green1 and fixed0..1 axes; series colour is
the most recent value, while step history retains numeric status. Unknown age
can appear as an empty curve. Those local replay checks do not certify a deployed
receiver, private production access or alert delivery.
Until peer/current PR review and rollout checks pass, all of this is preparation.
Approved
SLIs/SLOs, collector/sampling/redaction/retention and production dashboard/alert
verification remain open. No package or acceptance status is promoted.

### Look at the outbox dashboard in a real Grafana

`tools/preview_observability.py` starts Grafana and Prometheus on this computer with recorded metrics. It needs a clean checkout and these files:

- `target/grafana-13.4.1` and `target/prometheus`, for example copied with `docker cp` out of the images `grafana/grafana:13.4.1`
  (`/usr/share/grafana`) and `prom/prometheus:v3.17.0` (`/bin/prometheus`);
- `target/dashboard-preview-tools.json` with `grafanaVersion`, `prometheusVersion` and `grafanaHome`, the full path of the first;
- a directory with `http-metrics.prom` and `metrics-initial.prom`, which `OutboxMetricsEndpointTest` and `OutboxMetricsTest` write to
  `target/observability` of their modules.

```sh
python3 tools/preview_observability.py --sample-root target/preview-samples --source-sha "$(git rev-parse HEAD)"
```

Then type a state: `healthy`, `initial`, `stale`, `exporter-down`, `collector-down` or `recover`. The script compares the values of all panels
and prints the address of the dashboard. `stop` ends everything that it started. On Linux, end it with `stop`: if the script itself is killed,
Grafana and Prometheus go on.

## Traces of workflows

With tracing on (`quarkus.otel.sdk.disabled=false`, off by default) each workflow that is chosen by the sampler has one trace. Whatever
later processes do with the workflow belongs to it too, because the start is stored with the instance (`task.instance_trace`).

| Span | What it covers |
|---|---|
| `oa.workflow.start` | Accepting and starting the workflow. The other spans are below it |
| `oa.workflow.step` | One run of a step. The steps of a group are below the group. Effects, models and agents that run inside a step are below the step |
| `oa.workflow.run` | The whole time from the start to the end, written at the end |

| Attribute | |
|---|---|
| `oa.workflow.instance`, `oa.workflow.definition`, `oa.workflow.definition.version` | Which workflow it is |
| `oa.correlation.id` | The `X-Correlation-ID` of the start request, which the logs of that request contain too |
| `oa.workflow.step`, `oa.workflow.step.iteration`, `oa.workflow.step.retry` | The place in the definition, and which run of it |
| `oa.workflow.outcome` | `completed`, `failed`, `cancelled`, or `abandoned` for a step that was still open when its workflow ended |
| `oa.workflow.error` | The kind of error of the specification, such as `communication`. Other kinds are `other` |

- **No data of the workflow is in the spans:** no input, output, address, tenant, caller or error text. Names from definitions are, and
  so is the correlation ID, which the caller chooses. Callers should not put personal data in it.
- **A process that crashes** loses the spans of the steps that run at that moment, and those that it has not sent yet. The steps run
  again in the next process and get new spans there.
- **Other services** get the header `traceparent` only if they are named in `agentic.calls.send-traceparent-to`, for example
  `https://agents.example.com`. The agent interface of this platform continues such a trace if
  `agentic.observability.accept-agent-traceparent` is on.
- **Cost:** with tracing on, one row for each sampled workflow, and one database query for each workflow in each process that runs it.

- **Where they go:** set `quarkus.otel.exporter.otlp.endpoint` (default `http://localhost:4317`, gRPC). For HTTP also set
  `quarkus.otel.exporter.otlp.protocol=http/protobuf` and use port 4318. By default one of ten workflows is traced
  (`quarkus.otel.traces.sampler.arg`).
- **If the collector is away,** workflows go on as usual, and the log has a warning `Failed to export`. The spans of that time are
  lost, and later ones arrive again. Run a collector close to the application if that matters. A normal stop sends the last spans.

Tests: `WorkflowTracingTest`, `TracingRestartTest`. On 2026-12-27 the packaged application was also tried by hand with the
OpenTelemetry Collector 0.139.0, over gRPC and HTTP: seven workflows across a crash, a collector that went away and came back, and a
normal stop. Every workflow kept its one trace. Not tried: TLS and authentication to the collector.

## Logs of workflows

The application logs when a workflow starts and how it ends, and each step that fails. The facts are in the text and also in separate
fields.

| Line | Level |
|---|---|
| `workflow … starts` | INFO |
| `workflow …: step … has failed: communication, status 404 (…)`. The workflow can handle that and go on | INFO |
| `workflow … has completed`, `workflow … was cancelled` | INFO |
| `workflow … has failed: communication, status 500 (…)` | WARN |

| Field | |
|---|---|
| `oa.instance` | The ID that callers and operators use. A sub-workflow has none |
| `oa.engine-instance` | The engine's own ID, which some other lines contain |
| `oa.definition`, `oa.definition.version`, `oa.step` | The place in the definition |
| `oa.outcome` | `starting`, `completed`, `failed`, `cancelled` |
| `oa.error` | The kind of error, as in the traces |
| `correlationId` | The one of the start request |
| `traceId` | Only if the workflow is traced |

- **For a log system** set `QUARKUS_LOG_CONSOLE_JSON_ENABLED=true`. Each line is then one JSON object, with the fields under `mdc`.
- **No data of the workflow is in these lines.** The text of an error can contain some, so it is logged at DEBUG only
  (`QUARKUS_LOG_CATEGORY__IO_GITHUB_BASSEMZOHDY_OPENWORKFLOW_AGENTIC_RUNTIME_LIFECYCLE_WORKFLOWLOG__LEVEL=DEBUG`).
- **Do not set `quarkus.flow.tracing.enabled=true` in production.** The engine then logs each step with the whole input and output.
  It does that in development and in tests.
- **Other lines about one workflow**, for example of the reconciler, of human tasks or of calls, have `oa.instance` or `oa.engine-instance`, and
  `oa.step` if they are about a step. The line `workflow … starts` has both IDs. Lines about a grant or an audit chain name only that.
- After a crash the next process does not log that it goes on with a workflow.

Test: `WorkflowLogTest`.
