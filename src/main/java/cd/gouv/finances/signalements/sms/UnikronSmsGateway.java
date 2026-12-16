package cd.gouv.finances.signalements.sms;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Semaphore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
@Slf4j
public class UnikronSmsGateway {
    private static final int MAX_RESPONSE_BYTES = 65_536;
    private final UnikronProperties properties;
    private final RestClient client;
    private final CircuitBreaker circuit;
    private final ObjectMapper mapper;
    private final Semaphore capacity = new Semaphore(4);

    public UnikronSmsGateway(UnikronProperties properties, @Qualifier("unikronRestClient") RestClient client,
                             @Qualifier("unikronCircuitBreaker") CircuitBreaker circuit, ObjectMapper mapper) {
        this.properties = properties;
        this.client = client;
        this.circuit = circuit;
        this.mapper = mapper;
    }

    public SmsResult send(String phone, String message) {
        return send(phone, message, SmsText.LIMIT);
    }

    public SmsResult sendPayment(String phone, String message) {
        return send(phone, message, SmsText.PAYMENT_LIMIT);
    }

    private SmsResult send(String phone, String message, int limit) {
        var digits = UnikronProperties.cleanPhone(phone);
        if (!properties.permitted(digits)) return SmsResult.unavailable("recipient-blocked");
        if (!SmsText.valid(message, limit)) return SmsResult.unavailable("invalid-message");
        if (!properties.configured()) return SmsResult.unavailable("not-configured");
        if (!capacity.tryAcquire()) return SmsResult.unavailable("busy");
        try {
            var endpoint = URI.create(properties.endpoint());
            var v2 = UnikronProperties.usesV2(endpoint);
            var body = mapper.writeValueAsBytes(v2
                    ? new V2Payload("+" + digits, message, properties.senderId())
                    : new Payload(properties.username(), properties.appKey(), digits, message, properties.senderId()));
            var request = client.post().uri(endpoint).contentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8))
                    .contentLength(body.length);
            if (v2) request.headers(headers -> headers.setBearerAuth(properties.appKey()));
            return circuit.executeSupplier(() -> request.body(body).exchange((sent, response) -> {
                int status = response.getStatusCode().value();
                if (response.getStatusCode().is2xxSuccessful()) {
                    return readAcknowledgement(response.getBody(), status, v2 ? digits : null);
                }
                log.warn("SMS provider returned HTTP {}", status);
                if (status >= 500) return new SmsResult("unknown", "provider-error", status);
                return new SmsResult("rejected", status == 429 ? "rate-limited" : "provider-rejected", status);
            }));
        } catch (CallNotPermittedException open) {
            return SmsResult.unavailable("circuit-open");
        } catch (RestClientException failure) {
            // A timeout may happen after acceptance: never retry an SMS automatically.
            log.warn("SMS request outcome unknown ({})", failure.getClass().getSimpleName());
            return new SmsResult("unknown", "network-error", null);
        } finally { capacity.release(); }
    }

    private SmsResult readAcknowledgement(InputStream stream, int status, String v2Recipient) throws IOException {
        var body = stream.readNBytes(MAX_RESPONSE_BYTES + 1);
        if (body.length > MAX_RESPONSE_BYTES) return new SmsResult("unknown", "invalid-response", status);
        if (body.length == 0 && v2Recipient != null) return new SmsResult("unknown", "invalid-response", status);
        if (body.length > 0) {
            try {
                var acknowledgement = mapper.readTree(body);
                if (acknowledgement == null || !acknowledgement.isObject()) {
                    return new SmsResult("unknown", "invalid-response", status);
                }
                if (v2Recipient != null) return readV2Acknowledgement(acknowledgement, status, v2Recipient);
                if ("error".equalsIgnoreCase(acknowledgement.path("state").asText("").strip())) {
                    return new SmsResult("rejected", "provider-rejected", status);
                }
            } catch (RuntimeException invalid) {
                return new SmsResult("unknown", "invalid-response", status);
            }
        }
        return new SmsResult("accepted", "accepted", status);
    }

    private static SmsResult readV2Acknowledgement(JsonNode acknowledgement, int status, String recipient) {
        var rows = acknowledgement.path("results");
        if (!"processed".equalsIgnoreCase(acknowledgement.path("status").asText())
                || !rows.isArray() || rows.size() != 1) {
            return new SmsResult("unknown", "invalid-response", status);
        }
        var row = rows.get(0);
        if (!recipient.equals(UnikronProperties.cleanPhone(row.path("number").asText()))) {
            return new SmsResult("unknown", "recipient-unconfirmed", status);
        }
        var outcome = row.path("status").asText();
        if (List.of("FAILED", "REJECTED", "ERROR").contains(outcome)) {
            return new SmsResult("rejected", "provider-rejected", status);
        }
        if ("SUBMITTED".equals(outcome) && !row.path("sms_id").asText("").isBlank()
                && row.path("error").asText("").isBlank()) return new SmsResult("accepted", "accepted", status);
        return new SmsResult("unknown", "invalid-response", status);
    }

    private record Payload(String username, @JsonProperty("app_key") String appKey, String tel,
                           String message, @JsonProperty("from") String senderId) { }
    private record V2Payload(String number, String text, String sender) { }
}
