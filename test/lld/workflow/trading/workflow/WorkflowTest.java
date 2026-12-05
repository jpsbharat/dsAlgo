package lld.workflow.trading.workflow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/** The generic workflow engine, tested with a plain list as the context. */
class WorkflowTest {

    /** Step that records its name in the context, then returns a fixed outcome. */
    private record Recording(String name, StepOutcome outcome) implements WorkflowStep<List<String>> {
        @Override
        public StepOutcome execute(List<String> trace) {
            trace.add(name);
            return outcome;
        }
    }

    private static Recording proceeding(String name) {
        return new Recording(name, StepOutcome.proceed());
    }

    private final List<String> trace = new ArrayList<>();

    @Test
    void runsEveryStepInOrderAndCompletes() {
        Workflow<List<String>> wf = Workflow.<List<String>>named("wf")
                .step(proceeding("a")).step(proceeding("b")).step(proceeding("c")).build();

        WorkflowResult result = wf.run(trace);

        assertEquals(WorkflowResult.completed("wf"), result);
        assertEquals(List.of("a", "b", "c"), trace);
        assertEquals(List.of("a", "b", "c"), wf.stepNames());
    }

    @Test
    void firstRejectionStopsTheWorkflowAndNamesTheStep() {
        Workflow<List<String>> wf = Workflow.<List<String>>named("wf")
                .step(proceeding("a"))
                .step(new Recording("b", StepOutcome.reject("bad input")))
                .step(proceeding("c"))
                .build();

        WorkflowResult result = wf.run(trace);

        assertEquals(WorkflowResult.rejected("wf", "b", "bad input"), result);
        assertEquals(List.of("a", "b"), trace, "steps after the rejection must not run");
    }

    @Test
    void exceptionInAStepIsAFailureNotARejection() {
        WorkflowStep<List<String>> boom = new WorkflowStep<>() {
            @Override
            public StepOutcome execute(List<String> context) {
                throw new IllegalStateException("disk on fire");
            }

            @Override
            public String name() {
                return "boom";
            }
        };
        Workflow<List<String>> wf = Workflow.<List<String>>named("wf")
                .step(proceeding("a")).step(boom).step(proceeding("c")).build();

        WorkflowResult result = wf.run(trace);

        assertEquals(WorkflowResult.Status.FAILED, result.status());
        assertEquals("boom", result.step());
        assertEquals("IllegalStateException: disk on fire", result.reason());
        assertEquals(List.of("a"), trace);
    }

    @Test
    void stepReturningNullIsAFailure() {
        Workflow<List<String>> wf = Workflow.<List<String>>named("wf")
                .step(new Recording("nothing", null)).step(proceeding("c")).build();

        WorkflowResult result = wf.run(trace);

        assertEquals(WorkflowResult.failed("wf", "nothing", "step returned no outcome"), result);
        assertEquals(List.of("nothing"), trace);
    }

    @Test
    void emptyWorkflowCompletes() {
        WorkflowResult result = Workflow.<List<String>>named("empty").build().run(trace);

        assertTrue(result.isCompleted());
        assertNull(result.step());
        assertNull(result.reason());
    }

    @Test
    void workflowIsUnaffectedByLaterBuilderChanges() {
        Workflow.Builder<List<String>> builder = Workflow.<List<String>>named("wf").step(proceeding("a"));
        Workflow<List<String>> wf = builder.build();
        builder.step(proceeding("added-later"));

        wf.run(trace);

        assertEquals(List.of("a"), trace);
    }

    @Test
    void workflowCanBeRunManyTimes() {
        Workflow<List<String>> wf = Workflow.<List<String>>named("wf").step(proceeding("a")).build();

        wf.run(trace);
        wf.run(trace);

        assertEquals(List.of("a", "a"), trace);
    }

    @Test
    void defaultStepNameIsTheClassName() {
        class CheckSomething implements WorkflowStep<List<String>> {
            @Override
            public StepOutcome execute(List<String> context) {
                return StepOutcome.proceed();
            }
        }
        assertEquals("CheckSomething", new CheckSomething().name());
    }

    @Test
    void invalidConstructionIsRefused() {
        assertThrows(NullPointerException.class, () -> StepOutcome.reject(null), "a rejection needs a reason");
        assertThrows(NullPointerException.class, () -> Workflow.named(null));
        assertThrows(NullPointerException.class, () -> Workflow.<List<String>>named("wf").step(null));
    }

    @Test
    void proceedIsASharedInstance() {
        assertSame(StepOutcome.proceed(), StepOutcome.proceed(), "proceeding must not allocate");
    }
}
