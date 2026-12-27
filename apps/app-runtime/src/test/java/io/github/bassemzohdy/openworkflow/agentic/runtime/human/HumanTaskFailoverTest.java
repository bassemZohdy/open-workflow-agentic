package io.github.bassemzohdy.openworkflow.agentic.runtime.human;

import io.github.bassemzohdy.openworkflow.agentic.testkit.acceptance.Acceptance;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Two replicas run at the same time. One is lost while its workflows wait for a person and for a time limit, and the other one
 * goes on with them (T12). {@link HumanFailoverProcessPhase} is what the two processes do.
 */
class HumanTaskFailoverTest {

    private static PGSimpleDataSource source(String database) {
        var source = new PGSimpleDataSource();
        source.setUrl(System.getenv().getOrDefault("DB_URL", "jdbc:postgresql://localhost:5432/agentic"));
        source.setDatabaseName(database);
        source.setUser(System.getenv().getOrDefault("DB_USER", "postgres"));
        source.setPassword(System.getenv().getOrDefault("DB_PASSWORD", "postgres"));
        return source;
    }

    @Test
    @Acceptance(value = "T12", requirements = {"M03", "M04", "M05"})
    void theOtherReplicaAsksNobodyTwiceAndCarriesOutEachAnswerOnce() throws Exception {
        String database = "owa_hfailover_" + UUID.randomUUID().toString().replace("-", "");
        Path notes = Files.createTempDirectory("human-failover-");
        try (Connection admin = source("postgres").getConnection(); var statement = admin.createStatement();
                var one = new ServerSocket(0); var two = new ServerSocket(0); var three = new ServerSocket(0);
                var four = new ServerSocket(0)) {
            int[] ports = {one.getLocalPort(), two.getLocalPort(), three.getLocalPort(), four.getLocalPort()};
            one.close();
            two.close();
            three.close();
            four.close();
            statement.execute("create database " + database);
            try {
                var first = run("askAndGetLost", environment(database, notes, ports[0], ports[1], ports[2]), 137);
                // The first one creates the tables.
                while (!Files.exists(notes.resolve("first")) && !first.isDone()) {
                    TimeUnit.MILLISECONDS.sleep(100);
                }
                var second = run("takeOver", environment(database, notes, ports[2], ports[3], ports[2]), 0);
                CompletableFuture.allOf(first, second).join();
            } finally {
                statement.execute("drop database " + database + " with (force)");
            }
        } finally {
            try (var files = Files.walk(notes)) {
                files.sorted(Comparator.reverseOrder()).forEach(file -> file.toFile().delete());
            }
        }
    }

    private static CompletableFuture<String> run(String phase, Map<String, String> environment, int expectedExit) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return HumanQuarkusProcessRunner.run("HumanFailoverProcessPhase#" + phase, environment, expectedExit);
            } catch (Exception failed) {
                throw new CompletionException(failed);
            }
        });
    }

    private static Map<String, String> environment(String database, Path notes, int port, int idp, int survivor) {
        return new HashMap<>(Map.of(HumanFailoverProcessPhase.DATABASE, source(database).getURL(),
                HumanFailoverProcessPhase.NOTES, notes.toAbsolutePath().toString(),
                HumanFailoverProcessPhase.PORT, Integer.toString(port),
                HumanFailoverProcessPhase.IDP_PORT, Integer.toString(idp),
                HumanFailoverProcessPhase.SURVIVOR_PORT, Integer.toString(survivor)));
    }
}
