package lld.scheduler;

/**
 * Admission lane a request is assigned to when it is submitted. Each lane has its own reserved
 * share of the service's capacity, so no lane can take every slot. How slots are reserved is up
 * to the design: see {@link lld.scheduler.simple.SchedulerConfig} and
 * {@link lld.scheduler.slotTable.ReservedSlotConfig}.
 *
 * <p>A request is admitted to {@link #URGENT} if its remaining time
 * ({@code deadlineTimeMillis - currentTimeMillis}) is within the urgency window on arrival.
 * Otherwise it goes to the lane matching its priority. The slot stays charged to that lane until
 * the request completes or expires, even if the request becomes urgent while waiting.
 */
public enum Lane {
    URGENT,
    HIGH,
    MEDIUM,
    LOW;

    /** The lane for a non-urgent request of the given priority. */
    public static Lane of(Priority priority) {
        return switch (priority) {
            case HIGH -> HIGH;
            case MEDIUM -> MEDIUM;
            case LOW -> LOW;
        };
    }
}
