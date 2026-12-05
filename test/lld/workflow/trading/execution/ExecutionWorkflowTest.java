package lld.workflow.trading.execution;

import static lld.workflow.trading.TradingFixtures.SECURITY_MASTER;
import static lld.workflow.trading.TradingFixtures.T0;
import static lld.workflow.trading.TradingFixtures.assertCompleted;
import static lld.workflow.trading.TradingFixtures.assertFailed;
import static lld.workflow.trading.TradingFixtures.assertRejected;
import static lld.workflow.trading.TradingFixtures.buyLimit;
import static lld.workflow.trading.TradingFixtures.config;
import static lld.workflow.trading.TradingFixtures.fill;
import static lld.workflow.trading.TradingFixtures.sellLimit;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Stream;

import lld.workflow.trading.MutableClock;
import lld.workflow.trading.RecordingOutputFacade;
import lld.workflow.trading.TradingEngine;
import lld.workflow.trading.model.ExecType;
import lld.workflow.trading.model.Execution;
import lld.workflow.trading.model.ExecutionReport;
import lld.workflow.trading.model.NewOrderRequest;
import lld.workflow.trading.model.OrderStatus;
import lld.workflow.trading.model.Price;
import lld.workflow.trading.model.Side;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The execution workflow, driven through the {@link lld.workflow.trading.InputFacade}. Each test
 * starts with order 1: BUY 1,000 AAPL limit 190.00, routed and PENDING_NEW.
 */
class ExecutionWorkflowTest {

    private static final long BUY_ORDER = 1;

    private final MutableClock clock = new MutableClock(T0);
    private final RecordingOutputFacade output = new RecordingOutputFacade();
    private TradingEngine engine;

    @BeforeEach
    void placeBuyOrder() {
        engine = new TradingEngine(config(), SECURITY_MASTER, output, clock);
        assertCompleted(engine.onNewOrder(buyLimit("C-1", 1_000, "190.00")));
    }

    private Execution execution(long orderId) {
        return engine.execution(orderId).orElseThrow();
    }

    private void ack(long orderId) {
        assertCompleted(engine.onExecutionReport(ExecutionReport.ack(orderId, "ACK-" + orderId, "X-" + orderId)));
    }

    /** Asserts the report was rejected at {@code step} and changed nothing. */
    private void assertRejectedWithoutEffect(ExecutionReport report, String step, String reasonFragment) {
        Execution before = execution(BUY_ORDER);
        int publishedBefore = output.publishedExecutions.size();

        assertRejected(engine.onExecutionReport(report), step, reasonFragment);

        assertEquals(before, execution(BUY_ORDER), "a rejected report must not change the execution");
        assertEquals(publishedBefore, output.publishedExecutions.size(), "a rejected report is not published");
    }

    @Test
    void stepsRunInTheDocumentedOrder() {
        assertEquals(List.of("ValidateExecutionReportStep", "DuplicateExecutionCheckStep", "OrderLookupStep",
                "StateTransitionCheckStep", "FillCheckStep", "ApplyExecutionStep", "PublishExecutionStep"),
                engine.executionWorkflowSteps());
    }

    @Nested
    @DisplayName("ACK")
    class Ack {

        @Test
        void ackMakesTheOrderNewAndIsPublished() {
            clock.advance(10);

            assertCompleted(engine.onExecutionReport(ExecutionReport.ack(BUY_ORDER, "E-1", "X-123")));

            Execution e = execution(BUY_ORDER);
            assertEquals(OrderStatus.NEW, e.status());
            assertEquals("X-123", e.exchangeOrderId());
            assertEquals(1_000, e.leavesQty());
            assertEquals(T0 + 10, e.lastUpdateTime());
            assertEquals(List.of(e), output.publishedExecutions);
        }

        @Test
        void secondAckIsRejected() {
            ack(BUY_ORDER);
            assertRejectedWithoutEffect(ExecutionReport.ack(BUY_ORDER, "E-2", "X-OTHER"), "StateTransitionCheckStep",
                    "ACK not allowed for order 1 in status NEW");
        }

        @Test
        void resentAckIsRejectedAsADuplicate() {
            ack(BUY_ORDER);
            assertRejectedWithoutEffect(ExecutionReport.ack(BUY_ORDER, "ACK-1", "X-1"), "DuplicateExecutionCheckStep",
                    "duplicate execId ACK-1 (already applied to orderId 1)");
        }
    }

