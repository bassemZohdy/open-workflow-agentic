# ADR-0037: Bound the calls to each service, and let the others wait

**Status:** Proposed; implemented for `call: http` and `call: openapi`

**Date:** 2026-12-25

**Owners:** WP-110 (resilience and overload); extends [ADR 0019](0019-how-workflow-instances-are-started-queried-cancelled-and-resumed.md)

## Context and observed evidence

The engine occupies a thread of the application for each call until the service has answered. A test with a service that never answers, and with callers that repeat a refused start, brought the application down: about 210 workflows occupied all threads, the readiness check gave no answer any more, a checkpoint timed out after 30 seconds, and the process declared itself broken for good. All 213 accepted workflows stood still, also after the service answered again, until a restart. The existing limit counts only workflows that are starting, not those that run.

## Decision

1. **One process makes 20 calls at a time to one service, and 100 to all together.** A service is a scheme, a host and a port. The application does not start if the calls could take more than three quarters of its threads.
2. **The other calls wait in the workflow's own step, without a thread.** The services take turns. A waiting call is no failure, and a workflow notices nothing but the time.
3. **While 1,000 calls wait, no new workflow is started** (503, as for too many starts). What was accepted goes on. Nothing is stored for a refused start, so the caller repeats it with the same key.
4. **A call that nobody waits for any more is not made**: its workflow has ended, or its time is over.
5. **A call ends after five minutes without an answer.** Without that, a silent service would keep its places for ever.
6. **A call keeps its place until the service has answered or the call has ended**, also when the workflow goes on without it, because the thread is still occupied.

## Consequences

- A slow service holds up the workflows that call it, and no others, until five services at a time do not answer. Then calls to all services wait, but the API, the checkpoints and the health checks still work.
- The time in the queue counts for the time limit of the step. So a step can fail with a timeout although its service was never asked.
- Too many calls waiting for one service refuse the start of all workflows, also of those that never call it. The process cannot know what a new workflow will call.
- A service that needs more than five minutes needs a higher `quarkus.flow.http.client.read-timeout`. This changes the behaviour of existing workflows.
- The limits count in each process. Several replicas together make more calls.
- Steps that go through the effect ledger keep the limit of their approval ([ADR 0036](0036-call-services-from-workflow-steps-through-the-effect-ledger.md)). Model calls and the agent steps have their own.

## Alternatives not taken

| Alternative | Why not |
|---|---|
| Fail a call when its service is busy | An accepted workflow would fail because of load, and each definition would have to handle that |
| A circuit breaker for each service | It makes a call fail that could simply wait. It can be added for services that say they are overloaded |
| Virtual threads for all work of the engine | The calls would no longer block the others, but nothing would limit them: connections, memory and the service itself would be the next to give in |
| Limit the number of running workflows | Most of them wait for a person, an event or a time, and need nothing |
| Smaller limits for each workflow definition | The service is what is slow, and several definitions call the same one |
