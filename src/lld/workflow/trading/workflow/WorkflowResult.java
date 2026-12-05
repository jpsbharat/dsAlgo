package lld.workflow.trading.workflow;

import java.util.Objects;

/**
 * Result of running a {@link Workflow}.
 *
 * @param status    outcome
 * @param workflow  name of the workflow that ran
 * @param step      step that rejected or failed; {@code null} when completed
 * @param reason    why it rejected or failed; {@code null} when completed
 */
public record WorkflowResult(Status status, String workflow, String step, String reason) {

    public enum Status {
        /** Every step proceeded. */
        COMPLETED,
        /** A step rejected the input (business rule). */
        REJECTED,
        /** A step threw an exception (technical failure). */
        FAILED
    }

    public WorkflowResult {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(workflow, "workflow");
    }

    public static WorkflowResult completed(String workflow) {
        return new WorkflowResult(Status.COMPLETED, workflow, null, null);
    }

    public static WorkflowResult rejected(String workflow, String step, String reason) {
        return new WorkflowResult(Status.REJECTED, workflow, step, reason);
    }

    public static WorkflowResult failed(String workflow, String step, String reason) {
        return new WorkflowResult(Status.FAILED, workflow, step, reason);
    }

    public boolean isCompleted() {
        return status == Status.COMPLETED;
    }
}
