package lld.workflow.trading;

import lld.workflow.trading.cluster.ClusterTransport;
import lld.workflow.trading.cluster.PartitionMap;
import lld.workflow.trading.cluster.TradingCluster;
import lld.workflow.trading.cluster.TradingNode;
import lld.workflow.trading.model.CancelRequest;
import lld.workflow.trading.model.Execution;
import lld.workflow.trading.model.ExecutionReport;
import lld.workflow.trading.model.NewOrderRequest;
import lld.workflow.trading.model.Order;
import lld.workflow.trading.refdata.SecurityMaster;
import lld.workflow.trading.workflow.WorkflowResult;

import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;

/**
 * The trading system in a single process: one {@link TradingNode} that owns every partition, with one
 * consumer thread per partition. For several processes, use {@link TradingCluster}.
 *
 * <pre>
 *  client threads   ─┐                                  ┌─▶ consumer 0 ─▶ TradingEngine 0 (own off-heap stores)
 *  exchange threads ─┼─▶ InputFacade ─▶ MpmcRingBuffer ─┼─▶ consumer 1 ─▶ TradingEngine 1
 *  any thread       ─┘     (CAS claim)                  └─▶ consumer N ─▶ TradingEngine N ─▶ OutputFacade
 * </pre>
 *
 * <ul>
 *   <li><b>Producers.</b> Any number of threads call the {@link InputFacade}; each call publishes with a
 *       CAS and returns a future without blocking. If the ring is full or the system is closed, the
 *       future is already complete with a REJECTED result (step {@value #INPUT_STEP}).</li>
 *   <li><b>Partitions.</b> New orders and cancels are routed by a hash of the clOrdId, exchange reports by
 *       order id (see {@link PartitionMap}).</li>
 *   <li><b>Consumers.</b> One thread per partition reads every command in ring order and runs only its
 *       own partition's, on its own {@link TradingEngine}. So messages for one order are handled in order,
 *       each engine's state has a single writer, and partitions run in parallel with no locks.</li>
 *   <li><b>Queries</b> travel through the ring too, so they see every message published before them.</li>
 * </ul>
 *
 * <p>Call {@link #start()} to start the consumers; messages published earlier wait in the ring.
 * {@link #close()} stops accepting messages, finishes everything already accepted, then stops.
 */
public final class TradingSystem implements InputFacade, AutoCloseable {

    static final String INPUT_STEP = TradingNode.INPUT_STEP;
    private static final String NODE_ID = "local";

    private final TradingNode node;

    public TradingSystem(TradingConfig config, SecurityMaster securityMaster, OutputFacade outputFacade, Clock clock) {
        int partitions = config.partitions();
        this.node = new TradingNode(NODE_ID, config, partitions, PartitionMap.singleNode(partitions, NODE_ID),
                securityMaster, outputFacade, clock, ClusterTransport.NONE);
    }

    public TradingSystem(SecurityMaster securityMaster, OutputFacade outputFacade) {
        this(TradingConfig.defaults(), securityMaster, outputFacade, Clock.systemUTC());
    }

    /** Starts the consumer threads. Idempotent. */
    public void start() {
        node.start();
    }

    /**
     * Stops accepting messages, waits (up to 10 s per partition) for everything already accepted to be
     * processed, then stops. If {@link #start()} was never called, the consumers are started to do this.
     */
    @Override
    public void close() {
        node.close();
    }

    @Override
    public CompletableFuture<WorkflowResult> onNewOrder(NewOrderRequest request) {
        return node.onNewOrder(request);
    }

    @Override
    public CompletableFuture<WorkflowResult> onCancelRequest(CancelRequest request) {
        return node.onCancelRequest(request);
    }

    @Override
    public CompletableFuture<WorkflowResult> onExecutionReport(ExecutionReport report) {
        return node.onExecutionReport(report);
    }

    public CompletableFuture<Optional<Order>> order(long orderId) {
        return node.order(orderId);
    }

    public CompletableFuture<Optional<Execution>> execution(long orderId) {
        return node.execution(orderId);
    }

    public CompletableFuture<OptionalLong> orderIdOf(String clOrdId) {
        return node.orderIdOf(clOrdId);
    }

    /** Orders stored across all partitions. */
    public CompletableFuture<Integer> orderCount() {
        return node.orderCount();
    }

    public int partitions() {
        return node.partitions();
    }

    /** Partition that handles new orders and cancels for {@code clOrdId}. */
    public int partitionOf(String clOrdId) {
        return PartitionMap.partitionOf(clOrdId, node.partitions());
    }

    public List<String> orderWorkflowSteps() {
        return TradingEngine.ORDER_STEPS;
    }

    public List<String> cancelWorkflowSteps() {
        return TradingEngine.CANCEL_STEPS;
    }

    public List<String> executionWorkflowSteps() {
        return TradingEngine.EXECUTION_STEPS;
    }

    /** Total off-heap bytes reserved by all partitions. */
    public long offHeapBytes() {
        return node.offHeapBytes();
    }
}
