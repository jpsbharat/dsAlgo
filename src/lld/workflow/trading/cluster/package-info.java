/**
 * Horizontal scaling: the trading system spread over several nodes (processes or hosts).
 *
 * <h2>Unit of scale: the partition</h2>
 * The cluster has a fixed number of partitions (e.g. 64), each owned by exactly one node at a time, as
 * recorded in a versioned {@link lld.workflow.trading.cluster.PartitionMap}. A partition holds all state
 * for its orders (off-heap stores, duplicate indexes) and never needs another partition's state, so
 * throughput grows with the number of nodes. Fix the partition count well above the largest expected
 * node count: scaling changes which node owns a partition, never the number of partitions.
 *
 * <h2>Any message, any node</h2>
 * A message's partition is computed from the message alone: clOrdId hash for new orders and cancels,
 * order id for exchange reports (order ids encode their partition). So an order placed through node A,
 * cancelled through node B and filled through node C all reach the one engine that holds the order. A
 * node that does not own the partition relays the message to the owner
 * ({@link lld.workflow.trading.cluster.TradingNode}). Duplicate clOrdIds and resent fills are caught
 * cluster-wide, because duplicates always map to the same partition.
 *
 * <h2>Ordering</h2>
 * Messages for one partition that enter through one node are handled in entry order, also while the
 * partition moves. Messages entering through different nodes are ordered only by causality: if a
 * client waits for its order to be accepted before cancelling, the cancel finds the order. A client
 * that fires a cancel through another node without waiting may have it rejected as "unknown clOrdId",
 * and should retry (as with a FIX OrderCancelReject). Pipelining clients and exchange sessions should
 * therefore stay on one node.
 *
 * <h2>Scaling out and in</h2>
 * {@link lld.workflow.trading.cluster.TradingCluster} moves partitions live: the old owner finishes its
 * queued messages, snapshots the partition, and sends it; the new owner holds the partition's messages
 * until the snapshot is installed, then handles them in order. No message is lost, duplicated or
 * reordered, and the state lives on exactly one node at a time.
 *
 * <h2>Not covered here: losing a node</h2>
 * A move needs the old owner alive to hand over its state. Surviving a crash needs the state to exist
 * elsewhere beforehand, for example:
 * <ul>
 *   <li>replicate each partition's input to a durable, ordered log (Kafka, Aeron Cluster, Chronicle
 *       Queue) and rebuild a lost partition from its latest snapshot plus the log since. This needs
 *       deterministic engines, with timestamps assigned when a message enters the log, not read from the
 *       clock during processing;</li>
 *   <li>fence the old owner with the map epoch, so a node that was only partitioned from the network,
 *       not dead, cannot keep processing after its partitions were reassigned;</li>
 *   <li>make output idempotent (exchanges reject a repeated ClOrdID), because a recovering owner may
 *       repeat sends that the failed one made just before crashing.</li>
 * </ul>
 * The partition map's owner would then be a consensus service (ZooKeeper, etcd, Raft) rather than
 * {@link lld.workflow.trading.cluster.TradingCluster}.
 */
package lld.workflow.trading.cluster;
