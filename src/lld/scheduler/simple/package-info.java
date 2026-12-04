/**
 * Design 1: a single worker dispatching from a lock-protected scheduler in a global order.
 *
 * <ul>
 *   <li>{@link lld.scheduler.simple.RequestScheduler}: admission (reserved slots per lane plus
 *       a shared pool) and dispatch (urgent first with a burst limit, then priority with
 *       aging).</li>
 *   <li>{@link lld.scheduler.simple.SchedulerConfig}: capacity, urgency window, reservations,
 *       burst limit, aging step, clearing interval.</li>
 *   <li>{@link lld.scheduler.simple.RequestProcessor}: the single worker thread.</li>
 *   <li>{@link lld.scheduler.simple.RequestService}: scheduler + worker + clearing agent.</li>
 * </ul>
 */
package lld.scheduler.simple;
