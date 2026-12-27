package br.dev.pedro.lab;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/** Synthetic inputs and independent SQL reconciliation, outside the measurement clock. */
final class BenchmarkData {
    private record Key(String tenant, String payment) {}
    private record Receipt(String event, String state, String access) {}

    private final Connection db;

    BenchmarkData(Connection db) throws SQLException {
        this.db = db;
        // Only the test database has this trigger. Both builds use the same migration and fixture.
        try (var s = db.createStatement()) {
            s.execute("CREATE TABLE delayed_activation (payment_id text PRIMARY KEY, calls int NOT NULL DEFAULT 0)");
            s.execute("""
                    CREATE FUNCTION simulate_delay() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        UPDATE delayed_activation SET calls = calls + 1 WHERE payment_id = NEW.payment_id;
                        IF FOUND THEN PERFORM pg_sleep(0.060); END IF;
                        RETURN NEW;
                    END
                    $$
                    """);
            s.execute("""
                    CREATE TRIGGER delay_selected BEFORE INSERT ON benefit_access
                    FOR EACH ROW WHEN (NEW.tenant_id = 'alpha') EXECUTE FUNCTION simulate_delay()
                    """);
        }
    }

    void seed(List<Workload.Item> items, boolean delayed) throws SQLException {
        db.setAutoCommit(false);
        try (var reset = db.createStatement();
             var payment = db.prepareStatement("""
                     INSERT INTO payment(tenant_id,payment_id,amount_cents,currency,state)
                     VALUES (?,?,5000,'BRL','PENDING')
                     """);
             var slow = db.prepareStatement("INSERT INTO delayed_activation(payment_id) VALUES (?)")) {
            reset.execute("TRUNCATE payment,receipt,benefit_access,delayed_activation");
            for (var item : items) {
                payment.setString(1, item.tenant());
                payment.setString(2, item.payment());
                payment.addBatch();
                if (delayed && item.selected()) {
                    slow.setString(1, item.payment());
                    slow.addBatch();
                }
            }
            payment.executeBatch();
            if (delayed) slow.executeBatch();
            db.commit();
        } catch (SQLException | RuntimeException error) {
            db.rollback();
            throw error;
        } finally {
            db.setAutoCommit(true);
        }
    }

    List<List<Object>> reconcile(Workload.Capture capture, boolean delayed) throws SQLException {
        var stored = new HashMap<Key, Receipt>();
        var calls = new HashMap<String, Integer>();
        try (var s = db.createStatement()) {
            try (var r = s.executeQuery("""
                    SELECT p.tenant_id,p.payment_id,r.event_id,p.state,b.payment_id
                    FROM payment p LEFT JOIN receipt r USING(tenant_id,payment_id)
                    LEFT JOIN benefit_access b USING(tenant_id,payment_id)
                    """)) {
                while (r.next()) {
                    var id = new Key(r.getString(1), r.getString(2));
                    var receipt = new Receipt(r.getString(3), r.getString(4), r.getString(5));
                    if (stored.put(id, receipt) != null) throw new IllegalStateException("Multiple effects or receipts");
                }
            }
            try (var r = s.executeQuery("SELECT payment_id,calls FROM delayed_activation")) {
                while (r.next()) calls.put(r.getString(1), r.getInt(2));
            }
        }
        var rows = new ArrayList<List<Object>>();
        for (var response : capture.responses()) {
            var item = response.item();
            var receipt = stored.remove(new Key(item.tenant(), item.payment()));
            if (receipt == null) throw new IllegalStateException("Missing payment");
            int match = item.event().equals(receipt.event()) ? 1 : 0;
            int paid = "PAID".equals(receipt.state()) ? 1 : 0;
            int activated = item.payment().equals(receipt.access()) ? 1 : 0;
            if (match + paid + activated != 3) throw new IllegalStateException("Incorrect committed outcome");
            if (delayed && item.selected() && !Integer.valueOf(1).equals(calls.remove(item.payment()))) {
                throw new IllegalStateException("Missing or repeated delay");
            }
            rows.add(List.of(item.shop(), item.id(), item.node(), response.start(), response.end(),
                    response.reply().status(), response.reply().outcome(), match, paid, activated));
        }
        if (!stored.isEmpty() || !calls.isEmpty() || rows.size() != Workload.DEPTH * Workload.LANES) {
            throw new IllegalStateException("Unexpected payment or delay set");
        }
        return rows;
    }
}
