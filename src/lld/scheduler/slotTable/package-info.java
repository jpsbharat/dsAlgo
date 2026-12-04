/**
 * Design 2: a pre-allocated slot table with reserved slots per lane and one consumer per lane.
 *
 * <ul>
 *   <li>{@link lld.scheduler.slotTable.ReservedSlotScheduler}: lock-free slot table
 *       ({@code FREE -> WRITING -> WAITING -> CLAIMED -> FREE}, generation-stamped CAS).
 *       Ring-buffer-style cells without the FIFO cursors.</li>
 *   <li>{@link lld.scheduler.slotTable.ReservedSlotConfig}: slots per lane, urgency window,
 *       clearing interval, optional work stealing.</li>
 *   <li>{@link lld.scheduler.slotTable.ReservedSlotService}: one worker thread per lane + clearing agent.</li>
 * </ul>
 */
package lld.scheduler.slotTable;
