# ADR-0039: Continue a workflow only with the definition it began with

**Status:** Proposed; implemented

**Date:** 2026-12-26

**Owners:** WP-302 (version pinning); extends [ADR 0019](0019-how-workflow-instances-are-started-queried-cancelled-and-resumed.md)

## Context and observed evidence

The registry keeps the name and the version of each workflow's definition. Nothing kept what this version said. If a release brought other content under the same version, a running workflow went on with the new steps after the restart, and nobody was told. The engine only notices a step that is missing altogether.

M09 asks that new releases never change the meaning of running work.

## Decision

1. **The content is recorded with the engine's first record of a workflow**, in the same transaction (V77.22): once for each content in `task.definition_content`, and a reference for each running workflow in `task.running_definition`. The reference is deleted when the workflow ends.
2. **A workflow whose definition says something else now is not restored.** All others are. The log names the workflow, the reason and the way out. The registry row stays as it is, as for records that cannot be read.
3. **The way out is to deploy the former content under its version again,** and the new content under a new version. The workflow then goes on where it was. An operator can also cancel it.
4. **Only what a definition says counts.** Comments, the format and the order of keys do not. If the text differs, the recorded one is read and written again with the present SDK, so that an upgrade of the SDK does not stop workflows.
5. **A workflow from before V77.22 counts as unchanged** at the first restart, and its content is recorded then.

## Consequences

- A corrected definition needs a new version, also for a small correction. Workflows that run already do not get the correction.
- New workflows start with the new content, even if the version is the same. The start of the application is not refused.
- A held workflow does not run, but its time limits do. By default one that waits fails at its deadline ([lifecycle, 9.2](../lifecycle.md)).
- The rows of `task.definition_content` are never deleted. There is one for each content that ever ran.
- Prompts, models, tools, policies and the configuration are not part of this. A change of those still applies to running workflows. Only the approvals of calls are held since [ADR 0048](0048-continue-a-workflow-only-with-the-approvals-of-its-calls.md).

## Alternatives not taken

| Alternative | Why not |
|---|---|
| Record a checksum only | An upgrade of the SDK can write the same definition differently, and all workflows would stop |
| Go on with the recorded content instead of the deployed one | The engine knows one definition for each version, and approvals name steps of the deployed one |
| Refuse to start the application | One mistake would stop all other workflows, too |
| Leave it to the review of releases | Nobody would notice the mistake |
