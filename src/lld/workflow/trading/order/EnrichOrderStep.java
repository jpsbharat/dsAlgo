package lld.workflow.trading.order;

import lld.workflow.trading.refdata.Security;
import lld.workflow.trading.refdata.SecurityMaster;
import lld.workflow.trading.workflow.StepOutcome;
import lld.workflow.trading.workflow.WorkflowStep;

import java.util.Objects;
import java.util.Optional;

/**
 * Adds reference data to the order: the exchange it is routed to, its currency, and the lot size,
 * tick size and reference price used by later steps. Rejects symbols the security master does not know.
 */
public final class EnrichOrderStep implements WorkflowStep<OrderContext> {

    private final SecurityMaster securityMaster;

    public EnrichOrderStep(SecurityMaster securityMaster) {
        this.securityMaster = Objects.requireNonNull(securityMaster, "securityMaster");
    }

    @Override
    public StepOutcome execute(OrderContext context) {
        Optional<Security> security = securityMaster.find(context.request().symbol());
        if (security.isEmpty()) {
            return StepOutcome.reject("unknown symbol " + context.request().symbol());
        }
        context.security(security.get());
        return StepOutcome.proceed();
    }
}
