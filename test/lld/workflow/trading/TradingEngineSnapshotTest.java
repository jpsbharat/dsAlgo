package lld.workflow.trading;

import static lld.workflow.trading.TradingFixtures.SECURITY_MASTER;
import static lld.workflow.trading.TradingFixtures.T0;
import static lld.workflow.trading.TradingFixtures.assertCompleted;
import static lld.workflow.trading.TradingFixtures.assertRejected;
import static lld.workflow.trading.TradingFixtures.buyLimit;
import static lld.workflow.trading.TradingFixtures.config;
import static lld.workflow.trading.TradingFixtures.fill;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.OptionalLong;

import lld.workflow.trading.model.CancelRequest;
import lld.workflow.trading.model.ExecutionReport;
import lld.workflow.trading.model.OrderStatus;

import org.junit.jupiter.api.Test;

/** An engine's whole state can be moved: the restored engine behaves exactly like the original would. */
class TradingEngineSnapshotTest {

    private final MutableClock clock = new MutableClock(T0);
    private final RecordingOutputFacade oldOutput = new RecordingOutputFacade();
    private final RecordingOutputFacade newOutput = new RecordingOutputFacade();

    @Test
    void restoredEngineContinuesWhereTheOriginalStopped() {
        TradingEngine original = new TradingEngine(config(), SECURITY_MASTER, oldOutput, clock);
        assertCompleted(original.onNewOrder(buyLimit("C-1", 1_000, "190.00")));  // will be partly filled
        assertCompleted(original.onNewOrder(buyLimit("C-2", 100, "190.00")));    // will be cancel-pending
        assertCompleted(original.onNewOrder(buyLimit("C-3", 100, "190.00")));    // will be filled
        assertCompleted(original.onExecutionReport(ExecutionReport.ack(1, "A-1", "X-1")));
        assertCompleted(original.onExecutionReport(fill(1, "F-1", 400, "189.50")));
        assertCompleted(original.onCancelRequest(new CancelRequest("C-2")));
        assertCompleted(original.onExecutionReport(fill(3, "F-3", 100, "190.00")));

        TradingEngine restored = TradingEngine.restore(config(), original.snapshot(), SECURITY_MASTER, newOutput,
                clock);

        for (long id = 1; id <= 3; id++) {
            assertEquals(original.order(id), restored.order(id));
            assertEquals(original.execution(id), restored.execution(id));
        }
        assertEquals(OptionalLong.of(2), restored.orderIdOf("C-2"));
        assertEquals(3, restored.orderCount());

        // Duplicate detection carries over: clOrdIds and execIds seen before the move.
        assertRejected(restored.onNewOrder(buyLimit("C-1", 1, "190.00")), "DuplicateOrderCheckStep", "C-1");
        assertRejected(restored.onExecutionReport(fill(1, "F-1", 400, "189.50")), "DuplicateExecutionCheckStep",
                "F-1");
        // Lifecycle carries over: the pending cancel can complete, the open order keeps filling.
        assertCompleted(restored.onExecutionReport(ExecutionReport.canceled(2, "CX-2", null)));
        assertEquals(OrderStatus.CANCELED, restored.execution(2).orElseThrow().status());
        assertCompleted(restored.onExecutionReport(fill(1, "F-2", 600, "190.00")));
        assertEquals(OrderStatus.FILLED, restored.execution(1).orElseThrow().status());
        // New orders get the next id, and everything now goes out through the new node's facade.
        assertCompleted(restored.onNewOrder(buyLimit("C-4", 1, "190.00")));
        assertEquals(OptionalLong.of(4), restored.orderIdOf("C-4"));
        assertEquals(1, newOutput.sentOrders.size());
        assertEquals(2, newOutput.publishedExecutions.size());
        assertEquals(3, oldOutput.sentOrders.size(), "nothing more goes out through the old facade");
    }

    @Test
    void snapshotIsACopy() {
        TradingEngine original = new TradingEngine(config(), SECURITY_MASTER, oldOutput, clock);
        TradingEngine.Snapshot snapshot = original.snapshot();

        assertCompleted(original.onNewOrder(buyLimit("C-1", 1, "190.00")));

        TradingEngine restored = TradingEngine.restore(config(), snapshot, SECURITY_MASTER, newOutput, clock);
        assertEquals(0, restored.orderCount());
        assertTrue(restored.orderIdOf("C-1").isEmpty());
    }

    @Test
    void stepNameConstantsMatchTheBuiltWorkflows() {
        TradingEngine engine = new TradingEngine(config(), SECURITY_MASTER, oldOutput, clock);
        assertEquals(TradingEngine.ORDER_STEPS, engine.orderWorkflowSteps());
        assertEquals(TradingEngine.CANCEL_STEPS, engine.cancelWorkflowSteps());
        assertEquals(TradingEngine.EXECUTION_STEPS, engine.executionWorkflowSteps());
    }
}
