package lld.workflow.trading.cancel;

import lld.workflow.trading.model.CancelRequest;
import lld.workflow.trading.store.OffHeapOrderStore;

import java.util.Objects;

/** State shared by the steps of the cancel workflow while processing one cancel request. */
public final class CancelContext {

    private final CancelRequest request;
    private final long receivedTime;
    private long orderId = OffHeapOrderStore.NOT_FOUND;
    private boolean markedPending;

    public CancelContext(CancelRequest request, long receivedTime) {
        this.request = Objects.requireNonNull(request, "request");
        this.receivedTime = receivedTime;
    }

    public CancelRequest request() {
        return request;
    }

    public long receivedTime() {
        return receivedTime;
    }

    /** Order to cancel, set by {@link CancelLookupStep}; {@link OffHeapOrderStore#NOT_FOUND} before it. */
    public long orderId() {
        return orderId;
    }

    void orderId(long orderId) {
        this.orderId = orderId;
    }

    /** True once {@link MarkCancelPendingStep} has put the order in PENDING_CANCEL. */
    public boolean isMarkedPending() {
        return markedPending;
    }

    void markedPending() {
        this.markedPending = true;
    }

    long requireOrderId() {
        if (orderId == OffHeapOrderStore.NOT_FOUND) {
            throw new IllegalStateException("order not looked up: CancelLookupStep must run first");
        }
        return orderId;
    }
}
