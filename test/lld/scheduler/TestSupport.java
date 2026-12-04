package lld.scheduler;

import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

public final class TestSupport {

    public static final long T0 = 1_000_000L;

    private TestSupport() {
    }

    /** Polls until the condition holds, instead of sleeping a fixed amount. */
    public static void awaitTrue(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out waiting for: " + what);
            }
            Thread.sleep(2);
        }
    }

    public static Request req(String id, Priority priority, long deadline) {
        return new Request(id, priority, deadline);
    }
}
