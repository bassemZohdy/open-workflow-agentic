package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.util.List;
import org.junit.jupiter.api.Test;

/** A new release replaces the old one, replica by replica (WP-302). Only the new one has the second version of the definition. */
class RollingReleaseTest extends ReplicaSupport {

    private static final int WORKFLOWS = 3;

    private Replica replica(String name, String release, String version, int workflows) throws Exception {
        return new Replica(name, release, "release-test/claim", version, workflows);
    }

    private List<String> calls(String order) {
        return service.requests().stream().filter(call -> call.startsWith(order + "/")).map(call -> call.split("/")[1]).toList();
    }

    private void untilAllCalled(String replica, String what, int times) throws Exception {
        until(what + " of " + replica, () -> service.requests().stream()
                .filter(call -> call.matches(replica + "-\\d+/" + what)).count() == times * WORKFLOWS);
    }

    @Test
    void eachWorkflowIsLeftToAReplicaThatHasItsVersion() throws Exception {
        for (int i = 0; i < WORKFLOWS; i++) {
            service.stopAnswering("old-" + i + "/two");
            service.stopAnswering("new-" + i + "/check");
        }
        Replica old = replica("old", "flow-release-1", "1.0.0", WORKFLOWS);
        Replica first = replica("new", "flow-release-2", "2.0.0", WORKFLOWS);
        Files.createFile(notes.resolve("begin"));
        untilAllCalled("old", "two", 1);
        untilAllCalled("new", "check", 1);

        // The old release cannot go on with these. It says so, and changes nothing.
        first.kill();
        until("the report about the workflows of the new release",
                () -> count("task.repair_event where kind = 'instance.absent'") == WORKFLOWS);
        Thread.sleep(3_000); // Some more passes.
        assertEquals(2 * WORKFLOWS, count("task.instance where status = 'RUNNING'"), registry());

        Replica second = replica("next", "flow-release-2", "2.0.0", 0);
        untilAllCalled("new", "check", 2);
        untilAllCalled("old", "two", 1);
        old.kill();
        untilAllCalled("old", "two", 2);
        service.answer();
        until("the end of all workflows", () -> count("task.instance where status = 'COMPLETED'") == 2 * WORKFLOWS);
        for (int i = 0; i < WORKFLOWS; i++) {
            assertEquals(List.of("one", "two", "two", "three"), calls("old-" + i));
            assertEquals(List.of("one", "check", "check", "three"), calls("new-" + i));
        }
        assertEquals(200, second.health("ready"));
    }
}
