package br.dev.pedro.tenantpayments;

import static org.awaitility.Awaitility.await;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * A test-only foreign key pauses the last INSERT for one payment. The controller
 * connection never locks a row in the tenant, payment or receipt tables.
 */
final class ActivationGate implements AutoCloseable {
    private final JdbcTemplate database;
    private final Connection controller;
    private int controllerPid;
    private boolean installed;

    ActivationGate(JdbcTemplate database) throws SQLException {
        this.database = database;
        controller = database.getDataSource().getConnection();
    }

    void pause(String paymentId) throws SQLException {
        controller.setAutoCommit(false);
        try (var setup = controller.createStatement()) {
            setup.execute("SET LOCAL lock_timeout = '5s'");
            setup.execute("CREATE TABLE activation_permit AS SELECT tenant_id, payment_id FROM payment");
            setup.execute("ALTER TABLE activation_permit ADD PRIMARY KEY (tenant_id, payment_id)");
            setup.execute("""
                    ALTER TABLE benefit_access ADD CONSTRAINT test_activation_permit
                    FOREIGN KEY (tenant_id, payment_id) REFERENCES activation_permit
                    """);
        }
        controller.commit();
        installed = true;

        // Leave the deletion uncommitted. Only the matching FK check must wait.
        try (var hold = controller.prepareStatement("""
                DELETE FROM activation_permit WHERE tenant_id = 'alpha' AND payment_id = ?
                RETURNING pg_backend_pid()
                """)) {
            hold.setString(1, paymentId);
            try (var row = hold.executeQuery()) {
                if (!row.next()) throw new IllegalArgumentException("Missing test payment");
                controllerPid = row.getInt(1);
            }
        }
    }

    int awaitPausedActivation() {
        return blockedSession(controllerPid, "insert into benefit_access");
    }

    void awaitContestedReceipt(int owner) {
        blockedSession(owner, "insert into receipt");
    }

    void awaitContestedPayment(int owner) {
        blockedSession(owner, "from payment");
    }

    private int blockedSession(int blocker, String operation) {
        // Observe the actual wait edge, including which operation is waiting.
        return await("PostgreSQL lock wait during " + operation)
                .pollInterval(Duration.ofMillis(20)).atMost(Duration.ofSeconds(4))
                .until(() -> database.queryForList("""
                        SELECT pid FROM pg_stat_activity WHERE datname = current_database()
                          AND wait_event_type = 'Lock' AND ? = ANY(pg_blocking_pids(pid))
                          AND lower(query) LIKE ?
                        """, Integer.class, blocker, "%" + operation + "%"),
                        pids -> pids.size() == 1).getFirst();
    }

    void allowActivation() throws SQLException {
        controller.rollback(); // Restore the permit so the original request can commit.
    }

    void rejectActivation() throws SQLException {
        controller.commit(); // The missing permit forces the original request to roll back.
    }

    @Override
    public void close() throws SQLException {
        try (controller) {
            if (!controller.getAutoCommit()) controller.rollback();
            if (installed) {
                try (var cleanup = controller.createStatement()) {
                    cleanup.execute("SET LOCAL lock_timeout = '5s'");
                    cleanup.execute("ALTER TABLE benefit_access DROP CONSTRAINT test_activation_permit");
                    cleanup.execute("DROP TABLE activation_permit");
                }
                controller.commit();
            }
        }
    }
}
