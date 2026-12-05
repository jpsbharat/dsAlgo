package lld.workflow.trading;

import lld.workflow.trading.model.Execution;
import lld.workflow.trading.model.Order;

/**
 * The single way out of the trading system, e.g. an exchange gateway and a client drop-copy feed.
 *
 * <p><b>Must be thread-safe:</b> each partition's consumer thread calls it, so calls for different
 * partitions can run at the same time. Calls for one order always come from the same thread, in order.
 * It is called on the consumer thread, so it should hand messages off quickly rather than block.
 * It may call back into the {@link InputFacade} (e.g. a simulated exchange that ACKs at once); such
 * calls are queued like any other message.
 */
public interface OutputFacade {

    /** Sends an accepted, enriched order to its exchange. Throwing marks the order REJECTED. */
    void sendOrder(Order order);

    /** Sends a cancel for {@code order} to its exchange. Throwing leaves the order as it was before the cancel. */
    void sendCancel(Order order);

    /** Publishes an order's execution state after each exchange report is applied. */
    void publishExecution(Execution execution);
}
