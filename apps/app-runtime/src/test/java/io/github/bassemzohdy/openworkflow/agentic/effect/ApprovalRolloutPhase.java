package io.github.bassemzohdy.openworkflow.agentic.effect;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.bassemzohdy.openworkflow.agentic.effect.RememberingService.Behavior;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.RestartRun;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.InstanceStatus;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The releases of {@link ApprovalRolloutTest}, each in its own process on the same database. */
@QuarkusTest
@TestProfile(ApprovalRolloutPhase.Release.class)
@QuarkusTestResource(value = RestartRun.Idp.class, restrictToAnnotatedClass = true)
class ApprovalRolloutPhase extends EffectSupport {

    public static class Release implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> settings = RestartRun.settings();
            settings.putAll(orderApprovals());
            settings.putAll(Map.of("agentic.reconciler.enabled", "true", "agentic.reconciler.interval", "PT1S"));
            switch (RestartRun.life()) {
                case 1 -> settings.keySet().removeIf(key -> key.startsWith("agentic.effects.calls.gift.")); // Approved later.
                case 2 -> settings.keySet().removeIf(key -> key.startsWith("agentic.effects.calls.charge."));
                case 3 -> settings.put("agentic.effects.calls.charge.key-header", "Request-Id");
                default -> { }
            }
            return settings;
        }
    }

    /** The process stops when the service has done what the call asked for, and before its answer. */
    @Test
    void callAndCrash() throws Exception {
        RememberingService.prepare(dataSource);
        RememberingService.plan("order", "charge", Behavior.CRASH);
        RestartRun.tell(new Properties());
        order("order", "order");
        TimeUnit.MINUTES.sleep(1);
    }

    @Test
    void withoutTheApproval() throws Exception {
        staysAsItIs();
        // Another workflow of the same definition is not concerned.
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, order("order", "new")));
        RestartRun.crash(new Properties());
    }

    @Test
    void withAnotherHeader() throws Exception {
        staysAsItIs();
        RestartRun.crash(new Properties());
    }

    @Test
    void withTheApproval() throws Exception {
        assertEquals(InstanceStatus.COMPLETED, end(TENANT, instance()));
        until("the end of all records", () -> count("task.running_definition") == 0);
    }

    private String instance() throws Exception {
        return list("select id from task.instance where input ->> 'service' like '%/order/'").getFirst();
    }

    private void staysAsItIs() throws Exception {
        String id = instance();
        until("the report, or another request", () -> requests("order", "charge").size() > 1
                || count("task.repair_event where subject = ? and kind = 'instance.absent'", id) > 0);
        Thread.sleep(3_000);
        List<String> keys = requests("order", "charge");
        assertEquals(1, keys.size(), "the service was asked again, with these keys: " + keys + ", and did it "
                + done("order", "charge") + " times");
        assertEquals(InstanceStatus.RUNNING, row(TENANT, id).status());
        assertEquals(List.of("INTENDED"), effectStates(id, "charge"));
    }
}
