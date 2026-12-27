package br.dev.pedro.tenantpayments;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class PaymentConfirmation {
    enum Outcome { APPLIED, DUPLICATE_EVENT, ALREADY_PAID }

    private record Payment(long amountCents, String currency, String state) {}

    private final JdbcTemplate database;

    PaymentConfirmation(JdbcTemplate database) {
        this.database = database;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Outcome confirm(String tenant, PaymentEvent event) {
        // New writers share this lock. The previous release takes FOR UPDATE here,
        // so its receipt lookup and insert remain serialized during a rolling upgrade.
        database.queryForObject("SELECT id FROM tenant WHERE id = ? FOR KEY SHARE", String.class, tenant);
        Payment payment = lockPayment(tenant, event.paymentId());
        if (payment.amountCents() != event.amountCents() || !payment.currency().equals(event.currency())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "Payment details do not match");
        }

        if (!claimReceipt(tenant, event)) {
            return Outcome.DUPLICATE_EVENT;
        }
        if ("PAID".equals(payment.state())) {
            return Outcome.ALREADY_PAID;
        }

        database.update("UPDATE payment SET state = 'PAID' WHERE tenant_id = ? AND payment_id = ?",
                tenant, event.paymentId());
        database.update("INSERT INTO benefit_access (tenant_id, payment_id) VALUES (?, ?)",
                tenant, event.paymentId());
        return Outcome.APPLIED;
    }

    private Payment lockPayment(String tenant, String paymentId) {
        return database.query("""
                SELECT amount_cents, currency, state FROM payment
                WHERE tenant_id = ? AND payment_id = ? FOR UPDATE
                """, (row, number) -> new Payment(row.getLong(1), row.getString(2), row.getString(3)),
                tenant, paymentId).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown payment"));
    }

    private boolean claimReceipt(String tenant, PaymentEvent event) {
        int inserted = database.update("""
                INSERT INTO receipt (tenant_id, event_id, payment_id) VALUES (?, ?, ?)
                ON CONFLICT (tenant_id, event_id) DO NOTHING
                """, tenant, event.eventId(), event.paymentId());
        if (inserted == 1) {
            return true;
        }

        // Another payment can claim this event while the INSERT waits. A separate
        // READ COMMITTED statement sees the winner even if the INSERT snapshot did not.
        String recordedPaymentId = database.queryForObject("""
                SELECT payment_id FROM receipt WHERE tenant_id = ? AND event_id = ?
                """, String.class, tenant, event.eventId());
        if (!event.paymentId().equals(recordedPaymentId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Event ID is linked to another payment");
        }
        return false;
    }
}
