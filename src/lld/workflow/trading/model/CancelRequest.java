package lld.workflow.trading.model;

/**
 * A client's request to cancel one of its orders. Like a new order, it is not validated here: a bad
 * request reaches the cancel workflow and is rejected with a reason.
 *
 * @param clOrdId client order id of the order to cancel
 */
public record CancelRequest(String clOrdId) {
}
