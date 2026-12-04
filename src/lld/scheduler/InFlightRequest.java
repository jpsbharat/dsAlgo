package lld.scheduler;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A request that has been dispatched and is being processed. It keeps occupying one of the
 * service's capacity slots until {@link #complete()} (or {@link #close()}) is called.
 *
 * <pre>{@code
 * try (InFlightRequest task = scheduler.take()) {
 *     task.request().work().run();
 * }   // slot released here, even if the work throws
 * }</pre>
 */
public final class InFlightRequest implements AutoCloseable {

    private final Request request;
    private final Lane lane;
    private final Runnable releaseSlot;
    private final AtomicBoolean completed = new AtomicBoolean();

    /**
     * Created by a scheduler when it dispatches a request.
     *
     * @param releaseSlot frees the request's capacity slot; invoked at most once
     */
    public InFlightRequest(Request request, Lane lane, Runnable releaseSlot) {
        this.request = java.util.Objects.requireNonNull(request, "request");
        this.lane = java.util.Objects.requireNonNull(lane, "lane");
        this.releaseSlot = java.util.Objects.requireNonNull(releaseSlot, "releaseSlot");
    }

    public Request request() {
        return request;
    }

    /** The lane whose capacity slot this request occupies. */
    public Lane lane() {
        return lane;
    }

    /** Marks processing as finished and frees the capacity slot. Safe to call more than once. */
    public void complete() {
        if (completed.compareAndSet(false, true)) {
            releaseSlot.run();
        }
    }

    public boolean isCompleted() {
        return completed.get();
    }

    @Override
    public void close() {
        complete();
    }
}
