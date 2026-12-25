# WP-110 handoff: overload and services that do not answer

Status: implemented and author-checked. No independent review. WP-110 stays partial, see the end. The behaviour is described in
[lifecycle, 9.19](../../lifecycle.md), the decisions in
[ADR 0037](../../adr/0037-bound-the-calls-to-each-service-and-let-the-others-wait.md).

## Measured

One machine with 4 processors, 400 workflows with three calls each, 20 callers that repeat a refused start, and a service that gives
no answer for 30 to 45 seconds.

| | Before | Now |
|---|---|---|
| Accepted while the service does not answer | 213, then the application stood still | 400 |
| Readiness check meanwhile | No answer within a second | At most 60 ms |
| Checkpoints | One timed out, and the process stayed broken | Healthy |
| After the service answers again | No workflow went on | All 400 completed within 5 seconds |
| Calls | 209 of 639 | 1,200, each once |

A burst against a service that works, 400 starts from 100 callers, was no problem before: 91 were accepted, the others got 503, and all
accepted ones completed with each step done once.

## Changed

- `ServiceCalls` wraps the engine's calls and decides with `CallQueue` which are made now. `InstanceService` asks it through
  `Backpressure` before it starts something new. A request with a known key is still answered.
- `ReadableAnswers` lets the engine read an answer without content (204, for example) and a text. Before, such a step failed although
  the service had done its work. An approved step (`agentic.effects.calls`) would have repeated the call until somebody recorded the
  outcome.
- `quarkus.flow.http.client.read-timeout` is five minutes. There was no limit before.

## Tests

| Test | What it shows |
|---|---|
| `OverloadTest` (T17) | 300 workflows, a service that does not answer, the delivered settings: starts are refused and repeated, the application stays ready, another service is still called, and then each step is done once |
| `ServiceCallsTest` | Limits, refused starts, cancelled and late calls that are not made, places that stay occupied, answers without content and with text |
| `SilentServiceTest` | The end of a call without an answer |
| `CallQueueTest` | Order, turns and random sequences: no place is lost and no call forgotten |
| `EffectCallsTest#anAnswerWithoutContentIsAnAnswer` | The same for an approved call, and the next attempt knows the answer |

15 faults were put into copies of the code, one in each. The tests noticed 9 of them. For four others tests were added: a late call of a
workflow that goes on, a call that cannot be made, another character set, and approved calls that were limited twice. The other two
change nothing that a test could see: the status of an error counts, whatever its content is, and the engine does not cancel a request.

## Restart and database outage

| Test | What it shows |
|---|---|
| `OverloadRestartTest` | 300 workflows, the process stops while they wait for a silent service. The next one resumes all of them, stays ready with 20 calls at a time, and repeats at most the 20 calls that had no answer |
| `DatabaseOutageTest` | 60 workflows, the database disconnects and then is silent. The process stays alive and answers its health checks within a second. When the database works again, it asks for a new process, and that one completes all workflows. Each approved call keeps its key |
| `SilentDatabaseTest` | A process without running workflows recovers by itself from a silent database |

What this found, and what changed:

- After a lost checkpoint, a process needs a restart, but nothing asked for it: only the readiness check failed. `CheckpointLiveness`
  now asks, as soon as the database works again.
- One login without an answer blocked all later ones for ever, and a query without an answer blocked the outbox. The driver has limits
  now. `SilentDatabaseTest` fails without either of them.
- Requests got 500 while the database could not be reached. Now it is 503, and the text says that they can be repeated.

- `GroupTimeLimitTest` failed once in a full build: "Error creating synthetic bean". It was the first use of the engine's HTTP client
  in that process, by two calls at the same time. The exact cause inside the container library is not known, and 52 million later
  creations by eight threads did not repeat it. `ServiceCalls` now creates these beans before the first workflow, which
  `FirstCallTest` checks.

The liveness check matters only where a platform watches it. In production, it should restart the process after a few failures.

## Not done

- Limits for each caller or tenant (rate limits). One caller can still fill the queue for all.
- Circuit breakers for each service, retry budgets that several workflows share, and an answer to `429` with `Retry-After`.
- Overload and outages with several replicas.
- An answer in another format than JSON or text still fails the step.
