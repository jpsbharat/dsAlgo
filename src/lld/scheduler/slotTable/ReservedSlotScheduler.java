package lld.scheduler.slotTable;

import java.time.Clock;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import lld.scheduler.DropListener;
import lld.scheduler.DropReason;
import lld.scheduler.InFlightRequest;
import lld.scheduler.Lane;
import lld.scheduler.Request;
import lld.scheduler.SubmitResult;

/**
 * Lock-free scheduler built on <b>pre-allocated reserved slots per lane</b>: the
 * "ring buffer with reserved slots, one consumer per reservation" design.
 *
 * <h2>Why not a plain ring buffer</h2>
 * A ring buffer gives two things: pre-allocated fixed slots (bounded capacity by construction)
 * and FIFO hand-off through head/tail cursors. The first is exactly what the capacity rules need.
 * The cursors do not fit:
 * <ul>
 *   <li>FIFO only: the urgent lane needs earliest-deadline-first.</li>
 *   <li>Only the head can be removed: an expired request in the middle could only be marked dead
 *       and would keep its slot until the consumer reached it.</li>
 *   <li>A slot is freed when its request is taken, not when it finishes, so a running request
 *       would not count towards the limit.</li>
 * </ul>
 * So this class keeps the pre-allocated slots and replaces the cursors with a per-slot state
 * machine, similar to the per-cell sequence of {@code ds.conc.MPMCLockFreeRingBuffer}:
 *
 * <pre>
 *   FREE --producer CAS--> WRITING --publish--> WAITING --consumer CAS--> CLAIMED --complete--> FREE
 *                                                  \--cleaner CAS (expired)--> CLAIMED --> FREE
 * </pre>
 *
 * Every transition out of a shared state is a CAS on one {@code AtomicLong} word holding
 * {@code (generation << 2) | state}. Every publication gets a new, never-reused generation, so a
 * stale CAS on a slot that has since been recycled always fails (no ABA problem). This is also why
 * multiple producers are safe without funnelling submissions through a single producer thread.
 *
 * <h2>Rules</h2>
 * <ul>
 *   <li><b>Admission:</b> a request goes to the URGENT lane if {@code 0 <= remaining <= window},
 *       otherwise to its priority's lane. If that lane has no FREE slot it is dropped with
 *       {@link DropReason#OUT_OF_CAPACITY}. Lanes never borrow each other's slots, so total
 *       occupancy can never exceed the sum of the slots (10).</li>
 *   <li><b>Expired</b> ({@code remaining <= -1}): dropped on arrival; while waiting, cleared by
 *       {@link #clearExpired()} (and never claimed). The slot is freed immediately.</li>
 *   <li><b>In progress:</b> a claimed request keeps its slot until its {@link InFlightRequest} is
 *       completed.</li>
 *   <li><b>Order within a lane:</b> requests within the urgency window first (earliest deadline),
 *       then the rest in arrival order (FIFO).</li>
 *   <li><b>Order across lanes:</b> none. Each lane is meant to have its own consumer
 *       ({@link ReservedSlotService}), so lanes never wait for each other. Optional work stealing
 *       lets an idle consumer take from other lanes in URGENT, HIGH, MEDIUM, LOW order.</li>
 * </ul>
 */
public final class ReservedSlotScheduler {

    private static final int FREE = 0;
    private static final int WRITING = 1;
    private static final int WAITING = 2;
    private static final int CLAIMED = 3;

    private static long word(long generation, int state) {
        return (generation << 2) | state;
    }

    private static int state(long word) {
        return (int) (word & 3);
    }

    private static long generation(long word) {
        return word >>> 2;
    }

    /** One pre-allocated slot. {@code request} is only written by the thread that owns the slot. */
    private static final class Slot {
        final AtomicLong word = new AtomicLong(word(0, FREE));
        volatile Request request;
    }

    private static final Lane[] STEAL_ORDER = {Lane.URGENT, Lane.HIGH, Lane.MEDIUM, Lane.LOW};

