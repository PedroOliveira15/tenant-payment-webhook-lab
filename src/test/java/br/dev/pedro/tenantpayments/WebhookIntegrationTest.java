package br.dev.pedro.tenantpayments;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "webhooks.alpha-secret=" + WebhookIntegrationTest.ALPHA,
        "webhooks.beta-secret=" + WebhookIntegrationTest.BETA
})
@Import(PostgresTestConfiguration.class)
@Execution(ExecutionMode.SAME_THREAD)
class WebhookIntegrationTest {
    static final String ALPHA = "alpha-integration-fixture-for-tests";
    static final String BETA = "beta-integration-fixture-for-tests";

    @BeforeAll
    static void checkDatabaseAndFixtureIsolation(@Autowired JdbcTemplate database) {
        assertThat(database.queryForObject("SELECT version()", String.class)).startsWith("PostgreSQL");
        assertThat(database.queryForObject("SELECT COUNT(*) FROM tenant", Long.class)).isZero();
    }

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate database;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach
    void resetFixtures() {
        database.update("DELETE FROM benefit_access");
        database.update("DELETE FROM receipt");
        database.update("DELETE FROM payment");
        database.update("DELETE FROM tenant");
        database.update("INSERT INTO tenant (id) VALUES ('alpha'), ('beta')");
        database.update("""
                INSERT INTO payment (tenant_id, payment_id, amount_cents, currency, state)
                VALUES ('alpha', 'pay-demo', 5000, 'BRL', 'PENDING'),
                       ('beta', 'pay-demo', 7900, 'BRL', 'PENDING')
                """);
    }

    @Test
    void replaysAndDistinctEventsActivateTheBenefitOnlyOnce() throws Exception {
        var first = confirmed("event-one", 5000);
        assertOutcome(post("alpha", first, ALPHA).get(10, TimeUnit.SECONDS), "APPLIED");
        assertOutcome(post("alpha", first, ALPHA).get(10, TimeUnit.SECONDS), "DUPLICATE_EVENT");
        assertOutcome(post("alpha", confirmed("event-two", 5000), ALPHA).get(10, TimeUnit.SECONDS),
                "ALREADY_PAID");
        assertThat(accessCount("alpha")).isOne();
        assertThat(receiptCount("alpha")).isEqualTo(2);
    }

    @Test
    void concurrentReplaysProduceOneReceiptAndOneActivation() throws Exception {
        String payload = confirmed("parallel-event", 5000);
        List<CompletableFuture<HttpResponse<String>>> requests = IntStream.range(0, 6)
                .mapToObj(attempt -> post("alpha", payload, ALPHA)).toList();

        CompletableFuture.allOf(requests.toArray(CompletableFuture[]::new)).get(15, TimeUnit.SECONDS);
        var replies = requests.stream().map(CompletableFuture::join).toList();

        assertThat(replies).allSatisfy(reply -> assertThat(reply.statusCode()).isEqualTo(200));
        assertThat(replies.stream().filter(reply -> reply.body().contains("APPLIED")).count()).isOne();
        assertThat(replies.stream().filter(reply -> reply.body().contains("DUPLICATE_EVENT")).count())
                .isEqualTo(5);
        assertThat(accessCount("alpha")).isOne();
        assertThat(receiptCount("alpha")).isOne();
    }

