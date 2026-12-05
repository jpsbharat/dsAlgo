package lld.workflow.trading.store;

import lld.workflow.trading.model.FieldLimits;
import lld.workflow.trading.model.NewOrderRequest;
import lld.workflow.trading.model.Order;
import lld.workflow.trading.model.OrderType;
import lld.workflow.trading.model.Side;
import lld.workflow.trading.model.TimeInForce;
import lld.workflow.trading.refdata.Security;

import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.Optional;

/**
 * Off-heap store of accepted orders, so the orders of a whole trading day do not fill the Java heap
 * and slow down garbage collection.
 *
 * <p>Orders live in one direct {@link ByteBuffer} of fixed-size records, filled in slot order. Order ids
 * are assigned here from the slot by an {@link OrderIdScheme}, so finding an order's record needs no map.
 * A second off-heap index maps client order id to order id.
 *
 * <p>Field getters ({@link #quantity}, {@link #side}, ...) read single values without allocating.
 * {@link #read} copies a whole order into an on-heap {@link Order} snapshot.
 *
 * <p>Not thread-safe: the caller must serialise access (the trading system does).
 */
public final class OffHeapOrderStore {

    /** Returned by {@link #findOrderId} when no order has that client order id. */
    public static final long NOT_FOUND = 0L;

    // Record layout: byte offsets within one record.
    private static final int ORDER_ID = 0;
    private static final int QUANTITY = ORDER_ID + Long.BYTES;
    private static final int LIMIT_PRICE = QUANTITY + Long.BYTES;
    private static final int RECEIVED_TIME = LIMIT_PRICE + Long.BYTES;
    private static final int SIDE = RECEIVED_TIME + Long.BYTES;
    private static final int TYPE = SIDE + 1;
    private static final int TIME_IN_FORCE = TYPE + 1;
    private static final int CL_ORD_ID = TIME_IN_FORCE + 1;
    private static final int ACCOUNT = CL_ORD_ID + Ascii.fieldSize(FieldLimits.CL_ORD_ID);
    private static final int SYMBOL = ACCOUNT + Ascii.fieldSize(FieldLimits.ACCOUNT);
    private static final int EXCHANGE = SYMBOL + Ascii.fieldSize(FieldLimits.SYMBOL);
    private static final int CURRENCY = EXCHANGE + Ascii.fieldSize(FieldLimits.EXCHANGE);
    static final int RECORD_SIZE = CURRENCY + Ascii.fieldSize(FieldLimits.CURRENCY);

    private final int capacity;
    private final OrderIdScheme ids;
    private final ByteBuffer records;
    private final OffHeapStringIndex byClOrdId;
    private int size;

    public OffHeapOrderStore(int capacity) {
        this(capacity, OrderIdScheme.SINGLE);
    }

