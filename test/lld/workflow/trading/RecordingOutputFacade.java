package lld.workflow.trading;

import lld.workflow.trading.model.Execution;
import lld.workflow.trading.model.Order;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

/**
 * Test {@link OutputFacade} that records what was sent and published. Thread-safe, as the interface
 * requires. It can be told to fail, or to run a callback on each sent order or cancel (e.g. to play an
 * exchange that answers at once).
 */
public final class RecordingOutputFacade implements OutputFacade {

    public final List<Order> sentOrders = Collections.synchronizedList(new ArrayList<>());
    public final List<Order> sentCancels = Collections.synchronizedList(new ArrayList<>());
    public final List<Execution> publishedExecutions = Collections.synchronizedList(new ArrayList<>());
    public volatile boolean failSends;
    public volatile boolean failCancels;
    public volatile boolean failPublishes;
    public volatile Consumer<Order> onSend = order -> { };
    public volatile Consumer<Order> onCancel = order -> { };

    @Override
    public void sendOrder(Order order) {
        if (failSends) {
            throw new IllegalStateException("exchange session down");
        }
        sentOrders.add(order);
        onSend.accept(order);
    }

    @Override
    public void sendCancel(Order order) {
        if (failCancels) {
            throw new IllegalStateException("cancel channel down");
        }
        sentCancels.add(order);
        onCancel.accept(order);
    }

    @Override
    public void publishExecution(Execution execution) {
        if (failPublishes) {
            throw new IllegalStateException("drop-copy feed down");
        }
        publishedExecutions.add(execution);
    }
}
