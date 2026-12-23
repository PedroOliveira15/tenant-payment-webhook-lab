package br.dev.pedro.tenantpayments;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@RestController
class WebhookController {
    private static final Logger LOG = LoggerFactory.getLogger(WebhookController.class);
    private static final int MAX_BODY_BYTES = 16 * 1024;

    private final Map<String, String> tenantSecrets;
    private final JsonMapper json;
    private final PaymentConfirmation confirmation;

    WebhookController(
            @Value("${webhooks.alpha-secret}") String alphaSecret,
            @Value("${webhooks.beta-secret}") String betaSecret,
            JsonMapper json, PaymentConfirmation confirmation) {
        if (alphaSecret.isBlank() || betaSecret.isBlank()
                || alphaSecret.getBytes(StandardCharsets.UTF_8).length < 32
                || betaSecret.getBytes(StandardCharsets.UTF_8).length < 32
                || alphaSecret.equals(betaSecret)) {
            throw new IllegalArgumentException("Provide two different webhook secrets of at least 32 bytes.");
        }
        this.tenantSecrets = Map.of("alpha", alphaSecret, "beta", betaSecret);
        this.json = json;
        this.confirmation = confirmation;
    }

    @PostMapping(path = "/api/tenants/{tenant}/payment-events", consumes = MediaType.APPLICATION_JSON_VALUE)
    Map<String, String> receive(@PathVariable String tenant,
            @RequestHeader(value = "X-Demo-Signature", required = false) String signature,
            HttpServletRequest request) throws IOException {
        if (request.getContentLengthLong() > MAX_BODY_BYTES) {
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Webhook body too large");
        }

        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Webhook body too large");
        }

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

        try {
            return Map.of("outcome", confirmation.confirm(tenant, event).name());
        } catch (DataAccessException failure) {
            LOG.warn("Payment confirmation could not be persisted ({})", failure.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR);
        }
    }

    private boolean validSignature(String tenant, String signature, byte[] body) {
        String secret = tenantSecrets.get(tenant);
        if (secret == null || signature == null || !signature.matches("[0-9a-fA-F]{64}")) {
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
