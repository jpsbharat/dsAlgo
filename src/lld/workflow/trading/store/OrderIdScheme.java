package lld.workflow.trading.store;

/**
 * How order ids are spread across partitions: partition {@code p} of {@code n} owns ids
 * {@code p+1, p+1+n, p+1+2n, ...}, i.e. {@code orderId = slot * n + p + 1}. The partition of any order id
 * can then be worked out from the id alone, and with one partition the ids are simply 1, 2, 3, ...
 *
 * @param partitions total number of partitions
 * @param partition  this partition, {@code 0 <= partition < partitions}
 */
public record OrderIdScheme(int partitions, int partition) {

    public static final OrderIdScheme SINGLE = new OrderIdScheme(1, 0);

    public OrderIdScheme {
        if (partitions <= 0 || partition < 0 || partition >= partitions) {
            throw new IllegalArgumentException("invalid partition " + partition + " of " + partitions);
        }
    }

    /** Partition owning {@code orderId}; ids that cannot exist ({@code <= 0}) map to partition 0. */
    public static int partitionOf(long orderId, int partitions) {
        return orderId <= 0 ? 0 : (int) ((orderId - 1) % partitions);
    }

    public long orderId(int slot) {
        return (long) slot * partitions + partition + 1;
    }

    /** Slot of {@code orderId} in this partition, or {@code -1} if the id belongs elsewhere or cannot exist. */
    public long slotOf(long orderId) {
        if (orderId <= 0 || partitionOf(orderId, partitions) != partition) {
            return -1;
        }
        return (orderId - 1) / partitions;
    }
}
