package lld.scheduler;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

/**
 * Scheduled clearing agent: runs a "clear expired requests" action at a fixed interval, so a
 * request whose deadline has passed is removed and reported within one interval (default 10 ms),
 * even when no other scheduler activity happens.
 *
 * <p>Design-agnostic: give it any "clear expired" action, e.g.
 * {@link lld.scheduler.simple.RequestScheduler#clearExpired()} or
 * {@link lld.scheduler.slotTable.ReservedSlotScheduler#clearExpired()}.
 */
public final class ExpiredTaskCleaner implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(ExpiredTaskCleaner.class.getName());

    private final IntSupplier clearAction;
    private final long intervalMillis;
    private final ScheduledExecutorService executor;

    public ExpiredTaskCleaner(IntSupplier clearAction, long intervalMillis) {
        if (intervalMillis <= 0) {
            throw new IllegalArgumentException("intervalMillis must be positive: " + intervalMillis);
        }
        this.clearAction = Objects.requireNonNull(clearAction, "clearAction");
        this.intervalMillis = intervalMillis;
        this.executor = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("expired-task-cleaner").daemon().factory());
    }

    public void start() {
        executor.scheduleWithFixedDelay(this::clearOnce, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
    }

    private void clearOnce() {
        try {
            clearAction.getAsInt();
        } catch (RuntimeException e) {
            // An exception escaping here would silently cancel all future runs.
            LOG.log(System.Logger.Level.WARNING, "Clearing expired requests failed", e);
        }
    }

    @Override
    public void close() throws InterruptedException {
        executor.shutdownNow();
        executor.awaitTermination(5, TimeUnit.SECONDS);
    }
}
