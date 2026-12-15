package cd.gouv.finances.signalements.araka;

import static org.assertj.core.api.Assertions.assertThat;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class ArakaResponseTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ArakaResponse.Order order = new ArakaResponse.Order("FC1", new BigDecimal("5000.00"), "+243810000001", "MPESA");

    private ArakaResult parse(int http, String json, boolean requireProof) {
        return ArakaResponse.parse(http, mapper.readTree(json), order, null, requireProof);
    }

    @Test void acceptsBothObservedStatusFormatsAndReferenceArrays() {
        assertThat(parse(200, """
                {"statusCode":"200","statusDescription":"APPROVED","transactionId":"T1","originatingTransactionId":"FC1"}
                """, false).state()).isEqualTo("paid");
        assertThat(parse(200, """
                [{"statusCode":200,"status":"APPROVED","transactionId":"T1","transactionReference":"FC1"}]
                """, false).state()).isEqualTo("paid");
    }

    @Test void doesNotTreatHttpSuccessOrAcceptedAsProofOfPayment() {
        assertThat(parse(200, "{}", false).state()).isEqualTo("unknown");
        assertThat(parse(202, "{\"statusCode\":\"202\",\"statusDescription\":\"ACCEPTED\",\"transactionReference\":\"FC1\"}", false).state()).isEqualTo("pending");
        assertThat(parse(200, "{\"statusCode\":\"200\",\"statusDescription\":\"SUCCESS\"}", false).state()).isEqualTo("unknown");
        assertThat(parse(200, "{\"statusCode\":\"200\",\"status\":\"PENDING\"}", true).state()).isEqualTo("unknown");
    }

    @Test void rejectsUnrelatedAndAmbiguousTransactionReferences() {
        assertThat(parse(200, """
                {"statusCode":"200","status":"APPROVED","transactionId":"T1","transactionReference":"OTHER"}
                """, true).state()).isEqualTo("unknown");
        var duplicate = mapper.readTree("""
                [{"statusCode":"200","status":"APPROVED","transactionId":"T1","transactionReference":"FC1"},
                 {"statusCode":"200","status":"APPROVED","transactionId":"T2","transactionReference":"FC1"}]
                """);
        assertThat(ArakaResponse.parse(200, duplicate, order, "T1", true).code()).isEqualTo("ambiguous-reference");
    }

    @Test void onlyAnExplicitBusinessRejectionIsFinalAndNotFoundStaysUncertain() {
        assertThat(parse(400, "{\"statusCode\":400,\"statusDescription\":\"FAILED\"}", false).state()).isEqualTo("unknown");
        assertThat(parse(400, "{\"statusCode\":400,\"statusDescription\":\"Transaction Failed\",\"originatingTransactionId\":\"FC1\"}", false).state()).isEqualTo("failed");
        assertThat(parse(400, "{}", false).state()).isEqualTo("unknown");
        assertThat(parse(404, "{}", true).state()).isEqualTo("unknown");
        assertThat(parse(500, "{}", false).providerFailure()).isTrue();
    }

    @Test void requiresCorrelatedFinancialProofEvenWhenArakaReportsSuccess() {
        var bare = """
                {"statusCode":200,"status":"APPROVED","transactionId":"T1","originatingTransactionId":"FC1"}
                """;
        assertThat(parse(200, bare, true).code()).isEqualTo("proof-incomplete");
        assertThat(parse(200, bare, false).proofVerified()).isFalse();
        var detailed = """
                {"statusCode":200,"status":"APPROVED","transactionId":"T1","originatingTransactionId":"FC1",
                 "amount":5000,"currency":"CDF","destination":{"walletID":"+243810000001","provider":"MPESA"}}
                """;
        assertThat(parse(200, detailed, true))
                .isEqualTo(new ArakaResult("paid", "approved", "T1", false, true));
        for (var mismatch : java.util.List.of(detailed.replace("5000", "5001"),
                detailed.replace("CDF", "USD"), detailed.replace("810000001", "810000002"),
                detailed.replace("MPESA", "ORANGE"))) {
            assertThat(parse(200, mismatch, true).code()).isEqualTo("proof-mismatch");
        }
        assertThat(ArakaResponse.parse(200, mapper.readTree(detailed), order, "OTHER", true).state()).isEqualTo("unknown");
        assertThat(parse(200, detailed.replace("FC1", "OTHER"), true).state()).isEqualTo("unknown");
    }
}
