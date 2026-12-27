# ADR-0048: Continue a workflow only with the approvals of its calls

**Status:** Proposed; implemented

**Date:** 2026-12-27

**Owners:** WP-302 (version pinning), WP-108; extends [ADR 0036](0036-call-services-from-workflow-steps-through-the-effect-ledger.md) and [ADR 0039](0039-continue-a-workflow-only-with-the-definition-it-began-with.md)

## Context and observed evidence

An approved call (`agentic.effects.calls`) carries a key, so that its service recognizes a repeated request. The approval is a setting of the deployment, and nothing kept it for running workflows. If a release lacked the approval, an interrupted call was made again like any other request, without its key, and the service did the same thing twice. `ApprovalRolloutTest` showed this before the change. Another header for the key has the same effect. Without its approval, a step that undoes a call (`undoes`) would also be made if there is nothing to undo.

Other settings do no such harm. Without its approval a question reaches nobody, and an event from a producer that is no longer approved is not used.

## Decision

1. **With its first record each workflow notes the approvals of its definition's calls** (V77.30, `task.running_definition.approvals`): the step, the header for the key, and which call the step undoes.
2. **A workflow that would lack one of them, or have another one, is not restored.** It is held in the same way as one whose definition has changed. The log names the steps.
3. **More approvals do no harm.** They are noted at the next restart.
4. **The other settings of a call may change at any time**, such as `replay-window` and `rejected-statuses`.
5. **A workflow from before V77.30** counts as unchanged at the first restart, and its approvals are noted then.

## Consequences

- **To withdraw an approval, set `replay-window=PT0S`** instead of removing it. Then no call is repeated, and an unknown outcome waits for a person. Remove the approval together with the definition version, when its last workflow has ended.
- A workflow is held even if the call in question is over, because a loop or a retry can lead back to it.
- New workflows start with the present approvals.

## Alternatives not taken

| Alternative | Why not |
|---|---|
| Go on with the approval that was noted | If a service no longer recognizes keys, its approval could not be taken away |
| Hold only a workflow whose ledger has an entry for the step | It would not notice the missing approval of a step that undoes a call |
| Note all settings and hold a workflow if any of them differs | Each new limit would stop all running workflows |
