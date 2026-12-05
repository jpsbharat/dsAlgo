package lld.workflow.trading.order;

import static lld.workflow.trading.TradingFixtures.MAX_NOTIONAL;
import static lld.workflow.trading.TradingFixtures.MAX_QTY;
import static lld.workflow.trading.TradingFixtures.SECURITY_MASTER;
import static lld.workflow.trading.TradingFixtures.T0;
import static lld.workflow.trading.TradingFixtures.assertCompleted;
import static lld.workflow.trading.TradingFixtures.assertFailed;
import static lld.workflow.trading.TradingFixtures.assertRejected;
import static lld.workflow.trading.TradingFixtures.buyLimit;
import static lld.workflow.trading.TradingFixtures.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.OptionalLong;
import java.util.stream.Stream;

import lld.workflow.trading.MutableClock;
import lld.workflow.trading.RecordingOutputFacade;
import lld.workflow.trading.TradingEngine;
import lld.workflow.trading.model.Execution;
import lld.workflow.trading.model.ExecutionReport;
import lld.workflow.trading.model.NewOrderRequest;
import lld.workflow.trading.model.Order;
import lld.workflow.trading.model.OrderStatus;
import lld.workflow.trading.model.OrderType;
import lld.workflow.trading.model.Price;
import lld.workflow.trading.model.Side;
import lld.workflow.trading.model.TimeInForce;
import lld.workflow.trading.workflow.WorkflowResult;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The order workflow, driven through the {@link lld.workflow.trading.InputFacade}. */
class OrderWorkflowTest {

    private final MutableClock clock = new MutableClock(T0);
    private final RecordingOutputFacade output = new RecordingOutputFacade();
    private TradingEngine engine = new TradingEngine(config(), SECURITY_MASTER, output, clock);

    private static NewOrderRequest order(String clOrdId, String account, String symbol, Side side, OrderType type,
                                         long qty, long price, TimeInForce tif) {
        return new NewOrderRequest(clOrdId, account, symbol, side, type, qty, price, tif);
    }

    /** Asserts the order left no trace: not stored, not routed. */
    private void assertNothingStoredOrSent() {
        assertEquals(0, engine.orderCount());
        assertTrue(output.sentOrders.isEmpty());
        assertTrue(output.publishedExecutions.isEmpty());
    }

    @Test
    void stepsRunInTheDocumentedOrder() {
        assertEquals(List.of("ValidateOrderStep", "DuplicateOrderCheckStep", "EnrichOrderStep", "MarketRulesCheckStep",
                "RiskCheckStep", "PersistOrderStep", "RouteOrderStep"), engine.orderWorkflowSteps());
    }

    @Nested
    @DisplayName("Accepted orders are enriched, stored off-heap, given a PENDING_NEW execution and routed")
    class Accepted {

        @Test
        void limitOrder() {
            clock.advance(42);
            NewOrderRequest request = new NewOrderRequest("C-1", "ACC-1", "IBM", Side.SELL, OrderType.LIMIT, 300,
                    Price.of("150.25"), TimeInForce.IOC);

            assertCompleted(engine.onNewOrder(request));

            Order expected = new Order(1, "C-1", "ACC-1", "IBM", Side.SELL, OrderType.LIMIT, 300,
                    Price.of("150.25"), TimeInForce.IOC, "XNYS", "USD", T0 + 42);
            assertEquals(expected, engine.order(1).orElseThrow(), "stored with exchange and currency added");
            assertEquals(List.of(expected), output.sentOrders, "routed once, enriched");
            assertEquals(new Execution(1, OrderStatus.PENDING_NEW, 300, 0, 300, 0, 0, 0, 0, null, null, T0 + 42),
                    engine.execution(1).orElseThrow());
            assertEquals(OptionalLong.of(1), engine.orderIdOf("C-1"));
            assertTrue(output.publishedExecutions.isEmpty(), "nothing is published until the exchange answers");
        }

