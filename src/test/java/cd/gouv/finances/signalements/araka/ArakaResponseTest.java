package cd.gouv.finances.signalements.araka;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class ArakaResponseTest {
    private static final String APPROVED = """
            {"responseCode":"200","data":{"statusName":"Approved","systemReference":"T1","externalReference":"FC1",
             "amount":5000,"currency":"CDF","provider":"OrangeMoney","additionalInformation":{"walletId":"243840000001"}}}
            """;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ArakaResponse.Order order = new ArakaResponse.Order("FC1", new BigDecimal("5000.00"), "+243840000001", "ORANGE");

    private ArakaResult parse(int http, String json, boolean requireProof) {
        return ArakaResponse.parse(http, mapper.readTree(json), order, null, requireProof);
    }

    @Test void readsApprovedTransferFromTheV1Envelope() {
        assertThat(parse(200, APPROVED, true)).isEqualTo(new ArakaResult("paid", "approved", "T1", false, true));
        assertThat(parse(200, APPROVED.replace("statusName", "status"), true).state()).isEqualTo("paid");
    }

    @Test void doesNotTreatHttpSuccessOrPendingAsPayment() {
        assertThat(parse(200, "{}", false).state()).isEqualTo("unknown");
        assertThat(parse(201, """
                {"responseCode":"201","data":{"status":"Pending","externalReference":"FC1","systemReference":"T1"}}
                """, false)).isEqualTo(new ArakaResult("pending", "pending", "T1", false));
        assertThat(parse(201, APPROVED, false).state()).isEqualTo("unknown");
    }

    @Test void rejectsUnrelatedReferencesAndConflictingSystemIdentifiers() {
        assertThat(parse(200, APPROVED.replace("FC1", "OTHER"), false).code()).isEqualTo("reference-unconfirmed");
        assertThat(ArakaResponse.parse(200, mapper.readTree(APPROVED), order, "OTHER", true).state()).isEqualTo("unknown");
    }

    @Test void onlyAConfirmedBusinessDeclineIsFinalAndGatewayErrorsKeepTheReference() {
        var declined = """
                {"responseCode":"422","data":{"status":"Declined","externalReference":"FC1","systemReference":"T1"}}
                """;
        assertThat(parse(422, declined, false)).isEqualTo(new ArakaResult("failed", "declined", "T1", false));
        assertThat(parse(400, declined, false).state()).isEqualTo("unknown");
        assertThat(parse(404, "{}", false).state()).isEqualTo("unknown");
        assertThat(parse(502, declined, false)).isEqualTo(new ArakaResult("unknown", "provider-unavailable", "T1", true));
    }

    @Test void requiresMatchingPaymentProofForProduction() {
        var partial = """
                {"responseCode":"200","data":{"status":"Approved","systemReference":"T1","externalReference":"FC1",
                 "amount":5000,"currency":"CDF"}}
                """;
        assertThat(parse(200, partial, true).code()).isEqualTo("proof-incomplete");
        assertThat(parse(200, partial, false).proofVerified()).isFalse();
        for (var mismatch : List.of(APPROVED.replace("5000", "5001"), APPROVED.replace("CDF", "USD"),
                APPROVED.replace("840000001", "840000002"), APPROVED.replace("OrangeMoney", "AirtelMoney"))) {
            assertThat(parse(200, mismatch, true).code()).isEqualTo("proof-mismatch");
        }
    }
}