    private final ReservedSlotConfig config;
    private final Clock clock;
    private final DropListener dropListener;
    private final Consumer<Lane> onPublish;
    private final Map<Lane, Slot[]> slots = new EnumMap<>(Lane.class);
    private final AtomicLong generations = new AtomicLong();

    public ReservedSlotScheduler(ReservedSlotConfig config, Clock clock, DropListener dropListener) {
        this(config, clock, dropListener, lane -> { });
    }

    /** @param onPublish called after a request is published into {@code lane} (used to wake consumers) */
    ReservedSlotScheduler(ReservedSlotConfig config, Clock clock, DropListener dropListener, Consumer<Lane> onPublish) {
        this.config = Objects.requireNonNull(config, "config");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.dropListener = Objects.requireNonNull(dropListener, "dropListener");
        this.onPublish = Objects.requireNonNull(onPublish, "onPublish");
        for (Lane lane : Lane.values()) {
            Slot[] laneSlots = new Slot[config.slots(lane)];
            for (int i = 0; i < laneSlots.length; i++) {
                laneSlots[i] = new Slot();
            }
            slots.put(lane, laneSlots);
        }
    }

    /** Non-blocking and lock-free. Safe to call from any number of threads. */
    public SubmitResult submit(Request request) {
        Objects.requireNonNull(request, "request");
        long now = clock.millis();
        long remaining = request.deadlineTimeMillis() - now;
        SubmitResult result;
        if (remaining <= -1) {
            result = SubmitResult.dropped(request, DropReason.DEADLINE_EXPIRED,
                    "deadline already passed " + (-remaining) + " ms ago");
        } else {
            Lane lane = isWithinUrgencyWindow(request, now) ? Lane.URGENT : Lane.of(request.priority());
            if (publish(lane, request)) {
                onPublish.accept(lane);
                return SubmitResult.accepted(request, lane);
            }
            result = SubmitResult.dropped(request, DropReason.OUT_OF_CAPACITY,
                    "service is out of capacity for " + lane + " requests (all "
                            + config.slots(lane) + " reserved slots in use)");
        }
        dropListener.onDrop(request, result.dropReason());
        return result;
    }

    /** Claims the next request from {@code lane} only. */
    public Optional<InFlightRequest> tryClaim(Lane lane) {
        return tryClaim(lane, false);
    }

    /**
     * Claims the next request from {@code ownLane}. If it has none and {@code steal} is true, claims
     * from the other lanes in URGENT, HIGH, MEDIUM, LOW order.
     */
    public Optional<InFlightRequest> tryClaim(Lane ownLane, boolean steal) {
        long now = clock.millis();
        List<Request> expired = new ArrayList<>();
        InFlightRequest claimed = claimFrom(ownLane, now, expired);
        if (claimed == null && steal) {
            for (Lane lane : STEAL_ORDER) {
                if (lane != ownLane && (claimed = claimFrom(lane, now, expired)) != null) {
                    break;
                }
            }
        }
        notifyExpired(expired);
        return Optional.ofNullable(claimed);
    }

    /** Frees the slot of every waiting request whose deadline has passed and reports it. */
    public int clearExpired() {
        long now = clock.millis();
        List<Request> expired = new ArrayList<>();
        for (Slot[] laneSlots : slots.values()) {
            for (Slot slot : laneSlots) {
                long w = slot.word.get();
                if (state(w) == WAITING) {
                    Request r = slot.request;
                    if (r != null && r.deadlineTimeMillis() - now <= -1 && expire(slot, w)) {
                        expired.add(r);
                    }
                }
            }
        }
        notifyExpired(expired);
        return expired.size();
    }

    /** Occupied slots (writing, waiting or in progress) across all lanes; a momentary snapshot. */
    public int size() {
        int n = 0;
        for (Lane lane : Lane.values()) {
            n += usedSlots(lane);
        }
        return n;
    }

