package lld.scheduler.simple;

import static lld.scheduler.DropReason.DEADLINE_EXPIRED;
import static lld.scheduler.DropReason.OUT_OF_CAPACITY;
import static lld.scheduler.Priority.HIGH;
import static lld.scheduler.Priority.LOW;
import static lld.scheduler.Priority.MEDIUM;
import static lld.scheduler.Request.NO_DEADLINE;
import static lld.scheduler.TestSupport.T0;
import static lld.scheduler.TestSupport.req;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import lld.scheduler.DropListener;
import lld.scheduler.InFlightRequest;
import lld.scheduler.Lane;
import lld.scheduler.MutableClock;
import lld.scheduler.Priority;
import lld.scheduler.Request;
import lld.scheduler.SubmitResult;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Core rules: window edges, priority order, expiry, total capacity, blocking behaviour. */
class RequestSchedulerTest {

    private MutableClock clock;
    private List<String> drops;
    private RequestScheduler scheduler;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(T0);
        drops = Collections.synchronizedList(new ArrayList<>());
        scheduler = new RequestScheduler(SchedulerConfig.defaults(), clock,
                (request, reason) -> drops.add(request.id() + ":" + reason));
    }

    private String next() {
        InFlightRequest task = scheduler.poll().orElseThrow();
        task.complete();
        return task.request().id();
    }

    private List<String> drainIds() {
        List<String> ids = new ArrayList<>();
        Optional<InFlightRequest> task;
        while ((task = scheduler.poll()).isPresent()) {
            task.get().complete();
            ids.add(task.get().request().id());
        }
        return ids;
    }

    @Nested
    @DisplayName("Window edges: remaining = deadline - now")
    class WindowEdges {

        @Test
        void remaining100IsUrgent() {
            scheduler.submit(req("high", HIGH, NO_DEADLINE));
            assertEquals(Lane.URGENT, scheduler.submit(req("low-100", LOW, T0 + 100)).lane());
            assertEquals(List.of("low-100", "high"), drainIds());
        }

        @Test
        void remaining0IsUrgentNotExpired() {
            scheduler.submit(req("high", HIGH, NO_DEADLINE));
            assertEquals(Lane.URGENT, scheduler.submit(req("low-0", LOW, T0)).lane());
            assertEquals(List.of("low-0", "high"), drainIds());
            assertTrue(drops.isEmpty());
        }

        @Test
        void remaining101IsProcessedByPriority() {
            scheduler.submit(req("low-101", LOW, T0 + 101));
            scheduler.submit(req("high", HIGH, NO_DEADLINE));
            assertEquals(List.of("high", "low-101"), drainIds());
        }

        @Test
        void remainingMinus1IsExpiredAndDropped() {
            SubmitResult result = scheduler.submit(req("late", HIGH, T0 - 1));

            assertFalse(result.accepted());
            assertEquals(DEADLINE_EXPIRED, result.dropReason());
            assertTrue(result.message().contains("deadline already passed 1 ms ago"), result.message());
            assertEquals(0, scheduler.size());
            assertEquals(List.of("late:DEADLINE_EXPIRED"), drops);
        }
    }

    @Nested
    @DisplayName("Ordering")
    class Ordering {

        @Test
        void nonUrgentAreDispatchedHighMediumLow() {
            scheduler.submit(req("low", LOW, NO_DEADLINE));
            scheduler.submit(req("medium", MEDIUM, NO_DEADLINE));
            scheduler.submit(req("high", HIGH, NO_DEADLINE));
            assertEquals(List.of("high", "medium", "low"), drainIds());
        }

        @Test
        void samePriorityIsFifo() {
            scheduler.submit(req("m1", MEDIUM, T0 + 9_000));
            scheduler.submit(req("m2", MEDIUM, NO_DEADLINE));
            scheduler.submit(req("m3", MEDIUM, T0 + 5_000));
            assertEquals(List.of("m1", "m2", "m3"), drainIds());
        }

        @Test
        void urgentJumpsAheadOfHighPriority() {
            scheduler.submit(req("high", HIGH, NO_DEADLINE));
            scheduler.submit(req("medium", MEDIUM, NO_DEADLINE));
            scheduler.submit(req("low-50", LOW, T0 + 50));
            assertEquals(List.of("low-50", "high", "medium"), drainIds());
        }

        @Test
        void severalUrgentAreEarliestDeadlineFirst() {
            scheduler.submit(req("high-80", HIGH, T0 + 80));
            scheduler.submit(req("low-20", LOW, T0 + 20));
            scheduler.submit(req("medium-50", MEDIUM, T0 + 50));
            assertEquals(List.of("low-20", "medium-50", "high-80"), drainIds());
        }

        @Test
        void urgentWithSameDeadlineFallBackToPriority() {
            scheduler.submit(req("low", LOW, T0 + 30));
            scheduler.submit(req("high", HIGH, T0 + 30));
            assertEquals(List.of("high", "low"), drainIds());
        }

        @Test
        void requestEntersWindowWhileWaiting() {
            scheduler.submit(req("high-1", HIGH, NO_DEADLINE));
            scheduler.submit(req("high-2", HIGH, NO_DEADLINE));
            scheduler.submit(req("low-150", LOW, T0 + 150));

            assertEquals("high-1", next());  // remaining 150: priority wins
            clock.advance(50);                // remaining 100: now urgent
            assertEquals("low-150", next());
            assertEquals("high-2", next());
        }

        @Test
        void identicalRequestInstanceSubmittedTwiceIsKeptTwice() {
            Request same = req("dup", MEDIUM, NO_DEADLINE);
            scheduler.submit(same);
            scheduler.submit(same);
            assertEquals(List.of("dup", "dup"), drainIds());
        }
    }

    @Nested
    @DisplayName("Expiry while waiting")
    class Expiry {

        @Test
        void clearExpiredRemovesAndReportsExpiredRequests() {
            scheduler.submit(req("short", LOW, T0 + 10));
            scheduler.submit(req("long", LOW, NO_DEADLINE));
            clock.advance(10);
            assertEquals(0, scheduler.clearExpired(), "remaining 0 is not expired yet");

            clock.advance(1);
            assertEquals(1, scheduler.clearExpired());
            assertEquals(1, scheduler.size());
            assertEquals(0, scheduler.usedSlots(Lane.URGENT));
            assertEquals(List.of("short:DEADLINE_EXPIRED"), drops);
        }

        @Test
        void expiredRequestIsNeverDispatchedEvenBeforeCleanerRuns() {
            scheduler.submit(req("high", HIGH, NO_DEADLINE));
            scheduler.submit(req("will-expire", LOW, T0 + 500));
            clock.advance(501);

            assertEquals(List.of("high"), drainIds());
            assertEquals(List.of("will-expire:DEADLINE_EXPIRED"), drops);
        }

        @Test
        void expiredRequestNeverBlocksANewSubmissionEvenBeforeCleanerRuns() {
            for (int i = 0; i < 5; i++) {
                scheduler.submit(req("short-" + i, LOW, T0 + 10)); // URGENT lane: 2 reserved + 3 shared
            }
            assertFalse(scheduler.submit(req("blocked", LOW, T0 + 10)).accepted());
            clock.advance(11);

            assertTrue(scheduler.submit(req("fresh", LOW, T0 + 50)).accepted());
            assertEquals(5, drops.stream().filter(d -> d.endsWith(":DEADLINE_EXPIRED")).count());
        }

        @Test
        void requestsWithoutDeadlineNeverExpire() {
            scheduler.submit(req("forever", LOW, NO_DEADLINE));
            clock.advance(Long.MAX_VALUE / 2);
            assertEquals(0, scheduler.clearExpired());
            assertEquals(List.of("forever"), drainIds());
        }
    }

    @Nested
    @DisplayName("Total capacity: at most 10 in the service")
    class TotalCapacity {

        private void fillAllLanes() {
            // URGENT 3, HIGH 3, MEDIUM 3 (each: 2 reserved + 1 shared) + LOW 1 (reserved) = 10
            for (int i = 0; i < 3; i++) {
                assertTrue(scheduler.submit(req("u" + i, LOW, T0 + 50)).accepted());
                assertTrue(scheduler.submit(req("h" + i, HIGH, NO_DEADLINE)).accepted());
                assertTrue(scheduler.submit(req("m" + i, MEDIUM, NO_DEADLINE)).accepted());
            }
            assertTrue(scheduler.submit(req("l0", LOW, NO_DEADLINE)).accepted());
            assertEquals(10, scheduler.size());
        }

        @Test
        void defaultsAreTenSlotsAnd100msWindow() {
            SchedulerConfig config = new RequestScheduler().config();
            assertEquals(10, config.capacity());
            assertEquals(100, config.urgencyWindowMillis());
        }

        @Test
        void eleventhRequestIsDroppedWithOutOfCapacityMessage() {
            fillAllLanes();
            for (Priority p : Priority.values()) {
                SubmitResult result = scheduler.submit(req("extra-" + p, p, NO_DEADLINE));
                assertEquals(OUT_OF_CAPACITY, result.dropReason());
                assertTrue(result.message().contains("service is out of capacity"), result.message());
                assertTrue(result.message().contains("10/10 total"), result.message());
            }
            assertEquals(OUT_OF_CAPACITY, scheduler.submit(req("extra-urgent", HIGH, T0 + 5)).dropReason());
            assertEquals(10, scheduler.size());
        }

        @Test
        void acceptedResultReportsLaneAndNoDropReason() {
            SubmitResult result = scheduler.submit(req("ok", LOW, NO_DEADLINE));
            assertTrue(result.accepted());
            assertEquals(Lane.LOW, result.lane());
            assertNull(result.dropReason());
        }

        @Test
        void taskInProgressKeepsItsSlotUntilCompleted() {
            fillAllLanes();
            InFlightRequest running = scheduler.poll().orElseThrow();

            assertEquals(9, scheduler.waitingCount());
            assertEquals(1, scheduler.inProgressCount());
            assertEquals(10, scheduler.size());
            assertFalse(scheduler.submit(req("rejected", running.request().priority(),
                    running.request().deadlineTimeMillis())).accepted());

            running.complete();
            assertEquals(9, scheduler.size());
            assertTrue(scheduler.submit(req("accepted", running.request().priority(),
                    running.request().deadlineTimeMillis())).accepted());
        }

        @Test
        void completingTwiceReleasesOnlyOneSlot() {
            scheduler.submit(req("a", LOW, NO_DEADLINE));
            InFlightRequest task = scheduler.poll().orElseThrow();
            task.complete();
            task.close();

            assertTrue(task.isCompleted());
            assertEquals(0, scheduler.inProgressCount());
            assertEquals(0, scheduler.usedSlots(Lane.LOW));
        }

        @Test
        void concurrentSubmittersFillExactlyTenSlots() throws Exception {
            int threads = 8;
            int perThread = 200;
            AtomicInteger accepted = new AtomicInteger();
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            try {
                List<Future<?>> futures = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    futures.add(pool.submit(() -> {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            Request r = (i % 4 == 3)
                                    ? new Request(LOW, T0 + 50)
                                    : new Request(Priority.values()[i % 4], NO_DEADLINE);
                            if (scheduler.submit(r).accepted()) {
                                accepted.incrementAndGet();
                            }
                        }
                        return null;
                    }));
                }
                start.countDown();
                for (Future<?> f : futures) {
                    f.get(10, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }

            assertEquals(10, accepted.get());
            assertEquals(10, scheduler.size());
            SchedulerConfig config = scheduler.config();
            for (Lane lane : Lane.values()) {
                int used = scheduler.usedSlots(lane);
                assertTrue(used >= config.reserved(lane) && used <= config.maxSlots(lane),
                        lane + " used " + used);
            }
        }
    }

    @Nested
    @DisplayName("Blocking take()")
    class Take {

        @Test
        void pollOnEmptySchedulerReturnsEmpty() {
            assertEquals(Optional.empty(), scheduler.poll());
        }

        @Test
        @Timeout(5)
        void takeWaitsUntilARequestIsSubmitted() throws Exception {
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<InFlightRequest> taken = pool.submit(scheduler::take);
                Thread.sleep(50);
                assertFalse(taken.isDone(), "take() should block while empty");

                scheduler.submit(req("arrived", MEDIUM, NO_DEADLINE));
                assertEquals("arrived", taken.get(2, TimeUnit.SECONDS).request().id());
            } finally {
                pool.shutdownNow();
            }
        }

        @Test
        @Timeout(5)
        void takeSkipsExpiredRequestsAndKeepsWaiting() throws Exception {
            scheduler.submit(req("stale", LOW, T0 + 10));
            clock.advance(11);

            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<InFlightRequest> taken = pool.submit(scheduler::take);
                Thread.sleep(50);
                assertFalse(taken.isDone(), "only an expired request was waiting");
                assertEquals(List.of("stale:DEADLINE_EXPIRED"), drops);

                scheduler.submit(req("valid", LOW, NO_DEADLINE));
                assertEquals("valid", taken.get(2, TimeUnit.SECONDS).request().id());
            } finally {
                pool.shutdownNow();
            }
        }

        @Test
        @Timeout(5)
        void takeIsInterruptible() throws Exception {
            ExecutorService pool = Executors.newSingleThreadExecutor();
            Future<InFlightRequest> taken = pool.submit(scheduler::take);
            Thread.sleep(50);
            assertFalse(taken.isDone(), "take() should block while empty");
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(2, TimeUnit.SECONDS));
        }
    }

    @Nested
    @DisplayName("Configuration")
    class Configuration {

        @Test
        void rejectsInvalidConfig() {
            SchedulerConfig d = SchedulerConfig.defaults();
            assertThrows(IllegalArgumentException.class, () -> d.withCapacity(0));
            assertThrows(IllegalArgumentException.class, () -> d.withCapacity(6)); // reservations total 7
            assertThrows(IllegalArgumentException.class, () -> d.withReservedSlots(Map.of(Lane.HIGH, -1)));
            assertThrows(IllegalArgumentException.class, () -> d.withUrgentBurstLimit(0));
            assertThrows(IllegalArgumentException.class, () -> d.withAgingStepMillis(0));
            assertThrows(IllegalArgumentException.class, () -> d.withClearingIntervalMillis(0));
            assertThrows(NullPointerException.class, () -> new RequestScheduler(null, clock, DropListener.NO_OP));
            assertThrows(NullPointerException.class, () -> scheduler.submit(null));
        }

        @Test
        void defaultLaneLayout() {
            SchedulerConfig d = SchedulerConfig.defaults();
            assertEquals(3, d.sharedSlots());
            assertEquals(5, d.maxSlots(Lane.URGENT));
            assertEquals(5, d.maxSlots(Lane.HIGH));
            assertEquals(5, d.maxSlots(Lane.MEDIUM));
            assertEquals(4, d.maxSlots(Lane.LOW));
        }

        @Test
        void requestValidatesFieldsAndGeneratesIds() {
            assertThrows(NullPointerException.class, () -> new Request(null, 0L));
            assertFalse(new Request(HIGH, 0L).id().equals(new Request(HIGH, 0L).id()));
            assertFalse(new Request(LOW, NO_DEADLINE).hasDeadline());
        }
    }
}
