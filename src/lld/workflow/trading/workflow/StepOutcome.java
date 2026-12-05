package lld.workflow.trading.workflow;

import java.util.Objects;

/**
 * What a {@link WorkflowStep} decided: continue to the next step, or reject and stop the workflow.
 *
 * @param proceeding {@code true} to continue
 * @param reason  why the step rejected; {@code null} when proceeding
 */
public record StepOutcome(boolean proceeding, String reason) {

    private static final StepOutcome PROCEED = new StepOutcome(true, null);

    public StepOutcome {
        if (!proceeding) {
            Objects.requireNonNull(reason, "a rejection needs a reason");
        }
    }

    /** Shared instance: proceeding allocates nothing. */
    public static StepOutcome proceed() {
        return PROCEED;
    }

    public static StepOutcome reject(String reason) {
        return new StepOutcome(false, reason);
    }
}
