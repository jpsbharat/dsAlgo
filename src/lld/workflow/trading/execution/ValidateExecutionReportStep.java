package lld.workflow.trading.execution;

import lld.workflow.trading.model.ExecType;
import lld.workflow.trading.model.ExecutionReport;
import lld.workflow.trading.model.FieldLimits;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

/** Checks the exchange report is well formed, without looking at any order. */
public final class ValidateExecutionReportStep implements WorkflowStep<ExecutionContext> {

    @Override
    public StepOutcome execute(ExecutionContext context) {
        ExecutionReport r = context.report();
        if (r.orderId() <= 0) {
            return StepOutcome.reject("orderId must be positive: " + r.orderId());
        }
        if (!FieldLimits.isValidText(r.execId(), FieldLimits.EXEC_ID)) {
            return StepOutcome.reject("execId must be 1.." + FieldLimits.EXEC_ID + " printable ASCII chars");
        }
        if (r.execType() == null) {
            return StepOutcome.reject("execType is required");
        }
        boolean hasExchangeOrderId = r.exchangeOrderId() != null;
        if (hasExchangeOrderId && !FieldLimits.isValidText(r.exchangeOrderId(), FieldLimits.EXCHANGE_ORDER_ID)) {
            return StepOutcome.reject("exchangeOrderId must be 1.." + FieldLimits.EXCHANGE_ORDER_ID
                    + " printable ASCII chars");
        }
        if (r.execType() == ExecType.ACK && !hasExchangeOrderId) {
            return StepOutcome.reject("ACK needs an exchangeOrderId");
        }
        if (r.execType() == ExecType.FILL) {
            if (r.lastQty() <= 0) {
                return StepOutcome.reject("fill quantity must be positive: " + r.lastQty());
            }
            if (r.lastPx() <= 0) {
                return StepOutcome.reject("fill price must be positive: " + r.lastPx());
            }
        } else if (r.lastQty() != 0 || r.lastPx() != 0) {
            return StepOutcome.reject(r.execType() + " must not carry a fill quantity or price");
        }
        return StepOutcome.proceed();
    }
}
