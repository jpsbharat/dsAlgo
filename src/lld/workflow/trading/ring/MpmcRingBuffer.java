package lld.workflow.trading.ring;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.function.Consumer;

/**
 * Bounded, lock-free, multi-producer / multi-consumer ring buffer in the style of the LMAX Disruptor.
 *
 * <h2>Semantics</h2>
 * Every consumer sees every event, in the same global order (the order producers claimed slots).
 * Consumers do not compete for events; a consumer that only acts on some events (e.g. one partition)
 * filters them. This is what keeps events for one key in order: with competing consumers, two
 * events for the same order could be taken by two consumers and handled in either order.
 *
 * <h2>Algorithm</h2>
 * <ul>
 *   <li><b>Claim.</b> A producer takes the next sequence with a CAS on the claim cursor. It may
 *       only take sequence {@code s} when every consumer has moved past {@code s - size} (the event that
 *       used the slot one lap earlier). Otherwise the buffer is full and {@link #tryPublish} returns
 *       {@link PublishResult#FULL} at once: producers never block or spin-wait on consumers.</li>
 *   <li><b>Publish.</b> The producer writes the event into slot {@code s & mask}, then stores the lap
 *       number {@code s >>> log2(size)} in that slot's availability flag (release). Producers publish
 *       independently, so a slow producer only delays consumers at its own sequence.</li>
 *   <li><b>Consume.</b> Each consumer owns a sequence. It reads slot {@code s} once the slot's flag
 *       equals the lap of {@code s} (acquire), handles it, then advances its sequence (release). That
 *       frees the slot for producers once every consumer has passed it.</li>
 *   <li><b>Close.</b> {@link #close} sets a bit in the claim cursor with a CAS, so no claim can
 *       succeed afterwards. Events claimed before it are still published and consumed;
 *       {@link #isDrained} reports when a consumer has handled all of them.</li>
 * </ul>
 * No locks are used anywhere: every shared variable is updated with a CAS or written by exactly one
 * thread (release) and read by others (acquire).
 *
 * <h2>False sharing</h2>
 * The claim cursor, the gating cache and each consumer's sequence live in a {@link PaddedLongArray}, so
 * each is on its own cache line: a consumer advancing its sequence does not disturb the other consumers,
 * and producers claiming slots do not disturb the fields consumers read on every event. The slot arrays
 * ({@code entries}, {@code published}) have padding at both ends, so they share no line with other
 * objects. Neighbouring slots <i>do</i> share lines, on purpose: consumers read slots in sequence, so
 * 16 flags per line means one cache miss per 16 events. Padding every slot would cost a miss per event
 * to save the brief contention when two producers publish adjacent slots at the same moment.
 * The LMAX Disruptor makes the same trade-off.
 *
 * @param <E> event type
 */
public final class MpmcRingBuffer<E> {

    public enum PublishResult {
        PUBLISHED,
        /** Every slot holds an event not yet seen by some consumer; try again later. */
        FULL,
        /** {@link #close()} was called; no more events are accepted. */
        CLOSED
    }

    private static final long CLOSED_BIT = 1L << 62;
    /** Padding at each end of the slot arrays, in elements: 128 bytes of ints, and of references (even uncompressed). */
    private static final int INT_PAD = PaddedLongArray.PAD_BYTES / Integer.BYTES;
    private static final int REF_PAD = PaddedLongArray.PAD_BYTES / Integer.BYTES;
    /** Indexes into {@link #cursors}. */
    private static final int CLAIM = 0;
    private static final int GATING_CACHE = 1;

    private final int size;
    private final int mask;
    private final int lapShift;
    /** Events; slot {@code i} is at index {@code REF_PAD + i}. */
    private final Object[] entries;
    /** Per slot (at {@code INT_PAD + i}): lap number of the last event published there; -1 before the first. */
    private final AtomicIntegerArray published;
    /**
     * {@code CLAIM}: next sequence to claim, plus {@link #CLOSED_BIT} once closed.
     * {@code GATING_CACHE}: cached minimum of the consumer sequences, so producers rarely scan them;
     * never above the true minimum. Each on its own cache line.
     */
    private final PaddedLongArray cursors = new PaddedLongArray(2);
    /** Per consumer: next sequence it will read. Written only by that consumer; each on its own cache line. */
    private final PaddedLongArray consumerSequences;
    private final int consumers;

