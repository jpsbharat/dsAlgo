package lld.workflow.trading.store;

import static lld.workflow.trading.TradingFixtures.AAPL;
import static lld.workflow.trading.TradingFixtures.T0;
import static lld.workflow.trading.TradingFixtures.buyLimit;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.management.ManagementFactory;

import lld.workflow.trading.model.OrderStatus;
import lld.workflow.trading.model.Price;

import org.junit.jupiter.api.Test;

/**
 * Checks the reason the stores are off-heap: the hot path (lookups, status checks, ACK and FILL
 * updates) must not create heap objects. Measures bytes allocated by this thread with
 * {@link com.sun.management.ThreadMXBean}.
 */
class OffHeapAllocationTest {

    private static final int ORDERS = 1_000;
    private static final int ROUNDS = 20;
    /** Allowance for JVM background noise. Allocating even 16 bytes per operation would use ~2.5 MB. */
    private static final long TOLERANCE_BYTES = 16 * 1024;

    @Test
    void hotPathStoreOperationsDoNotAllocateOnTheHeap() {
        java.lang.management.ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        assumeTrue(bean instanceof com.sun.management.ThreadMXBean, "needs HotSpot allocation counters");
        com.sun.management.ThreadMXBean mx = (com.sun.management.ThreadMXBean) bean;
        assumeTrue(mx.isThreadAllocatedMemorySupported() && mx.isThreadAllocatedMemoryEnabled());

        OffHeapOrderStore orders = new OffHeapOrderStore(ORDERS);
        OffHeapExecutionStore executions = new OffHeapExecutionStore(ORDERS);
        String[] clOrdIds = new String[ORDERS];
        long orderQty = ROUNDS + 1;  // one share per round, plus the warm-up round
        for (int i = 0; i < ORDERS; i++) {
            clOrdIds[i] = "C-" + i;
            clOrdIds[i].hashCode();  // String caches its hash; compute it now, outside the measurement
            long id = orders.insert(buyLimit(clOrdIds[i], orderQty, "1.00"), AAPL, T0);
            executions.create(id, orderQty, T0);
        }

        oneRound(orders, executions, clOrdIds);  // warm-up: class loading, first-call paths
        long before = mx.getCurrentThreadAllocatedBytes();
        for (int r = 0; r < ROUNDS; r++) {
            oneRound(orders, executions, clOrdIds);
        }
        long allocated = mx.getCurrentThreadAllocatedBytes() - before;

        assertTrue(allocated < TOLERANCE_BYTES, "hot path allocated " + allocated + " bytes over "
                + (long) ORDERS * ROUNDS * 8 + " store operations");
        for (long id = 1; id <= ORDERS; id++) {
            assertEquals(OrderStatus.FILLED, executions.status(id));
            assertEquals(orderQty, executions.cumQty(id));
        }
    }

    /** For each order: the reads and writes the execution workflow makes for one ACK + FILL. */
    private static void oneRound(OffHeapOrderStore orders, OffHeapExecutionStore executions, String[] clOrdIds) {
        for (String clOrdId : clOrdIds) {
            long id = orders.findOrderId(clOrdId);
            executions.applyAck(id, "X-1", T0);
            executions.status(id);
            orders.side(id);
            orders.type(id);
            executions.leavesQty(id);
            executions.applyFill(id, 1, Price.SCALE, null, T0);
            executions.cumQty(id);
        }
    }
}