    @Nested
    @DisplayName("FILL")
    class Fill {

        @BeforeEach
        void ackFirst() {
            ack(BUY_ORDER);
        }

        @Test
        void partialFillsThenFullFill() {
            clock.advance(1);
            assertCompleted(engine.onExecutionReport(fill(BUY_ORDER, "F-1", 400, "189.50")));

            Execution partial = execution(BUY_ORDER);
            assertEquals(OrderStatus.PARTIALLY_FILLED, partial.status());
            assertEquals(400, partial.cumQty());
            assertEquals(600, partial.leavesQty());
            assertEquals(400, partial.lastQty());
            assertEquals(Price.of("189.50"), partial.lastPx());
            assertEquals(T0 + 1, partial.lastUpdateTime());

            clock.advance(1);
            assertCompleted(engine.onExecutionReport(fill(BUY_ORDER, "F-2", 600, "190.00")));

            Execution full = execution(BUY_ORDER);
            assertEquals(OrderStatus.FILLED, full.status());
            assertEquals(1_000, full.cumQty());
            assertEquals(0, full.leavesQty());
            assertEquals(2, full.fillCount());
            // (400 * 189.50 + 600 * 190.00) / 1000 = 189.80
            assertEquals(0, new BigDecimal("189.80").compareTo(full.avgPrice()));
            assertEquals(List.of(OrderStatus.NEW, OrderStatus.PARTIALLY_FILLED, OrderStatus.FILLED),
                    output.publishedExecutions.stream().map(Execution::status).toList(),
                    "every applied report is published");
        }

        @Test
        void overfillIsRejected() {
            assertCompleted(engine.onExecutionReport(fill(BUY_ORDER, "F-1", 700, "190.00")));
            assertRejectedWithoutEffect(fill(BUY_ORDER, "F-2", 301, "190.00"), "FillCheckStep",
                    "overfill: fill of 301 exceeds leaves 300");
        }

        @Test
        void fillAfterFilledIsRejected() {
            assertCompleted(engine.onExecutionReport(fill(BUY_ORDER, "F-1", 1_000, "190.00")));
            assertRejectedWithoutEffect(fill(BUY_ORDER, "F-2", 1, "190.00"), "StateTransitionCheckStep",
                    "FILL not allowed for order 1 in status FILLED");
        }

        @Test
        void resentFillIsNotCountedTwice() {
            assertCompleted(engine.onExecutionReport(fill(BUY_ORDER, "F-1", 100, "190.00")));
            assertRejectedWithoutEffect(fill(BUY_ORDER, "F-1", 100, "190.00"), "DuplicateExecutionCheckStep",
                    "duplicate execId F-1");
            assertEquals(100, execution(BUY_ORDER).cumQty());
        }

        @Test
        void rejectedReportDoesNotUseUpItsExecId() {
            assertRejected(engine.onExecutionReport(fill(BUY_ORDER, "F-1", 5_000, "190.00")), "FillCheckStep",
                    "overfill");

            assertCompleted(engine.onExecutionReport(fill(BUY_ORDER, "F-1", 500, "190.00")),
                    "a corrected resend with the same execId is applied");
        }

        @Test
        void buyFillMustBeAtOrBelowTheLimit() {
            assertRejectedWithoutEffect(fill(BUY_ORDER, "F-1", 1, "190.01"), "FillCheckStep",
                    "fill price 190.0100 is above buy limit 190.0000");
            assertCompleted(engine.onExecutionReport(fill(BUY_ORDER, "F-2", 1, "190.00")));
            assertCompleted(engine.onExecutionReport(fill(BUY_ORDER, "F-3", 1, "150.00")));
        }

        @Test
        void sellFillMustBeAtOrAboveTheLimit() {
            assertCompleted(engine.onNewOrder(sellLimit("C-2", 100, "190.00")));
            ack(2);

            assertRejected(engine.onExecutionReport(fill(2, "F-1", 1, "189.99")), "FillCheckStep",
                    "fill price 189.9900 is below sell limit 190.0000");
            assertCompleted(engine.onExecutionReport(fill(2, "F-2", 1, "190.00")));
            assertCompleted(engine.onExecutionReport(fill(2, "F-3", 1, "250.00")));
            assertEquals(2, execution(2).cumQty());
        }

