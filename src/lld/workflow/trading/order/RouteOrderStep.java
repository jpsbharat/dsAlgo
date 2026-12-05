package lld.workflow.trading.order;

import lld.workflow.trading.OutputFacade;
import lld.workflow.trading.model.Order;
import lld.workflow.trading.store.OffHeapOrderStore;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

import java.util.Objects;

/**
 * Sends the stored order to its exchange through the {@link OutputFacade}. If sending throws, the
 * workflow fails and the trading system marks the order REJECTED. Must run after {@link PersistOrderStep}.
 */
public final class RouteOrderStep implements WorkflowStep<OrderContext> {

    private final OffHeapOrderStore orderStore;
    private final OutputFacade outputFacade;

    public RouteOrderStep(OffHeapOrderStore orderStore, OutputFacade outputFacade) {
        this.orderStore = Objects.requireNonNull(orderStore, "orderStore");
        this.outputFacade = Objects.requireNonNull(outputFacade, "outputFacade");
    }

    @Override
    public StepOutcome execute(OrderContext context) {
        if (!context.isPersisted()) {
            throw new IllegalStateException("order is not stored: PersistOrderStep must run first");
        }
        Order order = orderStore.read(context.orderId()).orElseThrow();
        outputFacade.sendOrder(order);
        return StepOutcome.proceed();
    }
}
