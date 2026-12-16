package cd.gouv.finances.signalements.araka;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Component
@RequiredArgsConstructor
public class ArakaNotifications {
    public static final String PATH = "/api/araka/notification";
    public static final int MAX_BYTES = 16_384;
    private static final long CLOCK_TOLERANCE_SECONDS = 300;
    private final ArakaWebhookProperties webhook;
    private final ArakaProperties araka;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final Clock clock;

    public record Notification(UUID id, UUID transferId, String payload) { }

    public URI callbackUrl() { return webhook.callbackUrl(); }

    public HttpStatus receive(byte[] body, String signature, String timestamp, String nonce) {
        if (!webhook.enabled()) return HttpStatus.SERVICE_UNAVAILABLE;
        if (body.length > MAX_BYTES) return HttpStatus.PAYLOAD_TOO_LARGE;
        if (!authenticated(body, signature, timestamp, nonce)) return HttpStatus.UNAUTHORIZED;

        JsonNode envelope;
        try {
            envelope = mapper.readTree(body);
        } catch (RuntimeException malformed) {
            return HttpStatus.BAD_REQUEST;
        }
        if (envelope == null || !envelope.isObject()) return HttpStatus.BAD_REQUEST;
        // Signed availability checks have no business reference and never enter the payment inbox.
        if (envelope.size() == 1 && nonce.equals(envelope.path("probe").asText(""))) {
            jdbc.queryForObject("select count(*) from app.webhook_health where name='araka'", Integer.class);
            return HttpStatus.NO_CONTENT;
        }
        var data = envelope.path("data");
        var reference = ArakaResponse.text(data, "externalReference");
        var systemId = ArakaResponse.text(data, "systemReference");
        if (reference == null || !reference.matches("[A-Za-z0-9][A-Za-z0-9-]{0,19}")
                || systemId == null || !systemId.matches("[A-Za-z0-9-]{1,180}") || status(envelope) == 0) {
            return HttpStatus.BAD_REQUEST;
        }
        var payload = mapper.createObjectNode();
        copyFields(envelope, payload, List.of("responseCode"));
        var details = payload.putObject("data");
        copyFields(data, details, List.of("externalReference", "systemReference", "status", "statusName",
                "amount", "currency", "walletId", "provider", "message", "declineReason"));
        copyFields(data.path("additionalInformation"), details.putObject("additionalInformation"), List.of("walletId", "provider"));
        jdbc.update("""
                insert into app.araka_notification(id, transfer_id, environment, nonce, system_reference, payload)
                select ?, id, environment, ?, ?, cast(? as jsonb)
                from app.payment_transfer
                where environment=? and reference=? and state in ('submitting', 'pending', 'unknown')
                  and (transaction_id is null or transaction_id=?)
                on conflict do nothing
                """, UUID.randomUUID(), nonce.toLowerCase(Locale.ROOT), systemId, payload.toString(), environment(), reference, systemId);
        return HttpStatus.NO_CONTENT;
    }

    public List<UUID> due() {
        return jdbc.queryForList("""
                select id from app.araka_notification where environment=? and processed_at is null
                order by received_at limit 20
                """, UUID.class, environment());
    }

    public Notification claim(UUID id) {
        return jdbc.query("""
                select id, transfer_id, payload from app.araka_notification
                where id=? and environment=? and processed_at is null for update skip locked
                """, (row, index) -> new Notification(row.getObject(1, UUID.class), row.getObject(2, UUID.class), row.getString(3)),
                id, environment()).stream().findFirst().orElse(null);
    }

    public void completed(UUID id) {
        jdbc.update("update app.araka_notification set processed_at=current_timestamp where id=?", id);
    }

    public ArakaResult result(Notification notification, String reference, String transactionId, BigDecimal amount,
            String wallet, String provider) {
        var payload = mapper.readTree(notification.payload());
        return ArakaResponse.parse(status(payload), payload, new ArakaResponse.Order(reference, amount, wallet, provider),
                transactionId, !araka.sandbox());
    }

    private boolean authenticated(byte[] body, String signature, String timestamp, String nonce) {
        if (signature == null || signature.length() != 44 || timestamp == null || !timestamp.matches("[0-9]{1,12}")
                || nonce == null || !nonce.matches("[0-9a-fA-F]{32}")) return false;
        var now = clock.instant().getEpochSecond();
        var received = Long.parseLong(timestamp);
        if (received < now - CLOCK_TOLERANCE_SECONDS || received > now + CLOCK_TOLERANCE_SECONDS) return false;
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(webhook.secret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            var actual = Base64.getDecoder().decode(signature);
            if (MessageDigest.isEqual(mac.doFinal(body), actual)) return true;
            if (!webhook.rotationActive(clock.instant())) return false;
            mac.init(new SecretKeySpec(webhook.previousSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return MessageDigest.isEqual(mac.doFinal(body), actual);
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            return false;
        }
    }

    private static int status(JsonNode payload) {
        var data = payload.path("data");
        var state = data.path("statusName").asText(data.path("status").asText(""));
        var code = payload.path("responseCode").asText("");
        if ("Approved".equalsIgnoreCase(state) && "200".equals(code)) return 200;
        if ("Declined".equalsIgnoreCase(state) && "422".equals(code)) return 422;
        return 0;
    }

    private static void copyFields(JsonNode source, ObjectNode target, List<String> names) {
        for (var name : names) {
            var value = source.path(name);
            if (value.isNumber() || value.isString() && value.asText().length() <= 200) target.set(name, value);
        }
    }

    private String environment() { return araka.sandbox() ? "sandbox" : "production"; }
}
