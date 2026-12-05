package lld.workflow.trading.cluster;

import lld.workflow.trading.OutputFacade;
import lld.workflow.trading.TradingConfig;
import lld.workflow.trading.refdata.SecurityMaster;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Coordinator of a set of {@link TradingNode}s in one JVM, connected by an {@link InMemoryClusterTransport}.
 * It owns the authoritative {@link PartitionMap} and changes it: scale out ({@link #addNode}), scale in
 * ({@link #removeNode}), or move single partitions ({@link #movePartition}).
 *
 * <p>Processing never waits for the coordinator; only partition moves go through it. Moves run one at a
 * time: starting a second admin operation while one is running fails at once with
 * {@link IllegalStateException} (no locks, no waiting). In production this role would be held by a
 * consensus service (e.g. ZooKeeper, etcd or Raft), which also provides fencing when a node is lost.
 */
public final class TradingCluster implements AutoCloseable {

    private static final long MOVE_TIMEOUT_SECONDS = 30;

    private final TradingConfig config;
    private final int threadsPerNode;
    private final SecurityMaster securityMaster;
    private final Function<String, OutputFacade> outputFacades;
    private final Clock clock;
    private final InMemoryClusterTransport transport;
    private final Map<String, TradingNode> nodes = new ConcurrentHashMap<>();
    private final AtomicBoolean adminBusy = new AtomicBoolean();
    private volatile PartitionMap map;

    /**
     * Creates and starts one node per id, with {@code config.partitions()} partitions spread over them
     * round-robin.
     *
     * @param outputFacades gives each node, by id, its way out (e.g. its exchange gateway connection)
     */
    public TradingCluster(TradingConfig config, int threadsPerNode, SecurityMaster securityMaster,
                          Function<String, OutputFacade> outputFacades, Clock clock, List<String> nodeIds) {
        this(config, threadsPerNode, securityMaster, outputFacades, clock, nodeIds, new InMemoryClusterTransport());
    }

    /** As above, over a given transport (e.g. one that simulates network delay). */
    public TradingCluster(TradingConfig config, int threadsPerNode, SecurityMaster securityMaster,
                          Function<String, OutputFacade> outputFacades, Clock clock, List<String> nodeIds,
                          InMemoryClusterTransport transport) {
        this.transport = Objects.requireNonNull(transport, "transport");
        this.config = Objects.requireNonNull(config, "config");
        this.threadsPerNode = threadsPerNode;
        this.securityMaster = Objects.requireNonNull(securityMaster, "securityMaster");
        this.outputFacades = Objects.requireNonNull(outputFacades, "outputFacades");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.map = PartitionMap.assign(config.partitions(), nodeIds);
        for (String id : nodeIds) {
            startNode(id);
        }
    }

    public TradingNode node(String nodeId) {
        TradingNode node = nodes.get(nodeId);
        if (node == null) {
            throw new IllegalArgumentException("unknown node " + nodeId);
        }
        return node;
    }

    public List<String> nodeIds() {
        return List.copyOf(nodes.keySet());
    }

    public PartitionMap partitionMap() {
        return map;
    }

    /** Moves one partition to {@code targetNode}, live. Returns once the target has taken it over. */
    public void movePartition(int partition, String targetNode) {
        admin(() -> move(partition, targetNode));
    }

    /** Scale out: starts a new node, then moves partitions to it until the cluster is balanced. */
    public void addNode(String nodeId) {
        admin(() -> {
            if (nodes.containsKey(nodeId)) {
                throw new IllegalArgumentException("node already exists: " + nodeId);
            }
            startNode(nodeId);
            rebalance(nodeIds());
        });
    }

    /** Scale in: moves all of a node's partitions to the other nodes, then stops it. */
    public void removeNode(String nodeId) {
        admin(() -> {
            TradingNode leaving = node(nodeId);
            List<String> remaining = new ArrayList<>(nodeIds());
            remaining.remove(nodeId);
            if (remaining.isEmpty()) {
                throw new IllegalStateException("cannot remove the last node");
            }
            rebalance(remaining);
            transport.unregister(nodeId);
            nodes.remove(nodeId);
            leaving.close();
        });
    }

    /** Closes every node, then the transport. */
    @Override
    public void close() {
        nodes.values().forEach(TradingNode::close);
        transport.close();
    }

    // ------------------------------------------------------------------ internals

    private void startNode(String nodeId) {
        TradingNode node = new TradingNode(nodeId, config, threadsPerNode, map, securityMaster,
                outputFacades.apply(nodeId), clock, transport);
        transport.register(node);
        nodes.put(nodeId, node);
        node.start();
    }

    private void admin(Runnable operation) {
        if (!adminBusy.compareAndSet(false, true)) {
            throw new IllegalStateException("another cluster change is in progress");
        }
        try {
            operation.run();
        } finally {
            adminBusy.set(false);
        }
    }

    /**
     * Spreads the partitions evenly over {@code members} (each gets ⌊P/N⌋ or ⌈P/N⌉), moving as few as
     * possible: partitions leave only nodes that have too many or are not members.
     */
    private void rebalance(List<String> members) {
        int partitions = map.partitions();
        Map<String, List<Integer>> owned = new LinkedHashMap<>();
        members.forEach(m -> owned.put(m, new ArrayList<>()));
        List<Integer> toPlace = new ArrayList<>();
        for (int p = 0; p < partitions; p++) {
            List<Integer> list = owned.get(map.ownerOf(p));
            (list != null ? list : toPlace).add(p);
        }
        int base = partitions / members.size();
        int withExtra = partitions % members.size();  // this many members may keep base + 1
        List<String> byLoad = new ArrayList<>(members);
        byLoad.sort(Comparator.comparingInt((String m) -> owned.get(m).size()).reversed());
        for (int i = 0; i < byLoad.size(); i++) {
            List<Integer> list = owned.get(byLoad.get(i));
            int quota = base + (i < withExtra ? 1 : 0);
            while (list.size() > quota) {
                toPlace.add(list.remove(list.size() - 1));
            }
        }
        for (int p : toPlace) {
            String target = byLoad.stream()
                    .filter(m -> owned.get(m).size() < base + (byLoad.indexOf(m) < withExtra ? 1 : 0))
                    .findFirst().orElseThrow();
            owned.get(target).add(p);
            move(p, target);
        }
    }

    /** The move protocol; see {@link TradingNode}. */
    private void move(int partition, String targetNode) {
        String sourceNode = map.ownerOf(partition);
        if (sourceNode.equals(targetNode)) {
            return;
        }
        TradingNode target = node(targetNode);
        TradingNode source = node(sourceNode);
        PartitionMap next = map.withOwner(partition, targetNode);

        target.prepareIncoming(partition);                                        // 1. target holds messages
        var installed = source.handOff(partition, next);                          // 2. source drains, hands off
        nodes.values().forEach(n -> n.updateMap(next));                          //    everyone routes to target
        map = next;
        try {
            installed.get(MOVE_TIMEOUT_SECONDS, TimeUnit.SECONDS);                // 3. target installed it
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while moving partition " + partition, e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("moving partition " + partition + " to " + targetNode + " failed", e);
        }
    }
}
