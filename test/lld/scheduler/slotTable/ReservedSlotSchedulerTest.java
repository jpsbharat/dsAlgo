package lld.scheduler.slotTable;

import lld.scheduler.InFlightRequest;
import lld.scheduler.Lane;
import lld.scheduler.MutableClock;
import lld.scheduler.Priority;
import lld.scheduler.SubmitResult;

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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** Deterministic (single-threaded, controlled clock) tests of the reserved-slot design. */
class ReservedSlotSchedulerTest {

    private MutableClock clock;
    private List<String> drops;
    private ReservedSlotScheduler scheduler;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(T0);
        drops = Collections.synchronizedList(new ArrayList<>());
        scheduler = newScheduler(ReservedSlotConfig.defaults());
    }

    private ReservedSlotScheduler newScheduler(ReservedSlotConfig config) {
        return new ReservedSlotScheduler(config, clock, (r, reason) -> drops.add(r.id() + ":" + reason));
    }

    private int accepted(int n, String prefix, Priority priority, long deadline) {
        int count = 0;
        for (int i = 0; i < n; i++) {
            if (scheduler.submit(req(prefix + i, priority, deadline)).accepted()) {
                count++;
            }
        }
        return count;
    }

    /** Claims (and completes) everything in one lane, returning ids in claim order. */
    private List<String> drain(Lane lane) {
        List<String> ids = new ArrayList<>();
        Optional<InFlightRequest> t;
        while ((t = scheduler.tryClaim(lane)).isPresent()) {
            t.get().complete();
            ids.add(t.get().request().id());
        }
        return ids;
    }

    @Nested
    @DisplayName("Window edges and lane assignment")
    class Edges {

        @Test
        void remainingMinus1IsDroppedAsExpired() {
            SubmitResult r = scheduler.submit(req("late", HIGH, T0 - 1));
            assertEquals(DEADLINE_EXPIRED, r.dropReason());
            assertEquals(0, scheduler.size());
        }

        @Test
        void remaining0And100GoToUrgentLane_101GoesToPriorityLane() {
            assertEquals(Lane.URGENT, scheduler.submit(req("r0", LOW, T0)).lane());
            assertEquals(Lane.URGENT, scheduler.submit(req("r100", LOW, T0 + 100)).lane());
            assertEquals(Lane.LOW, scheduler.submit(req("r101", LOW, T0 + 101)).lane());
            assertEquals(Lane.MEDIUM, scheduler.submit(req("none", MEDIUM, NO_DEADLINE)).lane());
        }

        @Test
        void defaultLayoutIs3322AndTotals10() {
            ReservedSlotConfig d = ReservedSlotConfig.defaults();
            assertEquals(10, d.capacity());
            assertEquals(List.of(3, 3, 2, 2),
                    List.of(d.slots(Lane.URGENT), d.slots(Lane.HIGH), d.slots(Lane.MEDIUM), d.slots(Lane.LOW)));
            assertFalse(d.workStealing());
        }
    }

    @Nested
    @DisplayName("Admission isolation (both concerns)")
    class Admission {

        @Test
        void concern1_urgentFloodGetsOnlyItsThreeSlots_othersStillAdmitted() {
            assertEquals(3, accepted(10, "u", LOW, T0 + 50));
            SubmitResult extra = scheduler.submit(req("u-extra", HIGH, T0 + 50));
            assertEquals(OUT_OF_CAPACITY, extra.dropReason());
            assertTrue(extra.message().contains("out of capacity for URGENT requests (all 3 reserved slots in use)"),
                    extra.message());

            assertEquals(3, accepted(5, "h", HIGH, NO_DEADLINE));
            assertEquals(2, accepted(5, "m", MEDIUM, NO_DEADLINE));
            assertEquals(2, accepted(5, "l", LOW, NO_DEADLINE));
            assertEquals(10, scheduler.size());
        }

        @Test
        void concern2_highFloodGetsOnlyItsThreeSlots_101msMediumAndLowStillAdmitted() {
            assertEquals(3, accepted(10, "h", HIGH, NO_DEADLINE));
            assertTrue(scheduler.submit(req("m-101", MEDIUM, T0 + 101)).accepted());
            assertTrue(scheduler.submit(req("l", LOW, NO_DEADLINE)).accepted());
            assertTrue(scheduler.submit(req("u", LOW, T0 + 50)).accepted());
        }

        @Test
        void lanesNeverBorrowSlots_evenWhenOthersAreEmpty() {
            assertEquals(3, accepted(10, "h", HIGH, NO_DEADLINE));
            assertEquals(3, scheduler.size(), "7 slots stay free for other lanes");
        }
    }

    @Nested
    @DisplayName("Dispatch isolation (both concerns)")
    class Dispatch {

        @Test
        void concern1_highLaneIsServedWhileUrgentLaneIsFull() {
            accepted(3, "u", LOW, T0 + 50);
            accepted(1, "h", HIGH, NO_DEADLINE);
            assertEquals("h0", scheduler.tryClaim(Lane.HIGH).orElseThrow().request().id());
        }

        @Test
        void concern2_mediumAndLowLanesAreServedWhileHighLaneIsFull() {
            accepted(3, "h", HIGH, NO_DEADLINE);
            scheduler.submit(req("m-101", MEDIUM, T0 + 101));
            scheduler.submit(req("l", LOW, NO_DEADLINE));
            assertEquals("m-101", scheduler.tryClaim(Lane.MEDIUM).orElseThrow().request().id());
            assertEquals("l", scheduler.tryClaim(Lane.LOW).orElseThrow().request().id());
        }

        @Test
        void withoutStealingAnEmptyLaneClaimsNothing() {
            accepted(2, "h", HIGH, NO_DEADLINE);
            assertEquals(Optional.empty(), scheduler.tryClaim(Lane.LOW, false));
        }

        @Test
        void stealingPrefersOwnLaneThenUrgentHighMediumLow() {
            scheduler.submit(req("m", MEDIUM, NO_DEADLINE));
            scheduler.submit(req("h", HIGH, NO_DEADLINE));
            scheduler.submit(req("u", LOW, T0 + 50));
            scheduler.submit(req("l", LOW, NO_DEADLINE));

            List<String> order = new ArrayList<>();
            Optional<InFlightRequest> t;
            while ((t = scheduler.tryClaim(Lane.LOW, true)).isPresent()) {
                order.add(t.get().request().id() + "@" + t.get().lane());
                t.get().complete();
            }
            assertEquals(List.of("l@LOW", "u@URGENT", "h@HIGH", "m@MEDIUM"), order);
        }
    }

    @Nested
    @DisplayName("Order within a lane")
    class WithinLane {

        @Test
        void fifoForNonUrgent() {
            scheduler.submit(req("h1", HIGH, T0 + 5_000));
            scheduler.submit(req("h2", HIGH, NO_DEADLINE));
            scheduler.submit(req("h3", HIGH, T0 + 1_000));
            assertEquals(List.of("h1", "h2", "h3"), drain(Lane.HIGH));
        }

        @Test
        void urgentLaneIsEarliestDeadlineFirst() {
            scheduler.submit(req("u80", HIGH, T0 + 80));
            scheduler.submit(req("u20", LOW, T0 + 20));
            scheduler.submit(req("u50", MEDIUM, T0 + 50));
            assertEquals(List.of("u20", "u50", "u80"), drain(Lane.URGENT));
        }

        @Test
        void requestEnteringWindowJumpsAheadWithinItsLane() {
            scheduler.submit(req("old", HIGH, NO_DEADLINE));
            scheduler.submit(req("h150", HIGH, T0 + 150));
            clock.advance(50); // h150 now has 100 ms left
            assertEquals(List.of("h150", "old"), drain(Lane.HIGH));
        }
    }

    @Nested
    @DisplayName("Slots: in progress and expiry")
    class Slots {

        @Test
        void claimedRequestKeepsItsSlotUntilCompleted() {
            accepted(3, "h", HIGH, NO_DEADLINE);
            InFlightRequest running = scheduler.tryClaim(Lane.HIGH).orElseThrow();
            assertEquals(3, scheduler.usedSlots(Lane.HIGH));
            assertFalse(scheduler.submit(req("rejected", HIGH, NO_DEADLINE)).accepted());

            running.complete();
            running.complete(); // idempotent
            assertEquals(2, scheduler.usedSlots(Lane.HIGH));
            assertTrue(scheduler.submit(req("accepted", HIGH, NO_DEADLINE)).accepted());
            assertEquals(3, scheduler.usedSlots(Lane.HIGH));
        }

        @Test
        void clearExpiredFreesSlotImmediately() {
            accepted(3, "u", LOW, T0 + 10);
            assertFalse(scheduler.submit(req("blocked", LOW, T0 + 10)).accepted());
            clock.advance(10);
            assertEquals(0, scheduler.clearExpired(), "remaining 0 is not expired");

            clock.advance(1);
            assertEquals(3, scheduler.clearExpired());
            assertEquals(0, scheduler.usedSlots(Lane.URGENT));
            assertTrue(scheduler.submit(req("fresh", LOW, clock.millis() + 10)).accepted());
            assertEquals(3, drops.stream().filter(d -> d.startsWith("u") && d.endsWith(":DEADLINE_EXPIRED")).count());
        }

        @Test
        void expiredRequestIsNeverClaimedEvenBeforeCleanerRuns() {
            scheduler.submit(req("stale", HIGH, T0 + 500));
            scheduler.submit(req("ok", HIGH, NO_DEADLINE));
            clock.advance(501);
            assertEquals(List.of("ok"), drain(Lane.HIGH));
            assertTrue(drops.contains("stale:DEADLINE_EXPIRED"));
        }

        @Test
        void requestInProgressIsNotExpiredByTheCleaner() {
            scheduler.submit(req("running", HIGH, T0 + 500));
            InFlightRequest t = scheduler.tryClaim(Lane.HIGH).orElseThrow();
            clock.advance(1_000);
            assertEquals(0, scheduler.clearExpired());
            assertEquals(1, scheduler.usedSlots(Lane.HIGH));
            t.complete();
            assertEquals(0, scheduler.size());
        }
    }

    @Test
    void configValidation() {
        ReservedSlotConfig d = ReservedSlotConfig.defaults();
        assertThrows(IllegalArgumentException.class, () -> d.withSlotsPerLane(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> d.withSlotsPerLane(Map.of(Lane.HIGH, -1)));
        assertThrows(IllegalArgumentException.class, () -> new ReservedSlotConfig(Map.of(Lane.HIGH, 1), -1, 10, false));
        assertThrows(IllegalArgumentException.class, () -> new ReservedSlotConfig(Map.of(Lane.HIGH, 1), 100, 0, false));
        assertEquals(0, newScheduler(d.withSlotsPerLane(Map.of(Lane.HIGH, 1))).usedSlots(Lane.LOW));
    }
}
