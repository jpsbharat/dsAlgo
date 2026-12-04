package lld.scheduler.simple;

import lld.scheduler.InFlightRequest;
import lld.scheduler.Request;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Single worker thread that takes requests from a {@link RequestScheduler} and runs them in
 * dispatch order. The running request keeps its capacity slot until its work finishes, so the
 * scheduler's limit covers the whole service. A request that throws is counted and logged; the
 * worker keeps going.
 *
 * <p>{@link #close()} stops the worker after the request currently running finishes. Waiting
 * requests stay in the scheduler.
 */
public final class RequestProcessor implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(RequestProcessor.class.getName());

    private final RequestScheduler scheduler;
    private final Thread worker;
    private final AtomicLong processed = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();

    public RequestProcessor(RequestScheduler scheduler) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.worker = Thread.ofPlatform().name("request-processor").daemon().unstarted(this::runLoop);
    }

    public void start() {
        worker.start();
    }

    private void runLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            InFlightRequest task;
            try {
                task = scheduler.take();
            } catch (InterruptedException e) {
                return;
            }
            try (task) { // releases the capacity slot when the work is done
                task.request().work().run();
                processed.incrementAndGet();
            } catch (RuntimeException e) {
                failed.incrementAndGet();
                LOG.log(System.Logger.Level.WARNING, "Request " + task.request().id() + " failed", e);
            }
        }
    }

    /** Number of requests that completed successfully. */
    public long processedCount() {
        return processed.get();
    }

    /** Number of requests whose work threw an exception. */
    public long failedCount() {
        return failed.get();
    }

    @Override
    public void close() throws InterruptedException {
        worker.interrupt();
        worker.join();
    }
}
