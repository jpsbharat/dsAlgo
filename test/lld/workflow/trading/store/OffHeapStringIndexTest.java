package lld.workflow.trading.store;

import static lld.workflow.trading.store.OffHeapStringIndex.MISSING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class OffHeapStringIndexTest {

    private final OffHeapStringIndex index = new OffHeapStringIndex(4, 8);

    @Test
    void storesAndFindsKeys() {
        assertTrue(index.putIfAbsent("ORD-1", 11));
        assertTrue(index.putIfAbsent("ORD-2", 22));

        assertEquals(11, index.get("ORD-1"));
        assertEquals(22, index.get("ORD-2"));
        assertEquals(MISSING, index.get("ORD-3"));
        assertTrue(index.contains("ORD-1"));
        assertFalse(index.contains("ORD-3"));
        assertEquals(2, index.size());
    }

    @Test
    void duplicateKeyIsRefusedAndKeepsTheOriginalValue() {
        index.putIfAbsent("K", 1);

        assertFalse(index.putIfAbsent("K", 2));
        assertEquals(1, index.get("K"));
        assertEquals(1, index.size());
    }

    @Test
    void keysDifferingOnlyInLengthOrCaseAreDistinct() {
        index.putIfAbsent("AB", 1);
        index.putIfAbsent("ABC", 2);
        index.putIfAbsent("ab", 3);

        assertEquals(1, index.get("AB"));
        assertEquals(2, index.get("ABC"));
        assertEquals(3, index.get("ab"));
        assertEquals(MISSING, index.get("A"));
    }

    @Test
    void keysWithTheSameHashCodeAreBothFound() {
        assertEquals("Aa".hashCode(), "BB".hashCode());
        index.putIfAbsent("Aa", 1);
        index.putIfAbsent("BB", 2);

        assertEquals(1, index.get("Aa"));
        assertEquals(2, index.get("BB"));
    }

    @Test
    void fullIndexRefusesNewKeysButStillAnswersLookupsAndDuplicates() {
        for (int i = 0; i < 4; i++) {
            index.putIfAbsent("K" + i, i);
        }
        assertTrue(index.isFull());

        assertThrows(IllegalStateException.class, () -> index.putIfAbsent("K9", 9));
        assertFalse(index.putIfAbsent("K0", 99), "a duplicate is reported as such even when full");
        assertEquals(3, index.get("K3"));
        assertEquals(MISSING, index.get("K9"));
    }

    @Test
    void largeIndexFindsEveryKey() {
        int n = 50_000;
        OffHeapStringIndex big = new OffHeapStringIndex(n, 20);
        for (int i = 0; i < n; i++) {
            assertTrue(big.putIfAbsent("EXEC-" + i, i));
        }
        for (int i = 0; i < n; i++) {
            assertEquals(i, big.get("EXEC-" + i));
        }
        assertEquals(MISSING, big.get("EXEC-" + n));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "TOO-LONG-KEY", "Łódź", "tab\there"})
    void invalidKeysAreRefused(String key) {
        assertThrows(IllegalArgumentException.class, () -> index.putIfAbsent(key, 1));
        assertThrows(IllegalArgumentException.class, () -> index.get(key));
    }

    @Test
    void nonAsciiKeyNeverMatchesAnAsciiKeyWithTheSameLowByte() {
        index.putIfAbsent("A", 1);   // 'Ł' is U+0141; its low byte is 0x41 = 'A'
        assertThrows(IllegalArgumentException.class, () -> index.get("Ł"));
    }

    @Test
    void invalidSizingIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new OffHeapStringIndex(0, 8));
        assertThrows(IllegalArgumentException.class, () -> new OffHeapStringIndex(4, 0));
        assertThrows(IllegalArgumentException.class, () -> new OffHeapStringIndex(4, 128));
    }

    @Test
    void memoryIsReservedOffHeapUpFront() {
        // 4 entries * (8-byte value + 1 + 8 key bytes) + 8 buckets * 4 bytes
        assertEquals(4 * 17 + 8 * 4, index.offHeapBytes());
    }
}
