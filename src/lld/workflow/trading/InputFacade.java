package lld.workflow.trading;

import lld.workflow.trading.model.CancelRequest;
import lld.workflow.trading.model.ExecutionReport;
import lld.workflow.trading.model.NewOrderRequest;
import lld.workflow.trading.workflow.WorkflowResult;

import java.util.concurrent.CompletableFuture;

/**
 * The single way into the trading system. Safe to call from any number of threads at once.
 *
 * <p>Each call queues the message and returns at once, without blocking. The future completes once
 * the message's workflow has run, saying whether it completed, was rejected (by which step and why),
 * or failed. If the message cannot be queued (input buffer full, or system closed), the future is
 * already complete with a REJECTED result.
 *
 * <p>Messages about the same order are processed in the order they were queued.
 */
public interface InputFacade {

    /** Receives a new order from a client and runs the order workflow on it. */
    CompletableFuture<WorkflowResult> onNewOrder(NewOrderRequest request);

    /** Receives a client's cancel request and runs the cancel workflow on it. */
    CompletableFuture<WorkflowResult> onCancelRequest(CancelRequest request);

    /** Receives an exchange report (ACK, FILL, REJECT, CANCELED, CANCEL_REJECT) and runs the execution workflow. */
    CompletableFuture<WorkflowResult> onExecutionReport(ExecutionReport report);
}
