package lld.workflow.trading.model;

/** Side of an equity order. */
public enum Side {
    BUY,
    SELL;

    private static final Side[] VALUES = values();

    /** Allocation-free decode of the ordinal stored off-heap. */
    public static Side fromOrdinal(int ordinal) {
        return VALUES[ordinal];
    }
}
