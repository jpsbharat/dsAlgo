package lld.workflow.trading.model;

/** Kind of execution report received from the exchange. */
public enum ExecType {
    /** The exchange accepted the order; it is now working. */
    ACK,
    /** Some or all of the order executed. */
    FILL,
    /** The exchange refused the new order. Only possible before it is acknowledged. */
    REJECT,
    /** The order is cancelled: either our cancel request succeeded, or the exchange cancelled it
     *  (e.g. the unfilled rest of an IOC order, or end of day). */
    CANCELED,
    /** The exchange refused our cancel request (e.g. the order was already filled); the order stays live. */
    CANCEL_REJECT
}
