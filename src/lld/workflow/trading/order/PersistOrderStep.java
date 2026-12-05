package lld.workflow.trading.order;

import lld.workflow.trading.store.OffHeapExecutionStore;
import lld.workflow.trading.store.OffHeapOrderStore;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

import java.util.Objects;

/**
 * Stores the accepted, enriched order off-heap, gives it an order id, and creates its
 * {@code PENDING_NEW} execution. It runs before routing, so an ACK that arrives while the order is
 * still being sent finds the order.
 */
public final class PersistOrderStep implements WorkflowStep<OrderContext> {

    private final OffHeapOrderStore orderStore;
    private final OffHeapExecutionStore executionStore;

    public PersistOrderStep(OffHeapOrderStore orderStore, OffHeapExecutionStore executionStore) {
        this.orderStore = Objects.requireNonNull(orderStore, "orderStore");
        this.executionStore = Objects.requireNonNull(executionStore, "executionStore");
        if (executionStore.capacity() < orderStore.capacity()) {
            throw new IllegalArgumentException("execution store must hold at least as many records as the order store");
        }
    }

    @Override
    public StepOutcome execute(OrderContext context) {
        if (orderStore.isFull()) {
            return StepOutcome.reject("order store is full (capacity " + orderStore.capacity() + ")");
        }
        long orderId = orderStore.insert(context.request(), context.requireSecurity(),
                context.receivedTime());
        executionStore.create(orderId, context.request().quantity(), context.receivedTime());
        context.orderId(orderId);
        return StepOutcome.proceed();
    }
}
