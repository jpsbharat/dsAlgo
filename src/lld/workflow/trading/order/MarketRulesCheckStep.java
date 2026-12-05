package lld.workflow.trading.order;

import lld.workflow.trading.model.NewOrderRequest;
import lld.workflow.trading.model.OrderType;
import lld.workflow.trading.model.Price;
import lld.workflow.trading.refdata.Security;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

/**
 * Checks the exchange's trading rules from reference data: quantity is a whole number of lots, and a
 * limit price is a whole number of ticks. Must run after {@link EnrichOrderStep}.
 */
public final class MarketRulesCheckStep implements WorkflowStep<OrderContext> {

    @Override
    public StepOutcome execute(OrderContext context) {
        NewOrderRequest r = context.request();
        Security s = context.requireSecurity();
        if (r.quantity() % s.lotSize() != 0) {
            return StepOutcome.reject("quantity " + r.quantity() + " is not a multiple of lot size " + s.lotSize());
        }
        if (r.type() == OrderType.LIMIT && r.limitPrice() % s.tickSize() != 0) {
            return StepOutcome.reject("limit price " + Price.format(r.limitPrice())
                    + " is not a multiple of tick size " + Price.format(s.tickSize()));
        }
        return StepOutcome.proceed();
    }
}
