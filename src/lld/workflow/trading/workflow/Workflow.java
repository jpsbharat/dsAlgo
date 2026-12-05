package lld.workflow.trading.workflow;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * An ordered chain of {@link WorkflowStep}s run against one context. Steps run in the order they
 * were added; the first step that rejects or throws stops the workflow.
 *
 * <pre>{@code
 * Workflow<OrderContext> wf = Workflow.<OrderContext>named("order")
 *         .step(new ValidateOrderStep())
 *         .step(new EnrichOrderStep(securityMaster))
 *         .build();
 * WorkflowResult result = wf.run(context);
 * }</pre>
 *
 * <p>Immutable once built, so it is thread-safe if its steps are.
 *
 * @param <C> context type shared by the steps
 */
public final class Workflow<C> {

    private static final System.Logger LOG = System.getLogger(Workflow.class.getName());

    private final String name;
    private final List<WorkflowStep<C>> steps;

    private Workflow(String name, List<WorkflowStep<C>> steps) {
        this.name = name;
        this.steps = List.copyOf(steps);
    }

    public static <C> Builder<C> named(String name) {
        return new Builder<>(name);
    }

    public String name() {
        return name;
    }

    /** Names of the steps, in execution order. */
    public List<String> stepNames() {
        return steps.stream().map(WorkflowStep::name).toList();
    }

    public WorkflowResult run(C context) {
        for (WorkflowStep<C> step : steps) {
            StepOutcome outcome;
            try {
                outcome = step.execute(context);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "Workflow '" + name + "' step " + step.name() + " failed", e);
                return WorkflowResult.failed(name, step.name(), e.getClass().getSimpleName() + ": " + e.getMessage());
            }
            if (outcome == null) {
                return WorkflowResult.failed(name, step.name(), "step returned no outcome");
            }
            if (!outcome.proceeding()) {
                return WorkflowResult.rejected(name, step.name(), outcome.reason());
            }
        }
        return WorkflowResult.completed(name);
    }

    public static final class Builder<C> {

        private final String name;
        private final List<WorkflowStep<C>> steps = new ArrayList<>();

        private Builder(String name) {
            this.name = Objects.requireNonNull(name, "name");
        }

        public Builder<C> step(WorkflowStep<C> step) {
            steps.add(Objects.requireNonNull(step, "step"));
            return this;
        }

        public Workflow<C> build() {
            return new Workflow<>(name, steps);
        }
    }
}
