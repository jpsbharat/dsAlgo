package lld.scheduler.simple;

import static lld.scheduler.DropReason.OUT_OF_CAPACITY;
import static lld.scheduler.Priority.HIGH;
import static lld.scheduler.Priority.LOW;
import static lld.scheduler.Priority.MEDIUM;
import static lld.scheduler.Request.NO_DEADLINE;
import static lld.scheduler.TestSupport.T0;
import static lld.scheduler.TestSupport.awaitTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import lld.scheduler.DropListener;
import lld.scheduler.MutableClock;
import lld.scheduler.Priority;
import lld.scheduler.Request;
import lld.scheduler.SubmitResult;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class RequestProcessorTest {

    private final MutableClock clock = new MutableClock(T0);
    private final RequestScheduler scheduler =
            new RequestScheduler(SchedulerConfig.defaults(), clock, DropListener.NO_OP);
    private final List<String> executed = Collections.synchronizedList(new ArrayList<>());

    private Request recording(String id, Priority priority, long deadline, CountDownLatch done) {
        return new Request(id, priority, deadline, () -> {
            executed.add(id);
            done.countDown();
        });
    }

    @Test
    void executesRequestsInSchedulerOrder() throws Exception {
        CountDownLatch done = new CountDownLatch(4);
        scheduler.submit(recording("low", LOW, NO_DEADLINE, done));
        scheduler.submit(recording("medium", MEDIUM, NO_DEADLINE, done));
        scheduler.submit(recording("high", HIGH, NO_DEADLINE, done));
        scheduler.submit(recording("low-within-100ms", LOW, T0 + 10, done));

        RequestProcessor processor = new RequestProcessor(scheduler);
        try (processor) {
            processor.start();
            assertTrue(done.await(5, TimeUnit.SECONDS));
        }
        // Counters are read after close(): it joins the worker, so the last increment is visible.
        assertEquals(4, processor.processedCount());
        assertEquals(List.of("low-within-100ms", "high", "medium", "low"), executed);
        assertEquals(0, scheduler.size());
    }

    @Test
    void runningTaskCountsTowardsTheLimitOfTen() throws Exception {
        // No reservations: isolates the total-capacity rule from the per-lane rule.
        RequestScheduler pooled = new RequestScheduler(
                SchedulerConfig.defaults().withReservedSlots(Map.of()), clock, DropListener.NO_OP);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        pooled.submit(new Request("blocker", HIGH, NO_DEADLINE, () -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));

        try (RequestProcessor processor = new RequestProcessor(pooled)) {
            processor.start();
            assertTrue(started.await(5, TimeUnit.SECONDS));

            for (int i = 0; i < 9; i++) {
                assertTrue(pooled.submit(new Request("w" + i, LOW, NO_DEADLINE)).accepted());
            }
            assertEquals(1, pooled.inProgressCount());
            assertEquals(9, pooled.waitingCount());
            SubmitResult extra = pooled.submit(new Request("extra", HIGH, NO_DEADLINE));
            assertEquals(OUT_OF_CAPACITY, extra.dropReason(), extra.message());

            release.countDown();
            awaitTrue("drained", () -> pooled.size() == 0);
            assertTrue(pooled.submit(new Request("after-drain", HIGH, NO_DEADLINE)).accepted());
        }
    }

    @Test
    void failingRequestDoesNotStopTheWorkerAndReleasesItsSlot() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        scheduler.submit(new Request("boom", HIGH, NO_DEADLINE, () -> {
            throw new IllegalStateException("boom");
        }));
        scheduler.submit(recording("after", LOW, NO_DEADLINE, done));

        RequestProcessor processor = new RequestProcessor(scheduler);
        try (processor) {
            processor.start();
            assertTrue(done.await(5, TimeUnit.SECONDS));
        }
        assertEquals(1, processor.failedCount());
        assertEquals(1, processor.processedCount());
        assertEquals(List.of("after"), executed);
        assertEquals(0, scheduler.size());
    }

    @Test
    void processesRequestsSubmittedAfterStart() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        try (RequestProcessor processor = new RequestProcessor(scheduler)) {
            processor.start();
            scheduler.submit(recording("late-arrival", MEDIUM, NO_DEADLINE, done));
            assertTrue(done.await(5, TimeUnit.SECONDS));
        }
        assertEquals(List.of("late-arrival"), executed);
    }

    @Test
    void closeStopsIdleWorker() throws Exception {
        RequestProcessor processor = new RequestProcessor(scheduler);
        processor.start();
        processor.close();
        assertEquals(0, processor.processedCount());
    }
}
