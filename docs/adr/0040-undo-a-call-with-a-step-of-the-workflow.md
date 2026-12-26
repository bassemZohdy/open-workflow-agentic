# ADR-0040: Undo a call with a step of the workflow

**Status:** Proposed; implemented for `call: http`

**Date:** 2026-12-26

**Owners:** WP-108 (effect ledger) and WP-107 (T13); extends [ADR 0036](0036-call-services-from-workflow-steps-through-the-effect-ledger.md)

## Context

A workflow charges a customer, and then it cannot ship. A step in a `catch` pays the money back. The ledger could already record that one effect undoes another, but no step used it. For the platform the refund was a call like any other. So:

- The refund was sent even if the charge had been rejected.
- If the service refused the refund, nothing connected the two calls, and nobody saw that the customer was still charged.
- A `retry` could not surround both, because the platform did not know whether the next attempt had to charge again.

## Decision

1. **The deployment names the pair**: `agentic.effects.calls.<refund>.undoes=<charge>`. One step undoes one other step of the same definition.
2. **The start of the application checks the places.** Each run of the undo must belong to exactly one run of the earlier step. It can follow it in the same list, also if that step is inside a group or a `try` there, or it can be in the `catch` of the `try` around it. Parallel branches, loops around only the earlier step, and lists with a way back are refused.
3. **Only what was done is undone.** If the earlier call was rejected or never made, the step sends nothing, and its input is its output. If its outcome is not known, the step waits for it.
4. **The key of the undo depends only on the call that it undoes.** Whatever is repeated, the service gets one key for each call to undo.
5. **The earlier call counts as undone only when the service has confirmed that**, or somebody has recorded it.
6. **A refused undo is final.** The step fails, the earlier call still counts as done, and it is in the queue for somebody. There is a metric, an alert, and an entry in the operator view (`unresolvedCalls`), which stays after the end of the workflow.
7. **After an undo, the next attempt makes the call again**, with a new key. So a `retry` may surround both.

## Consequences

- An undo that could not be sent counts as unknown and not as refused, because a refusal is final. It is repeated within `replay-window`. Without one, somebody has to look.
- An undo holds two database connections while its service works, one for each of the two effects. The check at the start counts both.
- Nothing is undone by itself. If a workflow is cancelled or fails without such a step, what it did stays done. While an undo is open, a cancellation stops it, and `unresolvedCalls` shows it.
- Closing an entry by hand needs the operator interface of WP-108, as for unknown outcomes. That one accepts only running instances so far, so for an ended workflow the entry stays.

## Alternatives not taken

| Alternative | Why not |
|---|---|
| Undo everything by itself when a workflow fails | The definition decides what a failure means. Not everything can be undone, and the order matters |
| Find the pair by name or address | A wrong guess pays back something else |
| Undo the latest call of the earlier step | In a loop, that can be the call of another pass |
| Try a refused undo again with a new key | The service has decided. Without knowing why, a repetition can only do harm or nothing |
