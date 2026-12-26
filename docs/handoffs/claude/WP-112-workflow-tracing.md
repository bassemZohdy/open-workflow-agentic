# WP-112: traces and logs of workflows

Status: implemented and tested by the author, not independently reviewed. How it works and what the spans contain is in
[operations-observability.md](../../operations-observability.md#traces-of-workflows).

## What was built

- `WorkflowTracing` listens to the engine and makes a span for each step. For the time of a call, that span is the current one, so the
  existing spans of effects, models and agents become its children.
- The span of the start is stored in `task.instance_trace` in the transaction that creates the instance (V77_21). Later processes read it.
- `WorkflowLog` logs the start, the end and the failed steps, in the text and as fields. `WorkflowFacts` reads the ID, the correlation ID and
  the trace of a workflow once for both.
- `OwnContext` gives each call a context of its own. Quarkus keeps the current span in a context that all threads of a request share, and
  steps follow each other in such threads. In about 1 of 20 runs a late thread put its own span back, and the spans of the next step got
  the wrong parent. With the change, 330 runs had none.
- `ServiceCalls` sends `traceparent` to the services that are named for it.

A trace cannot be one open span, because a workflow can live for weeks and the process may not. So all steps are children of the short
span of the start, and the whole run gets its span at the end.

## Evidence

| Test | What it shows |
|---|---|
| `WorkflowTracingTest` | Start, group, steps and run are linked. A handled error, a failure and a cancellation are visible. No span contains input, an address, the tenant, the caller or an answer. The header goes to the named service only |
| `WorkflowTracingTest.anEffectBelongsToItsStep` | The spans of an approved call are below the step that makes it |
| `WorkflowLogTest` | With the settings for production and JSON lines: a handled failure, a failure and a cancellation have the right lines and fields. The whole log contains no input, address or answer. The line about a late answer has its workflow and step, and a thread does not keep these fields |
| `WorkflowMetricsTest` | The application exports each metric and outcome that the alerts and the dashboard use, before anything has happened |
| `tools/check_observability.py` | Each alert fires in its scenario and stays silent in the others, also after a restart |
| `TracingRestartTest` | The process crashes during the second of three steps. The next process continues the same trace with the second and third step and the run |

Seven faults were put into copies of the code, one in each. The tests noticed six. The other one concerns a cancelled step with a time
limit: the engine can report that as a timeout, and the trace then still says `cancelled`. In the tests the engine reported the
cancellation itself first, so no test covers that order. Of five faults in the log and in `OwnContext` the tests notice four, and the other one is
the same order again.

## Not done

- A test with a real collector, and a dashboard for traces.
- The dashboard for workflows has not been opened in Grafana. Its queries passed the syntax check of promtool.
- One name for all lines: those that know only the engine's ID have only that one. The line about the start has both.
- A trace from a workflow through the agent interface to the model, in one test.
- Human tasks and events that wait in the database: their wait is visible as a step, but not who decided or sent something.