        @Test
        void marketOrder() {
            assertCompleted(engine.onNewOrder(NewOrderRequest.market("C-1", "ACC-1", "AAPL", Side.BUY, 50)));

            Order sent = output.sentOrders.get(0);
            assertEquals(OrderType.MARKET, sent.type());
            assertEquals(0, sent.limitPrice());
            assertEquals("XNAS", sent.exchange());
            assertEquals(OrderStatus.PENDING_NEW, engine.execution(1).orElseThrow().status());
        }

        @Test
        void everyOrderGetsItsOwnIdAndExecution() {
            for (int i = 1; i <= 5; i++) {
                assertCompleted(engine.onNewOrder(buyLimit("C-" + i, i, "100.00")));
            }
            for (long id = 1; id <= 5; id++) {
                assertEquals("C-" + id, engine.order(id).orElseThrow().clOrdId());
                assertEquals(id, engine.execution(id).orElseThrow().orderQty());
            }
            assertEquals(5, engine.orderCount());
        }

        @Test
        void rejectedOrderDoesNotUseAnOrderId() {
            engine.onNewOrder(buyLimit("C-1", 0, "100.00"));
            assertCompleted(engine.onNewOrder(buyLimit("C-2", 1, "100.00")));

            assertEquals(OptionalLong.of(1), engine.orderIdOf("C-2"));
        }
    }

    @Nested
    @DisplayName("ValidateOrderStep rejects malformed orders")
    class Validation {

        static Stream<Arguments> malformedOrders() {
            long px = Price.of("100.00");
            return Stream.of(
                    Arguments.of(order(null, "A", "AAPL", Side.BUY, OrderType.LIMIT, 1, px, TimeInForce.DAY), "clOrdId"),
                    Arguments.of(order(" ", "A", "AAPL", Side.BUY, OrderType.LIMIT, 1, px, TimeInForce.DAY), "clOrdId"),
                    Arguments.of(order("C".repeat(21), "A", "AAPL", Side.BUY, OrderType.LIMIT, 1, px, TimeInForce.DAY),
                            "clOrdId"),
                    Arguments.of(order("C-é", "A", "AAPL", Side.BUY, OrderType.LIMIT, 1, px, TimeInForce.DAY), "clOrdId"),
                    Arguments.of(order("C-1", null, "AAPL", Side.BUY, OrderType.LIMIT, 1, px, TimeInForce.DAY), "account"),
                    Arguments.of(order("C-1", "A", null, Side.BUY, OrderType.LIMIT, 1, px, TimeInForce.DAY), "symbol"),
                    Arguments.of(order("C-1", "A", "S".repeat(13), Side.BUY, OrderType.LIMIT, 1, px, TimeInForce.DAY),
                            "symbol"),
                    Arguments.of(order("C-1", "A", "AAPL", null, OrderType.LIMIT, 1, px, TimeInForce.DAY), "side"),
                    Arguments.of(order("C-1", "A", "AAPL", Side.BUY, null, 1, px, TimeInForce.DAY), "order type"),
                    Arguments.of(order("C-1", "A", "AAPL", Side.BUY, OrderType.LIMIT, 1, px, null), "time in force"),
                    Arguments.of(order("C-1", "A", "AAPL", Side.BUY, OrderType.LIMIT, 0, px, TimeInForce.DAY), "quantity"),
                    Arguments.of(order("C-1", "A", "AAPL", Side.BUY, OrderType.LIMIT, -5, px, TimeInForce.DAY), "quantity"),
                    Arguments.of(order("C-1", "A", "AAPL", Side.BUY, OrderType.LIMIT, 1, 0, TimeInForce.DAY),
                            "limit order needs a positive limit price"),
                    Arguments.of(order("C-1", "A", "AAPL", Side.BUY, OrderType.LIMIT, 1, -px, TimeInForce.DAY),
                            "limit order needs a positive limit price"),
                    Arguments.of(order("C-1", "A", "AAPL", Side.BUY, OrderType.MARKET, 1, px, TimeInForce.DAY),
                            "market order must not have a limit price"));
        }

