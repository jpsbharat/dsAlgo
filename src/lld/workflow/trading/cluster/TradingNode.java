package lld.workflow.trading.cluster;

import lld.workflow.trading.InputFacade;
import lld.workflow.trading.OutputFacade;
import lld.workflow.trading.TradingConfig;
import lld.workflow.trading.TradingEngine;
import lld.workflow.trading.model.CancelRequest;
import lld.workflow.trading.model.Execution;
import lld.workflow.trading.model.ExecutionReport;
import lld.workflow.trading.model.NewOrderRequest;
import lld.workflow.trading.model.Order;
import lld.workflow.trading.refdata.SecurityMaster;
import lld.workflow.trading.ring.BackoffIdleStrategy;
import lld.workflow.trading.ring.MpmcRingBuffer;
import lld.workflow.trading.ring.MpmcRingBuffer.PublishResult;
import lld.workflow.trading.store.OrderIdScheme;
import lld.workflow.trading.workflow.WorkflowResult;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * One instance of the trading system. It owns some of the cluster's partitions (per its
 * {@link PartitionMap}) and accepts any message for any partition.
 *
 * <pre>
 *   any thread ─▶ InputFacade ─▶ MpmcRingBuffer ─▶ consumer thread (p % threads) ─┬─ owner is this node ─▶ TradingEngine p
 *                                                                                 └─ else ─▶ ClusterTransport ─▶ owner
 * </pre>
 *
 * <ul>
 *   <li><b>Routing.</b> A message's partition comes from its content ({@link PartitionMap}), so an order
 *       placed on node A and cancelled on node B reach the same engine. A node whose map is out of date
 *       sends to the owner it knows of, and that node relays on; after {@value #MAX_HOPS} hops the
 *       message is rejected as "ownership changing", for the sender to retry.</li>
 *   <li><b>Ordering.</b> Messages that enter through the same node for the same partition are handled in
 *       the order they entered, even while the partition moves. When a partition's owner changes, the entry
 *       node does not send to the new owner until everything it sent to the old one has been processed; it
 *       holds later messages meanwhile. Otherwise a CANCELED could overtake a FILL still being relayed by the
 *       old owner, and the fill would be lost. Messages entering through <i>different</i> nodes have no
 *       defined order relative to each other, as in any distributed system. So a client or exchange session
 *       that sends without waiting for results should stay connected to one node.</li>
 *   <li><b>Processing.</b> As in a single process: lock-free ring, one consumer thread per group of
 *       partitions, one single-threaded {@link TradingEngine} per owned partition with off-heap state.
 *       Messages for one partition are handled in the order they entered this node's ring.</li>
 *   <li><b>Moving a partition</b> (scaling out or in), driven by {@link TradingCluster}:
 *     <ol>
 *       <li>the new owner is told the partition is incoming (queued on its ring before any map names it
 *           the owner): from then on it holds that partition's messages, in order, instead of handling
 *           them. If its consumer sees the new map before reaching that notice, it starts holding then;</li>
 *       <li>the old owner switches to the new map and queues a hand-off behind every message already
 *           queued. When its consumer reaches the hand-off, all earlier messages are done; it snapshots
 *           the engine, drops it, and sends the snapshot. Any later message for the partition is forwarded,
 *           in ring order, to the new owner;</li>
 *       <li>the new owner installs the snapshot, then handles the messages it held, in order.</li>
 *     </ol>
 *     The state exists on exactly one node at any time, so two nodes can never both process a partition.</li>
 * </ul>
 *
 * <p>Partition state ({@code engines}, {@code ownership}, {@code stashes}, {@code held}, ...) is only ever
 * touched by the partition's consumer thread, except that other threads may read {@code engines} for
 * {@link #offHeapBytes()}.
 */
public final class TradingNode implements InputFacade, AutoCloseable {

    public static final String INPUT_STEP = "InputRingBuffer";
    public static final String ROUTING_STEP = "ClusterRouting";
    public static final int MAX_HOPS = 3;

    private static final System.Logger LOG = System.getLogger(TradingNode.class.getName());
    private static final int DRAIN_BATCH = 256;
    private static final long CONTROL_RETRY_PARK_NANOS = TimeUnit.MICROSECONDS.toNanos(50);

    private enum Ownership { NOT_OWNED, INCOMING, OWNED }

    /** What travels through the ring: a request to run, or a step of a partition move. */
    private sealed interface Command permits Deliver, Prepare, HandOff, Install {
        int partition();
    }

    private record Deliver<R>(int partition, ClusterRequest<R> request, int hops, CompletableFuture<R> result)
            implements Command {

        void fail(String step, String reason) {
            request.fail(result, step, reason);
        }

        void run(TradingEngine engine) {
            result.complete(request.apply(engine));
        }

        void forward(ClusterTransport transport, String node) {
            transport.forward(node, request, hops + 1, result);
        }
    }

    private record Prepare(int partition) implements Command {
    }

    private record HandOff(int partition, String target, CompletableFuture<Void> installed) implements Command {
    }

    private record Install(int partition, TradingEngine.Snapshot snapshot, CompletableFuture<Void> installed)
            implements Command {
    }

    private final String nodeId;
    private final TradingConfig config;
    private final SecurityMaster securityMaster;
    private final OutputFacade outputFacade;
    private final Clock clock;
    private final ClusterTransport transport;
    private final int partitions;
    private final int threads;
    private final AtomicReference<PartitionMap> map;
    private final MpmcRingBuffer<Command> ring;
    private final Thread[] consumers;
    private final BackoffIdleStrategy[] idlers;
    private final AtomicReferenceArray<TradingEngine> engines;
    private final Ownership[] ownership;
    /** Per partition, while INCOMING: messages waiting for the partition's state to arrive. */
    private final ArrayDeque<Deliver<?>>[] stashes;
    /** Per partition: messages that entered here, held while the previous destination finishes. */
    private final ArrayDeque<Deliver<?>>[] held;
    /** Per partition: where this node last sent a message that entered here (a node id, possibly its own). */
    private final String[] lastDestination;
    /** Per partition: result of the last message that entered here and was sent on; null once known done. */
    private final CompletableFuture<?>[] lastPending;
    /** Per consumer thread: its partitions that have held messages. */
    private final List<Integer>[] heldPartitions;
    private final AtomicBoolean started = new AtomicBoolean();

    /**
     * @param nodeId          this node's id, as used in the partition map
     * @param config          per-partition sizing and limits; {@code config.partitions()} must equal the
     *                        map's partition count
     * @param consumerThreads consumer threads; partition {@code p} is handled by thread {@code p % consumerThreads}
     * @param initialMap      partition ownership; this node creates empty engines for the partitions it owns
     */
    @SuppressWarnings({"unchecked", "rawtypes"})  // arrays of generic types
    public TradingNode(String nodeId, TradingConfig config, int consumerThreads, PartitionMap initialMap,
                       SecurityMaster securityMaster, OutputFacade outputFacade, Clock clock,
                       ClusterTransport transport) {
        this.nodeId = Objects.requireNonNull(nodeId, "nodeId");
        this.config = Objects.requireNonNull(config, "config");
        this.securityMaster = Objects.requireNonNull(securityMaster, "securityMaster");
        this.outputFacade = Objects.requireNonNull(outputFacade, "outputFacade");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.partitions = initialMap.partitions();
        if (config.partitions() != partitions) {
            throw new IllegalArgumentException("config has " + config.partitions() + " partitions, map has "
                    + partitions);
        }
        if (consumerThreads <= 0) {
            throw new IllegalArgumentException("consumerThreads must be positive: " + consumerThreads);
        }
        this.threads = Math.min(consumerThreads, partitions);
        this.map = new AtomicReference<>(initialMap);
        this.ring = new MpmcRingBuffer<>(config.ringBufferSize(), threads);
        this.engines = new AtomicReferenceArray<>(partitions);
        this.ownership = new Ownership[partitions];
        this.stashes = new ArrayDeque[partitions];
        this.held = new ArrayDeque[partitions];
        this.lastDestination = new String[partitions];
        this.lastPending = new CompletableFuture<?>[partitions];
        for (int p = 0; p < partitions; p++) {
            boolean owned = initialMap.ownerOf(p).equals(nodeId);
            ownership[p] = owned ? Ownership.OWNED : Ownership.NOT_OWNED;
            if (owned) {
                engines.set(p, new TradingEngine(config, new OrderIdScheme(partitions, p), securityMaster,
                        outputFacade, clock));
            }
        }
        this.consumers = new Thread[threads];
        this.idlers = new BackoffIdleStrategy[threads];
        this.heldPartitions = new List[threads];
        for (int t = 0; t < threads; t++) {
            idlers[t] = new BackoffIdleStrategy();
            heldPartitions[t] = new ArrayList<>();
            int thread = t;
            consumers[t] = Thread.ofPlatform().name("trading-" + nodeId + "-" + t).daemon()
                    .unstarted(() -> runConsumer(thread));
        }
    }

    /** Starts the consumer threads. Idempotent. */
    public void start() {
        if (started.compareAndSet(false, true)) {
            for (Thread consumer : consumers) {
                consumer.start();
            }
        }
    }

    /**
     * Stops accepting messages, finishes every message already accepted, then stops. Messages held for
     * a partition that never arrived are rejected. Waits up to 10 s per consumer thread.
     */
    @Override
    public void close() {
        ring.close();
        start();
        for (BackoffIdleStrategy idler : idlers) {
            idler.wake();
        }
        try {
            for (Thread consumer : consumers) {
                consumer.join(TimeUnit.SECONDS.toMillis(10));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ------------------------------------------------------------------ InputFacade and queries

    @Override
    public CompletableFuture<WorkflowResult> onNewOrder(NewOrderRequest request) {
        return submit(new ClusterRequest.NewOrder(request));
    }

    @Override
    public CompletableFuture<WorkflowResult> onCancelRequest(CancelRequest request) {
        return submit(new ClusterRequest.Cancel(request));
    }

    @Override
    public CompletableFuture<WorkflowResult> onExecutionReport(ExecutionReport report) {
        return submit(new ClusterRequest.Report(report));
    }

    public CompletableFuture<Optional<Order>> order(long orderId) {
        return submit(new ClusterRequest.GetOrder(orderId));
    }

    public CompletableFuture<Optional<Execution>> execution(long orderId) {
        return submit(new ClusterRequest.GetExecution(orderId));
    }

    public CompletableFuture<OptionalLong> orderIdOf(String clOrdId) {
        return submit(new ClusterRequest.GetOrderId(clOrdId));
    }

    /** Orders stored across the whole cluster (every partition is asked, wherever it lives). */
    public CompletableFuture<Integer> orderCount() {
        CompletableFuture<Integer> total = CompletableFuture.completedFuture(0);
        for (int p = 0; p < partitions; p++) {
            total = total.thenCombine(submit(new ClusterRequest.CountOrders(p)), Integer::sum);
        }
        return total;
    }

    /**
     * Sends {@code request} to its partition's owner (this node or another) without blocking. It always
     * goes through this node's ring first: the partition's consumer thread decides where it goes, which
     * is what keeps this node's messages for a partition in order (see class comment).
     */
    public <R> CompletableFuture<R> submit(ClusterRequest<R> request) {
        CompletableFuture<R> result = new CompletableFuture<>();
        publish(new Deliver<>(request.partition(partitions), request, 0, result));
        return result;
    }

    /**
     * Entry point for requests relayed by other nodes (called by the transport). The request is queued
     * here even if this node does not own the partition: the consumer then relays it in ring order, which
     * keeps messages in order while a partition is moving away.
     */
    public <R> void receive(ClusterRequest<R> request, int hops, CompletableFuture<R> result) {
        publish(new Deliver<>(request.partition(partitions), request, hops, result));
    }

    // ------------------------------------------------------------------ partition moves (control plane)

    /** Adopts {@code newMap} if it is newer than the current one. Lock-free. */
    public void updateMap(PartitionMap newMap) {
        if (newMap.partitions() != partitions) {
            throw new IllegalArgumentException("map has " + newMap.partitions() + " partitions, expected " + partitions);
        }
        map.getAndUpdate(current -> newMap.epoch() > current.epoch() ? newMap : current);
    }

    /** Step 1 of a move, on the new owner: hold {@code partition}'s messages until its state arrives. */
    public void prepareIncoming(int partition) {
        publishControl(new Prepare(partition));
    }

    /**
     * Step 2 of a move, on the old owner: adopt {@code newMap}, finish the queued messages, then send the
     * partition's state to its new owner.
     *
     * @return completes once the new owner has installed the state
     */
    public CompletableFuture<Void> handOff(int partition, PartitionMap newMap) {
        String target = newMap.ownerOf(partition);
        if (target.equals(nodeId)) {
            throw new IllegalArgumentException("new map still gives partition " + partition + " to " + nodeId);
        }
        updateMap(newMap);
        CompletableFuture<Void> installed = new CompletableFuture<>();
        publishControl(new HandOff(partition, target, installed));
        return installed;
    }

    /** Step 3 of a move, on the new owner (called by the transport): install the state, then run held messages. */
    public void install(int partition, TradingEngine.Snapshot snapshot, CompletableFuture<Void> installed) {
        publishControl(new Install(partition, snapshot, installed));
    }

    // ------------------------------------------------------------------ information

    public String nodeId() {
        return nodeId;
    }

    public PartitionMap partitionMap() {
        return map.get();
    }

    public int partitions() {
        return partitions;
    }

    /** Partitions this node owns according to its current map. */
    public List<Integer> ownedPartitions() {
        return map.get().partitionsOf(nodeId);
    }

    /** Off-heap bytes reserved by the engines currently on this node. */
    public long offHeapBytes() {
        long total = 0;
        for (int p = 0; p < partitions; p++) {
            TradingEngine engine = engines.get(p);
            if (engine != null) {
                total += engine.offHeapBytes();
            }
        }
        return total;
    }

    // ------------------------------------------------------------------ internals

    private int threadOf(int partition) {
        return partition % threads;
    }

    private void publish(Deliver<?> deliver) {
        PublishResult published = ring.tryPublish(deliver);
        if (published == PublishResult.PUBLISHED) {
            idlers[threadOf(deliver.partition())].wake();
        } else {
            deliver.fail(INPUT_STEP, published == PublishResult.FULL
                    ? "input ring buffer is full (size " + ring.size() + ")"
                    : "node " + nodeId + " is closed");
        }
    }

    /**
     * Control commands must not be lost, so they retry while the ring is full. This cannot deadlock:
     * consumers never wait on anything except this, and moves run one at a time. It backs off (spin,
     * then yield, then short parks) so that on a machine with few CPUs it does not starve the consumer
     * threads that must make room.
     */
    private void publishControl(Command command) {
        for (int attempt = 0; ; attempt++) {
            PublishResult published = ring.tryPublish(command);
            if (published == PublishResult.PUBLISHED) {
                idlers[threadOf(command.partition())].wake();
                return;
            }
            if (published == PublishResult.CLOSED) {
                throw new IllegalStateException("node " + nodeId + " is closed");
            }
            if (attempt < 100) {
                Thread.onSpinWait();
            } else if (attempt < 200) {
                Thread.yield();
            } else {
                LockSupport.parkNanos(CONTROL_RETRY_PARK_NANOS);
            }
        }
    }

    private void runConsumer(int thread) {
        BackoffIdleStrategy idle = idlers[thread];
        Consumer<Command> handler = command -> {
            if (threadOf(command.partition()) == thread) {
                handle(command);
            }
        };
        while (true) {
            boolean worked = ring.drain(thread, handler, DRAIN_BATCH) > 0;
            worked |= releaseHeld(thread);
            if (worked) {
                idle.reset();
            } else if (ring.isDrained(thread)) {
                rejectWaitingMessages(thread);
                return;
            } else {
                idle.idle(() -> ring.hasAvailable(thread) || ring.isClosed() || anyHeldReady(thread));
            }
        }
    }

    private void handle(Command command) {
        int p = command.partition();
        try {
            switch (command) {
                case Deliver<?> d -> deliver(p, d);
                case Prepare c -> {
                    if (ownership[p] == Ownership.NOT_OWNED) {
                        ownership[p] = Ownership.INCOMING;
                        stashes[p] = new ArrayDeque<>();
                    }
                }
                case HandOff c -> handOff(p, c);
                case Install c -> install(p, c);
            }
        } catch (Throwable t) {
            // One bad command must not stop the partition: fail it and carry on.
            LOG.log(System.Logger.Level.WARNING, "node " + nodeId + ": command failed: " + command, t);
            switch (command) {
                case Deliver<?> d -> d.result().completeExceptionally(t);
                case HandOff c -> c.installed().completeExceptionally(t);
                case Install c -> c.installed().completeExceptionally(t);
                case Prepare c -> { }
            }
        }
    }

    private void deliver(int p, Deliver<?> d) {
        if (d.hops() > 0) {
            send(p, d, destination(p));  // relayed: its entry node already ordered it
        } else if (held[p] != null) {
            held[p].add(d);              // keep behind the messages already held
        } else if (!trySendEntered(p, d)) {
            held[p] = new ArrayDeque<>();
            held[p].add(d);
            heldPartitions[threadOf(p)].add(p);
            wakeWhenDone(p);
        }
    }

    /** This node if it owns (or is receiving) the partition, else the owner in its map. */
    private String destination(int p) {
        return ownership[p] != Ownership.NOT_OWNED ? nodeId : map.get().ownerOf(p);
    }

    /**
     * Sends a message that entered through this node, unless that would switch destination while the
     * previous destination still has unprocessed messages from this node.
     */
    private boolean trySendEntered(int p, Deliver<?> d) {
        String destination = destination(p);
        CompletableFuture<?> pending = lastPending[p];
        if (pending != null && !pending.isDone() && !destination.equals(lastDestination[p])) {
            return false;
        }
        lastDestination[p] = destination;
        boolean runsHereNow = destination.equals(nodeId) && ownership[p] == Ownership.OWNED;
        lastPending[p] = runsHereNow ? null : d.result();
        send(p, d, destination);
        return true;
    }

    private void send(int p, Deliver<?> d, String destination) {
        if (destination.equals(nodeId)) {
            switch (ownership[p]) {
                case OWNED -> runSafely(p, d);
                case INCOMING -> stashes[p].add(d);
                case NOT_OWNED -> {
                    // The map already names this node, but the Prepare for the move is still further down
                    // this ring: this consumer is behind the map. The coordinator always queues the
                    // Prepare here before publishing the map, so the partition is certainly on its way:
                    // start holding its messages now (the Prepare will then find it INCOMING).
                    ownership[p] = Ownership.INCOMING;
                    stashes[p] = new ArrayDeque<>();
                    stashes[p].add(d);
                }
            }
        } else if (d.hops() >= MAX_HOPS) {
            d.fail(ROUTING_STEP, "partition " + p + " ownership is changing; retry");
        } else {
            d.forward(transport, destination);
        }
    }

    /** Sends held messages whose turn has come. Returns true if any was sent. */
    private boolean releaseHeld(int thread) {
        List<Integer> waiting = heldPartitions[thread];
        boolean releasedAny = false;
        for (Iterator<Integer> it = waiting.iterator(); it.hasNext(); ) {
            int p = it.next();
            ArrayDeque<Deliver<?>> queue = held[p];
            boolean released = false;
            while (!queue.isEmpty() && trySendEntered(p, queue.peek())) {
                queue.poll();
                released = true;
            }
            if (queue.isEmpty()) {
                held[p] = null;
                it.remove();
            } else if (released) {
                wakeWhenDone(p);  // blocked again, on a newer pending message
            }
            releasedAny |= released;
        }
        return releasedAny;
    }

    private boolean anyHeldReady(int thread) {
        for (int p : heldPartitions[thread]) {
            CompletableFuture<?> pending = lastPending[p];
            if (pending == null || pending.isDone()) {
                return true;
            }
        }
        return false;
    }

    /** Wakes the partition's consumer once its pending message completes (non-blocking, any thread). */
    private void wakeWhenDone(int p) {
        BackoffIdleStrategy idler = idlers[threadOf(p)];
        lastPending[p].whenComplete((result, error) -> idler.wake());
    }

    private void handOff(int p, HandOff c) {
        if (ownership[p] != Ownership.OWNED) {
            throw new IllegalStateException("node " + nodeId + " does not own partition " + p);
        }
        TradingEngine.Snapshot snapshot = engines.getPlain(p).snapshot();
        engines.set(p, null);
        ownership[p] = Ownership.NOT_OWNED;  // from here on, messages for p are forwarded in ring order
        transport.transfer(c.target(), p, snapshot, c.installed());
    }

    private void install(int p, Install c) {
        if (ownership[p] != Ownership.INCOMING) {
            throw new IllegalStateException("partition " + p + " was not prepared on node " + nodeId);
        }
        engines.set(p, TradingEngine.restore(config, c.snapshot(), securityMaster, outputFacade, clock));
        ownership[p] = Ownership.OWNED;
        ArrayDeque<Deliver<?>> held = stashes[p];
        stashes[p] = null;
        for (Deliver<?> d : held) {
            runSafely(p, d);
        }
        c.installed().complete(null);
    }

    private void runSafely(int p, Deliver<?> d) {
        try {
            d.run(engines.getPlain(p));
        } catch (Throwable t) {
            LOG.log(System.Logger.Level.WARNING, "node " + nodeId + ": request failed: " + d, t);
            d.result().completeExceptionally(t);
        }
    }

    /** On close: fail messages still waiting for a partition to arrive or for their turn. */
    private void rejectWaitingMessages(int thread) {
        for (int p = 0; p < partitions; p++) {
            if (threadOf(p) != thread) {
                continue;
            }
            String arrived = "node " + nodeId + " closed before partition " + p + " arrived";
            if (stashes[p] != null) {
                stashes[p].forEach(d -> d.fail(INPUT_STEP, arrived));
                stashes[p] = null;
            }
            if (held[p] != null) {
                held[p].forEach(d -> d.fail(INPUT_STEP, "node " + nodeId + " closed"));
                held[p] = null;
            }
        }
        heldPartitions[thread].clear();
    }
}
