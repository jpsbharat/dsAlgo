package lld.workflow.trading.store;

import java.nio.ByteBuffer;

/**
 * Allocates the direct buffers behind the off-heap stores. Each buffer starts on a 64-byte cache-line
 * boundary and has at least {@value #GUARD_BYTES} unused bytes on each side.
 *
 * <p>Direct buffers come from the native allocator and can sit right next to each other, so without
 * the guard bytes the first or last cache line of one partition's store could be shared with another
 * partition's store, which another thread writes (false sharing).
 */
public final class OffHeapMemory {

    public static final int CACHE_LINE = 64;
    /** Two cache lines, because x86 CPUs prefetch cache lines in adjacent pairs. */
    public static final int GUARD_BYTES = 2 * CACHE_LINE;

    private OffHeapMemory() {
    }

    /** A zeroed, cache-line-aligned direct buffer of exactly {@code bytes} capacity, with guard bytes around it. */
    public static ByteBuffer allocate(int bytes) {
        if (bytes < 0) {
            throw new IllegalArgumentException("bytes must not be negative: " + bytes);
        }
        // guard + up to (CACHE_LINE - 1) bytes lost to alignment + data + guard
        ByteBuffer raw = ByteBuffer.allocateDirect(Math.addExact(bytes, 2 * GUARD_BYTES + CACHE_LINE));
        raw.position(GUARD_BYTES);
        ByteBuffer aligned = raw.alignedSlice(CACHE_LINE);
        return aligned.slice(0, bytes);
    }
}
