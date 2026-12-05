package lld.workflow.trading.store;

import static lld.workflow.trading.TradingFixtures.AAPL;
import static lld.workflow.trading.TradingFixtures.IBM;
import static lld.workflow.trading.TradingFixtures.T0;
import static lld.workflow.trading.TradingFixtures.buyLimit;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;

import lld.workflow.trading.model.NewOrderRequest;
import lld.workflow.trading.model.Order;
import lld.workflow.trading.model.OrderType;
import lld.workflow.trading.model.Price;
import lld.workflow.trading.model.Side;
import lld.workflow.trading.model.TimeInForce;

import org.junit.jupiter.api.Test;

class OffHeapOrderStoreTest {

    private final OffHeapOrderStore store = new OffHeapOrderStore(3);

    @Test
    void roundTripsEveryField() {
        NewOrderRequest request = new NewOrderRequest("C-1", "ACC-42", "IBM", Side.SELL, OrderType.LIMIT, 500,
                Price.of("151.35"), TimeInForce.GTC);

        long orderId = store.insert(request, IBM, T0);

        Order expected = new Order(orderId, "C-1", "ACC-42", "IBM", Side.SELL, OrderType.LIMIT, 500,
                Price.of("151.35"), TimeInForce.GTC, "XNYS", "USD", T0);
        assertEquals(Optional.of(expected), store.read(orderId));
        assertEquals(500, store.quantity(orderId));
        assertEquals(Price.of("151.35"), store.limitPrice(orderId));
        assertEquals(Side.SELL, store.side(orderId));
        assertEquals(OrderType.LIMIT, store.type(orderId));
    }

    @Test
    void marketOrderHasNoLimitPrice() {
        long orderId = store.insert(NewOrderRequest.market("C-1", "ACC", "AAPL", Side.BUY, 10), AAPL, T0);

        assertEquals(OrderType.MARKET, store.type(orderId));
        assertEquals(0, store.limitPrice(orderId));
    }

    @Test
    void orderIdsAreSequentialFromOne() {
        assertEquals(1, store.insert(buyLimit("C-1", 1, "1.00"), AAPL, T0));
        assertEquals(2, store.insert(buyLimit("C-2", 1, "1.00"), AAPL, T0));
        assertEquals(3, store.insert(buyLimit("C-3", 1, "1.00"), AAPL, T0));
        assertEquals(3, store.size());
    }

    @Test
    void findsOrderIdByClientOrderId() {
        store.insert(buyLimit("C-1", 1, "1.00"), AAPL, T0);
        store.insert(buyLimit("C-2", 1, "1.00"), AAPL, T0);

        assertEquals(2, store.findOrderId("C-2"));
        assertEquals(OffHeapOrderStore.NOT_FOUND, store.findOrderId("C-9"));
    }

    @Test
    void unknownOrderIdsAreReportedNotMisread() {
        store.insert(buyLimit("C-1", 1, "1.00"), AAPL, T0);

        for (long bad : new long[] {0, -1, 2, Long.MAX_VALUE}) {
            assertFalse(store.contains(bad));
            assertEquals(Optional.empty(), store.read(bad));
            assertThrows(IllegalArgumentException.class, () -> store.quantity(bad));
        }
    }

    @Test
    void fullStoreRefusesInserts() {
        for (int i = 1; i <= 3; i++) {
            store.insert(buyLimit("C-" + i, 1, "1.00"), AAPL, T0);
        }
        assertTrue(store.isFull());
        assertThrows(IllegalStateException.class, () -> store.insert(buyLimit("C-4", 1, "1.00"), AAPL, T0));
        assertEquals(3, store.size());
    }

    @Test
    void duplicateClientOrderIdIsRefusedWithoutUsingAnId() {
        store.insert(buyLimit("C-1", 100, "1.00"), AAPL, T0);

        assertThrows(IllegalStateException.class, () -> store.insert(buyLimit("C-1", 999, "2.00"), AAPL, T0));

        assertEquals(1, store.size());
        assertEquals(100, store.quantity(1), "the original order is untouched");
        assertEquals(2, store.insert(buyLimit("C-2", 1, "1.00"), AAPL, T0));
    }

    @Test
    void badFieldLeavesNoHalfStoredOrder() {
        NewOrderRequest nonAsciiAccount = NewOrderRequest.limit("C-1", "ÄCC", "AAPL", Side.BUY, 1, 1);

        assertThrows(IllegalArgumentException.class, () -> store.insert(nonAsciiAccount, AAPL, T0));

        assertEquals(0, store.size());
        assertEquals(OffHeapOrderStore.NOT_FOUND, store.findOrderId("C-1"));
        assertEquals(1, store.insert(buyLimit("C-1", 1, "1.00"), AAPL, T0), "the id and clOrdId are still free");
    }

    @Test
    void partitionedStoreAssignsInterleavedOrderIds() {
        OffHeapOrderStore partition1of4 = new OffHeapOrderStore(3, new OrderIdScheme(4, 1));

        assertEquals(2, partition1of4.insert(buyLimit("C-1", 1, "1.00"), AAPL, T0));
        assertEquals(6, partition1of4.insert(buyLimit("C-2", 2, "1.00"), AAPL, T0));
        assertEquals(10, partition1of4.insert(buyLimit("C-3", 3, "1.00"), AAPL, T0));

        assertEquals(6, partition1of4.findOrderId("C-2"));
        assertEquals(2, partition1of4.quantity(6));
        assertEquals(6, partition1of4.read(6).orElseThrow().orderId());
        for (long notMine : new long[] {1, 3, 4, 5, 14}) {
            assertFalse(partition1of4.contains(notMine), "orderId " + notMine);
        }
    }

    @Test
    void memoryIsReservedOffHeapUpFront() {
        assertTrue(store.offHeapBytes() >= 3L * OffHeapOrderStore.RECORD_SIZE);
        assertThrows(IllegalArgumentException.class, () -> new OffHeapOrderStore(0));
    }
}
