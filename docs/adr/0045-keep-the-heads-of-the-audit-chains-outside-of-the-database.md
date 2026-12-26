# ADR-0045: Keep the heads of the audit chains outside of the database

**Status:** Proposed; implemented

**Date:** 2026-12-26

**Owners:** WP-401 (backup and restore), WP-111 (audit trail)

## Context and observed evidence

Each audit event has the hash of the one before it, and the last hash of a chain is recorded in `audit.head_log`. This shows a changed, removed or added event. It does not show two things, because the recorded heads are in the same database:

1. An owner of the tables writes the events and the heads again from some point, with correct hashes.
2. A restored backup has lost the last events together with their heads.

The verification also read a whole chain into memory, so a long chain could not be checked at all: 300,000 events were too many for a process with 96 MB.

## Decision

1. **The scheduled verification writes the last sequence and hash of every chain into a new file** in `agentic.audit.anchor-directory`. Each verification compares the chains with the latest complete file. It is off by default, because only the operator can name a storage that the administrators of the database cannot change.
2. **The application never changes or deletes a file.** So a storage that writes once is possible, and older files stay as evidence.
3. **A chain that does not fit keeps its old head.** The next check does not accept the new content. After a restore with a loss, the operator writes down what is missing and sets a new directory.
4. **A chain that only the files know counts as broken.**
5. **The verification reads 1,000 events at a time**, and each scheduled check is counted (`agentic_audit_checks_total`) with an alert.

## Consequences

- What was added after the latest file is not covered, at most one hour with the default schedule.
- Whoever controls the application can write new files. They cannot change the old ones if the storage prevents it.
- All replicas need the directory, and the application does not start if it cannot write there.
- Each check still reads every event from the first one. Archiving old chains is open.

## Alternatives not taken

| Alternative | Why not |
|---|---|
| Sign the heads with a key and keep them in the database | It shows content that was written again, but not a restore of an earlier state |
| Send them to a public time stamp service or a ledger | It needs a decision about an outside service. The files can be sent to one |
| Put them in the log of the application | They would have to be found again in another system before each comparison |
| Continue from the last checked event | An old event could be changed without being noticed |