        @ParameterizedTest(name = "[{index}] {1}")
        @MethodSource("malformedOrders")
        void malformedOrderIsRejectedAndLeavesNoTrace(NewOrderRequest request, String reasonFragment) {
            assertRejected(engine.onNewOrder(request), "ValidateOrderStep", reasonFragment);
            assertNothingStoredOrSent();
        }

        @Test
        void nullRequestIsAProgrammingError() {
            assertThrows(NullPointerException.class, () -> engine.onNewOrder(null));
        }
    }

    @Nested
    @DisplayName("DuplicateOrderCheckStep rejects reused client order ids")
    class Duplicates {

        @Test
        void secondOrderWithTheSameClOrdIdIsRejected() {
            assertCompleted(engine.onNewOrder(buyLimit("C-1", 100, "100.00")));

            assertRejected(engine.onNewOrder(buyLimit("C-1", 999, "101.00")), "DuplicateOrderCheckStep",
                    "duplicate clOrdId C-1 (orderId 1)");

            assertEquals(1, engine.orderCount());
            assertEquals(1, output.sentOrders.size());
            assertEquals(100, engine.order(1).orElseThrow().quantity(), "the original order is untouched");
        }

        @Test
        void clOrdIdOfAnOrderThatFailedRoutingCannotBeReused() {
            output.failSends = true;
            engine.onNewOrder(buyLimit("C-1", 100, "100.00"));
            output.failSends = false;

            assertRejected(engine.onNewOrder(buyLimit("C-1", 100, "100.00")), "DuplicateOrderCheckStep", "C-1");
        }
    }

    @Nested
    @DisplayName("EnrichOrderStep and MarketRulesCheckStep apply reference data")
    class ReferenceData {

        @Test
        void unknownSymbolIsRejected() {
            NewOrderRequest request = NewOrderRequest.limit("C-1", "A", "MSFT", Side.BUY, 1, Price.of("400.00"));

            assertRejected(engine.onNewOrder(request), "EnrichOrderStep", "unknown symbol MSFT");
            assertNothingStoredOrSent();
        }

        @Test
        void quantityMustBeAWholeNumberOfLots() {
            NewOrderRequest oddLot = NewOrderRequest.limit("C-1", "A", "IBM", Side.BUY, 150, Price.of("150.00"));

            assertRejected(engine.onNewOrder(oddLot), "MarketRulesCheckStep",
                    "quantity 150 is not a multiple of lot size 100");
            assertNothingStoredOrSent();
            assertCompleted(engine.onNewOrder(NewOrderRequest.limit("C-2", "A", "IBM", Side.BUY, 200,
                    Price.of("150.00"))));
        }

        @Test
        void limitPriceMustBeAWholeNumberOfTicks() {
            assertRejected(engine.onNewOrder(buyLimit("C-1", 1, "190.005")), "MarketRulesCheckStep",
                    "limit price 190.0050 is not a multiple of tick size 0.0100");
            assertRejected(engine.onNewOrder(NewOrderRequest.limit("C-2", "A", "IBM", Side.BUY, 100,
                    Price.of("150.02"))), "MarketRulesCheckStep", "tick size 0.0500");
            assertNothingStoredOrSent();
        }

        @Test
        void marketOrderHasNoTickCheck() {
            assertCompleted(engine.onNewOrder(NewOrderRequest.market("C-1", "A", "IBM", Side.SELL, 100)));
        }
    }

    @Nested
    @DisplayName("RiskCheckStep caps quantity and notional")
    class Risk {

