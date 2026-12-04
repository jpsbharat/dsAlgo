/**
 * Request scheduler for HIGH / MEDIUM / LOW requests with strict deadlines and a hard limit of
 * 10 tasks in the service.
 *
 * <h2>Package layout</h2>
 * <ul>
 *   <li>{@code lld.scheduler}: the API shared by both designs:
 *       {@link lld.scheduler.Request}, {@link lld.scheduler.Priority}, {@link lld.scheduler.Lane},
 *       {@link lld.scheduler.SubmitResult}, {@link lld.scheduler.DropReason},
 *       {@link lld.scheduler.DropListener}, {@link lld.scheduler.InFlightRequest} and the
 *       {@link lld.scheduler.ExpiredTaskCleaner} clearing agent. It depends on neither design.</li>
 *   <li>{@link lld.scheduler.simple}: one worker, global ordering, lock-based.</li>
 *   <li>{@link lld.scheduler.slotTable}: one worker per lane, pre-allocated slot table, lock-free.</li>
 * </ul>
 *
 * <h2>Choosing a design</h2>
 * <table>
 *   <caption>Comparison</caption>
 *   <tr><th></th><th>simple.RequestService</th><th>slotTable.ReservedSlotService</th></tr>
 *   <tr><td>Workers</td><td>1</td><td>1 per lane (4)</td></tr>
 *   <tr><td>Cross-lane order</td><td>urgent &gt; priority (burst limit, aging)</td><td>none: lanes run in parallel</td></tr>
 *   <tr><td>Starvation freedom</td><td>by policy (burst limit, aging)</td><td>by construction</td></tr>
 *   <tr><td>Capacity per lane</td><td>reserved + shared pool (max 5)</td><td>fixed (3/3/2/2)</td></tr>
 *   <tr><td>Synchronisation</td><td>one lock</td><td>lock-free CAS per slot</td></tr>
 * </table>
 * Use {@code simple} when work must be processed serially and "priority" must mean "runs first".
 * Use {@code slotTable} when requests can run in parallel and strict lane isolation is wanted.
 */
package lld.scheduler;
