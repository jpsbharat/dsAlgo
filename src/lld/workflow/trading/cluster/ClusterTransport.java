package lld.workflow.trading.cluster;

import lld.workflow.trading.TradingEngine;

import java.util.concurrent.CompletableFuture;

/**
 * How nodes reach each other. An implementation must deliver messages from one node to another in the
 * order they were sent (FIFO per pair of nodes), and must not block the caller: it may be called from a
 * partition's consumer thread. In production this would be e.g. Aeron or gRPC streams, with
 * the result futures completed by correlated responses; {@link InMemoryClusterTransport} connects
 * nodes in one JVM.
 */
public interface ClusterTransport {

    /** Hands {@code request} to {@code node}, which completes {@code result} once the owner has run it. */
    <R> void forward(String node, ClusterRequest<R> request, int hops, CompletableFuture<R> result);

    /** Sends a partition's state to {@code node}; {@code installed} completes once that node has taken it over. */
    void transfer(String node, int partition, TradingEngine.Snapshot snapshot, CompletableFuture<Void> installed);

    /** For a node with no peers: anything addressed elsewhere fails. */
    ClusterTransport NONE = new ClusterTransport() {
        @Override
        public <R> void forward(String node, ClusterRequest<R> request, int hops, CompletableFuture<R> result) {
            request.fail(result, TradingNode.ROUTING_STEP, "no route to node " + node);
        }

        @Override
        public void transfer(String node, int partition, TradingEngine.Snapshot snapshot,
                             CompletableFuture<Void> installed) {
            installed.completeExceptionally(new IllegalStateException("no route to node " + node));
        }
    };
}
