package lld.scheduler;

/**
 * Callback notified whenever the scheduler drops a request.
 * Invoked outside the scheduler's internal lock, on the thread that triggered the drop.
 * Drops at submission are also returned to the caller via {@link SubmitResult}; this listener is the
 * only way to observe requests that expire while waiting.
 */
@FunctionalInterface
public interface DropListener {

    DropListener NO_OP = (request, reason) -> { };

    void onDrop(Request request, DropReason reason);
}
