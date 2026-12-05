package lld.workflow.trading;

import lld.workflow.trading.model.Price;

/**
 * Sizing and risk limits of a {@link TradingSystem}. Capacities are per partition.
 *
 * @param orderCapacity    maximum orders each partition holds in its off-heap stores (one trading day)
 * @param execIdCapacity   maximum exchange report ids each partition remembers for duplicate detection
 * @param maxOrderQty      largest quantity a single order may have
 * @param maxOrderNotional largest fixed-point notional ({@code qty * price}, see {@link Price}) of a single order
 * @param partitions       number of partitions, each with its own consumer thread and stores
 * @param ringBufferSize   slots in the input ring buffer; a power of two
 */
public record TradingConfig(int orderCapacity, int execIdCapacity, long maxOrderQty, long maxOrderNotional,
                            int partitions, int ringBufferSize) {

    public TradingConfig {
        requirePositive(orderCapacity, "orderCapacity");
        requirePositive(execIdCapacity, "execIdCapacity");
        requirePositive(maxOrderQty, "maxOrderQty");
        requirePositive(maxOrderNotional, "maxOrderNotional");
        requirePositive(partitions, "partitions");
        if (ringBufferSize < 2 || Integer.bitCount(ringBufferSize) != 1) {
            throw new IllegalArgumentException("ringBufferSize must be a power of two >= 2: " + ringBufferSize);
        }
    }

    /**
     * 4 partitions, each holding 25k orders and 250k report ids (100k orders and 1M reports in total);
     * 1M shares and 10M notional per order; a 16k-slot ring buffer.
     */
    public static TradingConfig defaults() {
        return new TradingConfig(25_000, 250_000, 1_000_000L, Price.of("10000000"), 4, 16_384);
    }

    private static void requirePositive(long value, String field) {
        if (value <= 0) {
            throw new IllegalArgumentException(field + " must be positive: " + value);
        }
    }
}