        @Test
        void marketOrderFillsAtAnyPrice() {
            assertCompleted(engine.onNewOrder(NewOrderRequest.market("C-2", "A", "AAPL", Side.BUY, 10)));
            ack(2);

            assertCompleted(engine.onExecutionReport(fill(2, "F-1", 5, "999.99")));
            assertCompleted(engine.onExecutionReport(fill(2, "F-2", 5, "0.01")));
            assertEquals(OrderStatus.FILLED, execution(2).status());
        }

        @Test
        void execIdsAreUniqueAcrossOrders() {
            assertCompleted(engine.onNewOrder(buyLimit("C-2", 100, "190.00")));
            ack(2);
            assertCompleted(engine.onExecutionReport(fill(BUY_ORDER, "F-1", 1, "190.00")));

            assertRejected(engine.onExecutionReport(fill(2, "F-1", 1, "190.00")), "DuplicateExecutionCheckStep",
                    "already applied to orderId 1");
        }

        @Test
        void ordersAreFilledIndependently() {
            assertCompleted(engine.onNewOrder(buyLimit("C-2", 100, "190.00")));
            ack(2);

            assertCompleted(engine.onExecutionReport(fill(2, "F-1", 100, "190.00")));

            assertEquals(OrderStatus.FILLED, execution(2).status());
            assertEquals(OrderStatus.NEW, execution(BUY_ORDER).status());
        }
    }

    @Nested
    @DisplayName("Fill before ACK (the exchange's messages cross)")
    class FillBeforeAck {

        @Test
        void fillWhilePendingNewIsAppliedAndActsAsTheAck() {
            ExecutionReport fillWithExchangeId = new ExecutionReport(BUY_ORDER, "F-1", ExecType.FILL, "X-9", 100,
                    Price.of("190.00"), null);

            assertCompleted(engine.onExecutionReport(fillWithExchangeId));

            Execution e = execution(BUY_ORDER);
            assertEquals(OrderStatus.PARTIALLY_FILLED, e.status());
            assertEquals("X-9", e.exchangeOrderId());
        }

        @Test
        void lateAckAfterAFillIsRejectedAndDoesNotUndoTheFill() {
            assertCompleted(engine.onExecutionReport(fill(BUY_ORDER, "F-1", 100, "190.00")));

            assertRejectedWithoutEffect(ExecutionReport.ack(BUY_ORDER, "E-1", "X-1"), "StateTransitionCheckStep",
                    "ACK not allowed for order 1 in status PARTIALLY_FILLED");
            assertEquals(OrderStatus.PARTIALLY_FILLED, execution(BUY_ORDER).status());
        }
    }

    @Nested
    @DisplayName("Malformed reports and unknown orders")
    class Invalid {

        static Stream<Arguments> malformedReports() {
            long px = Price.of("190.00");
            return Stream.of(
                    Arguments.of(new ExecutionReport(0, "E-1", ExecType.ACK, "X", 0, 0, null), "orderId must be positive"),
                    Arguments.of(new ExecutionReport(-1, "E-1", ExecType.FILL, null, 1, px, null), "orderId must be positive"),
                    Arguments.of(new ExecutionReport(1, null, ExecType.ACK, "X", 0, 0, null), "execId"),
                    Arguments.of(new ExecutionReport(1, "", ExecType.ACK, "X", 0, 0, null), "execId"),
                    Arguments.of(new ExecutionReport(1, "E".repeat(25), ExecType.ACK, "X", 0, 0, null), "execId"),
                    Arguments.of(new ExecutionReport(1, "E-1", null, "X", 0, 0, null), "execType is required"),
                    Arguments.of(new ExecutionReport(1, "E-1", ExecType.ACK, null, 0, 0, null), "ACK needs an exchangeOrderId"),
                    Arguments.of(new ExecutionReport(1, "E-1", ExecType.ACK, "X".repeat(25), 0, 0, null), "exchangeOrderId"),
                    Arguments.of(new ExecutionReport(1, "E-1", ExecType.ACK, "X", 5, 0, null), "ACK must not carry a fill quantity or price"),
                    Arguments.of(new ExecutionReport(1, "E-1", ExecType.ACK, "X", 0, px, null), "ACK must not carry a fill quantity or price"),
                    Arguments.of(new ExecutionReport(1, "E-1", ExecType.FILL, null, 0, px, null), "fill quantity must be positive"),
                    Arguments.of(new ExecutionReport(1, "E-1", ExecType.FILL, null, -1, px, null), "fill quantity must be positive"),
                    Arguments.of(new ExecutionReport(1, "E-1", ExecType.FILL, null, 1, 0, null), "fill price must be positive"),
                    Arguments.of(new ExecutionReport(1, "E-1", ExecType.FILL, "", 1, px, null), "exchangeOrderId"),
                    Arguments.of(new ExecutionReport(1, "E-1", ExecType.REJECT, null, 1, 0, null),
                            "REJECT must not carry a fill quantity or price"),
                    Arguments.of(new ExecutionReport(1, "E-1", ExecType.CANCELED, null, 0, px, null),
                            "CANCELED must not carry a fill quantity or price"),
                    Arguments.of(new ExecutionReport(1, "E-1", ExecType.CANCEL_REJECT, null, 1, px, null),
                            "CANCEL_REJECT must not carry a fill quantity or price"));
        }

