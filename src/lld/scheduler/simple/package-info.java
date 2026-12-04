/**
 * Design 1: one worker, global ordering.
 *
 * <p>{@link lld.scheduler.simple.RequestScheduler} keeps waiting requests behind a single lock.
 * Each lane has reserved slots plus a shared pool ({@link lld.scheduler.simple.SchedulerConfig}).
 * One worker ({@link lld.scheduler.simple.RequestProcessor}) runs requests one at a time: urgent
 * first (with a burst limit), then priority (with aging).
 * {@link lld.scheduler.simple.RequestService} wires the scheduler, the worker and the
 * {@link lld.scheduler.ExpiredTaskCleaner} together.
 */
package lld.scheduler.simple;
