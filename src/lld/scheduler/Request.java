package lld.scheduler;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A unit of work submitted to a scheduler ({@link lld.scheduler.simple} or {@link lld.scheduler.slotTable}).
 *
 * @param id                 identifier used for tracing / drop reporting
 * @param priority           priority of the request
 * @param deadlineTimeMillis absolute deadline in epoch millis (same time base as the scheduler's clock),
 *                           or {@link #NO_DEADLINE} if the request has no deadline
 * @param work               the action to run when the request is processed
 */
public record Request(String id, Priority priority, long deadlineTimeMillis, Runnable work) {

    /** Sentinel for requests that have no deadline: they never become urgent and never expire. */
    public static final long NO_DEADLINE = Long.MAX_VALUE;

    private static final AtomicLong ID_SEQUENCE = new AtomicLong();
    private static final Runnable NO_OP = () -> { };

    public Request {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(priority, "priority");
        Objects.requireNonNull(work, "work");
    }

    /** Creates a request matching the problem spec: {@code Request(priority, deadlineTimeMillis)}. */
    public Request(Priority priority, long deadlineTimeMillis) {
        this("req-" + ID_SEQUENCE.incrementAndGet(), priority, deadlineTimeMillis, NO_OP);
    }

    public Request(String id, Priority priority, long deadlineTimeMillis) {
        this(id, priority, deadlineTimeMillis, NO_OP);
    }

    public boolean hasDeadline() {
        return deadlineTimeMillis != NO_DEADLINE;
    }
}
