package lld.workflow.trading.store;

import lld.workflow.trading.model.Execution;
import lld.workflow.trading.model.FieldLimits;
import lld.workflow.trading.model.OrderStatus;

import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.Optional;

/**
 * Off-heap store of each order's {@link Execution} state: status, exchange order id, fill totals and
 * reason text.
 *
 * <p>Exactly one record per order, at the same slot as the order (see {@link OrderIdScheme}), in one
 * direct {@link ByteBuffer} of fixed-size records. Updates change fields in place and allocate nothing.
 * {@link #read} copies a record into an on-heap {@link Execution} snapshot.
 *
 * <p><b>Status.</b> A terminal status (FILLED, CANCELED, REJECTED) is final. Otherwise the status is
 * worked out after every update from two flags and the filled quantity, so undoing a pending cancel
 * needs no memory of the status before it:
 * <pre>
 * cancel pending                -> PENDING_CANCEL
 * else some quantity filled     -> PARTIALLY_FILLED
 * else acknowledged             -> NEW
 * else                          -> PENDING_NEW
 * </pre>
 *
 * <p>This store does not enforce lifecycle rules: the workflows check a transition is allowed before
 * applying it. It does keep totals consistent and refuses overfills.
 *
 * <p>Not thread-safe: the caller must serialise access (the trading system does).
 */
public final class OffHeapExecutionStore {

    private static final int ORDER_ID = 0;
    private static final int ORDER_QTY = ORDER_ID + Long.BYTES;
    private static final int CUM_QTY = ORDER_QTY + Long.BYTES;
    private static final int CUM_NOTIONAL = CUM_QTY + Long.BYTES;
    private static final int LAST_QTY = CUM_NOTIONAL + Long.BYTES;
    private static final int LAST_PX = LAST_QTY + Long.BYTES;
    private static final int LAST_UPDATE_TIME = LAST_PX + Long.BYTES;
    private static final int FILL_COUNT = LAST_UPDATE_TIME + Long.BYTES;
    private static final int STATUS = FILL_COUNT + Integer.BYTES;
    private static final int FLAGS = STATUS + 1;
    private static final int EXCHANGE_ORDER_ID = FLAGS + 1;
    private static final int TEXT = EXCHANGE_ORDER_ID + Ascii.fieldSize(FieldLimits.EXCHANGE_ORDER_ID);
    static final int RECORD_SIZE = TEXT + Ascii.fieldSize(FieldLimits.TEXT);

    /** The exchange has acknowledged the order (by ACK, or implicitly by a FILL). */
    private static final int ACKED = 1;
    /** A cancel request is outstanding at the exchange. */
    private static final int CANCEL_PENDING = 2;

    private final int capacity;
    private final OrderIdScheme ids;
    private final ByteBuffer records;
    /** Number of records; records are created in slot order. */
    private int size;

    public OffHeapExecutionStore(int capacity) {
        this(capacity, OrderIdScheme.SINGLE);
    }

