package lld.workflow.trading;

import lld.workflow.trading.model.ExecutionReport;
import lld.workflow.trading.model.NewOrderRequest;
import lld.workflow.trading.model.Price;
import lld.workflow.trading.model.Side;
import lld.workflow.trading.refdata.Security;
import lld.workflow.trading.refdata.SecurityMaster;
import lld.workflow.trading.workflow.WorkflowResult;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Reference data, limits and assertion helpers shared by the trading tests. */
public final class TradingFixtures {

    public static final long T0 = 1_700_000_000_000L;

    /** Lot 1, tick 0.01, reference price 190.00. */
    public static final Security AAPL = new Security("AAPL", "XNAS", "USD", 1, Price.of("0.01"), Price.of("190.00"));
    /** Lot 100, tick 0.05, reference price 150.00. */
    public static final Security IBM = new Security("IBM", "XNYS", "USD", 100, Price.of("0.05"), Price.of("150.00"));

    public static final SecurityMaster SECURITY_MASTER = SecurityMaster.of(AAPL, IBM);

    public static final long MAX_QTY = 10_000;
    public static final long MAX_NOTIONAL = Price.of("1000000");

    private TradingFixtures() {
    }

    /** Single partition, small ring: for {@link TradingEngine} tests. */
    public static TradingConfig config(int orderCapacity, int execIdCapacity) {
        return new TradingConfig(orderCapacity, execIdCapacity, MAX_QTY, MAX_NOTIONAL, 1, 64);
    }

    public static TradingConfig config() {
        return config(100, 1_000);
    }

    /** For {@link TradingSystem} tests. */
    public static TradingConfig systemConfig(int partitions, int ringBufferSize, int orderCapacity) {
        return new TradingConfig(orderCapacity, orderCapacity * 20, MAX_QTY, MAX_NOTIONAL, partitions, ringBufferSize);
    }

    public static NewOrderRequest buyLimit(String clOrdId, long qty, String price) {
        return NewOrderRequest.limit(clOrdId, "ACC-1", "AAPL", Side.BUY, qty, Price.of(price));
    }

    public static NewOrderRequest sellLimit(String clOrdId, long qty, String price) {
        return NewOrderRequest.limit(clOrdId, "ACC-1", "AAPL", Side.SELL, qty, Price.of(price));
    }

    public static ExecutionReport fill(long orderId, String execId, long qty, String price) {
        return ExecutionReport.fill(orderId, execId, qty, Price.of(price));
    }

    public static void assertCompleted(WorkflowResult result) {
        assertCompleted(result, "");
    }

    public static void assertCompleted(WorkflowResult result, String message) {
        assertTrue(result.isCompleted(), () -> message + " expected COMPLETED but was " + result);
    }

    public static void assertRejected(WorkflowResult result, String step, String reasonFragment) {
        assertOutcome(WorkflowResult.Status.REJECTED, result, step, reasonFragment);
    }

    public static void assertFailed(WorkflowResult result, String step, String reasonFragment) {
        assertOutcome(WorkflowResult.Status.FAILED, result, step, reasonFragment);
    }

    private static void assertOutcome(WorkflowResult.Status status, WorkflowResult result, String step,
                                      String reasonFragment) {
        assertEquals(status, result.status(), () -> "unexpected result " + result);
        assertEquals(step, result.step(), () -> "unexpected step in " + result);
        assertTrue(result.reason().contains(reasonFragment),
                () -> "reason '" + result.reason() + "' should contain '" + reasonFragment + "'");
    }
}
