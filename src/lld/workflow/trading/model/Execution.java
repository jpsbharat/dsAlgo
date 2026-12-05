package lld.workflow.trading.model;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Immutable snapshot of an order's execution state (its ACK and fills), copied out of the
 * off-heap execution store. Every accepted order has exactly one Execution, which
 * tracks its ACK, fills, rejection and cancellation.
 *
 * @param exchangeOrderId exchange's id for the order, or {@code null} before the first ACK/FILL carrying one
 * @param lastQty         quantity of the most recent fill
 * @param lastPx          fixed-point price of the most recent fill
 * @param cumNotional     sum of {@code fillQty * fillPx} (fixed-point) over all fills
 * @param text            latest reason text (order rejected, cancelled, or cancel refused), or {@code null}
 * @param lastUpdateTime  epoch millis of the last change
 */
public record Execution(long orderId, OrderStatus status, long orderQty, long cumQty, long leavesQty,
                        long lastQty, long lastPx, long cumNotional, int fillCount, String exchangeOrderId,
                        String text, long lastUpdateTime) {

    /** Volume-weighted average fill price, or zero if nothing has filled. */
    public BigDecimal avgPrice() {
        if (cumQty == 0) {
            return BigDecimal.ZERO;
        }
        return Price.toBigDecimal(cumNotional).divide(BigDecimal.valueOf(cumQty), Price.DECIMALS + 4,
                RoundingMode.HALF_EVEN);
    }
}
