package lld.workflow.trading.model;

/**
 * A simple equity order as received from a client, before enrichment.
 *
 * <p>The constructor deliberately does not validate: a malformed order must reach the order
 * workflow so it can be rejected with a reason, rather than failing with an exception at the edge.
 *
 * @param clOrdId     client order id; must be unique
 * @param account     trading account
 * @param symbol      equity ticker, e.g. {@code "AAPL"}
 * @param side        buy or sell
 * @param type        market or limit
 * @param quantity    number of shares
 * @param limitPrice  fixed-point price (see {@link Price}); {@code 0} for market orders
 * @param timeInForce how long the order stays working
 */
public record NewOrderRequest(String clOrdId, String account, String symbol, Side side, OrderType type,
                              long quantity, long limitPrice, TimeInForce timeInForce) {

    public static NewOrderRequest limit(String clOrdId, String account, String symbol, Side side,
                                        long quantity, long limitPrice) {
        return new NewOrderRequest(clOrdId, account, symbol, side, OrderType.LIMIT, quantity, limitPrice,
                TimeInForce.DAY);
    }

    public static NewOrderRequest market(String clOrdId, String account, String symbol, Side side,
                                         long quantity) {
        return new NewOrderRequest(clOrdId, account, symbol, side, OrderType.MARKET, quantity, 0L,
                TimeInForce.DAY);
    }
}
