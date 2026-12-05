package lld.workflow.trading.cancel;

import lld.workflow.trading.store.OffHeapExecutionStore;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

import java.util.Objects;

/**
 * Puts the order in PENDING_CANCEL before the cancel is sent, so the exchange's answer (even an
 * immediate one) always finds the cancel pending. If sending then fails, the trading engine undoes this.
 */
public final class MarkCancelPendingStep implements WorkflowStep<CancelContext> {

    private final OffHeapExecutionStore executionStore;

    public MarkCancelPendingStep(OffHeapExecutionStore executionStore) {
        this.executionStore = Objects.requireNonNull(executionStore, "executionStore");
    }

    @Override
    public StepOutcome execute(CancelContext context) {
        executionStore.markCancelPending(context.requireOrderId(), context.receivedTime());
        context.markedPending();
        return StepOutcome.proceed();
    }
}
