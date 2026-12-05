package lld.workflow.trading.store;

import static lld.workflow.trading.TradingFixtures.AAPL;
import static lld.workflow.trading.TradingFixtures.T0;
import static lld.workflow.trading.TradingFixtures.buyLimit;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import lld.workflow.trading.model.OrderStatus;
import lld.workflow.trading.model.Price;

import org.junit.jupiter.api.Test;

/** Stores can be copied out and recreated elsewhere (how a partition moves between nodes). */
class SnapshotTest {

    @Test
    void stringIndexRoundTripsAndKeepsWorking() {
        OffHeapStringIndex original = new OffHeapStringIndex(100, 10);
        for (int i = 0; i < 50; i++) {
            original.putIfAbsent("K" + i, i * 10L);
        }

        OffHeapStringIndex copy = OffHeapStringIndex.restore(100, 10, original.snapshot());

        assertEquals(50, copy.size());
        for (int i = 0; i < 50; i++) {
            assertEquals(i * 10L, copy.get("K" + i));
        }
        assertFalse(copy.putIfAbsent("K7", 1), "duplicates are still detected");
        assertTrue(copy.putIfAbsent("NEW", 1));
        assertEquals(OffHeapStringIndex.MISSING, original.get("NEW"), "the copy is independent");
    }

    @Test
    void stringIndexCanBeRestoredIntoADifferentCapacity() {
        OffHeapStringIndex original = new OffHeapStringIndex(8, 10);
        original.putIfAbsent("Aa", 1);
        original.putIfAbsent("BB", 2);  // same hashCode as "Aa"

        OffHeapStringIndex bigger = OffHeapStringIndex.restore(1_000, 10, original.snapshot());

        assertEquals(1, bigger.get("Aa"));
        assertEquals(2, bigger.get("BB"));
        assertThrows(IllegalArgumentException.class, () -> OffHeapStringIndex.restore(1, 10, original.snapshot()),
                "too small");
        assertThrows(IllegalArgumentException.class, () -> OffHeapStringIndex.restore(8, 12, original.snapshot()),
                "different key length");
    }

    @Test
    void orderStoreRoundTripsAndContinuesTheIdSequence() {
        OrderIdScheme ids = new OrderIdScheme(4, 3);
        OffHeapOrderStore original = new OffHeapOrderStore(10, ids);
        original.insert(buyLimit("C-1", 100, "190.00"), AAPL, T0);
        original.insert(buyLimit("C-2", 200, "191.00"), AAPL, T0 + 1);

        OffHeapOrderStore copy = OffHeapOrderStore.restore(10, original.snapshot());

        assertEquals(original.read(4), copy.read(4));
        assertEquals(original.read(8), copy.read(8));
        assertEquals(8, copy.findOrderId("C-2"));
        assertEquals(12, copy.insert(buyLimit("C-3", 1, "1.00"), AAPL, T0), "next id in the partition's sequence");
        assertThrows(IllegalStateException.class, () -> copy.insert(buyLimit("C-1", 1, "1.00"), AAPL, T0),
                "clOrdIds used before the move stay used");
        assertThrows(IllegalArgumentException.class, () -> OffHeapOrderStore.restore(1, original.snapshot()));
    }

    @Test
    void executionStoreRoundTripsEveryFieldAndFlag() {
        OffHeapExecutionStore original = new OffHeapExecutionStore(10);
        original.create(1, 500, T0);
        original.applyAck(1, "X-1", T0 + 1);
        original.applyFill(1, 200, Price.of("10.00"), null, T0 + 2);
        original.markCancelPending(1, T0 + 3);
        original.create(2, 10, T0);
        original.reject(2, "halted", T0 + 4);

        OffHeapExecutionStore copy = OffHeapExecutionStore.restore(10, original.snapshot());

        assertEquals(original.read(1), copy.read(1));
        assertEquals(original.read(2), copy.read(2));
        assertTrue(copy.isCancelPending(1));
        copy.applyCancelRejected(1, "no", T0 + 5);
        assertEquals(OrderStatus.PARTIALLY_FILLED, copy.status(1), "flags survived: acked, partly filled");
        copy.create(3, 1, T0);  // continues the sequence
        assertThrows(IllegalArgumentException.class, () -> OffHeapExecutionStore.restore(1, original.snapshot()));
    }
}
