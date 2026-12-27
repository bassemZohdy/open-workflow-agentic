# ADR-0047: Let operators settle the calls that nobody knows the outcome of

**Status:** Proposed; implemented

**Date:** 2026-12-27

**Owners:** WP-108 (effect ledger); extends [ADR 0036](0036-call-services-from-workflow-steps-through-the-effect-ledger.md) and [ADR 0040](0040-undo-a-call-with-a-step-of-the-workflow.md)

## Context

If the answer of a service is lost and the service does not recognize a repeated key, the step waits "until somebody has recorded the outcome". Nobody could. The parts were there, but not connected:

- `ManualEffectResolver` checks the token, the policy and the audit trail before it writes an outcome. No route led to it, and its tables were a draft (`proposed/V80`).
- It accepted only running workflows. With the default settings one lost answer keeps a workflow waiting. If it is cancelled for that reason, nobody can close the entry any more.
- A call that a service refused to undo could not be closed either.

## Decision

1. **An operator records what became of a call**: `POST /operations/instances/{id}/calls/settle`, with the key of the call, the outcome (`done`, `not-done` or `undone`) and a reason. It needs a verified token of a user with `oa.recover`, like the other decisions of this kind. The operator view shows the keys.
2. **The workflow may have ended.** What a service has done does not depend on that. The row locks and the lock of the ledger remain, so an outcome cannot be recorded while the call is being made.
3. **A settled undo also settles the call that it was to undo.** If it was done, the earlier call counts as undone. If not, the earlier call waits for somebody. Otherwise only a step could do this, and after the end there is none.
4. **`undone` is only for a call that the service refused to undo.** It says that somebody has done it in another way.
5. **A decision is final**, like every known outcome. The decision, with the reason, is kept in `effect.manual_decision` (`V77_27`) and cannot be changed. Its event is in the audit trail before the ledger takes the outcome; the database checks that. The reason is not in the audit trail, because it can name persons.
6. **After the end of a workflow, a call that a process did not finish is listed too.** If the workflow is cancelled before it comes back to such a call, no step can note that its outcome is not known.
7. **The answer of the service cannot be supplied.** A step whose call was `done` still fails with `effect-without-answer` (ADR 0036). The definition can handle that.

## Consequences

- A waiting step goes on within about five seconds. This also holds while it pauses between repetitions of the call, which can take hours if the service recognizes keys for a long time.
- The operator view now shows the key that the service got. It is no secret, but whoever can call the service directly could repeat the call with it. The view needs `oa.inspect`.
- Whoever has `oa.recover` can record a wrong outcome. If they record `not-done` for a call that was done, the next attempt makes it again. The audit trail names them. A second person does not have to agree.
- The draft pull request 149 has another way in, for unknown outcomes of running workflows only. It does not install the tables. It is not used here.

## Alternatives not taken

| Alternative | Why not |
|---|---|
| Write the outcome into the ledger with SQL | No check of rights, no record of who decided |
| Settle all open calls when a workflow is cancelled | Nobody has looked. An invented outcome is worse than an open one |
| Let the operator enter the answer | The next steps would work with data that no service has given, and the platform could not tell the difference |
| Only a list of outcomes without a reason | Later nobody would know how the operator knew it |
