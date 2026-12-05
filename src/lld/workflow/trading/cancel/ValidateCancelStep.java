package lld.workflow.trading.cancel;

import lld.workflow.trading.model.FieldLimits;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

/** Checks the cancel request is well formed. */
public final class ValidateCancelStep implements WorkflowStep<CancelContext> {

    @Override
    public StepOutcome execute(CancelContext context) {
        if (!FieldLimits.isValidText(context.request().clOrdId(), FieldLimits.CL_ORD_ID)) {
            return StepOutcome.reject("clOrdId must be 1.." + FieldLimits.CL_ORD_ID + " printable ASCII chars");
        }
        return StepOutcome.proceed();
    }
}
