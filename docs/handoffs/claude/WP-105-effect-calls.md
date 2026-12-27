# WP-105/WP-108 handoff: workflow steps call services through the effect ledger

Status: implemented and author-checked for `call: http`. No independent review. WP-105, WP-108 and WP-113 stay partial. The behaviour
is described in [lifecycle, 9.18](../../lifecycle.md), the decisions in
[ADR 0036](../../adr/0036-call-services-from-workflow-steps-through-the-effect-ledger.md). Parts of the area belong to GPT in the
execution plan; the work crossed areas under the delivery agreement.

## Why

After a restart the engine repeats the step that was running, and a `retry` repeats all steps of an attempt. The effect ledger was ready,
but no workflow step used it, so a service could be asked twice for the same thing.

## Changed

- `EffectCalls` wraps the engine's call of an approved step. It is the innermost wrapper, inside that of `TimeLimitGuard`, which can hold
  back a late answer for ever: the ledger must still get the answer.
- `ApprovedCalls` checks the settings against the definitions at the start. The position of a step is also its place in the JSON form of
  the definition.
- `StepOccurrences` tells which run of a step this is. It uses `task.step_place`, so the workflow needs its records.
- `EffectReplies` keeps the answers (`effect.reply`, V77.20). `StepRecordingOperations` deletes them with the workflow's records.
- `DurableEffects.executeScoped` is new: the same as `executeResourceScoped`, for a workflow instance itself. `JdbcEffectLedger` throws
  `EffectConflictException`, a kind of `IllegalStateException`, if a key stands for something else.

- With an approved step the application does not start if the HTTP client repeats requests by itself. A named client does by default.

## The operator interface (WP-108)

`EffectSettlement` is the way in for operators since ADR 0047. Before, only this was there:

The effects are bound to their instance (`effect.audit_scope`), and an unknown outcome is in `effect.manual_resolution`, as
`ManualEffectOperations` expects it. The step looks at the ledger every 5 seconds and goes on with a recorded outcome. Pull request 149
is not used.

## Checked

| Test | What it shows |
|---|---|
| `EffectCallsTest` | Real workflows: a lost answer repeats the call with the same key; the next attempt of a retry does not repeat a call, also inside a group, a loop and a second retry; each pass of a loop makes its own call; a step that the workflow comes back to makes another call; another request with the same key is refused; a service that does not run was not called, but one that stops after a lost answer may have been; an answer after the time limit of the call counts; without a guarantee the step waits until an outcome is recorded; nothing is sent after a cancellation or a time limit; a slow service does not hold up others; the audit trail knows of each call before the service |
| `EffectRestartTest` | If the service cannot be reached after the restart, the call still counts as open and keeps its key. The process stops after the service has acted and before it answers, and after the answer and before the step is recorded: the service acts once. A step that waits for somebody still waits, and goes on when the outcome is recorded |
| `ApprovedCallsTest` | Which approvals are accepted, and which steps are reported |

19 faults were put into copies of the code, one in each. The tests notice 17 of them. For one of these, a refused connection after a
crash that counts as "never sent", a test had to be added. The two others change nothing that a test could see:

- Without the check of the workflow's status, the ledger itself still refuses the call of a cancelled workflow.
- `StepOccurrences` counts only completed runs. Records of other runs can only come from a workflow that an earlier version has started.

## Not done

- `call: openapi`, `grpc`, `a2a` and `mcp`, scripts and containers. They are repeated as before.
- A question to the service about an earlier call (`EffectTarget.lookup`). Only the stored answer is looked up.
- Recording an outcome by hand, see above. A step that undoes another call was added later, see
  [ADR 0040](../../adr/0040-undo-a-call-with-a-step-of-the-workflow.md) and `UndoCallsTest`.
- A current-authority check of its own directly before the request. `agentic.identity.task-guard` checks before the step starts.
- An outcome that is still open when its workflow ends stays in `effect.manual_resolution`. No rule removes it, and the resolver of WP-108
  accepts only instances that run. The same is true for a call that the service refused to undo.
