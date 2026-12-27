# ADR-0046: Run the application without the rights of the owner

**Status:** Proposed; implemented

**Date:** 2026-12-27

**Owners:** WP-304 (separation of authority), WP-109 (deployed role grants), WP-111 (audit trail)

## Context and observed evidence

Triggers keep audit events and histories from being changed or removed. They do not bind the owner of the tables, who can switch them off. The application had to be the owner:

1. It applies its migrations at each start.
2. Hibernate created the six tables of the workflow engine at each start (`generation=update`), after the migrations. With another role this failed.
3. The rights were described for single features. Nobody had written down, or tried, what the whole application needs.

The backlog also asked for a separate connection for the audit writer. Several audit events are stored in the same transaction as what they are about: human decisions, checkpoint receipts, the acknowledgement of effects. With a connection of their own, one of the two could be lost.

## Decision

1. **The application can run with a role that has only the rights it needs.** `deploy/sql/runtime-role-grants.sql` has all of them: records can only be read and added, and of a workflow only the columns of its state can change.
2. **A separate step migrates as the owner.** The same application does it and ends (`QUARKUS_INIT_AND_EXIT`). The running one gets no credentials of the owner, and does not start if a migration is missing.
3. **A migration creates the tables of the workflow engine** (`V77_26`). Hibernate only checks them.
4. **The application says if it has more rights than it should.** With `agentic.database.require-restricted-role=true` it does not start then. The default is a warning, so existing installations and development go on.
5. **There is no separate connection for audit events.** The decision and its audit event stay in one transaction.

## Consequences

- A deployment has one more step for each release: migrate, then apply the script.
- A new version of the engine can need other columns. The application then does not start until a migration adds them. Before, Hibernate changed the table without anyone noticing.
- Whoever controls the application can still add false audit events, but cannot change earlier ones.
- The replicas can end only sessions of their own role. All of them need the same one (ADR 0042).
- Roles for authors, approvers and operators stay open until there is something that they use.

## Alternatives not taken

| Alternative | Why not |
|---|---|
| A second connection for the audit writer | It would separate a decision from its audit event, and both passwords would be in the same process |
| Functions that add audit events with the rights of the owner | Whoever controls the application could call them too. They would be more code to protect |
| Give the application both roles, the owner's for its migrations | The credentials of the owner would be in the running process |
| Refuse to start as the owner by default | It would stop every existing installation at its next release |
