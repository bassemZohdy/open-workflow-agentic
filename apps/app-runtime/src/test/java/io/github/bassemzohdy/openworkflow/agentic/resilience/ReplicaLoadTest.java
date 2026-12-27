package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Two replicas carry many workflows, whose service does not answer for a while. Then one replica is lost, or its connection to the
 * database, or both connections.
 */
class ReplicaLoadTest extends ReplicaSupport {

    private static final String THREE_CALLS = "load-test/three-calls";
    /** Of each replica. */
    private static final int WORKFLOWS = 100;
    /** So many calls one process makes at a time: 20 usual ones and 20 approved ones. Only those without an answer are repeated. */
    private static final int CALLS = 40;

    /** The two replicas with all their workflows, most of which wait for the service. Some have done a step or two. */
    private List<Replica> twoWithWaitingWorkflows() throws Exception {
        var both = List.of(new Replica("one", THREE_CALLS, WORKFLOWS), new Replica("two", THREE_CALLS, WORKFLOWS)); // The first one creates the tables.
        Files.createFile(notes.resolve("begin"));
        until("some steps", () -> service.requests().size() > WORKFLOWS);
        service.stopAnswering();
        for (Replica replica : both) {
            until("the workflows of " + replica.name, () -> Files.exists(notes.resolve(replica.name + "-started")));
        }
        assertEquals(2 * WORKFLOWS, count("task.instance"));
        long left = count("task.instance where status = 'RUNNING'");
        assertTrue(left > WORKFLOWS, "waiting: " + left);
        // A start is answered when the engine has accepted the workflow. The first record of it, with the holder, comes later.
        until("a holder for each", () -> count("task.instance where status = 'RUNNING' and holder is null") == 0);
        assertEquals(2, count("(select distinct holder from task.instance where status = 'RUNNING') holders"));
        return both;
    }

    /** All workflows end, each step was done, and at most the calls without an answer were made twice. */
    private void allEndWithEachStepDone(int repeatedAtMost) throws Exception {
        until("the end of all", () -> count("task.instance where status = 'COMPLETED'") == 2 * WORKFLOWS);
        List<String> requests = service.requests();
        assertEquals(3 * 2 * WORKFLOWS, new TreeSet<>(requests).size(), "every step was done");
        int repeated = requests.size() - 3 * 2 * WORKFLOWS;
        assertTrue(repeated <= repeatedAtMost, () -> "repeated: " + requests.stream().filter(
                request -> Collections.frequency(requests, request) > 1).sorted().toList());
        assertEquals(2 * WORKFLOWS, new TreeSet<>(service.keys()).size(), "one key for each approved call");
        assertEquals(0, count("(select instance_id from task.instance_event where from_status <> to_status "
                + "and to_status = 'COMPLETED' group by instance_id having count(*) > 1) twice"));
        until("the removal of the records", () -> count("public.workflowinstanceentity") == 0);
    }

    private long heldByOthersThan(Replica survivor) throws Exception {
        return count("task.instance where status = 'RUNNING' and holder is distinct from "
                + "(select holder from task.instance where idempotency_key = '" + survivor.name + "-0')");
    }

    @Test
    void theOtherReplicaCarriesTheWorkflowsOfTheOneThatIsLost() throws Exception {
        var both = twoWithWaitingWorkflows();
        both.get(0).kill();
        until("the takeover of all", () -> heldByOthersThan(both.get(1)) == 0);
        assertEquals(200, both.get(1).health("ready"));
        service.answer();
        allEndWithEachStepDone(CALLS);
        assertEquals(200, both.get(1).health("ready"));
        assertEquals(200, both.get(1).health("live"));
    }

    /** Neither replica gets to know that the other one still runs. */
    @Test
    void aReplicaWithoutDatabaseLosesItsWorkflowsAndCannotDisturbThem() throws Exception {
        var both = twoWithWaitingWorkflows();
        both.get(0).cable.block();
        until("the takeover of all", () -> heldByOthersThan(both.get(1)) == 0);
        assertEquals(200, both.get(0).health("live"));
        service.answer(); // Also those who wait in the replica without a database. It cannot record these answers.
        until("the end of all", () -> count("task.instance where status = 'COMPLETED'") == 2 * WORKFLOWS);
        both.get(0).cable.repair();
        allEndWithEachStepDone(CALLS);
        assertEquals(200, both.get(1).health("ready"));
        assertEquals(200, both.get(1).health("live"));
        until("the request for a new process", () -> both.get(0).health("live") == 503);
    }

    @Test
    void newReplicasGoOnAfterBothHaveLostTheDatabase() throws Exception {
        var both = twoWithWaitingWorkflows();
        for (Replica replica : both) {
            replica.cable.cut();
        }
        for (Replica replica : both) {
            replica.loseACheckpoint();
        }
        service.answer(); // Nobody can record these answers, and nobody may ask for more of them.
        for (Replica replica : both) {
            until("the end of readiness", () -> replica.health("ready") != 200);
            assertEquals(200, replica.health("live"), "a new process could not work either");
        }
        for (Replica replica : both) {
            replica.cable.repair();
        }
        for (Replica replica : both) {
            until("the request for a new process", () -> replica.health("live") == 503);
        }
        // One after the other, as a platform does it.
        both.get(0).kill();
        var next = new Replica("three", THREE_CALLS, 0);
        both.get(1).kill();
        allEndWithEachStepDone(2 * (CALLS + 1)); // The one answer let one more call begin in each.
        assertEquals(200, next.health("ready"));
    }
}
