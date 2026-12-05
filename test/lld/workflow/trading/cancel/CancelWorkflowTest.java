package lld.workflow.trading.cancel;

import static lld.workflow.trading.TradingFixtures.SECURITY_MASTER;
import static lld.workflow.trading.TradingFixtures.T0;
import static lld.workflow.trading.TradingFixtures.assertCompleted;
import static lld.workflow.trading.TradingFixtures.assertFailed;
import static lld.workflow.trading.TradingFixtures.assertRejected;
import static lld.workflow.trading.TradingFixtures.buyLimit;
import static lld.workflow.trading.TradingFixtures.config;
import static lld.workflow.trading.TradingFixtures.fill;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import lld.workflow.trading.MutableClock;
import lld.workflow.trading.RecordingOutputFacade;
import lld.workflow.trading.TradingEngine;
import lld.workflow.trading.model.CancelRequest;
import lld.workflow.trading.model.Execution;
import lld.workflow.trading.model.ExecutionReport;
import lld.workflow.trading.model.OrderStatus;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Client cancel requests and the exchange's answers to them, on a single {@link TradingEngine}.
 * Each test starts with order 1 (clOrdId C-1): BUY 1,000 AAPL limit 190.00, routed and PENDING_NEW.
 */
class CancelWorkflowTest {

    private static final long ORDER = 1;
    private static final CancelRequest CANCEL = new CancelRequest("C-1");

    private final MutableClock clock = new MutableClock(T0);
    private final RecordingOutputFacade output = new RecordingOutputFacade();
    private final TradingEngine engine = new TradingEngine(config(), SECURITY_MASTER, output, clock);

    @BeforeEach
    void placeOrder() {
        assertCompleted(engine.onNewOrder(buyLimit("C-1", 1_000, "190.00")));
    }

    private Execution execution() {
        return engine.execution(ORDER).orElseThrow();
    }

    private OrderStatus status() {
        return execution().status();
    }

    private void report(ExecutionReport report) {
        assertCompleted(engine.onExecutionReport(report));
    }

    private void ack() {
        report(ExecutionReport.ack(ORDER, "A-1", "X-1"));
    }

    @Test
    void stepsRunInTheDocumentedOrder() {
        assertEquals(List.of("ValidateCancelStep", "CancelLookupStep", "CancelableCheckStep", "MarkCancelPendingStep",
                "RouteCancelStep"), engine.cancelWorkflowSteps());
    }

    @Nested
    @DisplayName("Cancel request, then the exchange confirms it")
    class Confirmed {

        @Test
        void cancelOfAWorkingOrder() {
            ack();
            clock.advance(5);

            assertCompleted(engine.onCancelRequest(CANCEL));

            assertEquals(OrderStatus.PENDING_CANCEL, status());
            assertEquals(T0 + 5, execution().lastUpdateTime());
            assertEquals(List.of(engine.order(ORDER).orElseThrow()), output.sentCancels, "cancel sent once");

            report(ExecutionReport.canceled(ORDER, "C-1", null));

            Execution e = execution();
            assertEquals(OrderStatus.CANCELED, e.status());
            assertEquals(0, e.leavesQty());
            assertEquals(OrderStatus.CANCELED, output.publishedExecutions.get(output.publishedExecutions.size() - 1)
                    .status());
        }

        @Test
        void cancelOfAPartiallyFilledOrderKeepsItsFills() {
            ack();
            report(fill(ORDER, "F-1", 400, "190.00"));

            assertCompleted(engine.onCancelRequest(CANCEL));
            assertEquals(OrderStatus.PENDING_CANCEL, status());
            assertEquals(400, execution().cumQty());

            report(ExecutionReport.canceled(ORDER, "C-1", "user requested"));
            assertEquals(OrderStatus.CANCELED, status());
            assertEquals(400, execution().cumQty());
            assertEquals("user requested", execution().text());
        }

        @Test
        void cancelBeforeTheAckThenAckThenCanceled() {
            assertCompleted(engine.onCancelRequest(CANCEL));
            assertEquals(OrderStatus.PENDING_CANCEL, status());

            report(ExecutionReport.ack(ORDER, "A-1", "X-1"));
            assertEquals(OrderStatus.PENDING_CANCEL, status(), "the ACK does not end the pending cancel");
            assertEquals("X-1", execution().exchangeOrderId());

            report(ExecutionReport.canceled(ORDER, "C-1", null));
            assertEquals(OrderStatus.CANCELED, status());
        }

        @Test
        void cancelBeforeTheAckThenTheExchangeRejectsTheOrder() {
            assertCompleted(engine.onCancelRequest(CANCEL));

            report(ExecutionReport.reject(ORDER, "R-1", "unknown account"));

            assertEquals(OrderStatus.REJECTED, status());
            assertEquals("unknown account", execution().text());
        }

        @Test
        void exchangeConfirmingTheCancelFromInsideSendCancelStillFindsItPending() {
            ack();
            output.onCancel = order -> report(ExecutionReport.canceled(order.orderId(), "C-1", null));

            assertCompleted(engine.onCancelRequest(CANCEL));

            assertEquals(OrderStatus.CANCELED, status());
        }
    }

    @Nested
    @DisplayName("Cancel request, then the exchange refuses it")
    class Refused {

