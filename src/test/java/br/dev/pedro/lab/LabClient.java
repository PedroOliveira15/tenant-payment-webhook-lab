package br.dev.pedro.lab;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import tools.jackson.databind.json.JsonMapper;

/** Local test traffic only. No configurable HTTP destination or external gateway. */
final class LabClient implements AutoCloseable {
    record Reply(int status, String outcome) {}

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final LocalPair pair;
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(4)).build();

    LabClient(LocalPair pair) {
        this.pair = pair;
    }

    Connection open() throws SQLException {
        var properties = new Properties();
        properties.setProperty("user", LocalPair.USER);
        properties.setProperty("password", pair.password());
        properties.setProperty("reWriteBatchedInserts", "true");
        return DriverManager.getConnection(pair.url("observer"), properties);
    }

    void insert(String tenant, String payment) throws SQLException {
        try (var db = open(); var insert = db.prepareStatement("""
                INSERT INTO payment(tenant_id,payment_id,amount_cents,currency,state)
                VALUES (?,?,5000,'BRL','PENDING')
                """)) {
            insert.setString(1, tenant);
            insert.setString(2, payment);
            if (insert.executeUpdate() != 1) throw new IllegalStateException("Missing fixture");
        }
    }

    HttpRequest request(int node, String tenant, String payment, String event) {
        byte[] bytes = JSON.writeValueAsBytes(Map.of(
                "eventId", event, "paymentId", payment, "type", "payment.confirmed",
                "amountCents", 5000, "currency", "BRL"));
        String origin = "http://127.0.0.1:" + pair.port(node);
        return HttpRequest.newBuilder(URI.create(origin + "/api/tenants/" + tenant + "/payment-events"))
                .timeout(Duration.ofSeconds(15)).header("Content-Type", "application/json")
                .header("X-Demo-Signature", sign(bytes, pair.key(tenant)))
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
    }

    private static String sign(byte[] payload, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Cannot sign local fixture", ex);
        }
    }

    CompletableFuture<Reply> post(int node, String tenant, String payment, String event) {
        return send(request(node, tenant, payment, event));
    }

    CompletableFuture<Reply> send(HttpRequest request) {
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray()).thenApply(response -> {
            int status = response.statusCode();
            String outcome = status == 200 ? JSON.readTree(response.body()).path("outcome").asString() : "";
            return new Reply(status, outcome);
        });
    }

    static void expect(Reply reply, int status, String outcome) {
        if (reply.status() != status || !outcome.equals(reply.outcome())) {
            throw new IllegalStateException("Unexpected confirmation, HTTP " + reply.status());
        }
    }

    @Override
    public void close() {
        http.close();
    }
}
