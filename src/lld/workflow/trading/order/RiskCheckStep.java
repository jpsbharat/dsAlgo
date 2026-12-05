package lld.workflow.trading.order;

import lld.workflow.trading.model.NewOrderRequest;
import lld.workflow.trading.model.OrderType;
import lld.workflow.trading.model.Price;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

/**
 * Pre-trade risk: caps the quantity and the notional value of a single order. A limit order is
 * valued at its limit price; a market order at the security's reference price. Must run after
 * {@link EnrichOrderStep}.
 */
public final class RiskCheckStep implements WorkflowStep<OrderContext> {

    private final long maxOrderQty;
    private final long maxOrderNotional;

    /**
     * @param maxOrderQty      largest quantity allowed
     * @param maxOrderNotional largest fixed-point notional allowed (see {@link Price})
     */
    public RiskCheckStep(long maxOrderQty, long maxOrderNotional) {
        this.maxOrderQty = maxOrderQty;
        this.maxOrderNotional = maxOrderNotional;
    }

    @Override
    public StepOutcome execute(OrderContext context) {
        NewOrderRequest r = context.request();
        if (r.quantity() > maxOrderQty) {
            return StepOutcome.reject("quantity " + r.quantity() + " exceeds max order quantity " + maxOrderQty);
        }
        long price = r.type() == OrderType.LIMIT
                ? r.limitPrice()
                : context.requireSecurity().referencePrice();
        long notional;
        try {
            notional = Math.multiplyExact(r.quantity(), price);
        } catch (ArithmeticException overflow) {
            notional = Long.MAX_VALUE;  // larger than any limit
        }
        if (notional > maxOrderNotional) {
            return StepOutcome.reject("notional " + Price.format(notional) + " exceeds max order notional "
                    + Price.format(maxOrderNotional));
        }
        return StepOutcome.proceed();
    }
}
