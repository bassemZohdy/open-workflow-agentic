package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.ALICE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.BOB;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.CAROL;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.DECIDE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.ROUTE;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.caller;
import static io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.id;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.api.PageRequest;
import io.github.bassemzohdy.openworkflow.agentic.contracts.event.InboxWait;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanDecision.Outcome;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTaskChange;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTaskStatus;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import io.github.bassemzohdy.openworkflow.agentic.runtime.audit.AuditTrail;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.Settings;
import io.github.bassemzohdy.openworkflow.agentic.runtime.human.HumanTaskDatabase.Step;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/** The grant template of deploy/human-task-roles.md on a real restricted role: enough for the service, and no more. */
class HumanTaskRolesTest {

    private static final String PASSWORD = "human-role-fixture-only";

    @Test
    void theRoleRunsTheServiceAndCanRewriteNothing() throws Exception {
        String role = "oa_human_" + UUID.randomUUID().toString().replace("-", "");
        try (HumanTaskDatabase database = new HumanTaskDatabase()) {
            database.update("create role " + role + " login noinherit nosuperuser nocreatedb nocreaterole noreplication "
                    + "nobypassrls password '" + PASSWORD + "'");
            try {
                for (String prerequisite : List.of("usage on schema task, inbox, identity, audit",
                        "select, update (updated_at) on task.instance", "select, update (state) on inbox.delivery",
                        "select on inbox.wait_profile, identity.instance_authority, identity.delegation_grant",
                        "select, insert on audit.event, audit.head_log")) {
                    database.update("grant " + prerequisite + " to " + role);
                }
                PGSimpleDataSource restricted = HumanTaskDatabase.connectTo(database.name());
                restricted.setUser(role);
                restricted.setPassword(PASSWORD);

                InboxWait wait = database.waiting(BOB, database.grant(BOB, new Subject(SubjectKind.AGENT, "agent")),
                        Duration.ofHours(1));
                var lifecycle = new HumanTaskLifecycle(restricted, Settings.of(Step.approved().assignedTo(ALICE)),
                        HumanTaskDatabase.telemetry());
                assertThrows(HumanTaskException.class, () -> lifecycle.open(wait), "without the template");
                database.update(Files.readString(template()).replace("__HUMAN_TASK_ROLE__", role));

                RetainedHumanTask task = lifecycle.open(wait);
                HumanTaskService service = HumanTaskDatabase.service(restricted, HumanTaskDatabase.shippedPolicy(),
                        new AuditTrail(restricted), Clock.systemUTC());
                service.change(caller(CAROL, ROUTE), task.id(), id(), 0, HumanTaskChange.Kind.REASSIGN, CAROL.id(), null);
                service.decide(caller(CAROL, DECIDE), task.id(), id(), 1, Outcome.APPROVE, "a private comment");
                assertEquals(3, service.history(caller(CAROL, ROUTE), task.id(), PageRequest.of(null, null)).items().size());
                assertEquals(HumanTaskStatus.COMPLETED, service.get(caller(CAROL, DECIDE), task.id()).task().status());

                RetainedHumanTask ended = database.open(BOB, Step.approved().assignedTo(ALICE).dueIn(Duration.ofSeconds(1)));
                Thread.sleep(1_100);
                assertTrue(lifecycle.closeEnded() >= 1);
                assertEquals("EXPIRED", database.text("select status from human.task where task_id = ?",
                        ended.id().value()));

                for (String refused : List.of("update human.task set title = 'other'",
                        "update human.task set due_at = due_at + interval '1 day'",
                        "update human.task set initiator_id = 'other'", "update human.task set separation = 'NONE'",
                        "delete from human.task", "truncate human.task cascade",
                        "update human.transition set reason = 'other'", "delete from human.transition",
                        "update human.decision set outcome = 'REJECT'", "delete from human.decision",
                        "update human.pending set wake_state = 'STAGED'", "delete from human.pending",
                        "select * from human.wake_stage", "insert into human.wake_stage default values",
                        "alter table human.task disable trigger all", "drop table human.pending",
                        "create table human.other (id integer)", "update audit.event set actor_id = 'other'")) {
                    assertEquals("42501", assertThrows(SQLException.class, () -> execute(restricted, refused), refused)
                            .getSQLState(), refused);
                }
            } finally {
                database.update("drop owned by " + role);
                database.update("drop role " + role);
            }
        }
    }

    private static void execute(PGSimpleDataSource source, String sql) throws SQLException {
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static Path template() {
        for (Path folder = Path.of("").toAbsolutePath(); folder != null; folder = folder.getParent()) {
            Path file = folder.resolve("deploy/sql/human-task-grants.sql");
            if (Files.isRegularFile(file)) {
                return file;
            }
        }
        throw new IllegalStateException("the grant template is missing");
    }
}
