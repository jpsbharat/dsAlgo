package lld.workflow.trading.model;

/** How long an order stays working at the exchange. Carried through to the exchange as-is. */
public enum TimeInForce {
    DAY,
    IOC,
    GTC;

    private static final TimeInForce[] VALUES = values();

    public static TimeInForce fromOrdinal(int ordinal) {
        return VALUES[ordinal];
    }
}
