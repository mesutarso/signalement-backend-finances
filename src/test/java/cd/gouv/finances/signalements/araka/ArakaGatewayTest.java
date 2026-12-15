package cd.gouv.finances.signalements.araka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Clock;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

class ArakaGatewayTest {
    private static final String BASE = "https://" + ArakaProperties.SANDBOX_HOST;
    private static final String SEND = "/v1/vas/mobilemoney/createtransfer";
    private static final String LOOKUP = "/v1/vas/mobilemoney/reporting/getstatusbyexternalreference/FC1";
    private static final String APPROVED = """
            {"responseCode":"200","data":{"status":"Approved","externalReference":"FC1","systemReference":"T1"}}
            """;
    private static final String PENDING = """
            {"responseCode":"201","data":{"status":"Pending","externalReference":"FC1","systemReference":"T1"}}
            """;
    private static final UUID TRANSFER_ID = UUID.fromString("6482154c-9075-4c3a-ba4d-2c15aa178b40");
    private final ArakaProperties properties = new ArakaProperties(URI.create(BASE), "fixture-public", "fixture-secret", null, false);

    private ArakaGateway gateway(RestClient.Builder builder) {
        return new ArakaGateway(properties, builder.build(), new ArakaConfiguration().arakaCircuitBreaker(),
                new ObjectMapper(), Clock.systemUTC());
    }

