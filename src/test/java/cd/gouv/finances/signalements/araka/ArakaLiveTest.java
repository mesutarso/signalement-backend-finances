package cd.gouv.finances.signalements.araka;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

@EnabledIfEnvironmentVariable(named = "ARAKAPAY_LIVE_TEST", matches = "sandbox-v1")
class ArakaLiveTest {
    @Test void sendsOneV1UatTransferAndChecksItsFinalState() throws InterruptedException {
        var config = new ArakaConfiguration();
        var properties = new ArakaProperties(URI.create("https://" + ArakaProperties.SANDBOX_HOST),
                System.getenv("ARAKA_PUBLIC_KEY"), System.getenv("ARAKA_SECRET_KEY"), ArakaProperties.Mode.SANDBOX, false);
        assertThat(properties.configured()).as("Clés Araka UAT").isTrue();
        var gateway = new ArakaGateway(properties, config.arakaRestClient(RestClient.builder()),
                config.arakaCircuitBreaker(), new ObjectMapper(), Clock.systemUTC());

        var id = UUID.randomUUID();
        var reference = "UT" + id.toString().replace("-", "").substring(0, 18);
        var amount = new BigDecimal("5000.00");
        var phone = "084 000 00 01";
        var operator = "orange";
        System.out.println("ARAKA V1 UAT reference=" + reference);
        var submitted = gateway.send(id, reference, amount, phone, operator);
        System.out.println("ARAKA V1 UAT submission=" + submitted.state() + " code=" + submitted.code());
        assertThat(submitted.state()).as("Soumission %s (%s)", reference, submitted.code()).isNotEqualTo("queued");

        var result = submitted;
        var systemReference = submitted.transactionId();
        for (int delay : List.of(0, 2, 4, 8, 12)) {
            Thread.sleep(delay * 1000L);
            result = gateway.lookup(reference, systemReference, amount, phone, operator);
            if (systemReference == null) systemReference = result.transactionId();
            System.out.println("ARAKA V1 UAT follow-up=" + result.state() + " code=" + result.code());
            if (List.of("paid", "failed").contains(result.state())) break;
        }
        assertThat(result.state()).as("Statut final Araka %s (%s)", reference, result.code()).isEqualTo("paid");
    }
}
