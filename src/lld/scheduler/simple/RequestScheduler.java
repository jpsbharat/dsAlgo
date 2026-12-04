package lld.scheduler.simple;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntSupplier;

import lld.scheduler.DropListener;
import lld.scheduler.DropReason;
import lld.scheduler.ExpiredTaskCleaner;
import lld.scheduler.InFlightRequest;
import lld.scheduler.Lane;
import lld.scheduler.Request;
import lld.scheduler.SubmitResult;

/**
 * Bounded, thread-safe, starvation-free scheduler for HIGH / MEDIUM / LOW requests with deadlines.
 *
 * <p>Throughout, {@code remaining = deadlineTimeMillis - currentTimeMillis}.
 *
 * <h2>Core rules</h2>
 * <ul>
 *   <li><b>Expired</b> ({@code remaining <= -1}): dropped with {@link DropReason#DEADLINE_EXPIRED}
 *       on arrival, or removed while waiting by the {@link ExpiredTaskCleaner} (see
 *       {@link #clearExpired()}). As a safety net between cleaner runs, an expired request is
 *       also never dispatched and never counted against capacity.</li>
 *   <li><b>Urgent</b> ({@code 0 <= remaining <= 100}): taken before non-urgent requests, earliest
 *       deadline first, subject to the burst limit below.</li>
 *   <li><b>Non-urgent</b> ({@code remaining > 100}, or no deadline): priority order, subject to
 *       aging below. A request with a deadline becomes urgent on its own once
 *       {@code remaining <= 100}.</li>
 * </ul>
 *
 * <h2>Fairness: admission (who gets one of the 10 slots)</h2>
 * Each request is assigned a {@link Lane} on arrival: URGENT if within the window, otherwise its
 * priority. Every lane has <i>reserved</i> slots nobody else can use, and the remaining slots form a
 * <i>shared</i> pool. A request is admitted if its lane still has a reserved slot free, or if a shared
 * slot is free. Otherwise it is dropped immediately with {@link DropReason#OUT_OF_CAPACITY}. So a
 * flood of one kind of request can fill at most {@code reserved + shared} slots, and every other
 * lane keeps its reservation.
 *
 * <h2>Fairness: dispatch (who runs next)</h2>
 * <ul>
 *   <li><b>Urgent burst limit:</b> urgent requests may bypass waiting non-urgent requests at most
 *       {@code urgentBurstLimit} times in a row. Then the best non-urgent request is dispatched
 *       once, so a stream of urgent work cannot starve HIGH/MEDIUM/LOW.</li>
 *   <li><b>Aging:</b> among non-urgent requests, effective level =
 *       {@code priorityLevel - waitedMillis / agingStepMillis} (never below HIGH). The lowest level
 *       wins and ties go to the earliest arrival. A stream of new HIGH requests therefore cannot
 *       starve an older MEDIUM/LOW request: after two aging steps a LOW request competes as HIGH
 *       and, being older, wins.</li>
 * </ul>
 *
 * <h2>Implementation notes</h2>
 * Waiting requests are kept in two ordered sets: by deadline (expiry and urgency are always
 * decided at its head) and by arrival. Picking the best non-urgent request scans the arrival set.
 * That is O(capacity), i.e. at most 10 entries, and it is simpler and safer than a heap whose
 * order would shift as time passes (which aging and urgency both cause).
 */
public final class RequestScheduler {

    private record Entry(Request request, Lane lane, long seq, long enqueuedAtMillis) {
        long deadline() {
            return request.deadlineTimeMillis();
        }
    }

    private static final Comparator<Entry> BY_DEADLINE = Comparator
            .comparingLong(Entry::deadline)
            .thenComparing(e -> e.request().priority())
            .thenComparingLong(Entry::seq);

    private static final Comparator<Entry> BY_ARRIVAL = Comparator.comparingLong(Entry::seq);

    private final SchedulerConfig config;
    private final Clock clock;
    private final DropListener dropListener;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition notEmpty = lock.newCondition();
    private final TreeSet<Entry> byDeadline = new TreeSet<>(BY_DEADLINE);
    private final TreeSet<Entry> byArrival = new TreeSet<>(BY_ARRIVAL);
    /** Slots held per lane: waiting + in progress. */
    private final Map<Lane, Integer> used = new EnumMap<>(Lane.class);
    private int inProgress;
    private int urgentStreak;
    private long nextSeq;

