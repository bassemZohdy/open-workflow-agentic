# WP-112: traces of workflows

Status: implemented and tested by the author, not independently reviewed. How it works and what the spans contain is in
[operations-observability.md](../../operations-observability.md#traces-of-workflows).

## What was built

- `WorkflowTracing` listens to the engine and makes a span for each step. For the time of a call, that span is the current one, so the
  existing spans of effects, models and agents become its children.
- The span of the start is stored in `task.instance_trace` in the transaction that creates the instance (V77_21). Later processes read it.
- `ServiceCalls` sends `traceparent` to the services that are named for it.

A trace cannot be one open span, because a workflow can live for weeks and the process may not. So all steps are children of the short
span of the start, and the whole run gets its span at the end.

## Evidence

| Test | What it shows |
|---|---|
| `WorkflowTracingTest` | Start, group, steps and run are linked. A handled error, a failure and a cancellation are visible. No span contains input, an address, the tenant, the caller or an answer. The header goes to the named service only |
| `WorkflowTracingTest.anEffectBelongsToItsStep` | The spans of an approved call are below the step that makes it |
| `TracingRestartTest` | The process crashes during the second of three steps. The next process continues the same trace with the second and third step and the run |

Seven faults were put into copies of the code, one in each. The tests noticed six. The other one concerns a cancelled step with a time
limit: the engine can report that as a timeout, and the trace then still says `cancelled`. In the tests the engine reported the
cancellation itself first, so no test covers that order.

## Not done

- A test with a real collector, and a dashboard for traces.
- Structured logs with the trace and the instance. The logs contain the correlation ID only during a request.
- A trace from a workflow through the agent interface to the model, in one test.
- Human tasks and events that wait in the database: their wait is visible as a step, but not who decided or sent something.
