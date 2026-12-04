package lld.scheduler;

/** Why the scheduler dropped a request instead of processing it. */
public enum DropReason {
    /** The request's lane had no reserved slot left and the shared pool was full. */
    OUT_OF_CAPACITY,
    /** {@code deadlineTimeMillis - currentTimeMillis <= -1}: on arrival or while waiting. */
    DEADLINE_EXPIRED
}
