package lld.scheduler.simple;

import lld.scheduler.ExpiredTaskCleaner;
import lld.scheduler.Lane;
import lld.scheduler.MutableClock;

import static lld.scheduler.Priority.HIGH;
import static lld.scheduler.Priority.LOW;
import static lld.scheduler.Request.NO_DEADLINE;
import static lld.scheduler.TestSupport.T0;
import static lld.scheduler.TestSupport.awaitTrue;
import static lld.scheduler.TestSupport.req;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class ExpiredTaskCleanerTest {

    private final MutableClock clock = new MutableClock(T0);
    private final List<String> drops = Collections.synchronizedList(new ArrayList<>());

    private static ExpiredTaskCleaner newCleaner(RequestScheduler scheduler) {
        return new ExpiredTaskCleaner(scheduler::clearExpired, scheduler.config().clearingIntervalMillis());
    }

    @Test
    void clearsExpiredRequestsWithoutAnyOtherSchedulerActivity() throws Exception {
        RequestScheduler scheduler = new RequestScheduler(SchedulerConfig.defaults(), clock,
                (r, reason) -> drops.add(r.id() + ":" + reason));
        scheduler.submit(req("short", LOW, T0 + 10));
        scheduler.submit(req("keep", HIGH, NO_DEADLINE));

        try (ExpiredTaskCleaner cleaner = newCleaner(scheduler)) {
            cleaner.start();
            Thread.sleep(50);
            assertTrue(drops.isEmpty(), "nothing has expired yet");

            clock.advance(11); // remaining = -1
            awaitTrue("cleaner drops 'short'", () -> drops.contains("short:DEADLINE_EXPIRED"));
        }
        // Cleaner (not a dispatch/submit) freed the slot.
        assertEquals(1, scheduler.waitingCount());
        assertEquals(0, scheduler.usedSlots(Lane.URGENT));
    }

    @Test
    void keepsRunningIfTheDropListenerThrows() throws Exception {
        AtomicBoolean thrown = new AtomicBoolean();
        RequestScheduler scheduler = new RequestScheduler(SchedulerConfig.defaults(), clock, (r, reason) -> {
            if (thrown.compareAndSet(false, true)) {
                throw new IllegalStateException("listener failure");
            }
            drops.add(r.id());
        });

        try (ExpiredTaskCleaner cleaner = newCleaner(scheduler)) {
            cleaner.start();
            scheduler.submit(req("first", LOW, T0 + 10));
            clock.advance(11);
            awaitTrue("first expiry processed", thrown::get);

            scheduler.submit(req("second", LOW, clock.millis() + 10));
            clock.advance(11);
            awaitTrue("cleaner still running", () -> drops.contains("second"));
        }
    }
}
