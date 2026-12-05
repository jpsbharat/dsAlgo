package lld.workflow.trading.ring;

import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Fixed number of atomic {@code long} counters, each on its own cache line, so that threads writing
 * different counters never slow each other down (false sharing).
 *
 * <p>Counters are {@value #PAD_BYTES} bytes apart, and the first and last are that far from the array's
 * ends, so they share no cache line with each other or with neighbouring objects. 128 bytes rather
 * than 64 because x86 CPUs prefetch cache lines in adjacent pairs.
 *
 * <p>It is backed by one {@link AtomicLongArray}. Array elements have a guaranteed layout, so the padding
 * cannot be undone by the JVM, whereas padding fields in a class relies on how the JVM orders them.
 * Measured on this project's build machine: 4 threads each writing their own counter took ~1,100 ms with
 * the counters packed together, ~110 ms padded, and 70-480 ms (depending on the allocator) as separate
 * {@code AtomicLong} objects.
 */
public final class PaddedLongArray {

    /** Distance between counters, in bytes. */
    public static final int PAD_BYTES = 128;
    static final int STRIDE = PAD_BYTES / Long.BYTES;

    private final AtomicLongArray values;
    private final int length;

    public PaddedLongArray(int length) {
        if (length <= 0) {
            throw new IllegalArgumentException("length must be positive: " + length);
        }
        this.length = length;
        this.values = new AtomicLongArray((length + 2) * STRIDE);
    }

    /** Array index of counter {@code i}: one stride of padding before the first counter. */
    static int slot(int i) {
        return (i + 1) * STRIDE;
    }

    public int length() {
        return length;
    }

    public long get(int i) {
        return values.get(slot(i));
    }

    public long getAcquire(int i) {
        return values.getAcquire(slot(i));
    }

    public void set(int i, long value) {
        values.set(slot(i), value);
    }

    public void setRelease(int i, long value) {
        values.setRelease(slot(i), value);
    }

    public boolean compareAndSet(int i, long expected, long value) {
        return values.compareAndSet(slot(i), expected, value);
    }
}
