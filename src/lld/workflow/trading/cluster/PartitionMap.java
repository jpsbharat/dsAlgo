package lld.workflow.trading.cluster;

import lld.workflow.trading.store.OrderIdScheme;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Which node owns each partition, at a given epoch. Immutable: a change produces a new map with a
 * higher epoch, so nodes can always tell which of two maps is newer.
 *
 * <p>Every message maps to a partition from its own content, the same way on every node:
 * <ul>
 *   <li>new orders and cancels: a hash of the clOrdId, so a cancel finds its order and a duplicate
 *       clOrdId is caught wherever it arrives;</li>
 *   <li>exchange reports and order queries: the order id, which encodes its partition (see {@link OrderIdScheme}).</li>
 * </ul>
 */
public final class PartitionMap {

    private final long epoch;
    private final String[] owners;

    private PartitionMap(long epoch, String[] owners) {
        this.epoch = epoch;
        this.owners = owners;
    }

    /** Spreads {@code partitions} over {@code nodes} round-robin, at epoch 1. */
    public static PartitionMap assign(int partitions, List<String> nodes) {
        if (partitions <= 0) {
            throw new IllegalArgumentException("partitions must be positive: " + partitions);
        }
        if (nodes.isEmpty() || new LinkedHashSet<>(nodes).size() != nodes.size()) {
            throw new IllegalArgumentException("need at least one node and no duplicates: " + nodes);
        }
        String[] owners = new String[partitions];
        for (int p = 0; p < partitions; p++) {
            owners[p] = Objects.requireNonNull(nodes.get(p % nodes.size()), "node id");
        }
        return new PartitionMap(1, owners);
    }

    public static PartitionMap singleNode(int partitions, String node) {
        return assign(partitions, List.of(node));
    }

    /** A copy with {@code partition} owned by {@code node}, one epoch later. */
    public PartitionMap withOwner(int partition, String node) {
        Objects.requireNonNull(node, "node");
        String[] copy = owners.clone();
        copy[checkPartition(partition)] = node;
        return new PartitionMap(epoch + 1, copy);
    }

    public long epoch() {
        return epoch;
    }

    public int partitions() {
        return owners.length;
    }

    public String ownerOf(int partition) {
        return owners[checkPartition(partition)];
    }

    public List<Integer> partitionsOf(String node) {
        List<Integer> owned = new ArrayList<>();
        for (int p = 0; p < owners.length; p++) {
            if (owners[p].equals(node)) {
                owned.add(p);
            }
        }
        return owned;
    }

    /** Nodes owning at least one partition. */
    public Set<String> nodes() {
        return new LinkedHashSet<>(Arrays.asList(owners));
    }

    /** Partition of a new order or cancel. Null or malformed ids go to partition 0, to be rejected there. */
    public static int partitionOf(String clOrdId, int partitions) {
        if (clOrdId == null) {
            return 0;
        }
        int h = clOrdId.hashCode() * 0x9E3779B9;
        return Math.floorMod(h ^ (h >>> 16), partitions);
    }

    /** Partition of an exchange report or order query. */
    public static int partitionOf(long orderId, int partitions) {
        return OrderIdScheme.partitionOf(orderId, partitions);
    }

    private int checkPartition(int partition) {
        if (partition < 0 || partition >= owners.length) {
            throw new IllegalArgumentException("partition " + partition + " of " + owners.length);
        }
        return partition;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof PartitionMap m && m.epoch == epoch && Arrays.equals(m.owners, owners);
    }

    @Override
    public int hashCode() {
        return Long.hashCode(epoch) * 31 + Arrays.hashCode(owners);
    }

    @Override
    public String toString() {
        return "PartitionMap[epoch=" + epoch + ", owners=" + Arrays.toString(owners) + "]";
    }
}
