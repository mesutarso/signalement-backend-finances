package cd.gouv.finances.signalements.sms;

public final class SmsText {
    public static final int LIMIT = 100;
    public static final String PAYMENT_TITLE = "Récompenses FACNO\n";
    static final int PAYMENT_LIMIT = 160;

    private SmsText() { }

    public static boolean valid(String text) {
        return valid(text, LIMIT);
    }

    static boolean valid(String text, int limit) {
        if (text == null || text.length() > limit) return false;
        // Only payment receipts can use the single line break after the title.
        var body = limit == PAYMENT_LIMIT && text.startsWith(PAYMENT_TITLE)
                ? text.substring(PAYMENT_TITLE.length()) : text;
        return !body.isBlank() && body.chars().noneMatch(Character::isISOControl);
    }
}
