# ADR-0038: Limit the requests of each caller and tenant

**Status:** Accepted by the owner on 2027-01-02; implemented

**Date:** 2026-12-25

**Owners:** WP-110 (resilience and overload)

## Context

[ADR 0037](0037-bound-the-calls-to-each-service-and-let-the-others-wait.md) bounds what the workflows do. Nothing bounded the requests that arrive. One client with an error in its retry loop could take the threads, the database connections and the policy checks from all other tenants.

## Decision

1. **Each caller of a tenant has a share, and so has each tenant.** The defaults are 100 and 300 requests a second. After a quiet time, five seconds' worth can come at once.
2. **All interfaces that need a caller count together.** The check is in the one place that determines the caller, so a new interface cannot forget it.
3. **Only verified callers count.** Otherwise anybody could use up the share of somebody else with a name in a header. So the signature of the token is checked before the limit.
4. **A refused request gets 429 with `Retry-After`, and has done nothing.** It is not in the audit trail, like a request without a valid token. A counter shows how many there were.
5. **Each process counts for itself.** A shared counter would need a database or network call for each request, and the limit is there to avoid exactly such work.

## Consequences

- With several replicas the limits hold for each of them. Whoever needs an exact total sets it in the gateway in front of them.
- A flood of requests without a valid token is not limited here. That is a task of the gateway too.
- An operator shares the limit of the tenant. If other callers of the tenant use it up, a cancellation can get 429 and has to be repeated. At the default a refusal is over within a second.
- A producer that delivers more than 100 events a second needs a higher limit, or several identities.
- The defaults are estimates. No measurement of real use exists yet.

## Alternatives

| Alternative | Why not |
|---|---|
| No limit unless it is configured | The first client that runs wild would show that it was needed |
| Let requests wait instead of refusing them | Each waiting request occupies a connection and memory. The caller knows better what can wait |
| Only a limit on requests at the same time | A fast client with few connections takes a large part as well |
| Leave operations out | The operator's interface could then be used to overload the process |
