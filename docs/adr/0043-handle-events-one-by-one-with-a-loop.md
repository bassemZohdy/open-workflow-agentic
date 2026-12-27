# ADR-0043: Handle events one by one with a loop, not with foreach

**Status:** Proposed; implemented

**Date:** 2026-12-26

**Owners:** WP-107 (events); extends [ADR 0031](0031-answer-listens-for-approved-producers-only-from-the-inbox.md) and [ADR 0041](0041-collect-events-until-another-one-comes.md)

## Context and observed evidence

A `listen` can have a `foreach` with steps for each event. The platform refused it for events of approved producers, and left it to the engine for all others. A test with the pinned engine (serverlessworkflow 7.35.3) and two events shows:

1. **The steps for both events run at the same time**, at the same position. Both events got the number 0.
2. **A failure in these steps is lost.** The workflow stays `RUNNING` and never ends.
3. **After a restart** the engine listens again. It has no record of which events it has handled.

A loop around a `listen` to `one` or `any` has none of these problems. Each round takes the next event in the order of receipt, and every step is recorded with its round.

## Decision

1. **A step with `foreach` fails when it begins to wait**, whoever sends its events. The error says to use a loop.
2. **The loop is the supported way**, and is tested as such: with an event that ends it, and with a crash at an event in the middle ([lifecycle, 12.2](../lifecycle.md)).
3. **`all` with several filters for one type stays refused.** Parallel steps do it if the events differ, and `any` with a condition that counts does it if they do not.

## Consequences

- Nothing new has to be stored. The group records of V71 and V72 stay unused.
- A definition that used `foreach` for events that no approved producer sends has to be changed. It may have worked if its events never overlapped and its steps never failed. A workflow that waits in such a step fails after the update, when it is restored.
- The next event is handled only after the steps for this one. Events meanwhile wait in the inbox. Events that no approved producer sends are not kept, so a loop can miss them between two rounds.

## Alternatives not taken

| Alternative | Why not |
|---|---|
| Correct `foreach` in the platform | It needs a record of each iteration and an own executor instead of the one of the engine, for something that a loop does already |
| Leave it to the engine for other events | A workflow that hangs without an error is worse than one that fails at once |
| Do not start with such a definition | One old definition would stop all workflows. Whether it should is an open question for the product owner |
