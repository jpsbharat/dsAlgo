package lld.workflow.trading.store;

import lld.workflow.trading.model.FieldLimits;

import java.nio.ByteBuffer;

/**
 * Fixed-capacity map from a short ASCII key to a {@code long} value, held entirely off-heap.
 * Used to look up an order by client order id and to detect duplicate execution ids.
 *
 * <p>Layout:
 * <ul>
 *   <li>entries: {@code capacity} fixed-size records of [value: 8 bytes][key: 1 + maxKeyLength bytes],
 *       filled in insertion order;</li>
 *   <li>table: open-addressing hash table (linear probing) of {@code int} entry numbers, where 0 means
 *       "empty" and {@code n} means entry {@code n - 1}. Its size is a power of two at least twice the
 *       capacity, so the load factor stays at or below 0.5.</li>
 * </ul>
 * Lookups and inserts allocate nothing. Keys cannot be removed: the index covers one trading day.
 *
 * <p>Not thread-safe: the caller must serialise access.
 */
public final class OffHeapStringIndex {

    /** Returned by {@link #get} when the key is absent. */
    public static final long MISSING = -1L;

    private static final int VALUE_OFFSET = 0;
    private static final int KEY_OFFSET = Long.BYTES;

    private final int capacity;
    private final int maxKeyLength;
    private final int entrySize;
    private final int tableMask;
    private final ByteBuffer entries;
    private final ByteBuffer table;
    private int size;

    public OffHeapStringIndex(int capacity, int maxKeyLength) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive: " + capacity);
        }
        if (maxKeyLength <= 0 || maxKeyLength > Byte.MAX_VALUE) {
            throw new IllegalArgumentException("maxKeyLength must be in 1..127: " + maxKeyLength);
        }
        this.capacity = capacity;
        this.maxKeyLength = maxKeyLength;
        this.entrySize = KEY_OFFSET + Ascii.fieldSize(maxKeyLength);
        int tableSize = Integer.highestOneBit(Math.max(2, capacity) * 2 - 1) << 1; // next pow2 >= 2 * capacity
        this.tableMask = tableSize - 1;
        this.entries = OffHeapMemory.allocate(Math.multiplyExact(capacity, entrySize));
        this.table = OffHeapMemory.allocate(Math.multiplyExact(tableSize, Integer.BYTES));
    }

    /**
     * Adds {@code key -> value}.
     *
     * @return {@code false} (and changes nothing) if the key is already present
     * @throws IllegalStateException    if the index is full
     * @throws IllegalArgumentException if the key is blank, too long or not printable ASCII
     */
    public boolean putIfAbsent(String key, long value) {
        checkKey(key);
        int bucket = findBucket(key);
        if (table.getInt(bucket * Integer.BYTES) != 0) {
            return false;
        }
        if (size == capacity) {
            throw new IllegalStateException("index is full (capacity " + capacity + ")");
        }
        int entryOffset = size * entrySize;
        entries.putLong(entryOffset + VALUE_OFFSET, value);
        Ascii.put(entries, entryOffset + KEY_OFFSET, key, maxKeyLength);
        size++;
        table.putInt(bucket * Integer.BYTES, size); // entry number = index + 1
        return true;
    }

    /** Returns the value for {@code key}, or {@link #MISSING}. */
    public long get(String key) {
        checkKey(key);
        int entryNumber = table.getInt(findBucket(key) * Integer.BYTES);
        return entryNumber == 0 ? MISSING : entries.getLong((entryNumber - 1) * entrySize + VALUE_OFFSET);
    }

    public boolean contains(String key) {
        return get(key) != MISSING;
    }

    public int size() {
        return size;
    }

    public int capacity() {
        return capacity;
    }

    public boolean isFull() {
        return size == capacity;
    }

    /** Total off-heap bytes reserved by this index. */
    public long offHeapBytes() {
        return (long) entries.capacity() + table.capacity();
    }

    /**
     * Copy of the used entries, for moving the index to another node. The hash table is not copied:
     * {@link #restore} rebuilds it, so the copy can be restored into an index of a different capacity.
     */
    public Snapshot snapshot() {
        byte[] used = new byte[size * entrySize];
        entries.get(0, used);
        return new Snapshot(size, used);
    }

    /**
     * Recreates an index from a {@link #snapshot()}.
     *
     * @throws IllegalArgumentException if the snapshot has more entries than {@code capacity}, or was
     *                                  taken from an index with a different key length
     */
    public static OffHeapStringIndex restore(int capacity, int maxKeyLength, Snapshot snapshot) {
        OffHeapStringIndex index = new OffHeapStringIndex(capacity, maxKeyLength);
        if (snapshot.size() > capacity) {
            throw new IllegalArgumentException("snapshot has " + snapshot.size() + " keys; capacity is " + capacity);
        }
        if (snapshot.entries().length != snapshot.size() * index.entrySize) {
            throw new IllegalArgumentException("snapshot was taken with a different key length");
        }
        index.entries.put(0, snapshot.entries());
        for (int i = 0; i < snapshot.size(); i++) {
            String key = Ascii.get(index.entries, i * index.entrySize + KEY_OFFSET);
            int bucket = index.findBucket(key);
            index.table.putInt(bucket * Integer.BYTES, i + 1);
        }
        index.size = snapshot.size();
        return index;
    }

    /** Entries of an {@link OffHeapStringIndex}, copied on-heap for transfer. */
    public record Snapshot(int size, byte[] entries) {
    }

    /** Bucket holding {@code key}, or the empty bucket where it would go. */
    private int findBucket(String key) {
        int bucket = mix(key.hashCode()) & tableMask;
        while (true) {
            int entryNumber = table.getInt(bucket * Integer.BYTES);
            if (entryNumber == 0 || Ascii.equalsString(entries, (entryNumber - 1) * entrySize + KEY_OFFSET, key)) {
                return bucket;
            }
            bucket = (bucket + 1) & tableMask;
        }
    }

    private void checkKey(String key) {
        // Printable ASCII only: a non-ASCII char could otherwise compare equal to a stored byte.
        if (!FieldLimits.isValidText(key, maxKeyLength)) {
            throw new IllegalArgumentException("key must be 1.." + maxKeyLength + " printable ASCII chars: " + key);
        }
    }

    /** Spreads String.hashCode so similar keys ("ORD-1", "ORD-2", ...) do not cluster. */
    private static int mix(int h) {
        h *= 0x9E3779B9;
        return h ^ (h >>> 16);
    }
}