    public RequestScheduler() {
        this(SchedulerConfig.defaults(), Clock.systemUTC(), DropListener.NO_OP);
    }

    public RequestScheduler(SchedulerConfig config, Clock clock, DropListener dropListener) {
        this.config = Objects.requireNonNull(config, "config");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.dropListener = Objects.requireNonNull(dropListener, "dropListener");
        for (Lane lane : Lane.values()) {
            used.put(lane, 0);
        }
    }

    /**
     * Submits a request without blocking. The result says whether it was accepted and, if not,
     * why it was dropped. Drops are also reported to the {@link DropListener}.
     */
    public SubmitResult submit(Request request) {
        Objects.requireNonNull(request, "request");
        List<Request> expired = new ArrayList<>();
        SubmitResult result;
        lock.lock();
        try {
            long now = clock.millis();
            removeExpired(now, expired); // safety net: expired tasks never hold a slot
            long remaining = remainingMillis(request, now);
            if (remaining <= -1) {
                result = SubmitResult.dropped(request, DropReason.DEADLINE_EXPIRED,
                        "deadline already passed " + (-remaining) + " ms ago");
            } else {
                Lane lane = isWithinUrgencyWindow(request, now) ? Lane.URGENT : Lane.of(request.priority());
                if (!hasSlotFor(lane)) {
                    result = SubmitResult.dropped(request, DropReason.OUT_OF_CAPACITY,
                            "service is out of capacity for " + lane + " requests ("
                                    + used.get(lane) + "/" + config.maxSlots(lane) + " lane slots, "
                                    + inSystemCount() + "/" + config.capacity() + " total)");
                } else {
                    Entry entry = new Entry(request, lane, nextSeq++, now);
                    byDeadline.add(entry);
                    byArrival.add(entry);
                    used.merge(lane, 1, Integer::sum);
                    notEmpty.signal();
                    result = SubmitResult.accepted(request, lane);
                }
            }
        } finally {
            lock.unlock();
        }
        notifyExpired(expired);
        if (!result.accepted()) {
            dropListener.onDrop(request, result.dropReason());
        }
        return result;
    }

    /**
     * Dispatches the next request, or returns empty if nothing is waiting. The returned task holds
     * its capacity slot until it is completed.
     */
    public Optional<InFlightRequest> poll() {
        List<Request> expired = new ArrayList<>();
        InFlightRequest next;
        lock.lock();
        try {
            next = dequeue(clock.millis(), expired);
        } finally {
            lock.unlock();
        }
        notifyExpired(expired);
        return Optional.ofNullable(next);
    }

    /**
     * Dispatches the next request, waiting until one is available. The returned task holds its
     * capacity slot until it is completed.
     */
    public InFlightRequest take() throws InterruptedException {
        List<Request> expired = new ArrayList<>();
        while (true) {
            InFlightRequest next;
            lock.lockInterruptibly();
            try {
                while (byArrival.isEmpty()) {
                    notEmpty.await();
                }
                next = dequeue(clock.millis(), expired);
            } finally {
                lock.unlock();
            }
            notifyExpired(expired);
            expired.clear();
            if (next != null) {
                return next;
            }
        }
    }

    /**
     * Removes every waiting request whose deadline has passed and reports each to the
     * {@link DropListener}. Called periodically by {@link ExpiredTaskCleaner}.
     *
     * @return number of requests removed
     */
    public int clearExpired() {
        List<Request> expired = new ArrayList<>();
        lock.lock();
        try {
            removeExpired(clock.millis(), expired);
        } finally {
            lock.unlock();
        }
        notifyExpired(expired);
        return expired.size();
    }

    /** Tasks in the service (waiting + in progress). Never exceeds the capacity. */
    public int size() {
        return locked(this::inSystemCount);
    }

    /** Tasks waiting to be dispatched (may include expired ones not yet cleared). */
    public int waitingCount() {
        return locked(byArrival::size);
    }