    @Test
    void tenantCredentialsAndIdentifiersStayIndependent() throws Exception {
        String alphaEvent = confirmed("shared-event", 5000);
        assertThat(post("beta", alphaEvent, ALPHA).get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(401);
        assertOutcome(post("alpha", alphaEvent, ALPHA).get(10, TimeUnit.SECONDS), "APPLIED");
        assertThat(paymentState("beta")).isEqualTo("PENDING");
        assertThat(accessCount("beta")).isZero();

        assertOutcome(post("beta", confirmed("shared-event", 7900), BETA).get(10, TimeUnit.SECONDS), "APPLIED");
        assertThat(accessCount("alpha")).isOne();
        assertThat(accessCount("beta")).isOne();
        assertThat(receiptCount("alpha")).isOne();
        assertThat(receiptCount("beta")).isOne();
    }

    @Test
    void rejectsMismatchedPaymentAndKeepsStatePending() throws Exception {
        assertThat(post("alpha", confirmed("bad-amount", 5010), ALPHA)
                .get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(422);
        assertThat(paymentState("alpha")).isEqualTo("PENDING");
        assertThat(receiptCount("alpha")).isZero();
        assertThat(accessCount("alpha")).isZero();
    }

    @Test
    void rejectsMalformedEventsBeforeChangingState() throws Exception {
        assertThat(post("alpha", "{", ALPHA).get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(400);
        assertThat(post("alpha", confirmed("unknown-payment", 5000).replace("pay-demo", "absent"), ALPHA)
                .get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(404);
        assertThat(paymentState("alpha")).isEqualTo("PENDING");
        assertThat(receiptCount("alpha")).isZero();
    }

    @Test
    void concurrentDistinctEventsProduceTwoReceiptsAndOneActivation() throws Exception {
        var first = post("alpha", confirmed("event-parallel-first", 5000), ALPHA);
        var second = post("alpha", confirmed("event-parallel-second", 5000), ALPHA);
        var replies = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));

        assertThat(replies).allSatisfy(reply -> assertThat(reply.statusCode()).isEqualTo(200));
        assertThat(replies.stream().filter(reply -> reply.body().contains("APPLIED")).count()).isOne();
        assertThat(replies.stream().filter(reply -> reply.body().contains("ALREADY_PAID")).count()).isOne();
        assertThat(paymentState("alpha")).isEqualTo("PAID");
        assertThat(receiptCount("alpha")).isEqualTo(2);
        assertThat(accessCount("alpha")).isOne();
    }

    @Test
    void aFailedActivationRollsBackReceiptAndPaymentAndTheSameEventCanBeRetried() throws Exception {
        var payload = confirmed("event-retry", 5000);
        database.execute("""
                ALTER TABLE benefit_access ADD CONSTRAINT test_reject_activation CHECK (tenant_id <> 'alpha')
                """);
        try {
            var response = post("alpha", payload, ALPHA).get(10, TimeUnit.SECONDS);
            assertThat(response.statusCode()).isEqualTo(500);
            assertThat(response.body()).doesNotContain("test_reject_activation");
            assertThat(paymentState("alpha")).isEqualTo("PENDING");
            assertThat(receiptCount("alpha")).isZero();
            assertThat(accessCount("alpha")).isZero();
        } finally {
            database.execute("ALTER TABLE benefit_access DROP CONSTRAINT test_reject_activation");
        }

        assertOutcome(post("alpha", payload, ALPHA).get(10, TimeUnit.SECONDS), "APPLIED");
        assertThat(paymentState("alpha")).isEqualTo("PAID");
        assertThat(receiptCount("alpha")).isOne();
        assertThat(accessCount("alpha")).isOne();
    }

    @Test
    void oversizedWebhookBodiesNeverReachTheDatabase() throws Exception {
        var oversized = " ".repeat(16 * 1024 + 1);
        assertThat(post("alpha", oversized, ALPHA).get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(413);

        var request = HttpRequest.newBuilder(webhookUri("alpha"))
                .header("Content-Type", "application/json")
                .header("X-Demo-Signature", sign(oversized, ALPHA))
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofInputStream(
                        () -> new ByteArrayInputStream(oversized.getBytes(StandardCharsets.UTF_8))))
                .build();
        assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(413);
        assertThat(paymentState("alpha")).isEqualTo("PENDING");
        assertThat(receiptCount("alpha")).isZero();
        assertThat(accessCount("alpha")).isZero();
    }

    @Test
    void aPausedActivationLetsAnotherPaymentAndAnotherTenantCommit() throws Exception {
        try (var gate = new ActivationGate(database)) {
            addSecondPayment();
            gate.pause("pay-demo");
            var first = post("alpha", confirmed("event-held", 5000), ALPHA);
            int owner = gate.awaitPausedActivation();

            var independent = post("alpha", confirmed("event-next", "pay-next", 5000), ALPHA);
            var otherTenant = post("beta", confirmed("event-held", 7900), BETA);
            CompletableFuture.allOf(independent, otherTenant).get(4, TimeUnit.SECONDS);
            assertOutcome(independent.join(), "APPLIED");
            assertOutcome(otherTenant.join(), "APPLIED");
            assertOnlyAlphaActivation("pay-next", "pay-demo", "event-next");
            assertThat(accessCount("beta")).isOne();
            assertThat(receiptCount("beta")).isOne();
            assertThat(paymentState("beta")).isEqualTo("PAID");
            assertThat(gate.awaitPausedActivation()).isEqualTo(owner);
            assertThat(first.isDone()).isFalse();

            gate.allowActivation();
            assertOutcome(first.get(5, TimeUnit.SECONDS), "APPLIED");
            assertThat(paymentState("alpha")).isEqualTo("PAID");
            assertThat(receiptCount("alpha")).isEqualTo(2);
            assertThat(accessCount("alpha")).isEqualTo(2);
        }
    }

    @ParameterizedTest
    @CsvSource({"pay-demo, pay-next", "pay-next, pay-demo"})
    void oneEventCannotActivateTwoPayments(String winner, String loser) throws Exception {
        try (var gate = new ActivationGate(database)) {
            addSecondPayment();
            gate.pause(winner);
            var first = post("alpha", confirmed("event-shared", winner, 5000), ALPHA);
            int owner = gate.awaitPausedActivation();
            var second = post("alpha", confirmed("event-shared", loser, 5000), ALPHA);
            gate.awaitContestedReceipt(owner);

            gate.allowActivation();
            assertOutcome(first.get(5, TimeUnit.SECONDS), "APPLIED");
            assertThat(second.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(409);
            assertOnlyAlphaActivation(winner, loser, "event-shared");
        }
    }

    @Test
    void waitingPaymentClaimsTheEventWhenTheFirstTransactionRollsBack() throws Exception {
        try (var gate = new ActivationGate(database)) {
            addSecondPayment();
            gate.pause("pay-demo");
            var first = post("alpha", confirmed("event-shared", 5000), ALPHA);
            int owner = gate.awaitPausedActivation();
            var second = post("alpha", confirmed("event-shared", "pay-next", 5000), ALPHA);
            gate.awaitContestedReceipt(owner);

            gate.rejectActivation();
            var failure = first.get(5, TimeUnit.SECONDS);
            assertThat(failure.statusCode()).isEqualTo(500);
            assertThat(failure.body()).doesNotContain("test_activation_permit");
            assertOutcome(second.get(5, TimeUnit.SECONDS), "APPLIED");
            assertOnlyAlphaActivation("pay-next", "pay-demo", "event-shared");
        }
    }

    @Test
    void distinctEventsForOnePaymentWaitOnThePaymentRow() throws Exception {
        try (var gate = new ActivationGate(database)) {
            gate.pause("pay-demo");
            var first = post("alpha", confirmed("event-first", 5000), ALPHA);
            int owner = gate.awaitPausedActivation();
            var second = post("alpha", confirmed("event-second", 5000), ALPHA);
            gate.awaitContestedPayment(owner);

            gate.allowActivation();
            assertOutcome(first.get(5, TimeUnit.SECONDS), "APPLIED");
            assertOutcome(second.get(5, TimeUnit.SECONDS), "ALREADY_PAID");
            assertThat(paymentState("alpha")).isEqualTo("PAID");
            assertThat(receiptCount("alpha")).isEqualTo(2);
            assertThat(accessCount("alpha")).isOne();
        }
    }

    private void addSecondPayment() {
        database.update("""
                INSERT INTO payment (tenant_id, payment_id, amount_cents, currency, state)
                VALUES ('alpha', 'pay-next', 5000, 'BRL', 'PENDING')
                """);
    }

    private void assertOnlyAlphaActivation(String paid, String pending, String event) {
        assertThat(paymentState("alpha", paid)).isEqualTo("PAID");
        assertThat(paymentState("alpha", pending)).isEqualTo("PENDING");
        assertThat(receiptCount("alpha")).isOne();
        assertThat(database.queryForList("""
                SELECT payment_id FROM receipt WHERE tenant_id = 'alpha' AND event_id = ?
                """, String.class, event)).containsExactly(paid);
        assertThat(database.queryForList("""
                SELECT payment_id FROM benefit_access WHERE tenant_id = 'alpha'
                """, String.class)).containsExactly(paid);
    }

    private URI webhookUri(String tenant) {
        return URI.create("http://127.0.0.1:" + port + "/api/tenants/" + tenant + "/payment-events");
    }

    private CompletableFuture<HttpResponse<String>> post(String tenant, String payload, String secret) {
        var request = HttpRequest.newBuilder(webhookUri(tenant))
                .header("Content-Type", "application/json")
                .header("X-Demo-Signature", sign(payload, secret))
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();
        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String sign(String payload, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception failure) {
            throw new AssertionError("Could not sign the test fixture", failure);
        }
    }

    private static String confirmed(String eventId, int amount) {
        return confirmed(eventId, "pay-demo", amount);
    }

    private static String confirmed(String eventId, String paymentId, int amount) {
        return """
                {"eventId":"%s","paymentId":"%s","type":"payment.confirmed","amountCents":%d,"currency":"BRL"}
                """.formatted(eventId, paymentId, amount).strip();
    }

    private static void assertOutcome(HttpResponse<String> reply, String outcome) {
        assertThat(reply.statusCode()).isEqualTo(200);
        assertThat(reply.body()).contains(outcome);
    }

    private int accessCount(String tenant) {
        return database.queryForObject("SELECT COUNT(*) FROM benefit_access WHERE tenant_id = ?",
                Integer.class, tenant);
    }

    private int receiptCount(String tenant) {
        return database.queryForObject("SELECT COUNT(*) FROM receipt WHERE tenant_id = ?",
                Integer.class, tenant);
    }

    private String paymentState(String tenant) {
        return paymentState(tenant, "pay-demo");
    }

    private String paymentState(String tenant, String paymentId) {
        return database.queryForObject("SELECT state FROM payment WHERE tenant_id = ? AND payment_id = ?",
                String.class, tenant, paymentId);
    }
}