        @ParameterizedTest(name = "[{index}] {1}")
        @MethodSource("malformedReports")
        void malformedReportIsRejectedWithoutEffect(ExecutionReport report, String reasonFragment) {
            assertRejectedWithoutEffect(report, "ValidateExecutionReportStep", reasonFragment);
        }

        @Test
        void reportForAnUnknownOrderIsRejected() {
            assertRejected(engine.onExecutionReport(ExecutionReport.ack(99, "E-1", "X-1")), "OrderLookupStep",
                    "unknown orderId 99");
            assertRejected(engine.onExecutionReport(fill(2, "F-1", 1, "1.00")), "OrderLookupStep",
                    "unknown orderId 2");
        }

        @Test
        void nullReportIsAProgrammingError() {
            assertThrows(NullPointerException.class, () -> engine.onExecutionReport(null));
        }
    }

    @Nested
    @DisplayName("REJECT: the exchange refuses the new order")
    class ExchangeReject {

        @Test
        void rejectBeforeAckClosesTheOrderWithTheExchangeReason() {
            clock.advance(3);

            assertCompleted(engine.onExecutionReport(ExecutionReport.reject(BUY_ORDER, "R-1", "symbol halted")));

            Execution e = execution(BUY_ORDER);
            assertEquals(OrderStatus.REJECTED, e.status());
            assertEquals(0, e.leavesQty());
            assertEquals("symbol halted", e.text());
            assertEquals(T0 + 3, e.lastUpdateTime());
            assertEquals(List.of(e), output.publishedExecutions);
        }

        @Test
        void rejectWithoutTextGetsADefaultReason() {
            assertCompleted(engine.onExecutionReport(ExecutionReport.reject(BUY_ORDER, "R-1", null)));
            assertEquals("rejected by exchange", execution(BUY_ORDER).text());
        }

        @Test
        void rejectAfterAckIsRefused() {
            ack(BUY_ORDER);
            assertRejectedWithoutEffect(ExecutionReport.reject(BUY_ORDER, "R-1", "late"), "StateTransitionCheckStep",
                    "REJECT not allowed for order 1 in status NEW (already acknowledged)");
        }

        @Test
        void rejectAfterAFillIsRefused() {
            assertCompleted(engine.onExecutionReport(fill(BUY_ORDER, "F-1", 1, "190.00")));
            assertRejectedWithoutEffect(ExecutionReport.reject(BUY_ORDER, "R-1", "late"), "StateTransitionCheckStep",
                    "already acknowledged");
        }

        @Test
        void nothingIsAcceptedAfterAReject() {
            assertCompleted(engine.onExecutionReport(ExecutionReport.reject(BUY_ORDER, "R-1", "no")));

            assertRejectedWithoutEffect(ExecutionReport.ack(BUY_ORDER, "A-1", "X-1"), "StateTransitionCheckStep",
                    "in status REJECTED");
            assertRejectedWithoutEffect(fill(BUY_ORDER, "F-1", 1, "190.00"), "StateTransitionCheckStep",
                    "in status REJECTED");
            assertRejectedWithoutEffect(ExecutionReport.canceled(BUY_ORDER, "C-1", null), "StateTransitionCheckStep",
                    "in status REJECTED");
        }
    }

