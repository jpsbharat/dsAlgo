package lld.workflow.trading.execution;

import lld.workflow.trading.model.ExecType;
import lld.workflow.trading.model.ExecutionReport;
import lld.workflow.trading.model.OrderType;
import lld.workflow.trading.model.Price;
import lld.workflow.trading.model.Side;
import lld.workflow.trading.store.OffHeapExecutionStore;
import lld.workflow.trading.store.OffHeapOrderStore;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

import java.util.Objects;

/**
 * Checks a FILL against its order: it must not exceed the open (leaves) quantity, and for a limit
 * order its price must be at the limit or better. Does nothing for an ACK.
 */
public final class FillCheckStep implements WorkflowStep<ExecutionContext> {

    private final OffHeapOrderStore orderStore;
    private final OffHeapExecutionStore executionStore;

    public FillCheckStep(OffHeapOrderStore orderStore, OffHeapExecutionStore executionStore) {
        this.orderStore = Objects.requireNonNull(orderStore, "orderStore");
        this.executionStore = Objects.requireNonNull(executionStore, "executionStore");
    }

    @Override
    public StepOutcome execute(ExecutionContext context) {
        ExecutionReport r = context.report();
        if (r.execType() != ExecType.FILL) {
            return StepOutcome.proceed();
        }
        long orderId = r.orderId();
        long leaves = executionStore.leavesQty(orderId);
        if (r.lastQty() > leaves) {
            return StepOutcome.reject("overfill: fill of " + r.lastQty() + " exceeds leaves " + leaves);
        }
        if (orderStore.type(orderId) == OrderType.LIMIT) {
            long limit = orderStore.limitPrice(orderId);
            Side side = orderStore.side(orderId);
            if (side == Side.BUY && r.lastPx() > limit) {
                return StepOutcome.reject("fill price " + Price.format(r.lastPx()) + " is above buy limit "
                        + Price.format(limit));
            }
            if (side == Side.SELL && r.lastPx() < limit) {
                return StepOutcome.reject("fill price " + Price.format(r.lastPx()) + " is below sell limit "
                        + Price.format(limit));
            }
        }
        return StepOutcome.proceed();
    }
}
