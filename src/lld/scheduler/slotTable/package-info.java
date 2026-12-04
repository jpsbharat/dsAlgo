/**
 * Design 2: pre-allocated slot table, one worker per lane.
 *
 * <p>{@link lld.scheduler.slotTable.ReservedSlotScheduler} keeps a fixed table of pre-allocated
 * slots per lane ({@link lld.scheduler.slotTable.ReservedSlotConfig}, default 3/3/2/2). Each slot
 * has a lock-free state machine: ring-buffer-style cells without the FIFO cursors.
 * {@link lld.scheduler.slotTable.ReservedSlotService} runs one dedicated worker per lane plus the
 * {@link lld.scheduler.ExpiredTaskCleaner}, so no lane can starve another by construction.
 */
package lld.scheduler.slotTable;
