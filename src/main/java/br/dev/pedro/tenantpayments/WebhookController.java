package br.dev.pedro.tenantpayments;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@RestController
class WebhookController {
    private final Map<String, String> tenantSecrets;
    private final JsonMapper json;
    private final PaymentConfirmation confirmation;

    WebhookController(
            @Value("${webhooks.alpha-secret}") String alphaSecret,
            @Value("${webhooks.beta-secret}") String betaSecret,
            JsonMapper json, PaymentConfirmation confirmation) {
        if (!alphaSecret.isBlank() && alphaSecret.equals(betaSecret)) {
            throw new IllegalArgumentException("The demo tenants need different webhook secrets.");
        }
        this.tenantSecrets = Map.of("alpha", alphaSecret, "beta", betaSecret);
        this.json = json;
        this.confirmation = confirmation;
    }

    @PostMapping(path = "/api/tenants/{tenant}/payment-events", consumes = MediaType.APPLICATION_JSON_VALUE)
    Map<String, String> receive(@PathVariable String tenant,
            @RequestHeader(value = "X-Demo-Signature", required = false) String signature,
            @RequestBody byte[] body) {
        if (!validSignature(tenant, signature, body)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid webhook signature");
        }

        PaymentEvent event;
        try {
            event = json.readValue(body, PaymentEvent.class);
        } catch (JacksonException malformed) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid event body");
        }
        if (event == null || !event.isValidConfirmation()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid payment confirmation");
        }

        return Map.of("outcome", confirmation.confirm(tenant, event).name());
    }

    private boolean validSignature(String tenant, String signature, byte[] body) {
        String secret = tenantSecrets.get(tenant);
        if (secret == null || secret.isBlank() || signature == null || !signature.matches("[0-9a-fA-F]{64}")) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return MessageDigest.isEqual(mac.doFinal(body), HexFormat.of().parseHex(signature));
        } catch (GeneralSecurityException unavailable) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", unavailable);
        }
    }
}
