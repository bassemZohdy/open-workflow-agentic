package io.github.bassemzohdy.openworkflow.agentic.effect;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpServer;
import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.EffectState;
import io.github.bassemzohdy.openworkflow.agentic.effect.RememberingService.Behavior;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.EffectAuditProducer;
import io.github.bassemzohdy.openworkflow.agentic.runtime.effect.JdbcEffectLedger;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import jakarta.transaction.TransactionManager;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The two lives of the application for {@link EffectRestartTest}, each in its own process on the same database. */
@QuarkusTest
@TestProfile(EffectRestartPhase.Profile.class)
@QuarkusTestResource(value = RestartRun.Idp.class, restrictToAnnotatedClass = true)
class EffectRestartPhase extends EffectSupport {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = RestartRun.settings();
            settings.putAll(approvals());
            settings.putAll(Map.of("agentic.reconciler.enabled", "true", "agentic.reconciler.interval", "PT1S"));
            return settings;
        }
    }

    @Inject TransactionManager transactions;

    /**
     * When the process stops, one workflow has its answer, but the step is not recorded. One has a call whose outcome nobody
     * knows. One has a service that stops as well. And the service has just done what the last one asked for.
     */
    @Test
    void callAndCrash() throws Exception {
        RememberingService.prepare(dataSource);
        try (var c = dataSource.getConnection(); var s = c.createStatement()) {
            s.execute("""
                    create function service_test.stop() returns trigger language plpgsql as $$
                    begin
                      if new.jsonpointer like '%/ship' and exists (select from effect.reply r
                             where r.workflow_id = new.workflowinstanceid and r.node_id like '%/ship') then
                        perform pg_sleep(120);
                      end if;
                      return new;
                    end $$""");
            s.execute("create trigger service_test_stop before insert on public.taskinfoentity "
                    + "for each row execute function service_test.stop()");
        }
        Properties known = new Properties();
        RememberingService.plan("unknown", "charge", Behavior.LOSE_ANSWER);
        RememberingService.plan("crash", "charge", Behavior.CRASH);
        known.setProperty("unknown", order("pay", "unknown"));
        until("the unknown outcome", () -> list("select reason from effect.manual_resolution").size() == 1);
        RememberingService.plan("undo", "ship", Behavior.REJECT);
        RememberingService.plan("undo", "refund", Behavior.LOSE_ANSWER);
        known.setProperty("undo", order("refund", "undo"));
        until("the lost answer of the refund", () -> !requests("undo", "refund").isEmpty());
        int port = freePort();
        List<String> keys = new CopyOnWriteArrayList<>();
        service(port, 503, keys);
        known.setProperty("port", Integer.toString(port));
        known.setProperty("gone", start(TENANT, "effect-test/order",
                Map.of("service", "http://localhost:" + port + "/", "changing", false)));
        until("the lost answer", () -> !keys.isEmpty() && unknownOutcomes(known.getProperty("gone")) > 0);
        known.setProperty("answered", order("order", "answered"));
        until("the answer", () -> list("select node_id from effect.ledger where state = 'CONFIRMED' and node_id like '%/ship'")
                .size() == 1);
        RestartRun.tell(known); // The next workflow ends this process.
        known.setProperty("crash", order("order", "crash"));
        TimeUnit.MINUTES.sleep(1);
    }

    @Test
    void goOn() throws Exception {
        Properties known = RestartRun.known();
        String crashed = list("select id from task.instance where input ->> 'service' like '%/crash/'").getFirst();
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, known.getProperty("answered")));
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, crashed));
        // The first request before the crash can have reached the service, so a refused one now does not mean "never sent".
        String gone = known.getProperty("gone");
        int before = unknownOutcomes(gone);
        until("a refused request", () -> unknownOutcomes(gone) > before || effectStates(gone, "charge").size() > 1);
        HttpServer service = service(Integer.parseInt(known.getProperty("port")), 200, new CopyOnWriteArrayList<>());
        try {
            assertEquals(InstanceStatus.COMPLETED, end(TENANT, gone));
        } finally {
            service.stop(0);
        }
        assertEquals(List.of("CONFIRMED"), effectStates(gone, "charge"), "the same key again");
        String undo = known.getProperty("undo");
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, undo));
        assertEquals(List.of("COMPENSATED"), effectStates(undo, "charge"));
        assertEquals(List.of("CONFIRMED"), effectStates(undo, "refund"));
        String unknown = known.getProperty("unknown");
        assertEquals(InstanceStatus.RUNNING, row(TENANT, unknown).status());
        new JdbcEffectLedger(dataSource, transactions, new EffectAuditProducer()).recordOutcome(
                unresolved(unknown, "unknown"), EffectState.FAILED, "looked it up");
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, unknown));
        assertEquals(List.of("effect-not-done"), caught("unknown"));
    }
}