    /**
     * @param size      number of slots; a power of two
     * @param consumers number of consumers, identified as {@code 0 .. consumers - 1}
     */
    public MpmcRingBuffer(int size, int consumers) {
        if (size < 2 || Integer.bitCount(size) != 1) {
            throw new IllegalArgumentException("size must be a power of two >= 2: " + size);
        }
        if (consumers <= 0) {
            throw new IllegalArgumentException("consumers must be positive: " + consumers);
        }
        this.size = size;
        this.mask = size - 1;
        this.lapShift = Integer.numberOfTrailingZeros(size);
        this.entries = new Object[REF_PAD + size + REF_PAD];
        this.published = new AtomicIntegerArray(INT_PAD + size + INT_PAD);
        for (int i = 0; i < size; i++) {
            published.set(INT_PAD + i, -1);
        }
        this.consumers = consumers;
        this.consumerSequences = new PaddedLongArray(consumers);
    }

    /** Publishes {@code event} to all consumers without blocking. Safe to call from any thread. */
    public PublishResult tryPublish(E event) {
        Objects.requireNonNull(event, "event");
        long sequence;
        while (true) {
            long cursor = cursors.get(CLAIM);
            if ((cursor & CLOSED_BIT) != 0) {
                return PublishResult.CLOSED;
            }
            long wrapPoint = cursor - size;  // the sequence that last used this slot
            if (wrapPoint >= cursors.get(GATING_CACHE)) {
                long slowest = minConsumerSequence();
                cursors.set(GATING_CACHE, slowest);
                if (wrapPoint >= slowest) {
                    return PublishResult.FULL;
                }
            }
            if (cursors.compareAndSet(CLAIM, cursor, cursor + 1)) {
                sequence = cursor;
                break;
            }
            // Lost the race to another producer (or to close()): re-read and retry.
        }
        int slot = (int) (sequence & mask);
        entries[REF_PAD + slot] = event;                                      // plain write ...
        published.setRelease(INT_PAD + slot, (int) (sequence >>> lapShift));  // ... made visible by this release
        return PublishResult.PUBLISHED;
    }

    /**
     * Hands up to {@code limit} published events, in order, to {@code handler} on the calling thread.
     * Only one thread may drain a given consumer at a time. If the handler throws, the event still
     * counts as consumed and the exception propagates.
     *
     * @return number of events handled; 0 if none was available
     */
    public int drain(int consumer, Consumer<? super E> handler, int limit) {
        checkConsumer(consumer);
        long next = consumerSequences.get(consumer);
        int handled = 0;
        while (handled < limit) {
            int slot = (int) (next & mask);
            if (published.getAcquire(INT_PAD + slot) != (int) (next >>> lapShift)) {
                break;  // not published yet
            }
            @SuppressWarnings("unchecked")
            E event = (E) entries[REF_PAD + slot];
            handled++;
            next++;
            try {
                handler.accept(event);
            } finally {
                consumerSequences.setRelease(consumer, next);  // frees the slot once every consumer has passed it
            }
        }
        return handled;
    }

    /** True if {@code consumer} has at least one published event waiting. */
    public boolean hasAvailable(int consumer) {
        checkConsumer(consumer);
        long next = consumerSequences.get(consumer);
        return published.getAcquire(INT_PAD + (int) (next & mask)) == (int) (next >>> lapShift);
    }

    /** Stops accepting events. Events already claimed are still delivered. Idempotent. */
    public void close() {
        while (true) {
            long cursor = cursors.get(CLAIM);
            if ((cursor & CLOSED_BIT) != 0 || cursors.compareAndSet(CLAIM, cursor, cursor | CLOSED_BIT)) {
                return;
            }
        }
    }

    public boolean isClosed() {
        return (cursors.get(CLAIM) & CLOSED_BIT) != 0;
    }

    /** True once the buffer is closed and {@code consumer} has handled every event published before that. */
    public boolean isDrained(int consumer) {
        checkConsumer(consumer);
        long cursor = cursors.get(CLAIM);
        return (cursor & CLOSED_BIT) != 0 && consumerSequences.get(consumer) == (cursor & ~CLOSED_BIT);
    }

    public int size() {
        return size;
    }

    public int consumers() {
        return consumers;
    }

    /** Events claimed but not yet handled by the slowest consumer. A snapshot; may be stale at once. */
    public long backlog() {
        return (cursors.get(CLAIM) & ~CLOSED_BIT) - minConsumerSequence();
    }

    private long minConsumerSequence() {
        long min = Long.MAX_VALUE;
        for (int i = 0; i < consumers; i++) {
            min = Math.min(min, consumerSequences.get(i));
        }
        return min;
    }

    private void checkConsumer(int consumer) {
        if (consumer < 0 || consumer >= consumers) {
            throw new IndexOutOfBoundsException("consumer " + consumer + " of " + consumers);
        }
    }
}
