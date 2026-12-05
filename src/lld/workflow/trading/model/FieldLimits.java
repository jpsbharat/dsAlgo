package lld.workflow.trading.model;

/**
 * Maximum lengths of text fields. Records are stored off-heap in fixed-size slots, so every text
 * field has a fixed maximum length and must be printable ASCII.
 */
public final class FieldLimits {

    public static final int CL_ORD_ID = 20;
    public static final int ACCOUNT = 16;
    public static final int SYMBOL = 12;
    public static final int EXCHANGE = 8;
    public static final int CURRENCY = 3;
    public static final int EXEC_ID = 24;
    public static final int EXCHANGE_ORDER_ID = 24;
    /** Free text (reject / cancel reasons); longer text is truncated when stored. */
    public static final int TEXT = 64;

    private FieldLimits() {
    }

    /** True if {@code s} is non-blank, at most {@code maxLength} chars, and printable ASCII only. */
    public static boolean isValidText(String s, int maxLength) {
        if (s == null || s.isBlank() || s.length() > maxLength) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }
}
