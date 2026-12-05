package lld.workflow.trading.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;

import org.junit.jupiter.api.Test;

class OffHeapMemoryTest {

    @Test
    void buffersAreDirectZeroedExactSizeAndCacheLineAligned() {
        for (int bytes : new int[] {0, 1, 63, 64, 99, 4096, 100_003}) {
            ByteBuffer buffer = OffHeapMemory.allocate(bytes);

            assertTrue(buffer.isDirect());
            assertEquals(bytes, buffer.capacity());
            if (bytes > 0) {
                // for a direct buffer this is the native address modulo 64
                assertEquals(0, buffer.alignmentOffset(0, 8), "8-byte aligned");
                assertEquals(0, buffer.alignmentOffset(0, OffHeapMemory.CACHE_LINE), "cache-line aligned");
                assertEquals(0, buffer.get(bytes - 1));
            }
        }
    }

    @Test
    void negativeSizeIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> OffHeapMemory.allocate(-1));
    }
}