        @Test
        void cancelRejectReturnsAWorkingOrderToNew() {
            ack();
            engine.onCancelRequest(CANCEL);

            report(ExecutionReport.cancelReject(ORDER, "CR-1", "order locked"));

            assertEquals(OrderStatus.NEW, status());
            assertEquals("order locked", execution().text());
            assertEquals(1_000, execution().leavesQty());
        }

        @Test
        void cancelRejectReturnsAPartiallyFilledOrderToPartiallyFilled() {
            ack();
            report(fill(ORDER, "F-1", 100, "190.00"));
            engine.onCancelRequest(CANCEL);

            report(ExecutionReport.cancelReject(ORDER, "CR-1", null));

            assertEquals(OrderStatus.PARTIALLY_FILLED, status());
            assertEquals("cancel rejected by exchange", execution().text());
        }

        @Test
        void cancelRejectBeforeTheAckReturnsToPendingNew() {
            engine.onCancelRequest(CANCEL);

            report(ExecutionReport.cancelReject(ORDER, "CR-1", "too early"));

            assertEquals(OrderStatus.PENDING_NEW, status());
        }

        @Test
        void orderCanBeCancelledAgainAfterARefusal() {
            ack();
            engine.onCancelRequest(CANCEL);
            report(ExecutionReport.cancelReject(ORDER, "CR-1", null));

            assertCompleted(engine.onCancelRequest(CANCEL));

            assertEquals(OrderStatus.PENDING_CANCEL, status());
            assertEquals(2, output.sentCancels.size());
        }
    }

    @Nested
    @DisplayName("Fills racing with a pending cancel")
    class FillsWhilePending {

        @BeforeEach
        void ackAndRequestCancel() {
            ack();
            assertCompleted(engine.onCancelRequest(CANCEL));
        }

        @Test
        void partialFillIsAppliedAndTheCancelStaysPending() {
            report(fill(ORDER, "F-1", 300, "190.00"));

            assertEquals(OrderStatus.PENDING_CANCEL, status());
            assertEquals(300, execution().cumQty());
            assertEquals(700, execution().leavesQty());
        }

        @Test
        void fullFillWinsAndTheLateCancelAnswersAreRefused() {
            report(fill(ORDER, "F-1", 1_000, "190.00"));
            assertEquals(OrderStatus.FILLED, status());

            assertRejected(engine.onExecutionReport(ExecutionReport.cancelReject(ORDER, "CR-1", "too late")),
                    "StateTransitionCheckStep", "in status FILLED");
            assertRejected(engine.onExecutionReport(ExecutionReport.canceled(ORDER, "C-1", null)),
                    "StateTransitionCheckStep", "in status FILLED");
            assertEquals(OrderStatus.FILLED, status());
            assertEquals(1_000, execution().cumQty());
        }
    }

    @Nested
    @DisplayName("Cancel requests that are refused")
    class Refusals {

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = {" ", "CCCCCCCCCCCCCCCCCCCCC", "C-é"})
        void malformedClOrdId(String clOrdId) {
            assertRejected(engine.onCancelRequest(new CancelRequest(clOrdId)), "ValidateCancelStep", "clOrdId");
            assertTrue(output.sentCancels.isEmpty());
        }

        @Test
        void unknownClOrdId() {
            assertRejected(engine.onCancelRequest(new CancelRequest("C-9")), "CancelLookupStep", "unknown clOrdId C-9");
        }

        @Test
        void secondCancelWhileOneIsPending() {
            engine.onCancelRequest(CANCEL);

            assertRejected(engine.onCancelRequest(CANCEL), "CancelableCheckStep",
                    "order 1 already has a cancel pending");
            assertEquals(1, output.sentCancels.size());
        }

        @Test
        void cancelOfAFilledOrder() {
            report(fill(ORDER, "F-1", 1_000, "190.00"));
            assertRejected(engine.onCancelRequest(CANCEL), "CancelableCheckStep", "order 1 is FILLED: too late to cancel");
        }

        @Test
        void cancelOfACanceledOrder() {
            report(ExecutionReport.canceled(ORDER, "C-1", null));
            assertRejected(engine.onCancelRequest(CANCEL), "CancelableCheckStep", "is CANCELED");
        }

        @Test
        void cancelOfARejectedOrder() {
            report(ExecutionReport.reject(ORDER, "R-1", null));
            assertRejected(engine.onCancelRequest(CANCEL), "CancelableCheckStep", "is REJECTED");
            assertTrue(output.sentCancels.isEmpty());
        }

        @Test
        void nullRequestIsAProgrammingError() {
            assertThrows(NullPointerException.class, () -> engine.onCancelRequest(null));
        }
    }

    @Nested
    @DisplayName("Cancel that cannot be sent")
    class RoutingFailure {

        @Test
        void failedSendUndoesThePendingCancel() {
            ack();
            report(fill(ORDER, "F-1", 100, "190.00"));
            output.failCancels = true;

            assertFailed(engine.onCancelRequest(CANCEL), "RouteCancelStep", "cancel channel down");

            assertEquals(OrderStatus.PARTIALLY_FILLED, status(), "back to the status before the cancel");
            assertTrue(execution().text().startsWith("cancel not sent: RouteCancelStep"), execution().text());
        }

        @Test
        void cancelCanBeRetriedOnceTheChannelIsBack() {
            ack();
            output.failCancels = true;
            engine.onCancelRequest(CANCEL);
            output.failCancels = false;

            assertCompleted(engine.onCancelRequest(CANCEL));
            assertEquals(OrderStatus.PENDING_CANCEL, status());
        }
    }
}