    @Test void formatsTheWalletAsInternationalDigitsAndUsesThePersistedTransferIdForIdempotency() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(BASE + "/v1/auth/token")).andExpect(method(HttpMethod.POST))
                .andExpect(headerDoesNotExist("Authorization"))
                .andExpect(content().json("""
                        {"publicKey":"fixture-public","secretKey":"fixture-secret"}
                        """))
                .andRespond(withSuccess(token("fixture-token"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + SEND)).andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer fixture-token"))
                .andExpect(header("Idempotency-Key", TRANSFER_ID.toString()))
                .andExpect(content().json("""
                        {"externalReference":"FC1","amount":5000.00,"currency":"CDF","walletId":"243810000001",
                         "customer":{"phone":"243810000001"}}
                        """, org.springframework.test.json.JsonCompareMode.STRICT))
                .andRespond(withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON).body(PENDING));
        var result = gateway(builder).send(TRANSFER_ID, "FC1", new BigDecimal("5000"), "081 000 00 01", "M-Pesa");
        assertThat(result).isEqualTo(new ArakaResult("pending", "pending", "T1", false));
        server.verify();
        assertThat(properties.toString()).doesNotContain("fixture-public", "fixture-secret");
    }

    @Test void blocksRealNumbersMismatchedOperatorsAndUnapprovedProductionBeforeHttp() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        assertThat(gateway(builder).send(TRANSFER_ID, "FC1", BigDecimal.ONE, "+243827243119", "MPESA").code()).isEqualTo("recipient-blocked");
        assertThat(gateway(builder).send(TRANSFER_ID, "FC1", BigDecimal.ONE, "+243840000001", "MPESA").code()).isEqualTo("recipient-blocked");
        var production = URI.create("https://production.example.invalid");
        assertThat(new ArakaProperties(production, "u", "p", ArakaProperties.Mode.SANDBOX, false).configured()).isFalse();
        assertThat(new ArakaProperties(production, "u", "p", ArakaProperties.Mode.PRODUCTION, false).configured()).isFalse();
        assertThat(new ArakaProperties(URI.create(BASE), "u", "p", ArakaProperties.Mode.PRODUCTION, true).configured()).isFalse();
        server.verify();
    }

    @Test void neverReplaysAnUnauthorizedPayoutAndRefreshesAuthenticationForALaterInquiry() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(BASE + "/v1/auth/token")).andRespond(withSuccess(token("old"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + SEND)).andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        server.expect(requestTo(BASE + "/v1/auth/token")).andRespond(withSuccess(token("new"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + LOOKUP)).andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer new"))
                .andRespond(withSuccess(APPROVED, MediaType.APPLICATION_JSON));
        var client = gateway(builder);
        assertThat(client.send(TRANSFER_ID, "FC1", BigDecimal.ONE, "+243810000001", "MPESA").state()).isEqualTo("unknown");
        assertThat(client.lookup("FC1", null, BigDecimal.ONE, "+243810000001", "MPESA").state()).isEqualTo("paid");
        server.verify();
    }

    @Test void aTimeoutAfterSubmissionIsUncertainAndNeverRetried() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(BASE + "/v1/auth/token")).andRespond(withSuccess(token("t"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + SEND)).andRespond(request -> { throw new IOException("Synthetic timeout"); });
        assertThat(gateway(builder).send(TRANSFER_ID, "FC1", BigDecimal.ONE, "+243810000001", "MPESA").state()).isEqualTo("unknown");
        server.verify();
    }

    @Test void productionRequiresMatchingProofBeforeMarkingTheTransferPaid() {
        var base = "https://fixture.invalid";
        var production = new ArakaProperties(URI.create(base), "fixture", "fixture", ArakaProperties.Mode.PRODUCTION, true);
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(base + "/v1/auth/token")).andRespond(withSuccess(token("fixture"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(base + SEND)).andRespond(withStatus(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON).body(PENDING));
        server.expect(requestTo(base + LOOKUP)).andRespond(withSuccess("""
                {"responseCode":"200","data":{"status":"Approved","externalReference":"FC1","systemReference":"T1",
                 "amount":5000,"currency":"CDF","additionalInformation":{"walletId":"243810000001"}}}
                """, MediaType.APPLICATION_JSON));
        var client = new ArakaGateway(production, builder.build(), new ArakaConfiguration().arakaCircuitBreaker(),
                new ObjectMapper(), Clock.systemUTC());
        var amount = new BigDecimal("5000.00");
        var acknowledgement = client.send(TRANSFER_ID, "FC1", amount, "+243810000001", "MPESA");
        assertThat(acknowledgement.state()).isEqualTo("pending");
        assertThat(client.lookup("FC1", acknowledgement.transactionId(), amount, "+243810000001", "MPESA"))
                .isEqualTo(new ArakaResult("paid", "approved", "T1", false, true));
        server.verify();
    }

    @Test void opensTheCircuitWithoutSendingAnotherOrderAndRecoversThroughAReadOnlyProbe() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(BASE + "/v1/auth/token")).andRespond(withSuccess(token("t"), MediaType.APPLICATION_JSON));
        server.expect(org.springframework.test.web.client.ExpectedCount.times(5), requestTo(BASE + SEND))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        server.expect(requestTo(BASE + LOOKUP)).andRespond(withSuccess(APPROVED, MediaType.APPLICATION_JSON));
        var circuit = new ArakaConfiguration().arakaCircuitBreaker();
        var client = new ArakaGateway(properties, builder.build(), circuit, new ObjectMapper(), Clock.systemUTC());
        for (int i = 0; i < 5; i++) {
            assertThat(client.send(UUID.randomUUID(), "FC" + (i + 1), BigDecimal.ONE, "+243810000001", "MPESA").state()).isEqualTo("unknown");
        }
        assertThat(circuit.getState()).isEqualTo(io.github.resilience4j.circuitbreaker.CircuitBreaker.State.OPEN);
        assertThat(client.send(TRANSFER_ID, "FC6", BigDecimal.ONE, "+243810000001", "MPESA").code()).isEqualTo("circuit-open");
        circuit.transitionToHalfOpenState();
        assertThat(client.lookup("FC1", null, BigDecimal.ONE, "+243810000001", "MPESA").state()).isEqualTo("paid");
        server.verify();
    }

    private static String token(String value) {
        return """
                {"accessToken":"%s","expiresIn":600}
                """.formatted(value);
    }
}
