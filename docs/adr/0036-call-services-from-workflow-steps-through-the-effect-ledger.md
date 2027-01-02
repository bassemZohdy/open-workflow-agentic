# ADR-0036: Call services from workflow steps through the effect ledger

**Status:** Proposed; implemented for `call: http`

**Date:** 2026-12-25

**Owners:** WP-105 (lifecycle), WP-108 (effect ledger) and WP-113 (service adapters); extends [ADR 0019](0019-how-workflow-instances-are-started-queried-cancelled-and-resumed.md)

## Context and observed evidence

After a restart the engine repeats the step that was running, and a `retry` repeats all steps of the attempt. If the step had called a service, the service was asked twice: a customer pays twice. The effect ledger can prevent that, but no workflow step used it.

Only the service can recognize that two requests are the same. For that it needs a key that is the same for each repetition, and different for each call that the workflow means. The engine has no such key.

## Decision

1. **The deployment approves single steps** (`agentic.effects.calls`): the definition, its version, the position, and what the service promises. By default there are none. Since 2027-01-02 the application does not start if a step can change something and is neither approved nor listed as harmless to repeat (`agentic.effects.repeatable`); before, the log only named these steps.
2. **The ledger and the audit trail know of the call before the service does.** Then the engine sends the request as always, with the key in a header.
3. **The key names a run that the definition asks for.** A pass of a loop has its own key. The attempts of a `retry` have the same one, so the next attempt gets the answer of the last one instead of a second call.
4. **An unknown outcome is not a failure.** The step repeats the call with the same key as long as the service promises to recognize it (`replay-window`). After that it waits until somebody has recorded the outcome. It neither fails nor goes on, because the workflow would then decide on something that nobody knows.
5. **Only known answers are failures**: the statuses that the deployment lists (`rejected-statuses`), and a request that was never sent. The next attempt then has a new key, because the ledger never changes a known outcome.
6. **The answer is kept until the workflow ends** (`effect.reply`). If somebody recorded that the call was done, but its answer is not known, the step fails with an error of its own.
7. **A `retry` with steps in its `catch` cannot surround an approved step.** These steps run between two attempts. If they take the call back, the next attempt has to repeat it, and otherwise it must not. The definition does not say which. Since [ADR 0040](0040-undo-a-call-with-a-step-of-the-workflow.md) this is possible if one of these steps is approved as the one that undoes the call.

## Consequences

- A service that keeps its promise does nothing twice, whenever the process stops. A service without one is never asked twice by the platform. This is not "exactly once": without a promise somebody has to look.
- A step can wait for a long time. The limits of the step and of the workflow still count. When the time of the step is over or the workflow ends, nothing more is sent, and the outcome stays open in the ledger.
- Recording an outcome by hand needs the operator interface of WP-108, which is not part of the application yet. Until then such a workflow can only be cancelled.
- The request must be the same when it is made again. If it contains the current time, for example, the step fails with a conflict instead of calling twice.
- Each approved step has its own threads, two by default, and each running call holds a database connection. All of them together may use half of the connections. Starts take only what is left of three quarters, so that both together never hold all of them ([capacity](../capacity.md)).
- An operator who retries a failed workflow starts a new one. It has other keys, so it makes all calls again.

## Alternatives not taken

| Alternative | Why not |
|---|---|
| All `call: http` steps, without approval | The ledger would wait for somebody after each lost answer, also where a repetition does no harm |
| The number that the engine gives each run | It counts each attempt, so a retry would have another key |
| A key written in the definition | Each author would have to get loops and retries right, and the platform would not know an open outcome |
| Let the step fail when the outcome is unknown | A `catch` would then handle something as failed that may have happened |
| An HTTP client of our own | The engine's client has the authentication, the addresses and the time limits of the definitions |
