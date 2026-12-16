package cd.gouv.finances.signalements.sms;

public final class SmsText {
    public static final int LIMIT = 100;
    static final int PAYMENT_LIMIT = 160;

    private SmsText() { }

    public static boolean valid(String text) {
        return valid(text, LIMIT);
    }

    static boolean valid(String text, int limit) {
        return text != null && !text.isBlank() && text.length() <= limit
                && text.chars().noneMatch(Character::isISOControl);
    }
}
