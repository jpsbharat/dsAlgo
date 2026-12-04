package lld.scheduler.simple;

import lld.scheduler.DropListener;
import lld.scheduler.InFlightRequest;
import lld.scheduler.Lane;
import lld.scheduler.MutableClock;
import lld.scheduler.Priority;
import lld.scheduler.SubmitResult;

import static lld.scheduler.DropReason.OUT_OF_CAPACITY;
import static lld.scheduler.Priority.HIGH;
import static lld.scheduler.Priority.LOW;
import static lld.scheduler.Priority.MEDIUM;
import static lld.scheduler.Request.NO_DEADLINE;
import static lld.scheduler.TestSupport.T0;
import static lld.scheduler.TestSupport.req;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** Starvation / fairness guarantees, one nested class per concern. */
class FairnessTest {

    private final MutableClock clock = new MutableClock(T0);
    private RequestScheduler scheduler = new RequestScheduler(SchedulerConfig.defaults(), clock, DropListener.NO_OP);

    private String next() {
        InFlightRequest task = scheduler.poll().orElseThrow();
        task.complete();
        return task.request().id();
    }

    private List<String> next(int n) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            ids.add(next());
        }
        return ids;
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

    @Nested
    @DisplayName("Concern 1: a flood of strict-deadline tasks must not starve HIGH")
    class UrgentFlood {

        @Test
        void admission_urgentFloodTakesAtMostFiveSlots_highStillAdmitted() {
            assertEquals(5, accepted(10, "u", LOW, T0 + 50), "URGENT: 2 reserved + 3 shared");

            SubmitResult sixthUrgent = scheduler.submit(req("u-extra", HIGH, T0 + 50));
            assertEquals(OUT_OF_CAPACITY, sixthUrgent.dropReason());
            assertTrue(sixthUrgent.message().contains("out of capacity for URGENT requests (5/5 lane slots"),
                    sixthUrgent.message());

            assertEquals(2, accepted(3, "h", HIGH, NO_DEADLINE), "HIGH keeps its 2 reserved slots");
            assertEquals(2, accepted(3, "m", MEDIUM, NO_DEADLINE), "MEDIUM keeps its 2 reserved slots");
            assertEquals(1, accepted(2, "l", LOW, NO_DEADLINE), "LOW keeps its 1 reserved slot");
            assertEquals(10, scheduler.size());
        }

        @Test
        void dispatch_highRunsAfterAtMostThreeUrgentInARow() {
            accepted(5, "u", LOW, T0 + 50);
            accepted(2, "h", HIGH, NO_DEADLINE);

            assertEquals(List.of("u0", "u1", "u2", "h0", "u3", "u4", "h1"), next(7));
        }

        @Test
        void dispatch_urgentStillGoesFirstWhenNothingIsBeingBypassed() {
            accepted(4, "u", LOW, T0 + 50);
            assertEquals(List.of("u0", "u1"), next(2)); // no non-urgent waiting: streak not counted

            scheduler.submit(req("h", HIGH, NO_DEADLINE));
            assertEquals(List.of("u2", "u3", "h"), next(3));
        }

        @Test
        void dispatch_burstLimitIsConfigurable() {
            scheduler = new RequestScheduler(SchedulerConfig.defaults().withUrgentBurstLimit(1), clock, DropListener.NO_OP);
            accepted(3, "u", LOW, T0 + 50);
            accepted(2, "h", HIGH, NO_DEADLINE);

            assertEquals(List.of("u0", "h0", "u1", "h1", "u2"), next(5));
        }
    }

    @Nested
    @DisplayName("Concern 2: a flood of HIGH must not starve MEDIUM / LOW / 101 ms tasks")
    class HighFlood {

        @Test
        void admission_highFloodTakesAtMostFiveSlots_othersStillAdmitted() {
            assertEquals(5, accepted(10, "h", HIGH, NO_DEADLINE), "HIGH: 2 reserved + 3 shared");

            SubmitResult medium101 = scheduler.submit(req("m-101", MEDIUM, T0 + 101));
            assertTrue(medium101.accepted(), medium101.message());
            assertEquals(Lane.MEDIUM, medium101.lane());
            assertTrue(scheduler.submit(req("l", LOW, NO_DEADLINE)).accepted());
            assertTrue(scheduler.submit(req("u", LOW, T0 + 50)).accepted());
        }

        @Test
        void dispatch_101msTaskBecomesUrgentAfter1msAndOvertakesHigh() {
            accepted(4, "h", HIGH, NO_DEADLINE);
            scheduler.submit(req("m-101", MEDIUM, T0 + 101));

            assertEquals("h0", next());   // remaining 101: priority order, HIGH first
            clock.advance(1);              // remaining 100: urgent
            assertEquals("m-101", next());
        }

        @Test
        void dispatch_agingLetsLowOvertakeAStreamOfNewHigh() {
            scheduler.submit(req("low", LOW, NO_DEADLINE));
            scheduler.submit(req("h0", HIGH, NO_DEADLINE));

            clock.advance(399); // LOW aged 1 step -> MEDIUM level; HIGH still wins
            assertEquals("h0", next());

            scheduler.submit(req("h1", HIGH, NO_DEADLINE));
            clock.advance(1);   // LOW aged 2 steps -> HIGH level, and it is older than h1
            assertEquals("low", next());
            assertEquals("h1", next());
        }

        @Test
        void dispatch_agingMediumOvertakesHighAfterOneStep() {
            scheduler.submit(req("medium", MEDIUM, NO_DEADLINE));
            clock.advance(200);
            scheduler.submit(req("high", HIGH, NO_DEADLINE));

            assertEquals(List.of("medium", "high"), next(2));
        }

        @Test
        void dispatch_withoutAgingTimeStrictPriorityApplies() {
            scheduler.submit(req("low", LOW, NO_DEADLINE));
            clock.advance(199); // less than one aging step
            scheduler.submit(req("high", HIGH, NO_DEADLINE));

            assertEquals(List.of("high", "low"), next(2));
        }
    }

    @Nested
    @DisplayName("Slot accounting")
    class SlotAccounting {

        @Test
        void sharedSlotsAreReturnedWhenBorrowerCompletes() {
            accepted(5, "h", HIGH, NO_DEADLINE);                       // HIGH uses all 3 shared
            assertEquals(2, accepted(3, "m", MEDIUM, NO_DEADLINE));     // only MEDIUM's reserved

            next(); // a HIGH completes -> a shared slot is free again
            assertTrue(scheduler.submit(req("m-borrow", MEDIUM, NO_DEADLINE)).accepted());
        }

        @Test
        void slotStaysChargedToAdmissionLaneWhenRequestBecomesUrgent() {
            scheduler.submit(req("h", HIGH, T0 + 500));
            clock.advance(450); // now urgent for dispatch purposes

            assertEquals(1, scheduler.usedSlots(Lane.HIGH));
            assertEquals(0, scheduler.usedSlots(Lane.URGENT));
            InFlightRequest task = scheduler.poll().orElseThrow();
            assertEquals(Lane.HIGH, task.lane());
            task.complete();
            assertEquals(0, scheduler.usedSlots(Lane.HIGH));
        }
    }
}
