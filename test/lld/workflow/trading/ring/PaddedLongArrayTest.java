package lld.workflow.trading.ring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PaddedLongArrayTest {

    @Test
    void countersAreAtLeast128BytesApartAndFromTheArrayEnds() {
        int length = 5;
        int backingLength = (length + 2) * PaddedLongArray.STRIDE;
        for (int i = 0; i < length; i++) {
            int bytesFromStart = PaddedLongArray.slot(i) * Long.BYTES;
            int bytesToEnd = (backingLength - 1 - PaddedLongArray.slot(i)) * Long.BYTES;
            assertTrue(bytesFromStart >= 128, "counter " + i + " too close to the array start");
            assertTrue(bytesToEnd >= 128, "counter " + i + " too close to the array end");
            if (i > 0) {
                assertEquals(128, (PaddedLongArray.slot(i) - PaddedLongArray.slot(i - 1)) * Long.BYTES);
            }
        }
    }

    @Test
    void countersAreIndependentAtomics() {
        PaddedLongArray counters = new PaddedLongArray(3);

        counters.set(0, 10);
        counters.setRelease(1, 20);
        assertTrue(counters.compareAndSet(2, 0, 30));
        assertFalse(counters.compareAndSet(2, 0, 99), "stale expected value");

        assertEquals(10, counters.get(0));
        assertEquals(20, counters.getAcquire(1));
        assertEquals(30, counters.get(2));
        assertEquals(3, counters.length());
        assertThrows(IllegalArgumentException.class, () -> new PaddedLongArray(0));
    }
}