    @Nested
    @DisplayName("CANCELED without a cancel request (e.g. IOC remainder, end of day)")
    class UnsolicitedCancel {

        @Test
        void exchangeCancelsTheUnfilledRest() {
            ack(BUY_ORDER);
            assertCompleted(engine.onExecutionReport(fill(BUY_ORDER, "F-1", 300, "190.00")));

            assertCompleted(engine.onExecutionReport(ExecutionReport.canceled(BUY_ORDER, "C-1", "IOC remainder")));

            Execution e = execution(BUY_ORDER);
            assertEquals(OrderStatus.CANCELED, e.status());
            assertEquals(300, e.cumQty(), "fills before the cancel are kept");
            assertEquals(0, e.leavesQty());
            assertEquals("IOC remainder", e.text());
            assertEquals(OrderStatus.CANCELED, output.publishedExecutions.get(2).status());
        }

        @Test
        void exchangeMayCancelBeforeTheAck() {
            assertCompleted(engine.onExecutionReport(ExecutionReport.canceled(BUY_ORDER, "C-1", null)));
            assertEquals(OrderStatus.CANCELED, execution(BUY_ORDER).status());
            assertEquals("canceled by exchange", execution(BUY_ORDER).text());
        }

        @Test
        void nothingIsAcceptedAfterACancel() {
            ack(BUY_ORDER);
            assertCompleted(engine.onExecutionReport(ExecutionReport.canceled(BUY_ORDER, "C-1", null)));

            assertRejectedWithoutEffect(fill(BUY_ORDER, "F-1", 1, "190.00"), "StateTransitionCheckStep",
                    "FILL not allowed for order 1 in status CANCELED");
            assertRejectedWithoutEffect(ExecutionReport.canceled(BUY_ORDER, "C-2", null), "StateTransitionCheckStep",
                    "in status CANCELED");
        }

        @Test
        void cancelRejectWithoutAPendingCancelIsRefused() {
            ack(BUY_ORDER);
            assertRejectedWithoutEffect(ExecutionReport.cancelReject(BUY_ORDER, "CR-1", "?"), "StateTransitionCheckStep",
                    "CANCEL_REJECT not allowed for order 1 in status NEW (no cancel pending)");
        }
    }

    @Nested
    @DisplayName("Failures after the report is applied")
    class Failures {

        @Test
        void publishFailureKeepsTheAppliedFillAndBlocksItsResend() {
            ack(BUY_ORDER);
            output.failPublishes = true;

            assertFailed(engine.onExecutionReport(fill(BUY_ORDER, "F-1", 100, "190.00")), "PublishExecutionStep",
                    "drop-copy feed down");
            assertEquals(100, execution(BUY_ORDER).cumQty(), "the store is the record of truth");

            output.failPublishes = false;
            assertRejected(engine.onExecutionReport(fill(BUY_ORDER, "F-1", 100, "190.00")),
                    "DuplicateExecutionCheckStep", "F-1");
            assertEquals(100, execution(BUY_ORDER).cumQty(), "the resend is not counted twice");
        }

        @Test
        void fullExecIdIndexRejectsReportsWithoutApplyingThem() {
            engine = new TradingEngine(config(10, 2), SECURITY_MASTER, output, clock);
            engine.onNewOrder(buyLimit("C-1", 1_000, "190.00"));
            ack(BUY_ORDER);
            assertCompleted(engine.onExecutionReport(fill(BUY_ORDER, "F-1", 1, "190.00")));

            assertRejectedWithoutEffect(fill(BUY_ORDER, "F-2", 1, "190.00"), "ApplyExecutionStep",
                    "execId index is full (capacity 2)");
        }
    }

    @Test
    void everyAcceptedOrderHasExactlyOneExecution() {
        assertCompleted(engine.onNewOrder(buyLimit("C-2", 10, "190.00")));
        assertCompleted(engine.onNewOrder(sellLimit("C-3", 10, "190.00")));

        for (long id = 1; id <= engine.orderCount(); id++) {
            assertEquals(id, execution(id).orderId());
            assertEquals(engine.order(id).orElseThrow().quantity(), execution(id).orderQty());
        }
        assertTrue(engine.execution(engine.orderCount() + 1).isEmpty());
    }
}
