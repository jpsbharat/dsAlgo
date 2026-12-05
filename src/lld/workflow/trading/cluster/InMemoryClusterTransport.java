package lld.workflow.trading.cluster;

import lld.workflow.trading.TradingEngine;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * {@link ClusterTransport} between nodes in one JVM.
 *
 * <p>By default delivery is a direct, non-blocking call that queues the message on the target node's
 * ring buffer, so calls from one thread arrive in order. With a maximum delay, each message instead waits
 * a random time before delivery, as it would on a network. Delivery stays FIFO per target node (one
 * delivery thread per target). This exposes ordering bugs that instant delivery hides.
 *
 * <p>For fault-injection tests, {@link #stall} holds every delivery to a node (as a network stall would)
 * until {@link Stall#release()}; held deliveries then arrive in their original order.
 */
public final class InMemoryClusterTransport implements ClusterTransport, AutoCloseable {

    private final Map<String, TradingNode> nodes = new ConcurrentHashMap<>();
    private final long maxDelayNanos;
    private final Map<String, ExecutorService> links = new ConcurrentHashMap<>();
    private final Map<String, Stall> stalls = new ConcurrentHashMap<>();

    /** Instant delivery. */
    public InMemoryClusterTransport() {
        this(0);
    }

    /** Each delivery is delayed by a random 0..{@code maxDelayMicros} µs, FIFO per target node. */
    public InMemoryClusterTransport(long maxDelayMicros) {
        if (maxDelayMicros < 0) {
            throw new IllegalArgumentException("maxDelayMicros must not be negative: " + maxDelayMicros);
        }
        this.maxDelayNanos = TimeUnit.MICROSECONDS.toNanos(maxDelayMicros);
    }

    public void register(TradingNode node) {
        if (nodes.putIfAbsent(node.nodeId(), node) != null) {
            throw new IllegalArgumentException("node already registered: " + node.nodeId());
        }
    }

    public void unregister(String nodeId) {
        nodes.remove(nodeId);
    }

    @Override
    public <R> void forward(String node, ClusterRequest<R> request, int hops, CompletableFuture<R> result) {
        deliver(node, () -> {
            TradingNode target = nodes.get(node);
            if (target == null) {
                request.fail(result, TradingNode.ROUTING_STEP, "node " + node + " is unreachable");
            } else {
                target.receive(request, hops, result);
            }
        });
    }

    @Override
    public void transfer(String node, int partition, TradingEngine.Snapshot snapshot,
                         CompletableFuture<Void> installed) {
        deliver(node, () -> {
            TradingNode target = nodes.get(node);
            if (target == null) {
                installed.completeExceptionally(new IllegalStateException("node " + node + " is unreachable"));
            } else {
                target.install(partition, snapshot, installed);
            }
        });
    }

    /**
     * Holds all deliveries to {@code node} from now until the returned stall is released. Deliveries to the
     * node go through a delivery thread from then on, so they stay in order.
     */
    public Stall stall(String node) {
        Stall stall = new Stall(node);
        if (stalls.putIfAbsent(node, stall) != null) {
            throw new IllegalStateException("link to " + node + " is already stalled");
        }
        link(node).execute(() -> {
            try {
                stall.gate.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        return stall;
    }

    /** A held link; see {@link #stall}. */
    public final class Stall {
        private final String node;
        private final CountDownLatch gate = new CountDownLatch(1);
        private final AtomicInteger held = new AtomicInteger();

        private Stall(String node) {
            this.node = node;
        }

        /** Deliveries to the node queued since the stall began (delivered or not). */
        public int heldDeliveries() {
            return held.get();
        }

        /** Lets the held deliveries through, in order. */
        public void release() {
            stalls.remove(node, this);
            gate.countDown();
        }
    }

    /** Stops the delivery threads (delayed mode only). */
    @Override
    public void close() {
        links.values().forEach(ExecutorService::shutdown);
    }

    private void deliver(String node, Runnable delivery) {
        Stall stall = stalls.get(node);
        if (stall != null) {
            stall.held.incrementAndGet();
        }
        ExecutorService link = links.get(node);
        if (link == null && maxDelayNanos == 0) {
            delivery.run();
            return;
        }
        (link != null ? link : link(node)).execute(() -> {
            if (maxDelayNanos > 0) {
                LockSupport.parkNanos(ThreadLocalRandom.current().nextLong(maxDelayNanos + 1));
            }
            delivery.run();
        });
    }

    private ExecutorService link(String node) {
        return links.computeIfAbsent(node, n -> Executors.newSingleThreadExecutor(
                Thread.ofPlatform().name("link-to-" + n).daemon().factory()));
    }
}
