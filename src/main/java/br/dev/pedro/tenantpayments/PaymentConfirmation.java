package br.dev.pedro.tenantpayments;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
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

    @Transactional
    public Outcome confirm(String tenant, PaymentEvent event) {
        // The tenant row serializes receipt checks and payment updates within one tenant.
        database.queryForObject("SELECT id FROM tenant WHERE id = ? FOR UPDATE", String.class, tenant);

        Payment payment = database.query("""
                SELECT amount_cents, currency, state FROM payment
                WHERE tenant_id = ? AND payment_id = ?
                """, (row, number) -> new Payment(row.getLong(1), row.getString(2), row.getString(3)),
                tenant, event.paymentId()).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown payment"));

        if (payment.amountCents() != event.amountCents() || !payment.currency().equals(event.currency())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "Payment details do not match");
        }

        var receipts = database.queryForList("""
                SELECT payment_id FROM receipt WHERE tenant_id = ? AND event_id = ?
                """, String.class, tenant, event.eventId());
        if (!receipts.isEmpty()) {
            if (!receipts.getFirst().equals(event.paymentId())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Event ID is linked to another payment");
            }
            return Outcome.DUPLICATE_EVENT;
        }

        database.update("INSERT INTO receipt (tenant_id, event_id, payment_id) VALUES (?, ?, ?)",
                tenant, event.eventId(), event.paymentId());

        if ("PAID".equals(payment.state())) {
            return Outcome.ALREADY_PAID;
        }

        database.update("UPDATE payment SET state = 'PAID' WHERE tenant_id = ? AND payment_id = ?",
                tenant, event.paymentId());
        database.update("INSERT INTO benefit_access (tenant_id, payment_id) VALUES (?, ?)",
                tenant, event.paymentId());
        return Outcome.APPLIED;
    }
}
