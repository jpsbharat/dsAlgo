package lld.workflow.trading.execution;

import lld.workflow.trading.OutputFacade;
import lld.workflow.trading.store.OffHeapExecutionStore;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

import java.util.Objects;

/**
 * Publishes the updated execution through the {@link OutputFacade}. If publishing throws, the workflow
 * fails, but the ACK/FILL stays applied (the store is the record of truth), and a resend of it is
 * rejected as a duplicate.
 */
public final class PublishExecutionStep implements WorkflowStep<ExecutionContext> {

    private final OffHeapExecutionStore executionStore;
    private final OutputFacade outputFacade;

    public PublishExecutionStep(OffHeapExecutionStore executionStore, OutputFacade outputFacade) {
        this.executionStore = Objects.requireNonNull(executionStore, "executionStore");
        this.outputFacade = Objects.requireNonNull(outputFacade, "outputFacade");
    }

    @Override
    public StepOutcome execute(ExecutionContext context) {
        outputFacade.publishExecution(executionStore.read(context.report().orderId()).orElseThrow());
        return StepOutcome.proceed();
    }
}
