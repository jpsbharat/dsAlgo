package lld.workflow.trading.execution;

import lld.workflow.trading.store.OffHeapStringIndex;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

import java.util.Objects;

/**
 * Rejects a report whose execId was already applied. Exchanges resend reports (e.g. after a
 * reconnect), and applying a FILL twice would overstate the position.
 */
public final class DuplicateExecutionCheckStep implements WorkflowStep<ExecutionContext> {

    private final OffHeapStringIndex appliedExecIds;

    public DuplicateExecutionCheckStep(OffHeapStringIndex appliedExecIds) {
        this.appliedExecIds = Objects.requireNonNull(appliedExecIds, "appliedExecIds");
    }

    @Override
    public StepOutcome execute(ExecutionContext context) {
        String execId = context.report().execId();
        long orderId = appliedExecIds.get(execId);
        if (orderId != OffHeapStringIndex.MISSING) {
            return StepOutcome.reject("duplicate execId " + execId + " (already applied to orderId " + orderId + ")");
        }
        return StepOutcome.proceed();
    }
}
