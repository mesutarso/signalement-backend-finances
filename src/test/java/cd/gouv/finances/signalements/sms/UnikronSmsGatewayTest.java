package cd.gouv.finances.signalements.sms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

class UnikronSmsGatewayTest {
    private static final String ENDPOINT = "https://sms.example.invalid/send";
    private static UnikronProperties properties() {
        return new UnikronProperties(ENDPOINT, "fixture-user", "fixture-key", null, null);
    }

    @Test
    void sendsThePhpContractAsJsonAndStripsPhoneFormatting() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(ENDPOINT)).andExpect(method(HttpMethod.POST))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().json("""
                        {"username":"fixture-user","app_key":"fixture-key","tel":"243827243119",
                         "message":"Message de recette","from":"FACNO RDC"}
                        """))
                .andRespond(withStatus(HttpStatus.ACCEPTED));
        var gateway = new UnikronSmsGateway(properties(), builder.build(), new UnikronConfiguration().unikronCircuitBreaker(), new ObjectMapper());
        assertThat(gateway.send("+082 724-31-19", "Message de recette").status()).isEqualTo("accepted");
        server.verify();
        assertThat(properties().toString()).doesNotContain("fixture-user", "fixture-key", ENDPOINT);
    }

    @Test
    void blocksOtherRecipientsBeforeAnyHttpCallEvenWithMissingCredentials() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var circuit = new UnikronConfiguration().unikronCircuitBreaker();
        var gateway = new UnikronSmsGateway(properties(), builder.build(), circuit, new ObjectMapper());
        assertThat(gateway.send("0990000000", "Message de recette").code()).isEqualTo("recipient-blocked");
        assertThat(gateway.send(null, "Message de recette").code()).isEqualTo("recipient-blocked");
        var absent = new UnikronSmsGateway(new UnikronProperties(null, null, null, null, null), builder.build(), circuit, new ObjectMapper());
        assertThat(absent.send(UnikronProperties.TEST_PHONE, "Test").code()).isEqualTo("not-configured");
        assertThat(circuit.getMetrics().getNumberOfBufferedCalls()).isZero();
        assertThat(properties().permitted("243827243119")).isTrue();
        assertThat(properties().permitted(UnikronProperties.cleanPhone("00243827243119"))).isTrue();
        assertThat(properties().permitted(UnikronProperties.cleanPhone("0852214059"))).isTrue();
        assertThat(properties().permitted(UnikronProperties.cleanPhone("+243 852 214 059"))).isTrue();
        assertThat(gateway.send(UnikronProperties.TEST_PHONE, "x".repeat(101)).code()).isEqualTo("invalid-message");
        assertThat(gateway.send(UnikronProperties.TEST_PHONE, "Merci\nBonjour").code()).isEqualTo("invalid-message");
        assertThat(new UnikronProperties(ENDPOINT, "fixture-user", "fixture-key", "x".repeat(12), null).configured()).isFalse();
        server.verify();
    }

    @Test void sendsExactlyOneHundredCharactersButNeverOneHundredAndOne() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess());
        var gateway = new UnikronSmsGateway(properties(),builder.build(),new UnikronConfiguration().unikronCircuitBreaker(),new ObjectMapper());
        assertThat(gateway.send(UnikronProperties.TEST_PHONE,"é".repeat(100)).status()).isEqualTo("accepted");
        assertThat(gateway.send(UnikronProperties.TEST_PHONE,"é".repeat(101)).code()).isEqualTo("invalid-message");
        assertThat(gateway.send(UnikronProperties.TEST_PHONE,"😀".repeat(51)).code()).isEqualTo("invalid-message");
        server.verify();
    }

    @Test
    void opensAfterProviderFailuresThenRecoversWithOneProbe() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(times(5), requestTo(ENDPOINT)).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess());
        var circuit = new UnikronConfiguration().unikronCircuitBreaker();
        var gateway = new UnikronSmsGateway(properties(), builder.build(), circuit, new ObjectMapper());
        for (int i = 0; i < 5; i++) assertThat(gateway.send(UnikronProperties.TEST_PHONE, "Test").status()).isEqualTo("unknown");
        assertThat(circuit.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(gateway.send(UnikronProperties.TEST_PHONE, "Test").code()).isEqualTo("circuit-open");
        circuit.transitionToHalfOpenState();
        assertThat(gateway.send(UnikronProperties.TEST_PHONE, "Test").status()).isEqualTo("accepted");
        assertThat(circuit.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        server.verify();
    }

    @Test
    void recordsAnUncertainNetworkOutcomeWithoutRetrying() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(ENDPOINT)).andRespond(request -> { throw new IOException("Synthetic timeout"); });
        var gateway = new UnikronSmsGateway(properties(), builder.build(), new UnikronConfiguration().unikronCircuitBreaker(), new ObjectMapper());
        assertThat(gateway.send(UnikronProperties.TEST_PHONE, "Test").status()).isEqualTo("unknown");
        server.verify();
    }

    @Test
    void distinguishesARejectionFromAnUncertainFailureAndCountsRateLimits() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(ENDPOINT)).andRespond(withStatus(HttpStatus.BAD_REQUEST));
        server.expect(requestTo(ENDPOINT)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        var circuit = new UnikronConfiguration().unikronCircuitBreaker();
        var gateway = new UnikronSmsGateway(properties(), builder.build(), circuit, new ObjectMapper());
        var rejection = gateway.send(UnikronProperties.TEST_PHONE, "Test");
        assertThat(rejection.status()).isEqualTo("rejected");
        assertThat(rejection.storedStatus()).isEqualTo("failed");
        assertThat(gateway.send(UnikronProperties.TEST_PHONE, "Test").code()).isEqualTo("rate-limited");
        assertThat(circuit.getMetrics().getNumberOfFailedCalls()).isEqualTo(1);
        server.verify();
    }

    @Test
    void doesNotMarkAProviderErrorAsAcceptedWhenHttpSucceeds() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(ENDPOINT))
                .andRespond(withSuccess("{\"state\":\"error\",\"message\":\"Message non fourni\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ENDPOINT))
                .andRespond(withSuccess("<html>Erreur</html>", MediaType.TEXT_HTML));
        var gateway = new UnikronSmsGateway(properties(), builder.build(),
                new UnikronConfiguration().unikronCircuitBreaker(), new ObjectMapper());
        var rejected = gateway.send(UnikronProperties.TEST_PHONE, "Test");
        assertThat(rejected).isEqualTo(new SmsResult("rejected", "provider-rejected", 200));
        assertThat(rejected.storedStatus()).isEqualTo("failed");
        assertThat(gateway.send(UnikronProperties.TEST_PHONE, "Test"))
                .isEqualTo(new SmsResult("unknown", "invalid-response", 200));
        server.verify();
    }

    @Test
    void sendsFullPaymentReceiptInUtf8WithoutChangingTheLimitForOtherMessages() {
        var endpoint = "https://sms.example.invalid/api/v2/sms/send";
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var text = "Récompenses FACNO\nVous avez reçu 995 000 FC pour 199 signalements validés. Merci et continuez à signaler!";
        var json = "{\"number\":\"+243827243119\",\"text\":\"" + text.replace("\n", "\\n") + "\",\"sender\":\"FACNO RDC\"}";
        server.expect(requestTo(endpoint)).andExpect(content().contentType("application/json;charset=UTF-8"))
                .andExpect(content().bytes(json.getBytes(StandardCharsets.UTF_8)))
                .andRespond(withSuccess("""
                        {"status":"processed","results":[{"number":"+243827243119","status":"SUBMITTED","sms_id":"fixture"}]}
                        """, MediaType.APPLICATION_JSON));
        var gateway = new UnikronSmsGateway(new UnikronProperties(endpoint, null, "fixture-key", null, null),
                builder.build(), new UnikronConfiguration().unikronCircuitBreaker(), new ObjectMapper());
        assertThat(gateway.send(UnikronProperties.TEST_PHONE, "x".repeat(101)).code()).isEqualTo("invalid-message");
        assertThat(gateway.sendPayment(UnikronProperties.TEST_PHONE, "x".repeat(161)).code()).isEqualTo("invalid-message");
        assertThat(gateway.sendPayment(UnikronProperties.TEST_PHONE, text + "\nAutre ligne").code()).isEqualTo("invalid-message");
        assertThat(gateway.sendPayment(UnikronProperties.TEST_PHONE, "Récompenses FACNO\n").code()).isEqualTo("invalid-message");
        assertThat(gateway.sendPayment(UnikronProperties.TEST_PHONE, text).status()).isEqualTo("accepted");
        server.verify();
    }

    @Test
    void usesTheV2ContractAndRequiresAnAcknowledgementForTheRequestedNumber() {
        var endpoint = "https://sms.example.invalid/api/v2/sms/send";
        var properties = new UnikronProperties(endpoint, null, "fixture-key", null, null);
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo(endpoint)).andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer fixture-key"))
                .andExpect(content().json("""
                        {"number":"+243827243119","text":"Message de recette","sender":"FACNO RDC"}
                        """, JsonCompareMode.STRICT))
                .andRespond(withSuccess("""
                        {"status":"processed","results":[{"number":"+243827243119","status":"SUBMITTED","error":null,"sms_id":"test-42"}]}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(endpoint)).andRespond(withSuccess("""
                {"status":"processed","results":[{"number":"+243827243119","status":"FAILED","error":"insufficient credits"}]}
                """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(endpoint)).andRespond(withSuccess("""
                {"status":"processed","results":[{"number":"+243852214059","status":"SUBMITTED","error":null,"sms_id":"test-43"}]}
                """, MediaType.APPLICATION_JSON));
        var gateway = new UnikronSmsGateway(properties, builder.build(),
                new UnikronConfiguration().unikronCircuitBreaker(), new ObjectMapper());
        assertThat(gateway.send(UnikronProperties.TEST_PHONE, "Message de recette").status()).isEqualTo("accepted");
        assertThat(gateway.send(UnikronProperties.TEST_PHONE, "Test").storedStatus()).isEqualTo("failed");
        assertThat(gateway.send(UnikronProperties.TEST_PHONE, "Test").code()).isEqualTo("recipient-unconfirmed");
        server.verify();
    }
}
