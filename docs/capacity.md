# Capacity and tuning

**Status:** first measurements (WP-405). They are author measurements on one machine, and no promise for another one.

## 1. What was measured

One process with 10,000 workflows. Each waits for an event. The application, PostgreSQL 16 and the clients shared 4 CPUs and 16 GB, so
separate machines should do better. Settings as delivered.

| What | Result |
|---|---|
| Start of the workflows, with 10 clients | about 60 in a second |
| An idle process with 10,000 waiting workflows | 6% of one CPU, less than 550 MB of Java heap, about 20 connections |
| 500 events for 500 workflows at the same time | received in 4 seconds, all used after 12 |
| New process after a crash: from the end of the lease until all 10,000 go on | about 100 seconds |
| The same with 1,500 workflows, while clients start thousands of new ones | about 30 seconds |
| New process after a stop: until it answers | 23 seconds, without `restore-before-start` 62 |
| The same: until all 10,000 go on | about 2 minutes |

Not measured: several machines, large payloads, days of operation, many due timers at once. There are no agreed target numbers yet.

## 2. What limits what

| Setting | Default | When to change it |
|---|---|---|
| `quarkus.datasource.jdbc.max-size` | 50 | **PostgreSQL must allow this for all processes together.** Its own default is 100 connections, some of them reserved. That is not enough for two full pools, or for the old and the new process of a release at the same time. Raise `max_connections` or lower the pool. A small pool leaves fewer places to starts: a quarter stays free, and approved calls can hold up to half |
| `agentic.lifecycle.max-concurrent-starts` | 4 | More starts at the same time. Others get 503 and repeat the request with the same key. Each start holds one connection and needs another one now and then |
| `agentic.reconciler.parallel-repairs` | 3 | How many workflows go on at the same time after a restart. It uses the places of the starts and leaves one of them, so raise both |
| `agentic.reconciler.restore-before-start` | 10 seconds | How long the start waits for the engine to restore workflows, before the application answers. The rest goes on later |
| `agentic.lifecycle.stop-patience` | 10 seconds | How long a normal stop waits for the answers of services. If they usually take longer, raise it, and let the platform wait longer before it kills the process |
| `agentic.reconciler.interval` | 30 seconds | A shorter one finds the workflows of a lost process sooner |
| `agentic.replicas.lease` | 30 seconds | The same. Too short, and a pause of the process or of the database looks like its loss |
| `agentic.calls.*` | see [9.19](lifecycle.md) | Calls of services at the same time. This is often the real limit of a workflow |
| `agentic.requests.*` | see [9.20](lifecycle.md) | Requests of one caller or tenant in a second |

## 3. Advice

- **Liveness and startup checks.** The application answers after its start, plus up to `restore-before-start`. Give a startup check at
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
The numbers above are older: they come from a throw-away test, with Quarkus Flow 1.2.0. The parts that must not get worse
have permanent tests: `ReconcilerManyWorkflowsTest`, `ReplicaLoadTest`, `OverloadTest` and `OverloadRestartTest`.
