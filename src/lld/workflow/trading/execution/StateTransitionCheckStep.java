package lld.workflow.trading.execution;

import lld.workflow.trading.model.ExecType;
import lld.workflow.trading.model.OrderStatus;
import lld.workflow.trading.store.OffHeapExecutionStore;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

import java.util.Objects;

/**
 * Checks the exchange report is allowed in the order's current state. Nothing is allowed once the
 * order is terminal (FILLED, CANCELED, REJECTED). For a live order:
 * <ul>
 *   <li>ACK: only if not yet acknowledged. A second ACK, or an ACK after a fill (which already acted
 *       as the ACK), is rejected and changes nothing.</li>
 *   <li>FILL: always, including before the ACK and while a cancel is pending; exchanges can send
 *       these, and refusing a fill would lose a real trade.</li>
 *   <li>REJECT: only if not yet acknowledged; once working, the exchange ends an order by cancelling it.</li>
 *   <li>CANCELED: always; the exchange may cancel on its own (e.g. IOC remainder, end of day).</li>
 *   <li>CANCEL_REJECT: only while a cancel is pending.</li>
 * </ul>
 */
public final class StateTransitionCheckStep implements WorkflowStep<ExecutionContext> {

    private final OffHeapExecutionStore executionStore;

    public StateTransitionCheckStep(OffHeapExecutionStore executionStore) {
        this.executionStore = Objects.requireNonNull(executionStore, "executionStore");
    }

    @Override
    public StepOutcome execute(ExecutionContext context) {
        long orderId = context.report().orderId();
        ExecType type = context.report().execType();
        OrderStatus status = executionStore.status(orderId);
        boolean allowed = !status.isTerminal() && switch (type) {
            case ACK, REJECT -> !executionStore.isAcked(orderId);
            case FILL, CANCELED -> true;
            case CANCEL_REJECT -> executionStore.isCancelPending(orderId);
        };
        if (!allowed) {
            String why = status.isTerminal() ? ""
                    : type == ExecType.CANCEL_REJECT ? " (no cancel pending)" : " (already acknowledged)";
            return StepOutcome.reject(type + " not allowed for order " + orderId + " in status " + status + why);
        }
        return StepOutcome.proceed();
    }
}