    public OffHeapExecutionStore(int capacity, OrderIdScheme ids) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive: " + capacity);
        }
        this.capacity = capacity;
        this.ids = Objects.requireNonNull(ids, "ids");
        this.records = OffHeapMemory.allocate(Math.multiplyExact(capacity, RECORD_SIZE));
    }

    /** Copy of the stored executions, for moving the store to another node. */
    public Snapshot snapshot() {
        byte[] used = new byte[size * RECORD_SIZE];
        records.get(0, used);
        return new Snapshot(ids, size, used);
    }

    /**
     * Recreates a store from a {@link #snapshot()}.
     *
     * @throws IllegalArgumentException if the snapshot holds more executions than {@code capacity}
     */
    public static OffHeapExecutionStore restore(int capacity, Snapshot snapshot) {
        if (snapshot.size() > capacity) {
            throw new IllegalArgumentException("snapshot has " + snapshot.size() + " executions; capacity is "
                    + capacity);
        }
        OffHeapExecutionStore store = new OffHeapExecutionStore(capacity, snapshot.ids());
        store.records.put(0, snapshot.records());
        store.size = snapshot.size();
        return store;
    }

    /** Executions of an {@link OffHeapExecutionStore}, copied on-heap for transfer. */
    public record Snapshot(OrderIdScheme ids, int size, byte[] records) {
    }

    /**
     * Creates the {@link OrderStatus#PENDING_NEW} execution of a newly stored order.
     *
     * @throws IllegalStateException if {@code orderId} is not the next id in sequence or the store is full
     */
    public void create(long orderId, long orderQty, long time) {
        if (size == capacity) {
            throw new IllegalStateException("execution store is full (capacity " + capacity + ")");
        }
        if (orderId != ids.orderId(size)) {
            throw new IllegalStateException("expected orderId " + ids.orderId(size) + " but got " + orderId);
        }
        int base = size * RECORD_SIZE;
        records.putLong(base + ORDER_ID, orderId);
        records.putLong(base + ORDER_QTY, orderQty);
        records.putLong(base + CUM_QTY, 0L);
        records.putLong(base + CUM_NOTIONAL, 0L);
        records.putLong(base + LAST_QTY, 0L);
        records.putLong(base + LAST_PX, 0L);
        records.putLong(base + LAST_UPDATE_TIME, time);
        records.putInt(base + FILL_COUNT, 0);
        records.put(base + STATUS, (byte) OrderStatus.PENDING_NEW.ordinal());
        records.put(base + FLAGS, (byte) 0);
        Ascii.put(records, base + EXCHANGE_ORDER_ID, null, FieldLimits.EXCHANGE_ORDER_ID);
        Ascii.put(records, base + TEXT, null, FieldLimits.TEXT);
        size++;
    }

    /** Records an exchange ACK: status becomes {@link OrderStatus#NEW} (or stays PENDING_CANCEL). */
    public void applyAck(long orderId, String exchangeOrderId, long time) {
        int base = checkedOffset(orderId);
        Ascii.put(records, base + EXCHANGE_ORDER_ID, exchangeOrderId, FieldLimits.EXCHANGE_ORDER_ID);
        setFlag(base, ACKED);
        update(base, liveStatus(base), time);
    }

    /**
     * Records a fill: adds it to the totals and marks the order acknowledged. A fill of the whole
     * open quantity makes the order FILLED, which also ends a pending cancel.
     * All checks happen before anything is written, so a refused fill changes nothing.
     *
     * @param exchangeOrderId stored only if none is stored yet; may be {@code null}
     * @throws IllegalArgumentException if the fill is not positive or is larger than the open quantity
     * @throws ArithmeticException      if the notional overflows a {@code long}
     */
    public void applyFill(long orderId, long qty, long px, String exchangeOrderId, long time) {
        int base = checkedOffset(orderId);
        if (qty <= 0 || px <= 0) {
            throw new IllegalArgumentException("fill qty and px must be positive: " + qty + " @ " + px);
        }
        long orderQty = records.getLong(base + ORDER_QTY);
        long cumQty = records.getLong(base + CUM_QTY);
        if (qty > orderQty - cumQty) {
            throw new IllegalArgumentException("overfill: " + qty + " > leaves " + (orderQty - cumQty));
        }
        long newCumNotional = Math.addExact(records.getLong(base + CUM_NOTIONAL), Math.multiplyExact(qty, px));
        if (exchangeOrderId != null && Ascii.isEmpty(records, base + EXCHANGE_ORDER_ID)) {
            Ascii.put(records, base + EXCHANGE_ORDER_ID, exchangeOrderId, FieldLimits.EXCHANGE_ORDER_ID);
        }
        long newCumQty = cumQty + qty;
        records.putLong(base + CUM_QTY, newCumQty);
        records.putLong(base + CUM_NOTIONAL, newCumNotional);
        records.putLong(base + LAST_QTY, qty);
        records.putLong(base + LAST_PX, px);
        records.putInt(base + FILL_COUNT, records.getInt(base + FILL_COUNT) + 1);
        setFlag(base, ACKED);
        if (newCumQty == orderQty) {
            clearFlag(base, CANCEL_PENDING);
            update(base, OrderStatus.FILLED, time);
        } else {
            update(base, liveStatus(base), time);
        }
    }

    /**
     * Marks the order {@link OrderStatus#REJECTED}: refused by the exchange, or not routable.
     * A reason longer than the text field is truncated.
     */
    public void reject(long orderId, String reason, long time) {
        terminate(checkedOffset(orderId), OrderStatus.REJECTED, reason, time);
    }

    /** Marks the order {@link OrderStatus#CANCELED}; nothing more can fill. */
    public void applyCanceled(long orderId, String text, long time) {
        terminate(checkedOffset(orderId), OrderStatus.CANCELED, text, time);
    }

    /** Records that a cancel request was sent: status becomes {@link OrderStatus#PENDING_CANCEL}. */
    public void markCancelPending(long orderId, long time) {
        int base = checkedOffset(orderId);
        setFlag(base, CANCEL_PENDING);
        update(base, liveStatus(base), time);
    }

    /**
     * Ends a pending cancel that did not happen (the exchange refused it, or it could not be sent):
     * the order goes back to its live status and {@code reason} is stored.
     */
    public void applyCancelRejected(long orderId, String reason, long time) {
        int base = checkedOffset(orderId);
        clearFlag(base, CANCEL_PENDING);
        Ascii.putTruncated(records, base + TEXT, reason, FieldLimits.TEXT);
        update(base, liveStatus(base), time);
    }

    public boolean contains(long orderId) {
        long slot = ids.slotOf(orderId);
        return slot >= 0 && slot < size;
    }

    public boolean isAcked(long orderId) {
        return (records.get(checkedOffset(orderId) + FLAGS) & ACKED) != 0;
    }

    public boolean isCancelPending(long orderId) {
        return (records.get(checkedOffset(orderId) + FLAGS) & CANCEL_PENDING) != 0;
    }

    public OrderStatus status(long orderId) {
        return OrderStatus.fromOrdinal(records.get(checkedOffset(orderId) + STATUS));
    }

    public long cumQty(long orderId) {
        return records.getLong(checkedOffset(orderId) + CUM_QTY);
    }

    public long leavesQty(long orderId) {
        int base = checkedOffset(orderId);
        return leaves(base);
    }

    /** Copies the execution into an on-heap snapshot. */
    public Optional<Execution> read(long orderId) {
        if (!contains(orderId)) {
            return Optional.empty();
        }
        int base = checkedOffset(orderId);
        return Optional.of(new Execution(
                orderId,
                OrderStatus.fromOrdinal(records.get(base + STATUS)),
                records.getLong(base + ORDER_QTY),
                records.getLong(base + CUM_QTY),
                leaves(base),
                records.getLong(base + LAST_QTY),
                records.getLong(base + LAST_PX),
                records.getLong(base + CUM_NOTIONAL),
                records.getInt(base + FILL_COUNT),
                Ascii.get(records, base + EXCHANGE_ORDER_ID),
                Ascii.get(records, base + TEXT),
                records.getLong(base + LAST_UPDATE_TIME)));
    }

    public int capacity() {
        return capacity;
    }

    public long offHeapBytes() {
        return records.capacity();
    }

    /** Open quantity; zero once the order is filled, cancelled or rejected. */
    private long leaves(int base) {
        if (OrderStatus.fromOrdinal(records.get(base + STATUS)).isTerminal()) {
            return 0L;
        }
        return records.getLong(base + ORDER_QTY) - records.getLong(base + CUM_QTY);
    }

    /** Status of a non-terminal order, from its flags and filled quantity (see class comment). */
    private OrderStatus liveStatus(int base) {
        int flags = records.get(base + FLAGS);
        if ((flags & CANCEL_PENDING) != 0) {
            return OrderStatus.PENDING_CANCEL;
        }
        if (records.getLong(base + CUM_QTY) > 0) {
            return OrderStatus.PARTIALLY_FILLED;
        }
        return (flags & ACKED) != 0 ? OrderStatus.NEW : OrderStatus.PENDING_NEW;
    }

    private void terminate(int base, OrderStatus status, String text, long time) {
        clearFlag(base, CANCEL_PENDING);
        Ascii.putTruncated(records, base + TEXT, text, FieldLimits.TEXT);
        update(base, status, time);
    }

    private void update(int base, OrderStatus status, long time) {
        records.put(base + STATUS, (byte) status.ordinal());
        records.putLong(base + LAST_UPDATE_TIME, time);
    }

    private void setFlag(int base, int flag) {
        records.put(base + FLAGS, (byte) (records.get(base + FLAGS) | flag));
    }

    private void clearFlag(int base, int flag) {
        records.put(base + FLAGS, (byte) (records.get(base + FLAGS) & ~flag));
    }

    private int checkedOffset(long orderId) {
        if (!contains(orderId)) {
            throw new IllegalArgumentException("unknown orderId " + orderId);
        }
        return (int) ids.slotOf(orderId) * RECORD_SIZE;
    }
}
