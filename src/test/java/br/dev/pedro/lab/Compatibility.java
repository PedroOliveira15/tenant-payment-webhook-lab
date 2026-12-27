package br.dev.pedro.lab;

import java.sql.Connection;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Exercise both upgrade and rollback against the same disposable PostgreSQL database. */
final class Compatibility {
    private static final List<String> STAGES = List.of("AA", "AB", "BB", "BA", "AA");

    private record Request(String tenant, String payment, String event) {
        CompletableFuture<LabClient.Reply> post(LabClient client, int node) throws Exception {
            return client.post(node, tenant, payment, event);
        }
    }

    private static List<Request> batch(int stage) {
        // The independent requests deliberately reuse the payment and event IDs across tenants.
        return List.of(
                new Request("alpha", "compat-held-" + stage, "held-" + stage),
                new Request("alpha", "compat-next-" + stage, "next-" + stage),
                new Request("beta", "compat-next-" + stage, "next-" + stage));
    }

    static void check(LabClient client, String versions, int stage) throws Exception {
        if (!STAGES.get(stage - 1).equals(versions)) throw new IllegalArgumentException("Invalid rollout stage");
        var requests = batch(stage);
        for (var request : requests) client.insert(request.tenant(), request.payment());

        String result;
        try (var observer = client.open(); var ddl = observer.createStatement()) {
            ddl.setQueryTimeout(5);
            // The barrier touches no tenant or payment rows. Only the first activation waits on it.
            ddl.execute("""
                    CREATE FUNCTION hold_compat_activation() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        PERFORM pg_advisory_xact_lock(49201, 17);
                        RETURN NEW;
                    END
                    $$
                    """);
            try {
                ddl.execute("""
                        CREATE TRIGGER compat_gate BEFORE INSERT ON benefit_access
                        FOR EACH ROW WHEN (NEW.tenant_id = 'alpha' AND NEW.payment_id LIKE 'compat-held-%')
                        EXECUTE FUNCTION hold_compat_activation()
                        """);
                try {
                    result = exercise(client, observer, versions, requests);
                } finally {
                    ddl.execute("DROP TRIGGER compat_gate ON benefit_access");
                }
            } finally {
                ddl.execute("DROP FUNCTION hold_compat_activation()");
            }

            // Include the receipts written by B/B when the original pair is back on stage five.
            for (int prior = 1; prior <= stage; prior++) {
                for (var request : batch(prior)) {
                    for (int node = 0; node < 2; node++) {
                        LabClient.expect(request.post(client, node).get(15, TimeUnit.SECONDS), 200, "DUPLICATE_EVENT");
                    }
                    verify(observer, request, true);
                }
            }
        }
        System.out.printf("PASS | compatibility %d %s | same tenant %s | other tenant APPLIED_BEFORE_RELEASE"
                + " | %d payments | %d replays%n", stage, versions, result, stage * 3, stage * 6);
    }

    private static String exercise(LabClient client, Connection db, String versions, List<Request> requests)
            throws Exception {
        var held = requests.get(0);
        var same = requests.get(1);
        var other = requests.get(2);
        boolean independent = versions.equals("BB");
        String lock = versions.endsWith("B") ? "key share" : "update";
        CompletableFuture<LabClient.Reply> first;
        CompletableFuture<LabClient.Reply> second;

        try (var gate = client.open(); var statement = gate.createStatement()) {
            gate.setAutoCommit(false);
            statement.setQueryTimeout(5);
            try {
                int owner;
                try (var row = statement.executeQuery("SELECT pg_backend_pid(), pg_advisory_xact_lock(49201, 17)")) {
                    row.next();
                    owner = row.getInt(1);
                }
                first = held.post(client, 0);
                int blocked = awaitWaiter(db, owner, "insert into benefit_access%");
                second = same.post(client, 1);
                if (independent) {
                    LabClient.expect(second.get(5, TimeUnit.SECONDS), 200, "APPLIED");
                } else {
                    awaitWaiter(db, blocked, "select id from tenant where id = % for " + lock + "%");
                }
                LabClient.expect(other.post(client, 1).get(5, TimeUnit.SECONDS), 200, "APPLIED");
                verify(db, held, false);
                verify(db, same, independent);
                verify(db, other, true);
                if (first.isDone() || (!independent && second.isDone())) {
                    throw new AssertionError("A blocked request completed before release");
                }
            } finally {
                gate.rollback();
            }
        }
        LabClient.expect(first.get(15, TimeUnit.SECONDS), 200, "APPLIED");
        if (independent) return "APPLIED_BEFORE_RELEASE";
        LabClient.expect(second.get(15, TimeUnit.SECONDS), 200, "APPLIED");
        return versions.endsWith("B") ? "WAIT_FOR_KEY_SHARE" : "WAIT_FOR_UPDATE";
    }

    private static int awaitWaiter(Connection db, int blocker, String query) throws Exception {
        try (var statement = db.prepareStatement("""
                SELECT pid FROM pg_stat_activity
                WHERE datname = current_database() AND wait_event_type = 'Lock'
                  AND ? = ANY(pg_blocking_pids(pid)) AND lower(btrim(query)) LIKE ?
                """)) {
            statement.setInt(1, blocker);
            statement.setString(2, query);
            long start = System.nanoTime();
            do {
                try (var rows = statement.executeQuery()) {
                    if (rows.next()) {
                        int pid = rows.getInt(1);
                        if (rows.next()) throw new AssertionError("Ambiguous database lock wait");
                        return pid;
                    }
                }
                // Throttle polling. Only a matching PostgreSQL wait edge can pass this check.
                Thread.sleep(15);
            } while (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(4));
            throw new AssertionError("Missing database lock wait for " + query);
        }
    }

    private static void verify(Connection db, Request request, boolean paid) throws Exception {
        try (var statement = db.prepareStatement("""
                SELECT p.state, r.event_id, b.payment_id FROM payment p
                LEFT JOIN receipt r USING (tenant_id, payment_id)
                LEFT JOIN benefit_access b USING (tenant_id, payment_id)
                WHERE p.tenant_id = ? AND p.payment_id = ?
                """)) {
            statement.setString(1, request.tenant());
            statement.setString(2, request.payment());
            try (var row = statement.executeQuery()) {
                if (!row.next() || !(paid ? "PAID" : "PENDING").equals(row.getString(1))
                        || !Objects.equals(paid ? request.event() : null, row.getString(2))
                        || !Objects.equals(paid ? request.payment() : null, row.getString(3)) || row.next()) {
                    throw new AssertionError("Unexpected payment, receipt or activation state");
                }
            }
        }
    }
}
