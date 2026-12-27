# The database role of the running application

The rules that protect the audit trail and the histories are in the database. An owner of the tables can switch them off. So the
application should not run as their owner, but with a role that has only the rights it needs
([ADR 0046](../docs/adr/0046-run-the-application-without-the-rights-of-the-owner.md)).

## Set up

1. As an administrator, create the role once. Take the password from your secret store.

   ```sql
   create role oa_runtime login noinherit nosuperuser nocreatedb nocreaterole noreplication nobypassrls password '…';
   ```

2. For each release, run the migrations as the owner. This starts the application, applies the migrations and ends it, before it
   touches a workflow:

   ```sh
   DB_USER=owner DB_PASSWORD=… QUARKUS_INIT_AND_EXIT=true java -jar quarkus-run.jar
   ```

3. Then apply the rights as the owner. The script takes away all earlier rights of the role in the schemas of the application, and
   can be repeated at any time:

   ```sh
   sed 's/__RUNTIME_ROLE__/oa_runtime/g' deploy/sql/runtime-role-grants.sql | psql -v ON_ERROR_STOP=1 "$OWNER_DATABASE"
   ```

4. Run the application with the role:

   ```sh
   DB_USER=oa_runtime DB_PASSWORD=… QUARKUS_FLYWAY_MIGRATE_AT_START=false QUARKUS_FLYWAY_VALIDATE_AT_START=true \
     AGENTIC_DATABASE_REQUIRE_RESTRICTED_ROLE=true java -jar quarkus-run.jar
   ```

   It does not start if a migration is missing. With the last setting it does not start either if the role is a superuser, may create
   roles, owns tables of the application, may create tables, or may change audit events. Without that setting it only logs a warning.

**The first change from the owner to this role:** stop all processes of the application first, in the normal way. If one was killed,
the server can keep its sessions for a while, and the new role may not end those of another role.

## What it may do

| Data | Rights |
|---|---|
| Audit events, histories, decisions, receipts and other records | read, add |
| Workflows, tasks, effects, waits, grants and the outbox | read, add, and change the columns of their state only |
| Working data: payloads that expire, received events, repeated requests, leases, the task view | read, add, change, remove |
| Tables of the workflow engine, the scheduler and the agent | what these libraries need |
| Lost times after a restore (`task.restore_point`), history of the migrations | read |

It cannot create, change or remove tables, triggers or functions. The record of a lost time ([backup and
restore](../docs/backup-and-restore.md)) is made by an operator with another role, for example the owner.
`TaskViewRebuilder`, which nothing in the application calls, needs the owner too.

The other files in this folder describe the rights of single features. For an application that runs as a whole, this one replaces them.

## What this does not do

- A role is no separate audit writer. Decisions, receipts and their audit events are stored in one transaction, so whoever controls
  the application can still add false events. It cannot change or remove earlier ones.
- An owner can still change everything. [Heads outside of the database](../docs/audit.md) show it.
- There are no roles for authors and approvers yet. The parts of the application that they would use do not exist.

`RestrictedRoleTest` runs a purchase, a human decision under a delegation grant and a cancellation with exactly this script, and shows
which statements the database refuses. It fails if a table is added and the script does not mention it. All tests with several replicas
(`ReplicaLoadTest`, `ReplicaEventTest`, `RollingReleaseTest`) use the role too.
