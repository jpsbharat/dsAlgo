package lld.workflow.trading.store;

import static lld.workflow.trading.TradingFixtures.T0;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.Optional;

import lld.workflow.trading.model.Execution;
import lld.workflow.trading.model.OrderStatus;
import lld.workflow.trading.model.Price;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class OffHeapExecutionStoreTest {

    private final OffHeapExecutionStore store = new OffHeapExecutionStore(2);

    @BeforeEach
    void createOrder1() {
        store.create(1, 400, T0);
    }

    private Execution exec() {
        return store.read(1).orElseThrow();
    }

    @Test
    void newExecutionIsPendingWithEverythingOpen() {
        Execution e = exec();

        assertEquals(new Execution(1, OrderStatus.PENDING_NEW, 400, 0, 400, 0, 0, 0, 0, null, null, T0), e);
        assertEquals(BigDecimal.ZERO, e.avgPrice());
    }

    @Test
    void ackMakesTheOrderNewAndStoresTheExchangeOrderId() {
        store.applyAck(1, "X-77", T0 + 5);

        Execution e = exec();
        assertEquals(OrderStatus.NEW, e.status());
        assertEquals("X-77", e.exchangeOrderId());
        assertEquals(T0 + 5, e.lastUpdateTime());
        assertEquals(400, e.leavesQty());
    }

    @Test
    void fillsAccumulateUntilFilled() {
        store.applyAck(1, "X-1", T0);
        store.applyFill(1, 100, Price.of("10.00"), null, T0 + 1);

        Execution partial = exec();
        assertEquals(OrderStatus.PARTIALLY_FILLED, partial.status());
        assertEquals(100, partial.cumQty());
        assertEquals(300, partial.leavesQty());

        store.applyFill(1, 300, Price.of("10.04"), null, T0 + 2);

        Execution full = exec();
        assertEquals(OrderStatus.FILLED, full.status());
        assertEquals(400, full.cumQty());
        assertEquals(0, full.leavesQty());
        assertEquals(300, full.lastQty());
        assertEquals(Price.of("10.04"), full.lastPx());
        assertEquals(2, full.fillCount());
        assertEquals(T0 + 2, full.lastUpdateTime());
        // (100 * 10.00 + 300 * 10.04) / 400 = 10.03
        assertEquals(0, new BigDecimal("10.03").compareTo(full.avgPrice()), full.avgPrice().toPlainString());
    }

    @Test
    void refusedFillChangesNothing() {
        store.applyFill(1, 100, Price.of("10.00"), null, T0 + 1);
        Execution before = exec();

        assertThrows(IllegalArgumentException.class, () -> store.applyFill(1, 301, 1, null, T0 + 9), "overfill");
        assertThrows(IllegalArgumentException.class, () -> store.applyFill(1, 0, 1, null, T0 + 9));
        assertThrows(IllegalArgumentException.class, () -> store.applyFill(1, 1, 0, null, T0 + 9));
        assertThrows(IllegalArgumentException.class, () -> store.applyFill(1, 1, 1, "Ẍ-NON-ASCII", T0 + 9));

        assertEquals(before, exec());
    }

    @Test
    void notionalOverflowIsRefusedAndChangesNothing() {
        store.applyFill(1, 2, Long.MAX_VALUE / 2, null, T0 + 1);
        Execution before = exec();

        assertThrows(ArithmeticException.class, () -> store.applyFill(1, 1, Long.MAX_VALUE / 2, null, T0 + 2));

        assertEquals(before, exec());
    }

    @Test
    void fillSetsTheExchangeOrderIdOnlyIfNoneIsStored() {
        store.applyFill(1, 1, 1, "X-FROM-FILL", T0);
        assertEquals("X-FROM-FILL", exec().exchangeOrderId());

        store.applyFill(1, 1, 1, "X-OTHER", T0);
        assertEquals("X-FROM-FILL", exec().exchangeOrderId());
    }

    @Test
    void rejectClosesTheOrderAndTruncatesALongReason() {
        String longReason = "x".repeat(100) + "é";

        store.reject(1, longReason, T0 + 3);

        Execution e = exec();
        assertEquals(OrderStatus.REJECTED, e.status());
        assertEquals(0, e.leavesQty());
        assertEquals("x".repeat(64), e.text());
        assertEquals(T0 + 3, e.lastUpdateTime());
    }

    @Test
    void nonAsciiCharsInAReasonAreReplaced() {
        store.reject(1, "prix refusé", T0);
        assertEquals("prix refus?", exec().text());
    }

    @Test
    void cancelledOrderKeepsItsFillsAndHasNothingOpen() {
        store.applyFill(1, 100, Price.of("10.00"), null, T0);

        store.applyCanceled(1, "IOC remainder", T0 + 1);

        Execution e = exec();
        assertEquals(OrderStatus.CANCELED, e.status());
        assertEquals(100, e.cumQty());
        assertEquals(0, e.leavesQty());
        assertEquals("IOC remainder", e.text());
    }

    @Test
    void pendingCancelIsUndoneToTheRightLiveStatus() {
        // not acknowledged -> PENDING_NEW
        store.markCancelPending(1, T0);
        assertEquals(OrderStatus.PENDING_CANCEL, exec().status());
        assertTrue(store.isCancelPending(1));
        store.applyCancelRejected(1, "no", T0);
        assertEquals(OrderStatus.PENDING_NEW, exec().status());
        assertFalse(store.isCancelPending(1));

        // acknowledged -> NEW
        store.applyAck(1, "X", T0);
        store.markCancelPending(1, T0);
        store.applyCancelRejected(1, "no", T0);
        assertEquals(OrderStatus.NEW, exec().status());

        // partly filled -> PARTIALLY_FILLED
        store.applyFill(1, 1, 1, null, T0);
        store.markCancelPending(1, T0);
        store.applyCancelRejected(1, "no", T0);
        assertEquals(OrderStatus.PARTIALLY_FILLED, exec().status());
    }

    @Test
    void ackAndPartialFillKeepACancelPending() {
        store.markCancelPending(1, T0);

        store.applyAck(1, "X", T0);
        assertEquals(OrderStatus.PENDING_CANCEL, exec().status());
        store.applyFill(1, 1, 1, null, T0);
        assertEquals(OrderStatus.PENDING_CANCEL, exec().status());

        store.applyFill(1, 399, 1, null, T0);
        assertEquals(OrderStatus.FILLED, exec().status(), "a complete fill ends the pending cancel");
        assertFalse(store.isCancelPending(1));
    }

    @Test
    void fillActsAsTheAck() {
        assertFalse(store.isAcked(1));
        store.applyFill(1, 1, 1, null, T0);
        assertTrue(store.isAcked(1));
    }

    @Test
    void partitionedStoreUsesInterleavedOrderIds() {
        OffHeapExecutionStore partition2of3 = new OffHeapExecutionStore(2, new OrderIdScheme(3, 2));

        assertThrows(IllegalStateException.class, () -> partition2of3.create(1, 10, T0), "id of partition 0");
        partition2of3.create(3, 10, T0);
        partition2of3.create(6, 20, T0);

        assertEquals(20, partition2of3.read(6).orElseThrow().orderQty());
        assertTrue(partition2of3.contains(3));
        assertFalse(partition2of3.contains(4));
        assertFalse(partition2of3.contains(9));
        assertThrows(IllegalStateException.class, () -> partition2of3.create(9, 10, T0), "full");
    }

    @Test
    void recordsMustBeCreatedInOrderIdSequenceWithinCapacity() {
        assertThrows(IllegalStateException.class, () -> store.create(1, 10, T0), "already exists");
        assertThrows(IllegalStateException.class, () -> store.create(3, 10, T0), "gap in the sequence");
        store.create(2, 10, T0);
        assertThrows(IllegalStateException.class, () -> store.create(3, 10, T0), "full");
    }

    @Test
    void unknownOrderIdsAreReportedNotMisread() {
        assertEquals(Optional.empty(), store.read(2));
        assertEquals(Optional.empty(), store.read(0));
        assertThrows(IllegalArgumentException.class, () -> store.status(2));
        assertThrows(IllegalArgumentException.class, () -> store.applyAck(2, "X", T0));
        assertNull(exec().text());
    }
}
