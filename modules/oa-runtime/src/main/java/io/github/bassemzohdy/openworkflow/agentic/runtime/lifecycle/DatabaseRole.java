package io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle;

import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.Optional;
import javax.sql.DataSource;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Whether the application could change what it must not, for example its own audit trail (WP-304, ADR 0046). The database
 * refuses that, but not to an owner of the tables, who can switch the rules off.
 */
@ApplicationScoped
public class DatabaseRole {

    private static final Logger LOG = Logger.getLogger(DatabaseRole.class);

    /** The first thing that is too much, in words. */
    private static final String EXCESS = """
            select case
                when r.rolsuper then 'is a superuser'
                when r.rolcreaterole then 'can create roles'
                when exists (select from pg_class c join pg_namespace n on n.oid = c.relnamespace
                              where n.nspname in ('task', 'audit', 'human', 'inbox', 'identity', 'effect')
                                and pg_has_role(r.oid, c.relowner, 'member')) then 'owns tables of the application'
                when exists (select from pg_namespace n
                              where n.nspname in ('task', 'audit', 'human', 'inbox', 'identity', 'effect', 'public')
                                and has_schema_privilege(r.oid, n.oid, 'create')) then 'can create tables'
                when exists (select from pg_class c join pg_namespace n on n.oid = c.relnamespace
                              where n.nspname = 'audit' and c.relname in ('event', 'head_log', 'source_binding')
                                and (has_table_privilege(r.oid, c.oid, 'update, delete, truncate, trigger')
                                       or has_any_column_privilege(r.oid, c.oid, 'update'))) then 'can change audit events'
                end
              from pg_roles r where r.rolname = current_user""";

    private final DataSource dataSource;
    private final boolean required;

    @Inject
    public DatabaseRole(DataSource dataSource,
                        @ConfigProperty(name = "agentic.database.require-restricted-role", defaultValue = "false") boolean required) {
        this.dataSource = dataSource;
        this.required = required;
    }

    /** Before the application writes anything. */
    void check(@Observes @Priority(-1) StartupEvent start) {
        check();
    }

    public void check() {
        excess().ifPresent(excess -> {
            String what = "The database role of the application " + excess + ". It should have only the rights of "
                    + "deploy/sql/runtime-role-grants.sql, see deploy/runtime-role.md";
            if (required) {
                throw new IllegalStateException(what);
            }
            LOG.warn(what);
        });
    }

    Optional<String> excess() {
        return Transactions.inTransaction(dataSource, c -> {
            try (var select = c.prepareStatement(EXCESS); var row = select.executeQuery()) {
                row.next();
                return Optional.ofNullable(row.getString(1));
            }
        });
    }
}
