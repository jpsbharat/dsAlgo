package lld.scheduler.simple;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;

import lld.scheduler.ExpiredTaskCleaner;
import lld.scheduler.Lane;

/**
 * Tuning knobs for {@link RequestScheduler}. {@link #defaults()} gives the values described below;
 * use the {@code with...} methods to override individual settings.
 *
 * @param capacity               max tasks in the service (waiting + in progress). Default 10.
 * @param urgencyWindowMillis    a request is urgent when {@code 0 <= remaining <= window}. Default 100.
 * @param reservedSlots          slots guaranteed to each lane. The rest of the capacity is a shared
 *                               pool any lane may borrow from. Default URGENT 2, HIGH 2, MEDIUM 2,
 *                               LOW 1, which leaves 3 shared. So one lane can hold at most 5 (LOW 4).
 * @param urgentBurstLimit       max urgent dispatches in a row while a non-urgent request is waiting.
 *                               After that, one non-urgent request goes. Default 3.
 * @param agingStepMillis        a waiting non-urgent request moves up one priority level per step
 *                               waited (LOW reaches HIGH level after 2 steps). Default 200.
 * @param clearingIntervalMillis how often the {@link ExpiredTaskCleaner} clears expired tasks. Default 10.
 */
public record SchedulerConfig(
        int capacity,
        long urgencyWindowMillis,
        Map<Lane, Integer> reservedSlots,
        int urgentBurstLimit,
        long agingStepMillis,
        long clearingIntervalMillis) {

    public SchedulerConfig {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive: " + capacity);
        }
        if (urgencyWindowMillis < 0) {
            throw new IllegalArgumentException("urgencyWindowMillis must be >= 0: " + urgencyWindowMillis);
        }
        Objects.requireNonNull(reservedSlots, "reservedSlots");
        EnumMap<Lane, Integer> copy = new EnumMap<>(Lane.class);
        int totalReserved = 0;
        for (Lane lane : Lane.values()) {
            int reserved = reservedSlots.getOrDefault(lane, 0);
            if (reserved < 0) {
                throw new IllegalArgumentException("reserved slots must be >= 0 for " + lane);
            }
            copy.put(lane, reserved);
            totalReserved += reserved;
        }
        if (totalReserved > capacity) {
            throw new IllegalArgumentException(
                    "reserved slots (" + totalReserved + ") exceed capacity (" + capacity + ")");
        }
        reservedSlots = Collections.unmodifiableMap(copy);
        if (urgentBurstLimit < 1) {
            throw new IllegalArgumentException("urgentBurstLimit must be >= 1: " + urgentBurstLimit);
        }
        if (agingStepMillis <= 0) {
            throw new IllegalArgumentException("agingStepMillis must be positive: " + agingStepMillis);
        }
        if (clearingIntervalMillis <= 0) {
            throw new IllegalArgumentException("clearingIntervalMillis must be positive: " + clearingIntervalMillis);
        }
    }

    public static SchedulerConfig defaults() {
        return new SchedulerConfig(
                10,
                100,
                Map.of(Lane.URGENT, 2, Lane.HIGH, 2, Lane.MEDIUM, 2, Lane.LOW, 1),
                3,
                200,
                10);
    }

    public int reserved(Lane lane) {
        return reservedSlots.get(lane);
    }

    /** Slots not reserved by any lane, available to whichever lane needs them first. */
    public int sharedSlots() {
        return capacity - reservedSlots.values().stream().mapToInt(Integer::intValue).sum();
    }

    /** Most slots a single lane can ever hold: its reservation plus the whole shared pool. */
    public int maxSlots(Lane lane) {
        return reserved(lane) + sharedSlots();
    }

    public SchedulerConfig withCapacity(int value) {
        return new SchedulerConfig(value, urgencyWindowMillis, reservedSlots, urgentBurstLimit, agingStepMillis, clearingIntervalMillis);
    }

    public SchedulerConfig withReservedSlots(Map<Lane, Integer> value) {
        return new SchedulerConfig(capacity, urgencyWindowMillis, value, urgentBurstLimit, agingStepMillis, clearingIntervalMillis);
    }

    public SchedulerConfig withUrgentBurstLimit(int value) {
        return new SchedulerConfig(capacity, urgencyWindowMillis, reservedSlots, value, agingStepMillis, clearingIntervalMillis);
    }

    public SchedulerConfig withAgingStepMillis(long value) {
        return new SchedulerConfig(capacity, urgencyWindowMillis, reservedSlots, urgentBurstLimit, value, clearingIntervalMillis);
    }

    public SchedulerConfig withClearingIntervalMillis(long value) {
        return new SchedulerConfig(capacity, urgencyWindowMillis, reservedSlots, urgentBurstLimit, agingStepMillis, value);
    }
}
