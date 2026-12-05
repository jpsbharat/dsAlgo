package lld.workflow.trading.order;

import lld.workflow.trading.model.NewOrderRequest;
import lld.workflow.trading.refdata.Security;
import lld.workflow.trading.store.OffHeapOrderStore;

import java.util.Objects;

/** State shared by the steps of the order workflow while processing one new order. */
public final class OrderContext {

    private final NewOrderRequest request;
    private final long receivedTime;
    private Security security;
    private long orderId = OffHeapOrderStore.NOT_FOUND;

    public OrderContext(NewOrderRequest request, long receivedTime) {
        this.request = Objects.requireNonNull(request, "request");
        this.receivedTime = receivedTime;
    }

    public NewOrderRequest request() {
        return request;
    }

    public long receivedTime() {
        return receivedTime;
    }

    /** Reference data, set by {@link EnrichOrderStep}; {@code null} before it. */
    public Security security() {
        return security;
    }

    /** The security set by {@link EnrichOrderStep}; for steps that must run after it. */
    public Security requireSecurity() {
        if (security == null) {
            throw new IllegalStateException("order is not enriched: EnrichOrderStep must run first");
        }
        return security;
    }

    void security(Security security) {
        this.security = security;
    }

    /** Id assigned by {@link PersistOrderStep}; {@link OffHeapOrderStore#NOT_FOUND} until stored. */
    public long orderId() {
        return orderId;
    }

    void orderId(long orderId) {
        this.orderId = orderId;
    }

    public boolean isPersisted() {
        return orderId != OffHeapOrderStore.NOT_FOUND;
    }
}
