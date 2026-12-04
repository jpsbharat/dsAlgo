package lld.scheduler.simple;

import lld.scheduler.DropListener;
import lld.scheduler.Priority;
import lld.scheduler.Request;

import static lld.scheduler.Request.NO_DEADLINE;
import static lld.scheduler.TestSupport.awaitTrue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End-to-end with the real clock: scheduler + cleaner + worker running together.
 *
 * <p>The load tests are live <i>smoke</i> tests. They check that under concurrent floods the
 * service stays within 10 tasks, nothing deadlocks, and every kind of request makes progress.
 * They are not proof of the fairness rules: real thread scheduling (especially on machines with
 * few cores) creates gaps in the floods, and starved work can slip through those gaps even
 * without fairness. The exact guarantees are asserted deterministically in {@link FairnessTest}.
 */
@Timeout(30)
class RequestServiceTest {

    private static final Clock CLOCK = Clock.systemUTC();

    @Test
    void cleanerDropsARequestThatExpiresWhileTheWorkerIsBusy() throws Exception {
        List<String> drops = new CopyOnWriteArrayList<>();
        CountDownLatch release = new CountDownLatch(1);

        try (RequestService service = new RequestService(SchedulerConfig.defaults(), CLOCK,
                (r, reason) -> drops.add(r.id() + ":" + reason))) {
            service.start();
            service.submit(new Request("busy", Priority.HIGH, NO_DEADLINE, () -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            awaitTrue("worker busy", () -> service.scheduler().inProgressCount() == 1);

            service.submit(new Request("doomed", Priority.LOW, CLOCK.millis() + 30));
            awaitTrue("cleaner drops 'doomed'", () -> drops.contains("doomed:DEADLINE_EXPIRED"));
            assertEquals(0, service.scheduler().waitingCount());
            release.countDown();
        }
    }

    /** Concern 1 under live load: three threads flood strict-deadline work while HIGH keeps arriving. */
    @Test
    void liveUrgentFlood_highStillMakesProgress() throws Exception {
        Map<String, Integer> executed = runLoad(SchedulerConfig.defaults(), Map.of(
                "urgent", new Load(3, () -> new Request(Priority.LOW, CLOCK.millis() + 80)),
                "high", new Load(1, () -> new Request(Priority.HIGH, NO_DEADLINE))));

        int total = executed.values().stream().mapToInt(Integer::intValue).sum();
        int high = executed.getOrDefault("high", 0);
        assertTrue(high * 10 >= total, "HIGH starved: " + executed);
    }

    /** Concern 2 under live load: three threads flood HIGH while MEDIUM (101 ms) and LOW keep arriving. */
    @Test
    void liveHighFlood_mediumAndLowStillMakeProgress() throws Exception {
        Map<String, Integer> executed = runLoad(SchedulerConfig.defaults().withAgingStepMillis(20), Map.of(
                "high", new Load(3, () -> new Request(Priority.HIGH, NO_DEADLINE)),
                "medium-101ms", new Load(1, () -> new Request(Priority.MEDIUM, CLOCK.millis() + 101)),
                "low", new Load(1, () -> new Request(Priority.LOW, NO_DEADLINE))));

        assertTrue(executed.getOrDefault("medium-101ms", 0) >= 5, "MEDIUM 101ms starved: " + executed);
        assertTrue(executed.getOrDefault("low", 0) >= 5, "LOW starved: " + executed);
    }

    // ------------------------------------------------------------------ load harness

    private record Load(int threads, Supplier<Request> factory) {
    }

    /**
     * Runs each load on its own submitter threads for one second against a live service. Every
     * request's work spins for ~300 us so the worker is the bottleneck. Also asserts that the
     * service never holds more than 10 tasks. Returns the number of executed requests per load.
     */
    private static Map<String, Integer> runLoad(SchedulerConfig config, Map<String, Load> loads) throws Exception {
        Map<String, AtomicInteger> executed = new ConcurrentHashMap<>();
        AtomicInteger maxObservedSize = new AtomicInteger();
        AtomicBoolean stop = new AtomicBoolean();
        List<Thread> submitters = new ArrayList<>();

        try (RequestService service = new RequestService(config, CLOCK, DropListener.NO_OP)) {
            service.start();
            loads.forEach((name, load) -> {
                AtomicInteger counter = executed.computeIfAbsent(name, k -> new AtomicInteger());
                for (int i = 0; i < load.threads(); i++) {
                    Thread t = new Thread(() -> {
                        while (!stop.get()) {
                            Request template = load.factory().get();
                            service.submit(new Request(template.id(), template.priority(),
                                    template.deadlineTimeMillis(), () -> {
                                        counter.incrementAndGet();
                                        spinMicros(300);
                                    }));
                            maxObservedSize.accumulateAndGet(service.scheduler().size(), Math::max);
                            Thread.onSpinWait();
                        }
                    }, "submitter-" + name + "-" + i);
                    submitters.add(t);
                    t.start();
                }
            });
            Thread.sleep(1_000);
            stop.set(true);
            for (Thread t : submitters) {
                t.join();
            }
        }
        assertTrue(maxObservedSize.get() <= 10, "size exceeded 10: " + maxObservedSize.get());
        Map<String, Integer> result = new java.util.TreeMap<>();
        executed.forEach((k, v) -> result.put(k, v.get()));
        return result;
    }

    private static void spinMicros(long micros) {
        long end = System.nanoTime() + micros * 1_000;
        while (System.nanoTime() < end) {
            Thread.onSpinWait();
        }
    }
}
