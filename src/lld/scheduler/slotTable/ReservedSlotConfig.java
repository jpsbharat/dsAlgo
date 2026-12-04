package lld.scheduler.slotTable;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

import lld.scheduler.ExpiredTaskCleaner;
import lld.scheduler.Lane;

/**
 * Configuration for {@link ReservedSlotScheduler} / {@link ReservedSlotService}.
 *
 * @param slotsPerLane           pre-allocated slots per lane. Their sum is the service capacity.
 *                               Default URGENT 3, HIGH 3, MEDIUM 2, LOW 2 = 10.
 * @param urgencyWindowMillis    a request is urgent when {@code 0 <= remaining <= window}. Default 100.
 * @param clearingIntervalMillis how often the {@link ExpiredTaskCleaner} runs. Default 10.
 * @param workStealing           if true, an idle lane worker may run requests from other lanes
 *                               (URGENT first, then HIGH, MEDIUM, LOW). Better throughput, but a
 *                               long stolen request can delay the worker's own lane, so strict
 *                               isolation is lost. Default false.
 */
public record ReservedSlotConfig(
        Map<Lane, Integer> slotsPerLane,
        long urgencyWindowMillis,
        long clearingIntervalMillis,
        boolean workStealing) {

    public ReservedSlotConfig {
        Objects.requireNonNull(slotsPerLane, "slotsPerLane");
        EnumMap<Lane, Integer> copy = new EnumMap<>(Lane.class);
        int total = 0;
        for (Lane lane : Lane.values()) {
            int n = slotsPerLane.getOrDefault(lane, 0);
            if (n < 0) {
                throw new IllegalArgumentException("slots must be >= 0 for " + lane);
            }
            copy.put(lane, n);
            total += n;
        }
        if (total == 0) {
            throw new IllegalArgumentException("at least one slot is required");
        }
        slotsPerLane = Collections.unmodifiableMap(copy);
        if (urgencyWindowMillis < 0) {
            throw new IllegalArgumentException("urgencyWindowMillis must be >= 0: " + urgencyWindowMillis);
        }
        if (clearingIntervalMillis <= 0) {
            throw new IllegalArgumentException("clearingIntervalMillis must be positive: " + clearingIntervalMillis);
        }
    }

    public static ReservedSlotConfig defaults() {
        return new ReservedSlotConfig(
                Map.of(Lane.URGENT, 3, Lane.HIGH, 3, Lane.MEDIUM, 2, Lane.LOW, 2), 100, 10, false);
    }

    public int slots(Lane lane) {
        return slotsPerLane.get(lane);
    }

    public int capacity() {
        return slotsPerLane.values().stream().mapToInt(Integer::intValue).sum();
    }

    public ReservedSlotConfig withSlotsPerLane(Map<Lane, Integer> value) {
        return new ReservedSlotConfig(value, urgencyWindowMillis, clearingIntervalMillis, workStealing);
    }

    public ReservedSlotConfig withWorkStealing(boolean value) {
        return new ReservedSlotConfig(slotsPerLane, urgencyWindowMillis, clearingIntervalMillis, value);
    }
}
