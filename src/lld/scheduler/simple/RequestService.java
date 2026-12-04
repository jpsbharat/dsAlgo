package lld.scheduler.simple;

import java.time.Clock;

import lld.scheduler.DropListener;
import lld.scheduler.ExpiredTaskCleaner;
import lld.scheduler.Request;
import lld.scheduler.SubmitResult;

/**
 * Ready-to-use service: a {@link RequestScheduler}, its {@link ExpiredTaskCleaner}, and a
 * {@link RequestProcessor} worker, started and stopped together.
 *
 * <pre>{@code
 * try (RequestService service = new RequestService()) {
 *     service.start();
 *     SubmitResult r = service.submit(new Request(Priority.HIGH, System.currentTimeMillis() + 500));
 *     if (!r.accepted()) log(r.message());   // e.g. "... service is out of capacity for HIGH requests ..."
 * }
 * }</pre>
 */
public final class RequestService implements AutoCloseable {

    private final RequestScheduler scheduler;
    private final ExpiredTaskCleaner cleaner;
    private final RequestProcessor processor;

    public RequestService() {
        this(SchedulerConfig.defaults(), Clock.systemUTC(), DropListener.NO_OP);
    }

    public RequestService(SchedulerConfig config, Clock clock, DropListener dropListener) {
        this.scheduler = new RequestScheduler(config, clock, dropListener);
        this.cleaner = new ExpiredTaskCleaner(scheduler::clearExpired, config.clearingIntervalMillis());
        this.processor = new RequestProcessor(scheduler);
    }

    public void start() {
        cleaner.start();
        processor.start();
    }

    public SubmitResult submit(Request request) {
        return scheduler.submit(request);
    }

    public RequestScheduler scheduler() {
        return scheduler;
    }

    public RequestProcessor processor() {
        return processor;
    }

    /** Stops the worker (after its current request) and the cleaner. */
    @Override
    public void close() throws InterruptedException {
        try {
            processor.close();
        } finally {
            cleaner.close();
        }
    }
}
