/**
 * Request scheduler for HIGH / MEDIUM / LOW requests with strict deadlines and a hard limit of
 * 10 tasks in the service.
 *
 * <p>This package holds the API shared by both designs: {@link lld.scheduler.Request},
 * {@link lld.scheduler.Priority}, {@link lld.scheduler.Lane}, {@link lld.scheduler.SubmitResult},
 * {@link lld.scheduler.DropReason}, {@link lld.scheduler.DropListener},
 * {@link lld.scheduler.InFlightRequest} and the {@link lld.scheduler.ExpiredTaskCleaner} clearing
 * agent. The designs themselves live in sub-packages:
 *
 * <table>
 *   <caption>Designs</caption>
 *   <tr><th></th><th>{@link lld.scheduler.simple}</th><th>{@link lld.scheduler.slotTable}</th></tr>
 *   <tr><td>Entry point</td><td>{@code RequestService}</td><td>{@code ReservedSlotService}</td></tr>
 *   <tr><td>Workers</td><td>1</td><td>1 per lane (4)</td></tr>
 *   <tr><td>Cross-lane order</td><td>urgent &gt; priority (burst limit, aging)</td><td>none: lanes run in parallel</td></tr>
 *   <tr><td>Starvation freedom</td><td>by policy (burst limit, aging)</td><td>by construction</td></tr>
 *   <tr><td>Capacity per lane</td><td>reserved + shared pool (max 5)</td><td>fixed (3/3/2/2)</td></tr>
 *   <tr><td>Synchronisation</td><td>one lock</td><td>lock-free CAS per slot</td></tr>
 * </table>
 *
 * Use {@code simple} when work must be processed serially and "priority" must mean "runs first".
 * Use {@code slotTable} when requests can run in parallel.
 */
package lld.scheduler;
