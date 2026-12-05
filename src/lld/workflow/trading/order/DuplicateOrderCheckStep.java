package lld.workflow.trading.order;

import lld.workflow.trading.store.OffHeapOrderStore;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

import java.util.Objects;

/** Rejects an order whose client order id was already used, so a resent order is not traded twice. */
public final class DuplicateOrderCheckStep implements WorkflowStep<OrderContext> {

    private final OffHeapOrderStore orderStore;

    public DuplicateOrderCheckStep(OffHeapOrderStore orderStore) {
        this.orderStore = Objects.requireNonNull(orderStore, "orderStore");
    }

    @Override
    public StepOutcome execute(OrderContext context) {
        String clOrdId = context.request().clOrdId();
        long existing = orderStore.findOrderId(clOrdId);
        if (existing != OffHeapOrderStore.NOT_FOUND) {
            return StepOutcome.reject("duplicate clOrdId " + clOrdId + " (orderId " + existing + ")");
        }
        return StepOutcome.proceed();
    }
}
