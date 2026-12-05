package br.dev.pedro.tenantpayments;

import static org.assertj.core.api.Assertions.assertThat;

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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:tenant-payments-test;DB_CLOSE_DELAY=-1",
        "webhooks.alpha-secret=alpha-integration-fixture",
        "webhooks.beta-secret=beta-integration-fixture"
})
class WebhookIntegrationTest {
    private static final String ALPHA = "alpha-integration-fixture";
    private static final String BETA = "beta-integration-fixture";

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate database;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach
    void resetFixtures() {
        database.update("DELETE FROM benefit_access");
        database.update("DELETE FROM receipt");
        database.update("UPDATE payment SET state = 'PENDING'");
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

    private CompletableFuture<HttpResponse<String>> post(String tenant, String payload, String secret) {
        var request = HttpRequest.newBuilder(URI.create(
                "http://127.0.0.1:" + port + "/api/tenants/" + tenant + "/payment-events"))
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
        return """
                {"eventId":"%s","paymentId":"pay-demo","type":"payment.confirmed","amountCents":%d,"currency":"BRL"}
                """.formatted(eventId, amount).strip();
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
        return database.queryForObject("SELECT state FROM payment WHERE tenant_id = ? AND payment_id = 'pay-demo'",
                String.class, tenant);
    }
}
