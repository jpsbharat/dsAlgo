package lld.workflow.trading.order;

import lld.workflow.trading.model.FieldLimits;
import lld.workflow.trading.model.NewOrderRequest;
import lld.workflow.trading.model.OrderType;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

/** Checks the order is well formed, using no reference data. */
public final class ValidateOrderStep implements WorkflowStep<OrderContext> {

    @Override
    public StepOutcome execute(OrderContext context) {
        NewOrderRequest r = context.request();
        if (!FieldLimits.isValidText(r.clOrdId(), FieldLimits.CL_ORD_ID)) {
            return StepOutcome.reject("clOrdId must be 1.." + FieldLimits.CL_ORD_ID + " printable ASCII chars");
        }
        if (!FieldLimits.isValidText(r.account(), FieldLimits.ACCOUNT)) {
            return StepOutcome.reject("account must be 1.." + FieldLimits.ACCOUNT + " printable ASCII chars");
        }
        if (!FieldLimits.isValidText(r.symbol(), FieldLimits.SYMBOL)) {
            return StepOutcome.reject("symbol must be 1.." + FieldLimits.SYMBOL + " printable ASCII chars");
        }
        if (r.side() == null) {
            return StepOutcome.reject("side is required");
        }
        if (r.type() == null) {
            return StepOutcome.reject("order type is required");
        }
        if (r.timeInForce() == null) {
            return StepOutcome.reject("time in force is required");
        }
        if (r.quantity() <= 0) {
            return StepOutcome.reject("quantity must be positive: " + r.quantity());
        }
        if (r.type() == OrderType.LIMIT && r.limitPrice() <= 0) {
            return StepOutcome.reject("limit order needs a positive limit price: " + r.limitPrice());
        }
        if (r.type() == OrderType.MARKET && r.limitPrice() != 0) {
            return StepOutcome.reject("market order must not have a limit price: " + r.limitPrice());
        }
        return StepOutcome.proceed();
    }
}
