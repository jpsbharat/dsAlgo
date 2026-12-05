package lld.workflow.trading.model;

/** Order type of an equity order. */
public enum OrderType {
    /** Executes at the best available price; must not carry a limit price. */
    MARKET,
    /** Executes at the limit price or better; must carry a positive limit price. */
    LIMIT;

    private static final OrderType[] VALUES = values();

    public static OrderType fromOrdinal(int ordinal) {
        return VALUES[ordinal];
    }
}