        @Test
        void quantityAboveTheLimitIsRejected() {
            assertRejected(engine.onNewOrder(buyLimit("C-1", MAX_QTY + 1, "1.00")), "RiskCheckStep",
                    "quantity 10001 exceeds max order quantity 10000");
            assertCompleted(engine.onNewOrder(buyLimit("C-2", MAX_QTY, "1.00")));  // exactly at the limit
        }

        @Test
        void limitOrderIsValuedAtItsLimitPrice() {
            // 5,000 * 200.00 = 1,000,000 (the limit); 5,000 * 200.01 is just over
            assertCompleted(engine.onNewOrder(buyLimit("C-1", 5_000, "200.00")));
            assertRejected(engine.onNewOrder(buyLimit("C-2", 5_000, "200.01")), "RiskCheckStep",
                    "notional 1000050.0000 exceeds max order notional " + Price.format(MAX_NOTIONAL));
        }

        @Test
        void marketOrderIsValuedAtTheReferencePrice() {
            // AAPL reference price 190.00: 5,263 * 190 = 999,970 (allowed); 5,264 * 190 = 1,000,160 (not)
            assertCompleted(engine.onNewOrder(NewOrderRequest.market("C-1", "A", "AAPL", Side.BUY, 5_263)));
            assertRejected(engine.onNewOrder(NewOrderRequest.market("C-2", "A", "AAPL", Side.BUY, 5_264)),
                    "RiskCheckStep", "notional 1000160.0000");
        }

        @Test
        void notionalOverflowIsRejectedNotThrown() {
            long hugeOnTickPrice = Long.MAX_VALUE / 100 * 100;

            WorkflowResult result = engine.onNewOrder(NewOrderRequest.limit("C-1", "A", "AAPL", Side.BUY, 100,
                    hugeOnTickPrice));

            assertRejected(result, "RiskCheckStep", "exceeds max order notional");
            assertNothingStoredOrSent();
        }
    }

    @Nested
    @DisplayName("PersistOrderStep and RouteOrderStep")
    class PersistAndRoute {

        @Test
        void fullOrderStoreRejectsNewOrders() {
            engine = new TradingEngine(config(2, 10), SECURITY_MASTER, output, clock);
            assertCompleted(engine.onNewOrder(buyLimit("C-1", 1, "1.00")));
            assertCompleted(engine.onNewOrder(buyLimit("C-2", 1, "1.00")));

            assertRejected(engine.onNewOrder(buyLimit("C-3", 1, "1.00")), "PersistOrderStep",
                    "order store is full (capacity 2)");
            assertEquals(2, output.sentOrders.size());
        }

        @Test
        void routingFailureFailsTheWorkflowAndMarksTheOrderRejected() {
            output.failSends = true;
            clock.advance(7);

            WorkflowResult result = engine.onNewOrder(buyLimit("C-1", 100, "100.00"));

            assertFailed(result, "RouteOrderStep", "IllegalStateException: exchange session down");
            Execution execution = engine.execution(1).orElseThrow();
            assertEquals(OrderStatus.REJECTED, execution.status());
            assertEquals(0, execution.leavesQty());
            assertTrue(execution.text().startsWith("RouteOrderStep: IllegalStateException: exchange"),
                    execution.text());
            assertEquals(T0 + 7, execution.lastUpdateTime());
            assertTrue(engine.order(1).isPresent(), "the order is kept for audit");
        }

        @Test
        void exchangeReportsForAnUnroutedOrderAreRejected() {
            output.failSends = true;
            engine.onNewOrder(buyLimit("C-1", 100, "100.00"));

            assertRejected(engine.onExecutionReport(ExecutionReport.ack(1, "E-1", "X-1")),
                    "StateTransitionCheckStep", "ACK not allowed for order 1 in status REJECTED");
            assertRejected(engine.onExecutionReport(ExecutionReport.fill(1, "E-2", 1, Price.of("100.00"))),
                    "StateTransitionCheckStep", "FILL not allowed for order 1 in status REJECTED");
        }
    }
}
