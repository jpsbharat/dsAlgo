package lld.workflow.trading.ring;

import java.lang.invoke.VarHandle;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/**
 * What a consumer thread does when it finds no work: spin briefly (lowest latency), then yield, then
 * park. A producer can cut the park short with {@link #wake()}, so an idle consumer still reacts in
 * microseconds, whatever the OS's sleep granularity (on some systems even a 1 µs park takes ~0.5 ms).
 *
 * <p>No wake-up can be lost. The consumer announces it is parking, then re-checks for work; the
 * producer publishes, then checks for the announcement. A full fence on each side guarantees at least
 * one of them sees the other. As a further safety net, a park never lasts more than {@value #MAX_PARK_MICROS} µs.
 *
 * <p>{@link #idle} and {@link #reset} are for the one consumer thread that owns this instance;
 * {@link #wake} may be called from any thread.
 *
 * <p><b>False sharing.</b> Producers read the parked-thread field on every publish, while the consumer
 * updates its idle counter on every idle round. So the parked-thread field lives in its own padded array
 * slot, on a cache line of its own, away from the counter and from other consumers' strategies.
 */
public final class BackoffIdleStrategy {

    private static final int SPINS = 100;
    private static final int YIELDS = 100;
    static final long MAX_PARK_MICROS = 1_000;
    private static final long MAX_PARK_NANOS = TimeUnit.MICROSECONDS.toNanos(MAX_PARK_MICROS);

    /** Padding on each side of the parked-thread slot: 128 bytes even with 4-byte compressed references. */
    private static final int PAD = 32;

    /** Slot {@code PAD}: the consumer thread while it is parked, else null. Read by producers. */
    private final AtomicReferenceArray<Thread> parked = new AtomicReferenceArray<>(PAD + 1 + PAD);
    /** Consumer-private. */
    private int idleCount;

    /** Idles once without a work check before parking (the park then just times out). */
    public void idle() {
        idle(() -> false);
    }

    /**
     * Idles once.
     *
     * @param workAvailable re-checked just before parking; parking is skipped if it returns true
     */
    public void idle(BooleanSupplier workAvailable) {
        if (idleCount < SPINS) {
            Thread.onSpinWait();
        } else if (idleCount < SPINS + YIELDS) {
            Thread.yield();
        } else {
            parked.set(PAD, Thread.currentThread());
            VarHandle.fullFence();  // announce before re-checking (pairs with the fence in wake())
            if (!workAvailable.getAsBoolean()) {
                LockSupport.parkNanos(this, MAX_PARK_NANOS);
            }
            parked.set(PAD, null);
        }
        idleCount++;
    }

    /** Call after doing work, so the next idle period starts with spinning again. */
    public void reset() {
        idleCount = 0;
    }

    /** Wakes the owner if it is parked. Call after publishing work for it. Lock-free; any thread. */
    public void wake() {
        VarHandle.fullFence();  // publish before checking (pairs with the fence in idle())
        Thread thread = parked.get(PAD);
        if (thread != null) {
            LockSupport.unpark(thread);
        }
    }
}
