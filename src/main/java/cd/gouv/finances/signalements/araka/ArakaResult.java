package cd.gouv.finances.signalements.araka;

public record ArakaResult(String state, String code, String transactionId, boolean providerFailure, boolean proofVerified,
        String providerReason) {
    public ArakaResult(String state, String code, String transactionId, boolean providerFailure) {
        this(state, code, transactionId, providerFailure, false);
    }

    public ArakaResult(String state, String code, String transactionId, boolean providerFailure, boolean proofVerified) {
        this(state, code, transactionId, providerFailure, proofVerified, null);
    }

    public static ArakaResult unknown(String code) { return new ArakaResult("unknown", code, null, false); }
    public static ArakaResult failed(String code) { return new ArakaResult("failed", code, null, false); }
    public static ArakaResult deferred(String code) { return new ArakaResult("queued", code, null, false); }
}
