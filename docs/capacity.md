# Capacity and tuning

**Status:** first measurements (WP-405). They are author measurements on one machine, and no promise for another one.

## 1. What was measured

One process with 10,000 workflows, on 2027-01-01 with `tools/measure_capacity.py`, one run each. The application, PostgreSQL 16 and the
clients shared 4 CPUs and 16 GB, so separate machines should do better. Settings as delivered. In the middle the present version, on the
right the one before the update of January 2027 (`6f3bfa0`, Quarkus Flow 1.2.0).

| Each workflow waits for an event | Flow 1.5.1 | Flow 1.2.0 |
|---|---|---|
| Starts in a second, with 10 clients | 94 | 91 |
| The process while nothing happens | 6% of one CPU, 690 MB of memory, 17 connections | 5%, 700 MB, 17 |
| New process after a crash: until it is ready | 15 seconds | 5 seconds |
| The same: until all 10,000 go on | 52 seconds | 60 seconds |
| 500 events for 500 workflows at the same time | received in 9 seconds, all used after 10 | the same |

"Ready" is the answer of `/q/health/ready`. Both versions open their port after 5 seconds, and then restore workflows for the 10
seconds of `restore-before-start`. The earlier one said that it was ready before it had done that, the present one says so after it.

| Each workflow has a `wait` | Flow 1.5.1 |
|---|---|
| Starts in a second, with 10 clients | 94 |
| 10,000 timers that are due at once, because no process ran: until the new process is ready | 18 seconds |
| The same: until all 10,000 workflows have completed, each with one call of a service | 94 seconds |

An earlier measurement, with Flow 1.2.0 and another test, had several replicas. Then a new process begins to take over when the lease of the
lost one has ended. That took about 100 seconds for 10,000 workflows, and about 30 seconds for 1,500 while clients started thousands of
new ones.

Not measured: several machines, large payloads, days of operation. There are no agreed target numbers yet.

## 2. What limits what

| Setting | Default | When to change it |
|---|---|---|
| `quarkus.datasource.jdbc.max-size` | 50 | **PostgreSQL must allow this for all processes together.** Its own default is 100 connections, some of them reserved. That is not enough for two full pools, or for the old and the new process of a release at the same time. Raise `max_connections` or lower the pool. A small pool leaves fewer places to starts: a quarter stays free, and approved calls can hold up to half |
| `agentic.lifecycle.max-concurrent-starts` | 4 | More starts at the same time. Others get 503 and repeat the request with the same key. Each start holds one connection and needs another one now and then |
| `agentic.reconciler.parallel-repairs` | 3 | How many workflows go on at the same time after a restart. It uses the places of the starts and leaves one of them, so raise both |
| `agentic.reconciler.restore-before-start` | 10 seconds | How long the engine restores workflows before the application is ready. The rest goes on later |
| `agentic.lifecycle.stop-patience` | 10 seconds | How long a normal stop waits for the answers of services. If they usually take longer, raise it, and let the platform wait longer before it kills the process |
| `agentic.reconciler.interval` | 30 seconds | A shorter one finds the workflows of a lost process sooner |
| `agentic.replicas.lease` | 30 seconds | The same. Too short, and a pause of the process or of the database looks like its loss |
| `agentic.calls.*` | see [9.19](lifecycle.md) | Calls of services at the same time. This is often the real limit of a workflow |
| `agentic.requests.*` | see [9.20](lifecycle.md) | Requests of one caller or tenant in a second |

## 3. Advice

- **Liveness and startup checks.** The port opens after the start, and the application is ready up to `restore-before-start` later. Give a startup check at
  least a minute. A platform that ends the process earlier starts all over again each time.
- **More replicas** share the workflows only as they start. Workflows do not move from a busy replica to an idle one. Leave each one
  enough memory and connections to take over those of a lost one.
- **Watch** the starts that were refused, the waiting calls, the workflows that are not in the engine, and the outbox lag
  ([observability](operations-observability.md)).
- **Memory** grows with the workflows that run or wait, and with their input and results, because the engine keeps them all. Measure with
  your own payloads.

## 4. How to measure again

```bash
python3 tools/measure_capacity.py [--ref <git ref>] [--events 500] [--timers 500]
```

It needs an empty database. It starts the workflows, kills the process, and lets the next one take them over when all timers are due.
The parts that must not
get worse have permanent tests: `ReconcilerManyWorkflowsTest`, `ReplicaLoadTest`, `OverloadTest` and `OverloadRestartTest`.
