package cd.gouv.finances.signalements.araka;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Component
@RequiredArgsConstructor
public class ArakaGateway {
    private static final String TRANSFERS = "/v1/vas/mobilemoney/";
    private static final String CURRENCY = "CDF";
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("999999.99");
    private final ArakaProperties properties;
    private final RestClient arakaRestClient;
    private final CircuitBreaker arakaCircuitBreaker;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final Semaphore capacity = new Semaphore(4);
    private String token;
    private Instant tokenUntil = Instant.MIN;

    public ArakaResult send(UUID transferId, String reference, BigDecimal amount, String wallet, String provider) {
        return send(transferId, reference, amount, wallet, provider, null);
    }

    public ArakaResult send(UUID transferId, String reference, BigDecimal amount, String wallet, String provider, URI notificationUrl) {
        if (!properties.configured()) return ArakaResult.deferred("not-configured");
        var recipient = ArakaProperties.wallet(wallet);
        var operator = ArakaProperties.provider(provider);
        if (!properties.permits(recipient, operator)) return ArakaResult.failed("recipient-blocked");
        if (transferId == null || !validReference(reference) || amount == null || amount.signum() <= 0
                || amount.scale() > 2 || amount.compareTo(MAX_AMOUNT) > 0) return ArakaResult.failed("invalid-order");
        var order = new ArakaResponse.Order(reference, amount, recipient, operator);
        return guarded(() -> {
            String auth;
            try {
                auth = authentication();
            } catch (RestClientException unavailable) {
                return new ArakaResult("queued", "authentication-unavailable", null, true);
            }
            if (auth == null) return ArakaResult.deferred("authentication");
            var response = request(TRANSFERS + "createtransfer", formatTransfer(order, notificationUrl), auth, transferId);
            if (response.http() == 401) invalidate(auth);
            return ArakaResponse.parse(response.http(), response.body(), order, null, !properties.sandbox());
        }, false);
    }

    public ArakaResult lookup(String reference, String transactionId, BigDecimal amount, String wallet, String provider) {
        if (!properties.configured()) return ArakaResult.unknown("not-configured");
        var recipient = ArakaProperties.wallet(wallet);
        var operator = ArakaProperties.provider(provider);
        if (!validReference(reference) || amount == null || recipient == null || operator == null) {
            return ArakaResult.unknown("invalid-order");
        }
        var order = new ArakaResponse.Order(reference, amount, recipient, operator);
        return guarded(() -> {
            var auth = authentication();
            if (auth == null) return ArakaResult.unknown("authentication");
            var response = request(TRANSFERS + "reporting/getstatusbyexternalreference/" + reference, null, auth, null);
            if (response.http() == 401) invalidate(auth);
            return ArakaResponse.parse(response.http(), response.body(), order, transactionId, !properties.sandbox());
        }, true);
    }

    public record Balance(BigDecimal available, BigDecimal reserved, String code) { }

    public Balance balance() {
        if (!properties.configured()) return new Balance(null, null, "not-configured");
        if (!capacity.tryAcquire()) return new Balance(null, null, "busy");
        try {
            var auth = authentication();
            if (auth == null) return new Balance(null, null, "authentication");
            var response = request("/v1/balance/" + CURRENCY, null, auth, null);
            if (response.http() == 401) invalidate(auth);
            if (response.http() == 401 || response.http() == 403) return new Balance(null, null, "authentication");
            if (response.http() != 200 || response.body() == null) return new Balance(null, null, "unavailable");
            var data = response.body().path("data");
            var available = data.path("balance");
            var reserved = data.path("reservedBalance");
            if (!CURRENCY.equals(ArakaResponse.text(data, "currency")) || !available.isNumber()) {
                return new Balance(null, null, "unavailable");
            }
            return new Balance(available.decimalValue(), reserved.isNumber() ? reserved.decimalValue() : null, "available");
        } catch (RestClientException | IllegalArgumentException failure) {
            return new Balance(null, null, "unavailable");
        } finally {
            capacity.release();
        }
    }

    private static boolean validReference(String reference) {
        return reference != null && reference.matches("[A-Za-z0-9][A-Za-z0-9-]{0,19}");
    }

    private static Map<String, Object> formatTransfer(ArakaResponse.Order order, URI notificationUrl) {
        var walletId = order.wallet().substring(1);
        var payload = new HashMap<String, Object>(Map.of("externalReference", order.reference(), "amount", order.amount().setScale(2),
                "currency", CURRENCY, "walletId", walletId, "customer", Map.of("phone", walletId)));
        if (notificationUrl != null) payload.put("notificationUrl", notificationUrl.toASCIIString());
        return payload;
    }

    private ArakaResult guarded(java.util.function.Supplier<ArakaResult> call, boolean inquiry) {
        if (!capacity.tryAcquire()) return inquiry ? ArakaResult.unknown("busy") : ArakaResult.deferred("busy");
        try { return arakaCircuitBreaker.executeSupplier(call); }
        catch (CallNotPermittedException open) { return inquiry ? ArakaResult.unknown("circuit-open") : ArakaResult.deferred("circuit-open"); }
        catch (RestClientException failure) { return ArakaResult.unknown("network-uncertain"); }
        catch (RuntimeException invalid) { return ArakaResult.unknown("invalid-response"); }
        finally { capacity.release(); }
    }

    private synchronized String authentication() {
        if (token != null && clock.instant().isBefore(tokenUntil)) return token;
        var response = request("/v1/auth/token", Map.of("publicKey", properties.publicKey(), "secretKey", properties.secretKey()), null, null);
        token = response.http() == 200 && response.body() != null ? response.body().path("accessToken").asText("") : null;
        if (token == null || !token.matches("[A-Za-z0-9._~-]{1,16000}")) { token = null; return null; }
        var expiresIn = response.body().path("expiresIn").asInt(0);
        tokenUntil = clock.instant().plusSeconds(Math.clamp((long) expiresIn - 15, 0, 240));
        return token;
    }

    private synchronized void invalidate(String used) { if (used.equals(token)) { token = null; tokenUntil = Instant.MIN; } }

    private record Response(int http, JsonNode body) { }

    private Response request(String path, Object payload, String auth, UUID idempotencyKey) {
        var request = payload == null ? arakaRestClient.get() : arakaRestClient.post();
        var spec = request.uri(properties.baseUrl().resolve(path)).accept(MediaType.APPLICATION_JSON);
        if (auth != null) spec.header("Authorization", "Bearer " + auth);
        if (idempotencyKey != null) spec.header("Idempotency-Key", idempotencyKey.toString());
        if (payload != null) {
            var bytes = mapper.writeValueAsBytes(payload);
            ((RestClient.RequestBodySpec) spec).contentType(MediaType.APPLICATION_JSON).contentLength(bytes.length).body(bytes);
        }
        return spec.exchange((req, response) -> {
            var bytes = response.getBody().readNBytes(65537);
            JsonNode body = null;
            if (bytes.length > 0 && bytes.length <= 65536) {
                try { body = mapper.readTree(bytes); } catch (RuntimeException invalid) { /* Never log provider bodies. */ }
            }
            return new Response(response.getStatusCode().value(), body);
        });
    }
}
