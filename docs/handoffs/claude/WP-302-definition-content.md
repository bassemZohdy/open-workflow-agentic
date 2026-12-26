# WP-302 handoff: a workflow keeps the definition it began with

Status: implemented and author-checked. No independent review. WP-302 stays partial. The behaviour is described in
[lifecycle, 9.21](../../lifecycle.md), the decisions in [ADR 0039](../../adr/0039-continue-a-workflow-only-with-the-definition-it-began-with.md).

## Why

The registry pinned the name and the version of a definition, but not what it said. A release with other content under the same version
changed the running workflows of this version at the next restart, and nobody was told.

## Changed

- `DefinitionContent` writes a definition as JSON with sorted keys and compares it with a recorded one.
- `StepRecordingOperations` records the content with the engine's first record of a workflow, compares it before a restore, and deletes
  the reference with the other records. V77.22 adds `task.definition_content` and `task.running_definition`.
- `RestartRun` can run any number of lives, each with settings of its own.

## Checked

| Test | What it shows |
|---|---|
| `VersionRolloutTest` (T28) | Five releases one after the other on the same database, each a new process after a crash of the last one. Workflows of two versions run side by side and end with their own steps. After a rollback the newer ones wait, and go on later. With changed content the running ones wait and new ones start; after the correction the waiting ones go on. No finished step runs again |
| `DefinitionContentTest` | Comments, format and the order of keys do not count, and neither does who wrote the record. Ten kinds of changes do. Any text is the same after it was stored, also one that PostgreSQL cannot store as it is |

## Not done

- Replicas with different releases at the same time.
- Prompts, models, tools, policies and settings are not pinned, so T14 stays open.
- An alert for held workflows if there are several replicas. With one there is `WorkflowAbsent`, see [observability](../../operations-observability.md).
