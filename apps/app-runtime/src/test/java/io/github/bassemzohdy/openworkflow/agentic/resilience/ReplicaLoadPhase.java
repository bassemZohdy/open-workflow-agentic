package io.github.bassemzohdy.openworkflow.agentic.resilience;

import io.github.bassemzohdy.openworkflow.agentic.identity.FakeIdpResource;
import io.github.bassemzohdy.openworkflow.agentic.lifecycle.WorkflowApiSupport;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

/** One of the replicas of {@link ReplicaSupport}, in a process of its own. It starts its workflows and then only runs. */
@QuarkusTest
@TestProfile(ReplicaLoadPhase.Profile.class)
@QuarkusTestResource(value = ReplicaLoadPhase.Idp.class, restrictToAnnotatedClass = true)
class ReplicaLoadPhase extends WorkflowApiSupport {

    static final String NAME = "REPLICA_NAME";
    /** Before the name of each further setting. */
    static final String SETTING = "REPLICA_SETTING_";
    static final String DATABASE = "REPLICA_DATABASE";
    static final String PORT = "REPLICA_PORT";
    static final String IDP_PORT = "REPLICA_IDP_PORT";
    static final String SERVICE = "REPLICA_SERVICE";
    static final String RELEASE = "REPLICA_RELEASE";
    static final String DEFINITION = "REPLICA_DEFINITION";
    static final String VERSION = "REPLICA_VERSION";
    static final String WORKFLOWS = "REPLICA_WORKFLOWS";
    /** Here the test finds the notes that the replica is ready, and leaves the one that it can begin. */
    static final String NOTES = "REPLICA_NOTES";

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            var settings = new HashMap<String, String>();
            System.getenv().forEach((key, value) -> {
                if (key.startsWith(SETTING)) {
                    settings.put(key.substring(SETTING.length()), value);
                }
            });
            settings.putAll(Map.ofEntries(Map.entry("quarkus.datasource.jdbc.url", System.getenv(DATABASE)),
                    Map.entry("quarkus.http.test-port", System.getenv(PORT)),
                    Map.entry("agentic.reconciler.enabled", "true"), Map.entry("agentic.reconciler.interval", "PT1S"),
                    Map.entry("agentic.reconciler.multi-replica", "true"), Map.entry("agentic.replicas.lease", "PT5S"),
                    Map.entry("agentic.persistence.commit-timeout", "PT10S")));
            if (!System.getenv(RELEASE).equals("flow")) {
                settings.put("quarkus.flow.definitions.dir", System.getenv(RELEASE));
                return settings;
            }
            settings.putAll(Map.of("agentic.effects.calls.two.definition", "load-test/three-calls",
                    "agentic.effects.calls.two.definition-version", "1.0.0", "agentic.effects.calls.two.position", "do/1/two",
                    "agentic.effects.calls.two.replay-window", "PT1H"));
            Map.of("tenant", "replicas", "kind", "USER", "subject", "shop", "source", "urn:test:shop",
                    "types", "order.paid,order.delivered", "definitions", "load-test/two-events", "correlations", "paid,delivered")
                    .forEach((key, value) -> settings.put("agentic.events.producers.shop." + key, value));
            return settings;
        }
    }

    public static class Idp extends FakeIdpResource {
        @Override
        protected int port() {
            return Integer.parseInt(System.getenv(IDP_PORT));
        }
    }

    @Test
    void run() throws Exception {
        String name = System.getenv(NAME);
        Path notes = Path.of(System.getenv(NOTES));
        Map<String, Object> claims = FakeIdpResource.idp().baseClaims("shop", FakeIdpResource.AUDIENCE, Duration.ofHours(1));
        claims.putAll(Map.of("tenant", "replicas", "scope", "oa.events.receive"));
        Files.writeString(notes.resolve(name + "-shop"), FakeIdpResource.idp().signClaims(claims));
        Files.createFile(notes.resolve(name + "-ready"));
        until("the sign to begin", Duration.ofMinutes(2), () -> Files.exists(notes.resolve("begin")));
        try (var clients = Executors.newFixedThreadPool(10)) {
            for (int i = 0; i < Integer.parseInt(System.getenv(WORKFLOWS)); i++) {
                String order = name + "-" + i;
                Map<String, Object> request = Map.of("definitionId", System.getenv(DEFINITION), "definitionVersion", System.getenv(VERSION),
                        "idempotencyKey", order, "input", Map.of("service", System.getenv(SERVICE) + order + "/"));
                clients.submit(() -> {
                    while (as("bob", "replicas", "oa.operate").body(request).post("/instances").statusCode() == 503) {
                        Thread.sleep(100);
                    }
                    return null;
                });
            }
        }
        Files.createFile(notes.resolve(name + "-started"));
        Thread.sleep(Duration.ofMinutes(10)); // The test ends this process.
    }
}
