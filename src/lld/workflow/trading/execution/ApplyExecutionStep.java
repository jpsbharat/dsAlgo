package lld.workflow.trading.execution;

import lld.workflow.trading.model.ExecutionReport;
import lld.workflow.trading.store.OffHeapExecutionStore;
import lld.workflow.trading.store.OffHeapStringIndex;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

import java.util.Objects;

/**
 * Applies the exchange report to the order's off-heap execution, then records its execId as applied.
 *
 * <p>Applying and recording happen together or not at all. Otherwise a report could be applied
 * without being recorded (so a resend is applied twice), or recorded without being applied (so a
 * resend of a lost fill is refused). So the full-index check runs first, and the store refuses a
 * bad fill before writing anything.
 */
public final class ApplyExecutionStep implements WorkflowStep<ExecutionContext> {

    private final OffHeapExecutionStore executionStore;
    private final OffHeapStringIndex appliedExecIds;

    public ApplyExecutionStep(OffHeapExecutionStore executionStore, OffHeapStringIndex appliedExecIds) {
        this.executionStore = Objects.requireNonNull(executionStore, "executionStore");
        this.appliedExecIds = Objects.requireNonNull(appliedExecIds, "appliedExecIds");
    }

    @Override
    public StepOutcome execute(ExecutionContext context) {
        if (appliedExecIds.isFull()) {
            return StepOutcome.reject("execId index is full (capacity " + appliedExecIds.capacity() + ")");
        }
        ExecutionReport r = context.report();
        long orderId = r.orderId();
        long time = context.receivedTime();
        switch (r.execType()) {
            case ACK -> executionStore.applyAck(orderId, r.exchangeOrderId(), time);
            case FILL -> executionStore.applyFill(orderId, r.lastQty(), r.lastPx(), r.exchangeOrderId(), time);
            case REJECT -> executionStore.reject(orderId, textOr(r, "rejected by exchange"), time);
            case CANCELED -> executionStore.applyCanceled(orderId, textOr(r, "canceled by exchange"), time);
            case CANCEL_REJECT -> executionStore.applyCancelRejected(orderId, textOr(r, "cancel rejected by exchange"),
                    time);
        }
        appliedExecIds.putIfAbsent(r.execId(), orderId);
        return StepOutcome.proceed();
    }

    private static String textOr(ExecutionReport r, String fallback) {
        return r.text() == null || r.text().isBlank() ? fallback : r.text();
    }
}