    public OffHeapOrderStore(int capacity, OrderIdScheme ids) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity must be positive: " + capacity);
        }
        this.capacity = capacity;
        this.ids = Objects.requireNonNull(ids, "ids");
        this.records = OffHeapMemory.allocate(Math.multiplyExact(capacity, RECORD_SIZE));
        this.byClOrdId = new OffHeapStringIndex(capacity, FieldLimits.CL_ORD_ID);
    }

    private OffHeapOrderStore(int capacity, OrderIdScheme ids, OffHeapStringIndex byClOrdId) {
        this.capacity = capacity;
        this.ids = ids;
        this.records = OffHeapMemory.allocate(Math.multiplyExact(capacity, RECORD_SIZE));
        this.byClOrdId = byClOrdId;
    }

    /** Copy of the stored orders and their clOrdId index, for moving the store to another node. */
    public Snapshot snapshot() {
        byte[] used = new byte[size * RECORD_SIZE];
        records.get(0, used);
        return new Snapshot(ids, size, used, byClOrdId.snapshot());
    }

    /**
     * Recreates a store from a {@link #snapshot()}; it carries on assigning order ids where the original stopped.
     *
     * @throws IllegalArgumentException if the snapshot holds more orders than {@code capacity}
     */
    public static OffHeapOrderStore restore(int capacity, Snapshot snapshot) {
        if (snapshot.size() > capacity) {
            throw new IllegalArgumentException("snapshot has " + snapshot.size() + " orders; capacity is " + capacity);
        }
        OffHeapOrderStore store = new OffHeapOrderStore(capacity, snapshot.ids(),
                OffHeapStringIndex.restore(capacity, FieldLimits.CL_ORD_ID, snapshot.clOrdIdIndex()));
        store.records.put(0, snapshot.records());
        store.size = snapshot.size();
        return store;
    }

    /** Orders of an {@link OffHeapOrderStore}, copied on-heap for transfer. */
    public record Snapshot(OrderIdScheme ids, int size, byte[] records, OffHeapStringIndex.Snapshot clOrdIdIndex) {
    }

    /**
     * Stores a validated, enriched order and returns its new order id.
     *
     * @throws IllegalStateException    if the store is full or the client order id is already stored
     * @throws IllegalArgumentException if a text field is too long or not ASCII
     */
    public long insert(NewOrderRequest request, Security security, long receivedTime) {
        if (isFull()) {
            throw new IllegalStateException("order store is full (capacity " + capacity + ")");
        }
        long orderId = ids.orderId(size);
        int base = size * RECORD_SIZE;
        // Write every field before indexing, so a bad field cannot leave a half-stored order findable.
        records.putLong(base + ORDER_ID, orderId);
        records.putLong(base + QUANTITY, request.quantity());
        records.putLong(base + LIMIT_PRICE, request.limitPrice());
        records.putLong(base + RECEIVED_TIME, receivedTime);
        records.put(base + SIDE, (byte) request.side().ordinal());
        records.put(base + TYPE, (byte) request.type().ordinal());
        records.put(base + TIME_IN_FORCE, (byte) request.timeInForce().ordinal());
        Ascii.put(records, base + CL_ORD_ID, request.clOrdId(), FieldLimits.CL_ORD_ID);
        Ascii.put(records, base + ACCOUNT, request.account(), FieldLimits.ACCOUNT);
        Ascii.put(records, base + SYMBOL, request.symbol(), FieldLimits.SYMBOL);
        Ascii.put(records, base + EXCHANGE, security.exchange(), FieldLimits.EXCHANGE);
        Ascii.put(records, base + CURRENCY, security.currency(), FieldLimits.CURRENCY);
        if (!byClOrdId.putIfAbsent(request.clOrdId(), orderId)) {
            throw new IllegalStateException("duplicate clOrdId " + request.clOrdId());
        }
        size++;
        return orderId;
    }

    /** Returns the order id for a client order id, or {@link #NOT_FOUND}. Allocation-free. */
    public long findOrderId(String clOrdId) {
        long orderId = byClOrdId.get(clOrdId);
        return orderId == OffHeapStringIndex.MISSING ? NOT_FOUND : orderId;
    }

    public boolean contains(long orderId) {
        long slot = ids.slotOf(orderId);
        return slot >= 0 && slot < size;
    }

    /** Copies the order into an on-heap snapshot. */
    public Optional<Order> read(long orderId) {
        if (!contains(orderId)) {
            return Optional.empty();
        }
        int base = checkedOffset(orderId);
        return Optional.of(new Order(
                orderId,
                Ascii.get(records, base + CL_ORD_ID),
                Ascii.get(records, base + ACCOUNT),
                Ascii.get(records, base + SYMBOL),
                side(orderId),
                type(orderId),
                quantity(orderId),
                limitPrice(orderId),
                TimeInForce.fromOrdinal(records.get(base + TIME_IN_FORCE)),
                Ascii.get(records, base + EXCHANGE),
                Ascii.get(records, base + CURRENCY),
                records.getLong(base + RECEIVED_TIME)));
    }

    public long quantity(long orderId) {
        return records.getLong(checkedOffset(orderId) + QUANTITY);
    }

    public long limitPrice(long orderId) {
        return records.getLong(checkedOffset(orderId) + LIMIT_PRICE);
    }

    public Side side(long orderId) {
        return Side.fromOrdinal(records.get(checkedOffset(orderId) + SIDE));
    }

    public OrderType type(long orderId) {
        return OrderType.fromOrdinal(records.get(checkedOffset(orderId) + TYPE));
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

    /** Total off-heap bytes reserved by this store, including its client order id index. */
    public long offHeapBytes() {
        return records.capacity() + byClOrdId.offHeapBytes();
    }

    private int checkedOffset(long orderId) {
        if (!contains(orderId)) {
            throw new IllegalArgumentException("unknown orderId " + orderId);
        }
        return (int) ids.slotOf(orderId) * RECORD_SIZE;
    }
}
