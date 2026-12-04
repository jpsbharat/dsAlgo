package lld.scheduler;

import java.util.Objects;

/**
 * Outcome of submitting a {@link Request} to a scheduler, returned to the caller immediately.
 *
 * @param request    the submitted request
 * @param lane       lane the request was admitted to, or {@code null} if it was dropped
 * @param dropReason why it was dropped, or {@code null} if it was accepted
 * @param message    human-readable explanation, e.g. "service is out of capacity ..."
 */
public record SubmitResult(Request request, Lane lane, DropReason dropReason, String message) {

    public SubmitResult {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(message, "message");
    }

    public static SubmitResult accepted(Request request, Lane lane) {
        return new SubmitResult(request, lane, null, "Request " + request.id() + " accepted into " + lane + " lane");
    }

    public static SubmitResult dropped(Request request, DropReason reason, String detail) {
        return new SubmitResult(request, null, reason, "Request " + request.id() + " dropped: " + detail);
    }

    public boolean accepted() {
        return dropReason == null;
    }
}
