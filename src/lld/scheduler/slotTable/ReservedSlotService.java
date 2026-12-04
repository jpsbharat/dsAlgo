package lld.scheduler.slotTable;

import java.time.Clock;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

import lld.scheduler.DropListener;
import lld.scheduler.ExpiredTaskCleaner;
import lld.scheduler.InFlightRequest;
import lld.scheduler.Lane;
import lld.scheduler.Request;
import lld.scheduler.SubmitResult;

/**
 * {@link ReservedSlotScheduler} plus <b>one dedicated consumer thread per lane</b> and the
 * {@link ExpiredTaskCleaner}.
 *
 * <p>Because every lane has its own reserved slots <i>and</i> its own consumer, no lane can be
 * starved by another, at admission or at dispatch. No burst limit or aging is needed. The price:
 * <ul>
 *   <li>lanes run in parallel (up to 4 requests at once), so "priority" means dedicated capacity
 *       and a dedicated worker, not "runs first";</li>
 *   <li>capacity is not shared: with the default layout 10 HIGH requests get 3 slots even when
 *       the other 7 are empty;</li>
 *   <li>an idle lane's worker sits idle unless work stealing is enabled.</li>
 * </ul>
 *
 * <p>Idle consumers park (no busy spinning) and are unparked when work is published to their
 * lane (or to any lane when stealing is on).
 */
public final class ReservedSlotService implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(ReservedSlotService.class.getName());

    private final ReservedSlotConfig config;
    private final ReservedSlotScheduler scheduler;
    private final ExpiredTaskCleaner cleaner;
    private final Map<Lane, Thread> workers = new EnumMap<>(Lane.class);
    private final Map<Lane, AtomicLong> processed = new EnumMap<>(Lane.class);
    private final Map<Lane, AtomicLong> failed = new EnumMap<>(Lane.class);
    private volatile boolean running;

    public ReservedSlotService() {
        this(ReservedSlotConfig.defaults(), Clock.systemUTC(), DropListener.NO_OP);
    }

    public ReservedSlotService(ReservedSlotConfig config, Clock clock, DropListener dropListener) {
        this.config = config;
        this.scheduler = new ReservedSlotScheduler(config, clock, dropListener, this::wake);
        this.cleaner = new ExpiredTaskCleaner(scheduler::clearExpired, config.clearingIntervalMillis());
        for (Lane lane : Lane.values()) {
            processed.put(lane, new AtomicLong());
            failed.put(lane, new AtomicLong());
            if (config.slots(lane) > 0) {
                workers.put(lane, Thread.ofPlatform().name("slot-worker-" + lane).daemon()
                        .unstarted(() -> runWorker(lane)));
            }
        }
    }

    public void start() {
        running = true;
        cleaner.start();
        workers.values().forEach(Thread::start);
    }

    public SubmitResult submit(Request request) {
        return scheduler.submit(request);
    }

    public ReservedSlotScheduler scheduler() {
        return scheduler;
    }

    /** Requests that ran successfully on {@code lane}'s worker (including stolen ones). */
    public long processedCount(Lane lane) {
        return processed.get(lane).get();
    }

    public long failedCount(Lane lane) {
        return failed.get(lane).get();
    }

    private void runWorker(Lane lane) {
        while (running) {
            var task = scheduler.tryClaim(lane, config.workStealing());
            if (task.isEmpty()) {
                // If work was published after tryClaim returned, unpark() has already granted the
                // permit, so this park returns immediately. No lost wake-ups.
                LockSupport.park(this);
                continue;
            }
            try (InFlightRequest t = task.get()) { // slot released when the work is done
                t.request().work().run();
                processed.get(lane).incrementAndGet();
            } catch (RuntimeException e) {
                failed.get(lane).incrementAndGet();
                LOG.log(System.Logger.Level.WARNING, "Request " + task.get().request().id() + " failed", e);
            }
        }
    }

    private void wake(Lane publishedLane) {
        if (config.workStealing()) {
            workers.values().forEach(LockSupport::unpark);
        } else {
            Thread owner = workers.get(publishedLane);
            if (owner != null) {
                LockSupport.unpark(owner);
            }
        }
    }

    /** Stops the workers (each after its current request) and the cleaner. */
    @Override
    public void close() throws InterruptedException {
        running = false;
        workers.values().forEach(LockSupport::unpark);
        try {
            for (Thread t : workers.values()) {
                if (t.isAlive()) {
                    t.join();
                }
            }
        } finally {
            cleaner.close();
        }
    }
}