    /** Occupied slots in one lane; a momentary snapshot. */
    public int usedSlots(Lane lane) {
        int n = 0;
        for (Slot slot : slots.get(lane)) {
            if (state(slot.word.get()) != FREE) {
                n++;
            }
        }
        return n;
    }

    /** Waiting (not yet claimed) requests in one lane; a momentary snapshot. */
    public int waitingCount(Lane lane) {
        int n = 0;
        for (Slot slot : slots.get(lane)) {
            if (state(slot.word.get()) == WAITING) {
                n++;
            }
        }
        return n;
    }

    public ReservedSlotConfig config() {
        return config;
    }

    // ------------------------------------------------------------------------------ internals

    private boolean publish(Lane lane, Request request) {
        for (Slot slot : slots.get(lane)) {
            long w = slot.word.get();
            if (state(w) == FREE && slot.word.compareAndSet(w, word(generation(w), WRITING))) {
                // We own the slot exclusively until the WAITING publish below.
                slot.request = request;
                slot.word.set(word(generations.incrementAndGet(), WAITING)); // release: request is visible
                return true;
            }
        }
        return false;
    }

    private InFlightRequest claimFrom(Lane lane, long now, List<Request> expired) {
        Slot[] laneSlots = slots.get(lane);
        while (true) {
            Slot best = null;
            long bestWord = 0;
            boolean bestUrgent = false;
            long bestDeadline = 0;

            for (Slot slot : laneSlots) {
                long w = slot.word.get();
                if (state(w) != WAITING) {
                    continue;
                }
                Request r = slot.request; // written before w was published, so visible here
                if (r == null) {
                    continue; // slot was recycled after we read w; our CAS would fail anyway
                }
                long remaining = r.deadlineTimeMillis() - now;
                if (remaining <= -1) {
                    if (expire(slot, w)) {
                        expired.add(r);
                    }
                    continue;
                }
                boolean urgent = r.hasDeadline() && remaining <= config.urgencyWindowMillis();
                if (best == null || isBetter(urgent, r.deadlineTimeMillis(), w, bestUrgent, bestDeadline, bestWord)) {
                    best = slot;
                    bestWord = w;
                    bestUrgent = urgent;
                    bestDeadline = r.deadlineTimeMillis();
                }
            }
            if (best == null) {
                return null;
            }
            long gen = generation(bestWord);
            if (best.word.compareAndSet(bestWord, word(gen, CLAIMED))) {
                Slot claimedSlot = best;
                return new InFlightRequest(claimedSlot.request, lane, () -> release(claimedSlot, gen));
            }
            // Lost a race (another consumer, the cleaner, or a recycle): rescan.
        }
    }

    /** Urgent before non-urgent; urgent by earliest deadline; otherwise by arrival (generation). */
    private static boolean isBetter(boolean urgent, long deadline, long w,
                                    boolean bestUrgent, long bestDeadline, long bestWord) {
        if (urgent != bestUrgent) {
            return urgent;
        }
        if (urgent && deadline != bestDeadline) {
            return deadline < bestDeadline;
        }
        return generation(w) < generation(bestWord);
    }

    /** CAS WAITING -> CLAIMED to win ownership, then free the slot. */
    private static boolean expire(Slot slot, long waitingWord) {
        long gen = generation(waitingWord);
        if (slot.word.compareAndSet(waitingWord, word(gen, CLAIMED))) {
            release(slot, gen);
            return true;
        }
        return false;
    }

    /** Called only by the slot's owner (state CLAIMED). */
    private static void release(Slot slot, long gen) {
        slot.request = null;
        slot.word.set(word(gen, FREE));
    }

    private boolean isWithinUrgencyWindow(Request request, long now) {
        if (!request.hasDeadline()) {
            return false;
        }
        long remaining = request.deadlineTimeMillis() - now;
        return remaining >= 0 && remaining <= config.urgencyWindowMillis();
    }

    private void notifyExpired(List<Request> expired) {
        for (Request r : expired) {
            dropListener.onDrop(r, DropReason.DEADLINE_EXPIRED);
        }
    }
}
