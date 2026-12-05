/**
 * Electronic trading workflow for simple equity orders, with cancels and exchange rejects.
 *
 * <h2>Flow</h2>
 * <pre>
 *  client   ─NewOrderRequest─▶ InputFacade ─▶ ring ─▶ order workflow ─────▶ OutputFacade.sendOrder   ─▶ exchange
 *  client   ─CancelRequest───▶ InputFacade ─▶ ring ─▶ cancel workflow ────▶ OutputFacade.sendCancel  ─▶ exchange
 *  exchange ─ACK / FILL / REJECT / CANCELED / CANCEL_REJECT─▶ InputFacade ─▶ ring ─▶ execution workflow
 *                                                                    ─▶ OutputFacade.publishExecution
 * </pre>
 *
 * <h2>Package layout</h2>
 * <ul>
 *   <li>{@code lld.workflow.trading}: {@link lld.workflow.trading.InputFacade},
 *       {@link lld.workflow.trading.OutputFacade}, {@link lld.workflow.trading.TradingConfig},
 *       {@link lld.workflow.trading.TradingSystem} (the whole system in one process) and
 *       {@link lld.workflow.trading.TradingEngine} (one single-threaded partition).</li>
 *   <li>{@link lld.workflow.trading.ring}: the lock-free multi-producer / multi-consumer ring buffer,
 *       padded against false sharing.</li>
 *   <li>{@link lld.workflow.trading.cluster}: horizontal scaling over several nodes: partition ownership,
 *       cross-node routing, live partition moves.</li>
 *   <li>{@link lld.workflow.trading.model}: the equity order, its execution, the messages and enums.</li>
 *   <li>{@link lld.workflow.trading.workflow}: a generic workflow engine (a chain of steps over a
 *       context) with no trading logic.</li>
 *   <li>{@link lld.workflow.trading.order}, {@link lld.workflow.trading.cancel},
 *       {@link lld.workflow.trading.execution}: the steps of the three workflows.</li>
 *   <li>{@link lld.workflow.trading.store}: off-heap stores for orders, executions and id lookups.</li>
 *   <li>{@link lld.workflow.trading.refdata}: security reference data used for enrichment.</li>
 * </ul>
 *
 * <h2>Concurrency: lock-free and partitioned</h2>
 * Producers publish to an {@link lld.workflow.trading.ring.MpmcRingBuffer} with a CAS and never block.
 * Each partition has one consumer thread which sees every message in ring order and handles those
 * for its partition on its own {@link lld.workflow.trading.TradingEngine}. Messages about one order
 * therefore keep their order, and each partition's state has exactly one writer thread, so no locks
 * are needed. Consumers do not compete for messages: if they did, two reports for the same order (e.g.
 * a FILL then a CANCELED) could be handled out of order and the fill lost.
 *
 * <h2>False sharing</h2>
 * Every variable written by one thread and read by others on the hot path has a cache line of its own:
 * the ring's claim cursor, gating cache and consumer sequences ({@link lld.workflow.trading.ring.PaddedLongArray}),
 * each consumer's parked-thread flag, the ends of the ring's slot arrays, and each off-heap store
 * ({@link lld.workflow.trading.store.OffHeapMemory}). Each partition's engine state is written by one
 * thread only.
 *
 * <h2>Order and Execution</h2>
 * Every accepted order gets exactly one {@link lld.workflow.trading.model.Execution}, created
 * {@code PENDING_NEW} when the order is stored. Exchange reports and cancel requests update it; see
 * {@link lld.workflow.trading.model.OrderStatus} for the allowed transitions.
 *
 * <h2>Off-heap storage</h2>
 * Orders and executions are fixed-size records in direct {@link java.nio.ByteBuffer}s (Java 21's
 * Foreign Memory API is still a preview feature). Order ids encode the record slot and partition, so
 * finding a record needs no map. The clOrdId and execId indexes are off-heap open-addressing hash
 * tables. Reads of single fields and all updates allocate nothing; only copying a whole record to a
 * snapshot does. Stores never delete and are sized for one trading day
 * ({@link lld.workflow.trading.TradingConfig}).
 */
package lld.workflow.trading;