    /** Tasks dispatched but not yet completed. */
    public int inProgressCount() {
        return locked(() -> inProgress);
    }

    /** Slots currently held by a lane (waiting + in progress). */
    public int usedSlots(Lane lane) {
        return locked(() -> used.get(lane));
    }

    public SchedulerConfig config() {
        return config;
    }

    // ---------------------------------------------------------------- internals (lock held)

    private int locked(IntSupplier supplier) {
        lock.lock();
        try {
            return supplier.getAsInt();
        } finally {
            lock.unlock();
        }
    }

    private int inSystemCount() {
        return byArrival.size() + inProgress;
    }

    /** A lane may use its own reserved slots, or any free slot in the shared pool. */
    private boolean hasSlotFor(Lane lane) {
        if (used.get(lane) < config.reserved(lane)) {
            return true;
        }
        int sharedInUse = 0;
        for (Lane l : Lane.values()) {
            sharedInUse += Math.max(0, used.get(l) - config.reserved(l));
        }
        return sharedInUse < config.sharedSlots();
    }

    private void removeExpired(long now, List<Request> expired) {
        // Expired requests have the earliest deadlines, so they are always at the head of byDeadline.
        while (!byDeadline.isEmpty() && remainingMillis(byDeadline.first().request(), now) <= -1) {
            Entry stale = byDeadline.pollFirst();
            byArrival.remove(stale);
            used.merge(stale.lane(), -1, Integer::sum);
            expired.add(stale.request());
        }
    }

    private InFlightRequest dequeue(long now, List<Request> expired) {
        removeExpired(now, expired);
        if (byArrival.isEmpty()) {
            return null;
        }
        Entry earliestDeadline = byDeadline.first();
        boolean urgentWaiting = isWithinUrgencyWindow(earliestDeadline.request(), now);
        Entry bestNonUrgent = bestNonUrgent(now);

        Entry chosen;
        if (urgentWaiting && (bestNonUrgent == null || urgentStreak < config.urgentBurstLimit())) {
            chosen = earliestDeadline;
            if (bestNonUrgent != null) {
                urgentStreak++; // a non-urgent request was bypassed
            }
        } else {
            chosen = bestNonUrgent; // non-null: either nothing is urgent, or the burst limit was hit
            urgentStreak = 0;
        }

        byDeadline.remove(chosen);
        byArrival.remove(chosen);
        inProgress++;
        Lane lane = chosen.lane();
        return new InFlightRequest(chosen.request(), lane, () -> release(lane));
    }

    /** Lowest aged level wins; ties go to the earliest arrival (byArrival iteration order). */
    private Entry bestNonUrgent(long now) {
        Entry best = null;
        long bestLevel = Long.MAX_VALUE;
        for (Entry e : byArrival) {
            if (isWithinUrgencyWindow(e.request(), now)) {
                continue;
            }
            long level = agedLevel(e, now);
            if (level < bestLevel) {
                best = e;
                bestLevel = level;
                if (level == 0) {
                    break; // can't do better than HIGH level, and this is the oldest such entry
                }
            }
        }
        return best;
    }

    private long agedLevel(Entry e, long now) {
        long steps = Math.max(0, now - e.enqueuedAtMillis()) / config.agingStepMillis();
        return Math.max(0, e.request().priority().ordinal() - steps);
    }

    private void release(Lane lane) {
        lock.lock();
        try {
            inProgress--;
            used.merge(lane, -1, Integer::sum);
        } finally {
            lock.unlock();
        }
    }

    /** {@code deadlineTimeMillis - currentTimeMillis}. */
    private static long remainingMillis(Request request, long now) {
        return request.deadlineTimeMillis() - now;
    }

    /** {@code 0 <= remaining <= window}. */
    private boolean isWithinUrgencyWindow(Request request, long now) {
        if (!request.hasDeadline()) {
            return false;
        }
        long remaining = remainingMillis(request, now);
        return remaining >= 0 && remaining <= config.urgencyWindowMillis();
    }

    private void notifyExpired(List<Request> expired) {
        for (Request request : expired) {
            dropListener.onDrop(request, DropReason.DEADLINE_EXPIRED);
        }
    }
}
