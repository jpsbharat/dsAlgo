package lld.workflow.trading.model;

/**
 * A report received from the exchange: ACK, FILL, REJECT, CANCELED or CANCEL_REJECT.
 *
 * @param orderId         id this system gave the order (sent to the exchange with it)
 * @param execId          exchange-assigned id of this report; used to drop duplicates
 * @param execType        what happened
 * @param exchangeOrderId exchange's id for the order; required on ACK, optional otherwise
 * @param lastQty         shares filled by this report; {@code 0} unless FILL
 * @param lastPx          fixed-point fill price (see {@link Price}); {@code 0} unless FILL
 * @param text            optional free text, e.g. why the exchange rejected or cancelled
 */
public record ExecutionReport(long orderId, String execId, ExecType execType, String exchangeOrderId,
                              long lastQty, long lastPx, String text) {

    public static ExecutionReport ack(long orderId, String execId, String exchangeOrderId) {
        return new ExecutionReport(orderId, execId, ExecType.ACK, exchangeOrderId, 0L, 0L, null);
    }

    public static ExecutionReport fill(long orderId, String execId, long lastQty, long lastPx) {
        return new ExecutionReport(orderId, execId, ExecType.FILL, null, lastQty, lastPx, null);
    }

    public static ExecutionReport reject(long orderId, String execId, String text) {
        return new ExecutionReport(orderId, execId, ExecType.REJECT, null, 0L, 0L, text);
    }

    public static ExecutionReport canceled(long orderId, String execId, String text) {
        return new ExecutionReport(orderId, execId, ExecType.CANCELED, null, 0L, 0L, text);
    }

    public static ExecutionReport cancelReject(long orderId, String execId, String text) {
        return new ExecutionReport(orderId, execId, ExecType.CANCEL_REJECT, null, 0L, 0L, text);
    }
}
