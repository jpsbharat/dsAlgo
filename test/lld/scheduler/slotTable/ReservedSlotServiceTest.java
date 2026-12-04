package lld.scheduler.slotTable;

import static lld.scheduler.Priority.HIGH;
import static lld.scheduler.Priority.LOW;
import static lld.scheduler.Priority.MEDIUM;
import static lld.scheduler.Request.NO_DEADLINE;
import static lld.scheduler.TestSupport.T0;
import static lld.scheduler.TestSupport.awaitTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import lld.scheduler.Lane;
import lld.scheduler.MutableClock;
import lld.scheduler.Priority;
import lld.scheduler.Request;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Live tests of the reserved-slot service: one consumer thread per lane. */
@Timeout(15)
class ReservedSlotServiceTest {

    private final MutableClock clock = new MutableClock(T0);
    private final List<String> drops = new CopyOnWriteArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private ReservedSlotService service;

    private ReservedSlotService start(ReservedSlotConfig config) {
        service = new ReservedSlotService(config, clock, (r, reason) -> drops.add(r.id() + ":" + reason));
        service.start();
        return service;
    }

    @AfterEach
    void tearDown() throws Exception {
        release.countDown();
        if (service != null) {
            service.close();
        }
    }

    /** A request whose work blocks until the test releases it. */
    private Request blocking(String id, Priority priority, long deadline, AtomicInteger started) {
        return new Request(id, priority, deadline, () -> {
            started.incrementAndGet();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private Request counting(String id, Priority priority, long deadline, CountDownLatch done) {
        return new Request(id, priority, deadline, done::countDown);
    }

    @Test
    void concern1_highCompletesWhileUrgentLaneIsSaturatedAndStuck() throws Exception {
        start(ReservedSlotConfig.defaults());
        AtomicInteger urgentStarted = new AtomicInteger();
        for (int i = 0; i < 3; i++) {
            assertTrue(service.submit(blocking("u" + i, LOW, T0 + 50, urgentStarted)).accepted());
        }
        awaitTrue("urgent worker busy", () -> urgentStarted.get() == 1);

        CountDownLatch highDone = new CountDownLatch(3);
        for (int i = 0; i < 3; i++) {
            assertTrue(service.submit(counting("h" + i, HIGH, NO_DEADLINE, highDone)).accepted());
        }
        assertTrue(highDone.await(5, TimeUnit.SECONDS), "HIGH was starved by URGENT");
        assertEquals(3, service.scheduler().usedSlots(Lane.URGENT), "urgent work is still stuck");
    }

    @Test
    void concern2_mediumAndLowCompleteWhileHighLaneIsSaturatedAndStuck() throws Exception {
        start(ReservedSlotConfig.defaults());
        AtomicInteger highStarted = new AtomicInteger();
        for (int i = 0; i < 3; i++) {
            service.submit(blocking("h" + i, HIGH, NO_DEADLINE, highStarted));
        }
        awaitTrue("high worker busy", () -> highStarted.get() == 1);

        CountDownLatch done = new CountDownLatch(2);
        assertTrue(service.submit(counting("m-101", MEDIUM, T0 + 101, done)).accepted());
        assertTrue(service.submit(counting("low", LOW, NO_DEADLINE, done)).accepted());
        assertTrue(done.await(5, TimeUnit.SECONDS), "MEDIUM/LOW were starved by HIGH");
    }

    @Test
    void withoutStealingOnlyTheOwningWorkerRunsALanesWork() throws Exception {
        start(ReservedSlotConfig.defaults());
        AtomicInteger started = new AtomicInteger();
        for (int i = 0; i < 3; i++) {
            service.submit(blocking("u" + i, LOW, T0 + 50, started));
        }
        awaitTrue("one urgent started", () -> started.get() == 1);
        Thread.sleep(100);
        assertEquals(1, started.get(), "other workers must not take URGENT work");
    }

    @Test
    void withStealingIdleWorkersHelpABusyLane() throws Exception {
        start(ReservedSlotConfig.defaults().withWorkStealing(true));
        AtomicInteger started = new AtomicInteger();
        for (int i = 0; i < 3; i++) {
            service.submit(blocking("u" + i, LOW, T0 + 50, started));
        }
        awaitTrue("all three urgent requests running in parallel", () -> started.get() == 3);
    }

    @Test
    void cleanerDropsRequestThatExpiresWhileItsWorkerIsBusy() throws Exception {
        start(ReservedSlotConfig.defaults());
        AtomicInteger started = new AtomicInteger();
        service.submit(blocking("busy", HIGH, NO_DEADLINE, started));
        awaitTrue("high worker busy", () -> started.get() == 1);

        service.submit(new Request("doomed", HIGH, T0 + 500));
        clock.advance(501);
        awaitTrue("cleaner drops 'doomed'", () -> drops.contains("doomed:DEADLINE_EXPIRED"));
        assertEquals(1, service.scheduler().usedSlots(Lane.HIGH), "only the running request holds a slot");
    }

    @Test
    void failingRequestDoesNotStopItsWorkerAndFreesItsSlot() throws Exception {
        start(ReservedSlotConfig.defaults());
        service.submit(new Request("boom", LOW, NO_DEADLINE, () -> {
            throw new IllegalStateException("boom");
        }));
        CountDownLatch done = new CountDownLatch(1);
        service.submit(counting("after", LOW, NO_DEADLINE, done));
        assertTrue(done.await(5, TimeUnit.SECONDS));
        awaitTrue("slots freed", () -> service.scheduler().size() == 0);
        assertEquals(1, service.failedCount(Lane.LOW));
    }

    @Test
    void closeReturnsPromptlyWhenWorkersAreIdle() throws Exception {
        start(ReservedSlotConfig.defaults());
        long t = System.nanoTime();
        service.close();
        service = null;
        assertTrue(System.nanoTime() - t < TimeUnit.SECONDS.toNanos(2));
    }
}
