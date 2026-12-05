package lld.scheduler.slotTable;

import lld.scheduler.DropReason;
import lld.scheduler.InFlightRequest;
import lld.scheduler.Lane;
import lld.scheduler.MutableClock;
import lld.scheduler.Priority;
import lld.scheduler.Request;
import lld.scheduler.TestSupport;

import static lld.scheduler.Request.NO_DEADLINE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Timeout;

/**
 * Hammers the lock-free slot state machine with concurrent producers, consumers (with stealing,
 * to maximise contention), a cleaner and a moving clock. It then checks the exactly-once
 * invariant: every accepted request ends up either executed once or expired once, never both,
 * never twice, never lost.
 */
class ReservedSlotConcurrencyTest {

    @RepeatedTest(5)
    @Timeout(30)
    void everyAcceptedRequestIsExecutedOrExpiredExactlyOnce() throws Exception {
        MutableClock clock = new MutableClock(TestSupport.T0);
        Map<String, String> expiredWhileWaiting = new ConcurrentHashMap<>();
        Set<String> accepted = ConcurrentHashMap.newKeySet();
        Map<String, Boolean> executed = new ConcurrentHashMap<>();
        AtomicInteger duplicates = new AtomicInteger();
        AtomicInteger executedAfterExpiry = new AtomicInteger();
        AtomicInteger maxSize = new AtomicInteger();

        ReservedSlotScheduler scheduler = new ReservedSlotScheduler(ReservedSlotConfig.defaults(), clock,
                (r, reason) -> {
                    if (reason == DropReason.DEADLINE_EXPIRED && expiredWhileWaiting.put(r.id(), "x") != null) {
                        duplicates.incrementAndGet();
                    }
                });

        AtomicBoolean producing = new AtomicBoolean(true);
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicLong ids = new AtomicLong();
        List<Thread> threads = new ArrayList<>();

        // Producers: random priorities and deadlines (none, urgent, near, far).
        for (int p = 0; p < 3; p++) {
            threads.add(new Thread(() -> {
                ThreadLocalRandom rnd = ThreadLocalRandom.current();
                while (producing.get()) {
                    Priority pr = Priority.values()[rnd.nextInt(3)];
                    long deadline = switch (rnd.nextInt(4)) {
                        case 0 -> NO_DEADLINE;
                        case 1 -> clock.millis() + rnd.nextInt(0, 101);
                        case 2 -> clock.millis() + rnd.nextInt(101, 200);
                        default -> clock.millis() + rnd.nextInt(0, 20);
                    };
                    String id = "r" + ids.incrementAndGet();
                    Request r = new Request(id, pr, deadline);
                    // Record acceptance *before* it can be claimed/expired by marking optimistically.
                    accepted.add(id);
                    if (!scheduler.submit(r).accepted()) {
                        accepted.remove(id);
                    }
                    maxSize.accumulateAndGet(scheduler.size(), Math::max);
                }
            }));
        }
        // Consumers: one per lane, with stealing to maximise contention on the same slots.
        for (Lane lane : Lane.values()) {
            threads.add(new Thread(() -> {
                while (running.get()) {
                    Optional<InFlightRequest> t = scheduler.tryClaim(lane, true);
                    if (t.isEmpty()) {
                        Thread.onSpinWait();
                        continue;
                    }
                    Request r = t.get().request();
                    if (executed.putIfAbsent(r.id(), true) != null) {
                        duplicates.incrementAndGet();
                    }
                    if (expiredWhileWaiting.containsKey(r.id())) {
                        executedAfterExpiry.incrementAndGet();
                    }
                    t.get().complete();
                }
            }));
        }
        // Cleaner and a clock that keeps moving, so requests keep expiring mid-flight.
        threads.add(new Thread(() -> {
            while (running.get()) {
                scheduler.clearExpired();
            }
        }));
        threads.add(new Thread(() -> {
            while (running.get()) {
                clock.advance(1);
                Thread.onSpinWait();
            }
        }));

        threads.forEach(Thread::start);
        // Produce for at least 1.5 s and until there is enough load to be meaningful (capped at 15 s).
        // A fixed 1.5 s is not enough on a machine with few CPUs: the spinning consumer, cleaner and clock
        // threads then leave the producers little CPU time.
        long producingSince = System.nanoTime();
        while (elapsedMillis(producingSince) < 1_500
                || (accepted.size() < 2_000 && elapsedMillis(producingSince) < 15_000)) {
            Thread.sleep(10);
        }
        producing.set(false);
        Thread.sleep(200);              // let consumers drain what producers left behind
        running.set(false);
        for (Thread t : threads) {
            t.join();
        }
        // Anything still waiting (claimable or expired) must be accounted for too.
        clock.advance(1_000_000);
        scheduler.clearExpired();
        List<InFlightRequest> leftovers = new ArrayList<>();
        for (Lane lane : Lane.values()) {
            scheduler.tryClaim(lane).ifPresent(leftovers::add);
        }
        leftovers.forEach(t -> executed.putIfAbsent(t.request().id(), true));
        leftovers.forEach(InFlightRequest::complete);
        while (true) { // requests with NO_DEADLINE never expire; drain them
            boolean any = false;
            for (Lane lane : Lane.values()) {
                Optional<InFlightRequest> t = scheduler.tryClaim(lane);
                if (t.isPresent()) {
                    any = true;
                    executed.putIfAbsent(t.get().request().id(), true);
                    t.get().complete();
                }
            }
            if (!any) {
                break;
            }
        }

        assertEquals(0, duplicates.get(), "a request was executed or expired twice");
        assertEquals(0, executedAfterExpiry.get(), "a request was both expired and executed");
        assertTrue(accepted.size() > 1_000, "not enough load generated: " + accepted.size());
        for (String id : accepted) {
            boolean ran = executed.containsKey(id);
            boolean exp = expiredWhileWaiting.containsKey(id);
            assertTrue(ran ^ exp, id + " executed=" + ran + " expired=" + exp);
        }
        // The listener also reports requests already expired on arrival (never accepted); exclude them.
        long expiredAccepted = expiredWhileWaiting.keySet().stream().filter(accepted::contains).count();
        assertTrue(accepted.containsAll(executed.keySet()), "executed a request that was never accepted");
        assertEquals(accepted.size(), executed.size() + expiredAccepted,
                "every accepted request accounted for exactly once");
        assertTrue(maxSize.get() <= 10, "size exceeded 10: " + maxSize.get());
        assertEquals(0, scheduler.size(), "all slots free at the end");
    }

    private static long elapsedMillis(long sinceNanos) {
        return (System.nanoTime() - sinceNanos) / 1_000_000;
    }
}
