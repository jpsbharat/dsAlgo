package lld.workflow.trading.model;

/**
 * Lifecycle state of an order, held by its {@link Execution}.
 *
 * <pre>
 * PENDING_NEW --ACK--> NEW --FILL--> PARTIALLY_FILLED --FILL--> FILLED
 * PENDING_NEW --FILL--> PARTIALLY_FILLED / FILLED        (fill before the ACK: implicit ack)
 * PENDING_NEW --REJECT or routing failed--> REJECTED
 * any live status --cancel request--> PENDING_CANCEL
 * PENDING_CANCEL --CANCELED--> CANCELED
 * PENDING_CANCEL --CANCEL_REJECT or cancel routing failed--> previous live status
 * PENDING_CANCEL --FILL--> PENDING_CANCEL (partial) or FILLED (complete)
 * any live status --CANCELED (unsolicited, e.g. IOC remainder)--> CANCELED
 * </pre>
 */
public enum OrderStatus {
    /** Accepted by this system and sent to the exchange; no ACK yet. */
    PENDING_NEW,
    /** Acknowledged by the exchange; nothing filled yet. */
    NEW,
    PARTIALLY_FILLED,
    /** A cancel request was sent to the exchange; waiting for CANCELED or CANCEL_REJECT. */
    PENDING_CANCEL,
    FILLED,
    CANCELED,
    /** Refused by the exchange, or could not be sent to it. */
    REJECTED;

    private static final OrderStatus[] VALUES = values();

    public static OrderStatus fromOrdinal(int ordinal) {
        return VALUES[ordinal];
    }

    /** No further exchange report or cancel request is accepted in a terminal state. */
    public boolean isTerminal() {
        return this == FILLED || this == CANCELED || this == REJECTED;
    }
}
