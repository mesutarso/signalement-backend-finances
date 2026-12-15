package cd.gouv.finances.signalements.report;

public final class ReportText {

    private ReportText() {
    }

    public static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        var trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
