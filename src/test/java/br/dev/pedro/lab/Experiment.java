package br.dev.pedro.lab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.json.JsonMapper;

/** Entry point for scripts/concurrency.ps1. Never included in the API JAR. */
public final class Experiment {
    private static final List<String> UPGRADE = List.of("AA", "AB", "BB", "BA", "AA");
    private static final String BASELINE = "c910e7483ee5225b98e6c6f2b2f36b8430e8ed79";
    private static final String CANDIDATE = "7d81d40cb533a04c43a07f8cd0951331eea7c5f1";

    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !(args[0].equals("rollout") || args[0].equals("benchmark"))) {
            throw new IllegalArgumentException("Choose rollout or benchmark");
        }
        var pair = new LocalPair();
        var cleanup = new Thread(pair::close);
        Runtime.getRuntime().addShutdownHook(cleanup);
        try (pair; var client = new LabClient(pair)) {
            pair.switchTo("AA");
            try (var observer = client.open()) {
                initialize(observer);
                if (args[0].equals("rollout")) {
                    for (int i = 0; i < UPGRADE.size(); i++) {
                        String versions = UPGRADE.get(i);
                        pair.switchTo(versions);
                        requireBothNodes(observer);
                        Compatibility.check(client, versions, i + 1);
                    }
                } else {
                    benchmark(observer, pair, client);
                }
            }
        } finally {
            Runtime.getRuntime().removeShutdownHook(cleanup);
        }
    }

    private static void initialize(Connection db) throws Exception {
        try (var stmt = db.createStatement()) {
            try (var rows = stmt.executeQuery("SELECT current_database(), current_user, (SELECT count(*) FROM tenant)")) {
                if (!rows.next() || !rows.getString(1).equals(System.getenv("LAB_DATABASE")) ||
                        !rows.getString(2).equals(LocalPair.USER) || rows.getInt(3) != 0) {
                    throw new IllegalStateException("Expected an empty disposable database");
                }
            }
            stmt.executeUpdate("INSERT INTO tenant VALUES ('alpha'),('beta')");
            System.out.println("Local PostgreSQL " + db.getMetaData().getDatabaseProductVersion() +
                    " | Java " + Runtime.version().feature());
        }
    }

    private static void requireBothNodes(Connection db) throws Exception {
        try (var stmt = db.createStatement();
             var r = stmt.executeQuery("""
                     SELECT count(DISTINCT application_name) FROM pg_stat_activity WHERE datname = current_database()
                       AND application_name IN ('payments_node_0','payments_node_1')
                     """)) {
            if (!r.next() || r.getInt(1) != 2) throw new IllegalStateException("Expected both application sessions");
        }
    }

    private static void benchmark(Connection db, LocalPair pair, LabClient client) throws Exception {
        var fixtures = new BenchmarkData(db);
        var runs = new ArrayList<Map<String, Object>>();
        for (int i = 1; i <= 4; i++) {
            var versions = i % 2 == 1 ? List.of("A", "B") : List.of("B", "A");
            var modes = i == 1 || i == 4 ? List.of("normal", "delayed") : List.of("delayed", "normal");
            for (String version : versions) {
                // Fresh application processes, including at the B/B and A/A pair boundaries.
                pair.switchTo(version.repeat(2));
                requireBothNodes(db);
                var load = new Workload(client);
                for (int warm = 0; warm < 2; warm++) {
                    fixtures.seed(load.items(), false);
                    fixtures.reconcile(load.run(db), false);
                }
                for (String mode : modes) {
                    boolean delayed = mode.equals("delayed");
                    fixtures.seed(load.items(), delayed);
                    var capture = load.run(db);
                    var rows = fixtures.reconcile(capture, delayed);
                    runs.add(Map.of("pair", i, "version", version, "mode", mode,
                            "rows", rows, "samples", capture.samples()));
                    System.out.printf("PASS | pair %d %s %s | %d paid | %d snapshots%n",
                            i, version, mode, rows.size(), capture.samples().size());
                }
                pair.close();
            }
        }
        var report = Map.of("schema", 1, "baseline", BASELINE, "candidate", CANDIDATE, "runs", runs);
        Files.write(Path.of("target", "comparison", "candidate.json"), JsonMapper.builder().build()
                .writeValueAsBytes(report), StandardOpenOption.CREATE_NEW);
    }
}
