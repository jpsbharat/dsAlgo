package lld.workflow.trading.execution;

import lld.workflow.trading.store.OffHeapExecutionStore;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

import java.util.Objects;

/** Rejects a report for an order this system does not have. */
public final class OrderLookupStep implements WorkflowStep<ExecutionContext> {

    private final OffHeapExecutionStore executionStore;

    public OrderLookupStep(OffHeapExecutionStore executionStore) {
        this.executionStore = Objects.requireNonNull(executionStore, "executionStore");
    }

    @Override
    public StepOutcome execute(ExecutionContext context) {
        long orderId = context.report().orderId();
        if (!executionStore.contains(orderId)) {
            return StepOutcome.reject("unknown orderId " + orderId);
        }
        return StepOutcome.proceed();
    }
}
