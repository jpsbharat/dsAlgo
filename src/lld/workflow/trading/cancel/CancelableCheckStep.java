package lld.workflow.trading.cancel;

import lld.workflow.trading.model.OrderStatus;
import lld.workflow.trading.store.OffHeapExecutionStore;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

import java.util.Objects;

/**
 * Rejects a cancel for an order that is already finished (FILLED, CANCELED, REJECTED) or already
 * has a cancel pending. An order may be cancelled before the exchange acknowledges it.
 */
public final class CancelableCheckStep implements WorkflowStep<CancelContext> {

    private final OffHeapExecutionStore executionStore;

    public CancelableCheckStep(OffHeapExecutionStore executionStore) {
        this.executionStore = Objects.requireNonNull(executionStore, "executionStore");
    }

    @Override
    public StepOutcome execute(CancelContext context) {
        long orderId = context.requireOrderId();
        OrderStatus status = executionStore.status(orderId);
        if (status.isTerminal()) {
            return StepOutcome.reject("order " + orderId + " is " + status + ": too late to cancel");
        }
        if (status == OrderStatus.PENDING_CANCEL) {
            return StepOutcome.reject("order " + orderId + " already has a cancel pending");
        }
        return StepOutcome.proceed();
    }
}
