package lld.workflow.trading.cancel;

import lld.workflow.trading.store.OffHeapOrderStore;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

import java.util.Objects;

/** Finds the order to cancel by its client order id. */
public final class CancelLookupStep implements WorkflowStep<CancelContext> {

    private final OffHeapOrderStore orderStore;

    public CancelLookupStep(OffHeapOrderStore orderStore) {
        this.orderStore = Objects.requireNonNull(orderStore, "orderStore");
    }

    @Override
    public StepOutcome execute(CancelContext context) {
        String clOrdId = context.request().clOrdId();
        long orderId = orderStore.findOrderId(clOrdId);
        if (orderId == OffHeapOrderStore.NOT_FOUND) {
            return StepOutcome.reject("unknown clOrdId " + clOrdId);
        }
        context.orderId(orderId);
        return StepOutcome.proceed();
    }
}
