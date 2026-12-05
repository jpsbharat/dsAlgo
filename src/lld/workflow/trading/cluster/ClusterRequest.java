package lld.workflow.trading.cluster;

import lld.workflow.trading.TradingEngine;
import lld.workflow.trading.model.CancelRequest;
import lld.workflow.trading.model.Execution;
import lld.workflow.trading.model.ExecutionReport;
import lld.workflow.trading.model.NewOrderRequest;
import lld.workflow.trading.model.Order;
import lld.workflow.trading.workflow.WorkflowResult;

import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;

/**
 * A message that can be sent to whichever node owns its partition: the three workflow inputs, plus
 * queries. Plain data, so in a real deployment it can be serialised onto the network.
 *
 * @param <R> result type
 */
public sealed interface ClusterRequest<R> {

    /** The partition this request belongs to, out of {@code partitions}. */
    int partition(int partitions);

    /** Runs the request on the owning partition's engine (on that partition's consumer thread). */
    R apply(TradingEngine engine);

    /** Completes {@code result} for a request that could not be delivered. */
    void fail(CompletableFuture<R> result, String step, String reason);

    /** Requests that run a workflow: an undeliverable one completes with a REJECTED result. */
    sealed interface WorkflowRequest extends ClusterRequest<WorkflowResult> {

        String workflow();

        @Override
        default void fail(CompletableFuture<WorkflowResult> result, String step, String reason) {
            result.complete(WorkflowResult.rejected(workflow(), step, reason));
        }
    }

    /** Read-only queries: an undeliverable one completes exceptionally. */
    sealed interface Query<R> extends ClusterRequest<R> {

        @Override
        default void fail(CompletableFuture<R> result, String step, String reason) {
            result.completeExceptionally(new RejectedExecutionException(step + ": " + reason));
        }
    }

    record NewOrder(NewOrderRequest request) implements WorkflowRequest {
        public NewOrder {
            Objects.requireNonNull(request, "request");
        }

        public int partition(int partitions) {
            return PartitionMap.partitionOf(request.clOrdId(), partitions);
        }

        public WorkflowResult apply(TradingEngine engine) {
            return engine.onNewOrder(request);
        }

        public String workflow() {
            return "order";
        }
    }

    record Cancel(CancelRequest request) implements WorkflowRequest {
        public Cancel {
            Objects.requireNonNull(request, "request");
        }

        public int partition(int partitions) {
            return PartitionMap.partitionOf(request.clOrdId(), partitions);
        }

        public WorkflowResult apply(TradingEngine engine) {
            return engine.onCancelRequest(request);
        }

        public String workflow() {
            return "cancel";
        }
    }

    record Report(ExecutionReport report) implements WorkflowRequest {
        public Report {
            Objects.requireNonNull(report, "report");
        }

        public int partition(int partitions) {
            return PartitionMap.partitionOf(report.orderId(), partitions);
        }

        public WorkflowResult apply(TradingEngine engine) {
            return engine.onExecutionReport(report);
        }

        public String workflow() {
            return "execution";
        }
    }

    record GetOrder(long orderId) implements Query<Optional<Order>> {
        public int partition(int partitions) {
            return PartitionMap.partitionOf(orderId, partitions);
        }

        public Optional<Order> apply(TradingEngine engine) {
            return engine.order(orderId);
        }
    }

    record GetExecution(long orderId) implements Query<Optional<Execution>> {
        public int partition(int partitions) {
            return PartitionMap.partitionOf(orderId, partitions);
        }

        public Optional<Execution> apply(TradingEngine engine) {
            return engine.execution(orderId);
        }
    }

    record GetOrderId(String clOrdId) implements Query<OptionalLong> {
        public int partition(int partitions) {
            return PartitionMap.partitionOf(clOrdId, partitions);
        }

        public OptionalLong apply(TradingEngine engine) {
            return engine.orderIdOf(clOrdId);
        }
    }

    /** Orders stored in one partition. */
    record CountOrders(int partition) implements Query<Integer> {
        public int partition(int partitions) {
            return partition;
        }

        public Integer apply(TradingEngine engine) {
            return engine.orderCount();
        }
    }
}
