package lld.workflow.trading.model;

/**
 * Immutable snapshot of an accepted, enriched order, copied out of the off-heap order store.
 *
 * @param orderId      id assigned by this system (1, 2, 3, ...)
 * @param exchange     exchange the order is routed to (enriched from reference data)
 * @param currency     trading currency (enriched from reference data)
 * @param receivedTime epoch millis when the order was received
 */
public record Order(long orderId, String clOrdId, String account, String symbol, Side side, OrderType type,
                    long quantity, long limitPrice, TimeInForce timeInForce, String exchange, String currency,
                    long receivedTime) {
}
