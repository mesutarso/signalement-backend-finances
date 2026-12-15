package cd.gouv.finances.signalements.araka;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import tools.jackson.databind.JsonNode;

/** The reference lookup returns an array; the ID lookup uses 'status', not 'statusDescription'. */
final class ArakaResponse {
    private ArakaResponse() { }

    record Order(String reference, BigDecimal amount, String wallet, String provider) { }

    static ArakaResult parse(int http, JsonNode body, Order order, String expectedId, boolean requireProof) {
        if (http == 401 || http == 403) return ArakaResult.unknown("authentication");
        if (http >= 500 || http == 429) return new ArakaResult("unknown", "provider-unavailable", null, true);
        if (body == null || http < 200 || (http >= 300 && http != 400)) return ArakaResult.unknown("unconfirmed");
        var candidates = new ArrayList<JsonNode>();
        if (body.isArray()) body.forEach(candidates::add); else candidates.add(body);
        var matches = new ArrayList<JsonNode>();
        for (var item : candidates) {
            var origin = text(item, "originatingTransactionId");
            var own = text(item, "transactionReference");
            if (origin == null && own == null) continue;
            if (origin != null && !order.reference().equals(origin) || own != null && !order.reference().equals(own)) continue;
            matches.add(item);
        }
        if (matches.size() != 1) return ArakaResult.unknown(matches.size() > 1 ? "ambiguous-reference" : "reference-unconfirmed");
        var item = matches.getFirst();
        if (expectedId != null && !expectedId.equals(text(item, "transactionId"))) return ArakaResult.unknown("reference-unconfirmed");
        var code = text(item, "statusCode");
        var status = text(item, "statusDescription");
        if (status == null) status = text(item, "status");
        status = status == null ? "" : status.toUpperCase(Locale.ROOT);
        var id = text(item, "transactionId");
        var proof = proof(item, order);
        if (proof == Proof.MISMATCH) return ArakaResult.unknown("proof-mismatch");
        if ("200".equals(code) && List.of("APPROVED", "SUCCESS").contains(status) && id != null && http < 300) {
            if (requireProof && proof != Proof.VERIFIED) return new ArakaResult("unknown", "proof-incomplete", id, false);
            return new ArakaResult("paid", "approved", id, false, proof == Proof.VERIFIED);
        }
        if ("400".equals(code) && List.of("FAILED", "TRANSACTION FAILED", "DECLINED", "REJECTED").contains(status))
            return new ArakaResult("failed", "declined", id, false);
        if ("202".equals(code) || List.of("PENDING", "ACCEPTED", "PROCESSING").contains(status))
            return new ArakaResult("pending", "pending", id, false);
        return new ArakaResult("unknown", "unconfirmed", id, false);
    }

    private enum Proof { VERIFIED, INCOMPLETE, MISMATCH }

    private static Proof proof(JsonNode response, Order expected) {
        var order = response.path("order");
        var destination = response.path("destination");
        var amount = compare(response, order, "amount",
                value -> value.matches("[0-9]{1,6}(\\.[0-9]{1,2})?") && expected.amount().compareTo(new BigDecimal(value)) == 0);
        var currency = compare(response, order, "currency", "CDF"::equalsIgnoreCase);
        var wallet = compare(response, destination, "walletID", value -> expected.wallet().equals(ArakaProperties.wallet(value)));
        var provider = compare(response, destination, "provider", value -> expected.provider().equals(ArakaProperties.provider(value)));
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
