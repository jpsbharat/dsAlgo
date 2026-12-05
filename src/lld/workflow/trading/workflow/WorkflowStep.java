package lld.workflow.trading.workflow;

/**
 * One step of a {@link Workflow}. A step reads and updates the shared context {@code C}, then
 * returns {@link StepOutcome#proceed()} or {@link StepOutcome#reject(String)}.
 *
 * <p>A step should report business failures (bad input, limits breached, ...) by rejecting.
 * A thrown exception is treated as a technical failure ({@link WorkflowResult.Status#FAILED}).
 *
 * @param <C> context type shared by all steps of a workflow
 */
@FunctionalInterface
public interface WorkflowStep<C> {

    StepOutcome execute(C context);

    /** Name used in results and logs. */
    default String name() {
        return getClass().getSimpleName();
    }
}
