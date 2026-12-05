package lld.workflow.trading.ring;

import static lld.workflow.trading.ring.MpmcRingBuffer.PublishResult.CLOSED;
import static lld.workflow.trading.ring.MpmcRingBuffer.PublishResult.FULL;
import static lld.workflow.trading.ring.MpmcRingBuffer.PublishResult.PUBLISHED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class MpmcRingBufferTest {

    private final MpmcRingBuffer<String> ring = new MpmcRingBuffer<>(4, 2);

    private List<String> drainAll(int consumer) {
        List<String> seen = new ArrayList<>();
        ring.drain(consumer, seen::add, Integer.MAX_VALUE);
        return seen;
    }

    @Test
    void everyConsumerSeesEveryEventInPublishOrder() {
        ring.tryPublish("a");
        ring.tryPublish("b");
        ring.tryPublish("c");

        assertEquals(List.of("a", "b", "c"), drainAll(0));
        assertEquals(List.of("a", "b", "c"), drainAll(1), "consumers do not compete for events");
        assertEquals(List.of(), drainAll(0), "nothing is delivered twice");
    }

    @Test
    void drainRespectsTheLimit() {
        ring.tryPublish("a");
        ring.tryPublish("b");
        List<String> seen = new ArrayList<>();

        assertEquals(1, ring.drain(0, seen::add, 1));
        assertEquals(1, ring.drain(0, seen::add, 1));
        assertEquals(0, ring.drain(0, seen::add, 1));
        assertEquals(List.of("a", "b"), seen);
    }

    @Test
    void fullUntilTheSlowestConsumerFreesASlot() {
        for (String e : List.of("a", "b", "c", "d")) {
            assertEquals(PUBLISHED, ring.tryPublish(e));
        }
        assertEquals(FULL, ring.tryPublish("e"));
        assertEquals(4, ring.backlog());

        drainAll(0);
        assertEquals(FULL, ring.tryPublish("e"), "consumer 1 has not read slot 0 yet");

        ring.drain(1, e -> { }, 1);
        assertEquals(PUBLISHED, ring.tryPublish("e"), "slot 0 is free once both consumers passed it");
        assertEquals(FULL, ring.tryPublish("f"));
        assertEquals(List.of("b", "c", "d", "e"), drainAll(1));
    }

    @Test
    void wrapsAroundManyLapsWithoutLosingOrder() {
        List<String> seen = new ArrayList<>();
        for (int i = 0; i < 1_000; i++) {
            assertEquals(PUBLISHED, ring.tryPublish("e" + i));
            ring.drain(0, seen::add, 10);
            ring.drain(1, e -> { }, 10);
        }
        for (int i = 0; i < 1_000; i++) {
            assertEquals("e" + i, seen.get(i));
        }
    }

    @Test
    void handlerExceptionConsumesTheEventAndPropagates() {
        ring.tryPublish("bad");
        ring.tryPublish("good");

        assertThrows(IllegalStateException.class, () -> ring.drain(0, e -> {
            throw new IllegalStateException(e);
        }, 10));

        assertEquals(List.of("good"), drainAll(0), "the bad event is not redelivered");
    }

    @Test
    void closeRejectsNewEventsButDeliversEarlierOnes() {
        ring.tryPublish("a");
        assertFalse(ring.isDrained(0));

        ring.close();
        ring.close();  // idempotent

        assertTrue(ring.isClosed());
        assertEquals(CLOSED, ring.tryPublish("b"));
        assertFalse(ring.isDrained(0), "'a' is still to be delivered");
        assertEquals(List.of("a"), drainAll(0));
        assertTrue(ring.isDrained(0));
        assertFalse(ring.isDrained(1));
    }

    @Test
    void invalidUseIsRefused() {
        assertThrows(NullPointerException.class, () -> ring.tryPublish(null));
        assertThrows(IllegalArgumentException.class, () -> new MpmcRingBuffer<>(3, 1), "not a power of two");
        assertThrows(IllegalArgumentException.class, () -> new MpmcRingBuffer<>(1, 1), "too small");
        assertThrows(IllegalArgumentException.class, () -> new MpmcRingBuffer<>(4, 0), "no consumers");
        assertEquals(4, ring.size());
        assertEquals(2, ring.consumers());
    }

    /**
     * Many producers and consumers on a small ring (so it wraps and fills constantly). Every consumer
     * must receive every event exactly once, each producer's events in the order it published them, and
     * all consumers must see the same global order.
     */
    @RepeatedTest(3)
    @Timeout(30)  // normally a few seconds; a broken ring hangs its consumers, so fail fast
    void concurrentProducersAndConsumers() throws Exception {
        int producers = 4;
        int consumers = 3;
        int perProducer = 50_000;
        MpmcRingBuffer<Long> ring = new MpmcRingBuffer<>(64, consumers);
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();

        long[][] lastSeen = new long[consumers][producers];
        long[] orderHash = new long[consumers];
        long[] received = new long[consumers];
        AtomicBoolean orderViolated = new AtomicBoolean();
        for (int c = 0; c < consumers; c++) {
            int consumer = c;
            java.util.Arrays.fill(lastSeen[c], -1);
            threads.add(Thread.ofPlatform().unstarted(() -> {
                await(start);
                BackoffIdleStrategy idle = new BackoffIdleStrategy();
                while (!ring.isDrained(consumer)) {
                    int n = ring.drain(consumer, event -> {
                        int producer = (int) (event >>> 32);
                        long seq = event & 0xFFFF_FFFFL;
                        if (seq != lastSeen[consumer][producer] + 1) {
                            orderViolated.set(true);
                        }
                        lastSeen[consumer][producer] = seq;
                        orderHash[consumer] = orderHash[consumer] * 31 + event;
                        received[consumer]++;
                    }, 128);
                    if (n == 0) {
                        idle.idle();
                    } else {
                        idle.reset();
                    }
                }
            }));
        }
        List<Thread> producerThreads = new ArrayList<>();
        for (int p = 0; p < producers; p++) {
            long producer = p;
            producerThreads.add(Thread.ofPlatform().unstarted(() -> {
                await(start);
                for (long seq = 0; seq < perProducer; seq++) {
                    Long event = (producer << 32) | seq;
                    while (ring.tryPublish(event) == FULL) {
                        Thread.yield();  // let consumers make room, even on one CPU
                    }
                }
            }));
        }
        threads.addAll(producerThreads);
        threads.forEach(Thread::start);
        start.countDown();
        for (Thread t : producerThreads) {
            t.join();
        }
        ring.close();
        for (Thread t : threads) {
            t.join();
        }

        assertFalse(orderViolated.get(), "a producer's events arrived out of order or twice");
        for (int c = 0; c < consumers; c++) {
            assertEquals((long) producers * perProducer, received[c], "consumer " + c + " missed events");
            for (int p = 0; p < producers; p++) {
                assertEquals(perProducer - 1, lastSeen[c][p]);
            }
            assertEquals(orderHash[0], orderHash[c], "consumers saw different global orders");
        }
    }

    /** Producers racing with close(): every event accepted before close is delivered; none after. */
    @RepeatedTest(3)
    @Timeout(60)
    void closeWhilePublishingLosesNoAcceptedEvent() throws Exception {
        MpmcRingBuffer<Long> ring = new MpmcRingBuffer<>(1024, 2);
        AtomicLong accepted = new AtomicLong();
        long[] received = new long[2];
        List<Thread> producers = new ArrayList<>();
        for (int p = 0; p < 4; p++) {
            producers.add(Thread.ofPlatform().start(() -> {
                while (true) {
                    var result = ring.tryPublish(1L);
                    if (result == PUBLISHED) {
                        accepted.incrementAndGet();
                    } else if (result == CLOSED) {
                        return;
                    } else {
                        Thread.yield();  // full: let consumers make room
                    }
                }
            }));
        }
        List<Thread> consumers = new ArrayList<>();
        for (int c = 0; c < 2; c++) {
            int consumer = c;
            consumers.add(Thread.ofPlatform().start(() -> {
                while (!ring.isDrained(consumer)) {
                    int n = ring.drain(consumer, e -> { }, 64);
                    received[consumer] += n;
                    if (n == 0) {
                        Thread.yield();
                    }
                }
            }));
        }
        Thread.sleep(50);
        ring.close();
        for (Thread t : producers) {
            t.join();
        }
        for (Thread t : consumers) {
            t.join();
        }

        assertTrue(accepted.get() > 0);
        assertEquals(accepted.get(), received[0]);
        assertEquals(accepted.get(), received[1]);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
