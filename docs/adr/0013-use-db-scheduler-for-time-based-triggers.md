# ADR-0013: Use db-scheduler for time-based triggers

**Status:** Accepted for the proof of concept  
**Date:** 2026-10-18

## Context

Schedules must survive restarts and run once across replicas. The scheduler choice was re-evaluated as a framework, not custom code.

## Decision

Use the Quarkiverse `quarkus-db-scheduler` extension (version 0.0.2) backed by the shared PostgreSQL database.

## Consequences

- Clustered, persistent schedules without another service.
- If a process dies while it runs a job, the job stays with it until it has missed six signs of life. The platform sets one every 5 seconds (`quarkus.db-scheduler.heartbeat-interval`), so another process runs the job again within 50 seconds of the crash. If there is no other one, the job runs again soon after the restart. With the default of 5 minutes it would be blocked for 30 to 40 minutes.
- A process that was only paused or cut off from the database for 30 seconds can still be busy with the job when it runs again. So every job has to bear two runs at the same time.
- The extension is young (0.0.x). Scheduled starts of workflow instances were not proven when this was decided. [ADR 0034](0034-start-workflows-at-fixed-times-only-from-approved-schedules.md) adds them.
