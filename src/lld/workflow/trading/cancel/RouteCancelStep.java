package lld.workflow.trading.cancel;

import lld.workflow.trading.OutputFacade;
import lld.workflow.trading.store.OffHeapOrderStore;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

import java.util.Objects;

/** Sends the cancel to the order's exchange through the {@link OutputFacade}. */
public final class RouteCancelStep implements WorkflowStep<CancelContext> {

    private final OffHeapOrderStore orderStore;
    private final OutputFacade outputFacade;

    public RouteCancelStep(OffHeapOrderStore orderStore, OutputFacade outputFacade) {
        this.orderStore = Objects.requireNonNull(orderStore, "orderStore");
        this.outputFacade = Objects.requireNonNull(outputFacade, "outputFacade");
    }

    @Override
    public StepOutcome execute(CancelContext context) {
        outputFacade.sendCancel(orderStore.read(context.requireOrderId()).orElseThrow());
        return StepOutcome.proceed();
    }
}
