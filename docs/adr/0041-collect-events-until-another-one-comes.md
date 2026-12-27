# ADR-0041: Collect events until another one comes, or until a condition holds

**Status:** Proposed; implemented for events and conditions that end the collection

**Date:** 2026-12-26

**Owner:** WP-107; extends [ADR 0031](0031-answer-listens-for-approved-producers-only-from-the-inbox.md)

## Context

A step can listen to `any` of several events `until` another one comes, for example to all readings of a meter until the day is closed. Until now such a step failed when it began to wait. The engine alone cannot keep its promises: it collects in memory, so a crash loses what it has, and it can still change the result after the end.

## Decision

1. **The step takes each event as it arrives.** Each one is recorded as a wait of its own, whose identity contains the event. So a restart finds the collection again, and the events do not expire.
2. **The order of receipt decides what belongs to the collection**: every event before the one that ends it, and none after it. The step looks for the end first, and takes only events from the same view of the inbox.
3. **The event that ends the collection is no part of it**, also if it matches one of the other filters. An event that several filters accept counts once.
4. **The engine gets everything at the end**, in the order of receipt, and one checkpoint commits it. Before that the workflow has seen nothing, so there is nothing to repeat or to take back.
5. **The next run goes on with the collection** if a run ends by its time limit, like with every other event that a step took without effect.
6. **A condition can end the collection instead** (`until` with an expression). The platform evaluates it like the engine does: after each event, on the list of all that the step has collected up to it. The first event with which it holds is the last one, and belongs to the collection. When the engine gets the events it evaluates the condition again and comes to the same result, because it sees the same events in the same order.
7. **An event can come out of order**, for example when its producer is approved again. The step then begins again with all that it has, in the order of receipt, because a condition can depend on the order.
8. **A step collects up to 128 events.** With more it does not go on, and the log says so.

## Consequences

- No migration is needed. The group records of V71 and V72 stay unused.
- A workflow cannot react to single events of a collection. That needs a loop ([ADR 0043](0043-handle-events-one-by-one-with-a-loop.md)).
- If a producer loses its approval, a restart gives its collected events back to the inbox. The wait of each one stays open without an event, so that the step can take it again if the approval returns.
- A condition must depend only on the events, the input and the context. If it uses the time or a random number, the engine can come to another result than the platform. The step then does not go on, and the log says so.
- If a condition fails, for example because an event has a text where it expects an object, the step does not go on. The log says that the condition failed, and nothing about the events. Give such a step a time limit.
- What identifies the collected events is stored with each later step of the workflow, because the engine does that with all metadata. This is the reason for the limit of 128.

## Alternatives not taken

| Alternative | Why not |
|---|---|
| Give the engine each event as it arrives | It has no record of a part of a listen. After a crash everything would have to be given again |
| Take the events only at the end | They could expire before, and operators would see them as unused |
| End the collection when it is full | The result would look complete, but it is not |
| Give the engine each event, so that only it evaluates the condition | The same: after a crash it has forgotten them |
| Treat a condition that fails as not fulfilled | The step would go on collecting, and nobody would see the mistake |

## Open

For the product owner: whether 128 events are enough. `foreach` stays refused ([ADR 0043](0043-handle-events-one-by-one-with-a-loop.md)), and so does `until` with `all` or with an empty list of events.
