package cd.gouv.finances.signalements.araka;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import tools.jackson.databind.JsonNode;

final class ArakaResponse {
    private ArakaResponse() { }

    record Order(String reference, BigDecimal amount, String wallet, String provider) { }

    static ArakaResult parse(int http, JsonNode body, Order order, String expectedId, boolean requireProof) {
        if (http == 401 || http == 403) return ArakaResult.unknown("authentication");
        var unavailable = http >= 500 || http == 429;
        var item = body == null ? null : body.path("data");
        var matches = item != null && item.isObject() && order.reference().equals(text(item, "externalReference"));
        var id = matches ? text(item, "systemReference") : null;
        if (id != null && !id.matches("[A-Za-z0-9-]{1,180}")) id = null;
        if (unavailable) {
            return new ArakaResult("unknown", "provider-unavailable", expectedId == null ? id : null, true);
        }
        if (!matches || id == null || expectedId != null && !expectedId.equals(id)) {
            return ArakaResult.unknown("reference-unconfirmed");
        }
        var code = text(body, "responseCode");
        var status = text(item, "status");
        if (status == null) status = text(item, "statusName");
        status = status == null ? "" : status.toUpperCase(Locale.ROOT);
        var proof = proof(item, order);
        if (proof == Proof.MISMATCH) {
            var reported = item.path("amount");
            var denomination = text(item, "currency");
            var reason = reported.isNumber() && reported.asText().length() < 40 && denomination != null
                    && denomination.matches("[A-Z]{3}") && order.amount().compareTo(reported.decimalValue()) != 0
                    ? "Montant Araka " + reported.asText() + " " + denomination : null;
            return new ArakaResult("unknown", "proof-mismatch", id, false, false, reason);
        }
        if (http == 200 && "200".equals(code) && "APPROVED".equals(status)) {
            if (requireProof && proof != Proof.VERIFIED) return new ArakaResult("unknown", "proof-incomplete", id, false);
            return new ArakaResult("paid", "approved", id, false, proof == Proof.VERIFIED);
        }
        if (http == 422 && "422".equals(code) && "DECLINED".equals(status)) {
            var reason = text(item, "declineReason");
            if (reason == null) reason = text(item, "message");
            if (reason != null) reason = reason.replaceAll("(?i)\\S+@\\S+|\\b\\+?243[0-9]{9}\\b|[\\p{Cntrl}]", " ").strip();
            return new ArakaResult("failed", "declined", id, false, false, reason);
        }
        if (http == 201 && "201".equals(code) && "PENDING".equals(status)) {
            return new ArakaResult("pending", "pending", id, false);
        }
        return new ArakaResult("unknown", "unconfirmed", id, false);
    }

    private enum Proof { VERIFIED, INCOMPLETE, MISMATCH }

    private static Proof proof(JsonNode response, Order expected) {
        var details = response.path("additionalInformation");
        var amount = compare(response, details, "amount",
                value -> value.matches("[0-9]{1,6}(\\.[0-9]{1,2})?") && expected.amount().compareTo(new BigDecimal(value)) == 0);
        var currency = compare(response, details, "currency", "CDF"::equalsIgnoreCase);
        var wallet = compare(response, details, "walletId", value -> expected.wallet().equals(ArakaProperties.wallet(value)));
        var provider = compare(response, details, "provider", value -> expected.provider().equals(ArakaProperties.provider(value)));
        if (List.of(amount, currency, wallet, provider).contains(Proof.MISMATCH)) return Proof.MISMATCH;
        return amount == Proof.VERIFIED && currency == Proof.VERIFIED && wallet == Proof.VERIFIED
                ? Proof.VERIFIED : Proof.INCOMPLETE;
    }

    private static Proof compare(JsonNode response, JsonNode nested, String field, Predicate<String> matches) {
        var flatValue = text(response, field);
        var nestedValue = text(nested, field);
        if (flatValue != null && !matches.test(flatValue) || nestedValue != null && !matches.test(nestedValue)) return Proof.MISMATCH;
        return flatValue != null || nestedValue != null ? Proof.VERIFIED : Proof.INCOMPLETE;
    }

    static String text(JsonNode node, String name) {
        var field = node.path(name);
        if (!field.isValueNode() || field.isNull()) return null;
        var text = field.asText().trim();
        return text.isEmpty() || text.length() > 180 ? null : text;
    }
}
