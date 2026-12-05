package lld.workflow.trading.cluster;

import static lld.workflow.trading.TradingFixtures.SECURITY_MASTER;
import static lld.workflow.trading.TradingFixtures.T0;
import static lld.workflow.trading.TradingFixtures.assertCompleted;
import static lld.workflow.trading.TradingFixtures.assertRejected;
import static lld.workflow.trading.TradingFixtures.buyLimit;
import static lld.workflow.trading.TradingFixtures.fill;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import lld.workflow.trading.MutableClock;
import lld.workflow.trading.OutputFacade;
import lld.workflow.trading.RecordingOutputFacade;
import lld.workflow.trading.TradingConfig;
import lld.workflow.trading.TradingFixtures;
import lld.workflow.trading.model.CancelRequest;
import lld.workflow.trading.model.Execution;
import lld.workflow.trading.model.ExecutionReport;
import lld.workflow.trading.model.Order;
import lld.workflow.trading.model.OrderStatus;
import lld.workflow.trading.workflow.WorkflowResult;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Several nodes in one JVM: cross-node routing, scale out / in, and partition moves under load. */
@Timeout(90)
class TradingClusterTest {

    private static final int PARTITIONS = 12;

    private final MutableClock clock = new MutableClock(T0);
    private final Map<String, RecordingOutputFacade> outputs = new ConcurrentHashMap<>();
    private TradingCluster cluster;

    private TradingCluster cluster(String... nodes) {
        return cluster(TradingFixtures.systemConfig(PARTITIONS, 1 << 14, 2_000), nodes);
    }

    private TradingCluster cluster(TradingConfig config, String... nodes) {
        return cluster(config, new InMemoryClusterTransport(), nodes);
    }

    private TradingCluster cluster(TradingConfig config, InMemoryClusterTransport transport, String... nodes) {
        cluster = new TradingCluster(config, 2, SECURITY_MASTER, this::output, clock, List.of(nodes), transport);
        return cluster;
    }

    private OutputFacade output(String node) {
        return outputs.computeIfAbsent(node, n -> new RecordingOutputFacade());
    }

    private RecordingOutputFacade out(String node) {
        return outputs.get(node);
    }

    @AfterEach
    void close() {
        if (cluster != null) {
            cluster.close();
        }
    }

    private static <T> T await(CompletableFuture<T> future) {
        try {
            return future.get(20, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("future did not complete normally", e);
        }
    }

    /** A clOrdId whose partition is owned by {@code node}. */
    private String clOrdIdOwnedBy(String node, String prefix) {
        for (int i = 0; ; i++) {
            String id = prefix + i;
            if (cluster.partitionMap().ownerOf(PartitionMap.partitionOf(id, PARTITIONS)).equals(node)) {
                return id;
            }
        }
    }

    private long orderId(String node, String clOrdId) {
        return await(cluster.node(node).orderIdOf(clOrdId)).orElseThrow();
    }

    private Execution execution(String node, long orderId) {
        return await(cluster.node(node).execution(orderId)).orElseThrow();
    }

    @Nested
    @DisplayName("One order, many entry points")
    class CrossNode {

        @Test
        void orderOnOneNodeCancelOnAnotherExchangeReportsOnAThird() {
            cluster("A", "B", "C");
            String clOrdId = clOrdIdOwnedBy("A", "ORD-");

            assertCompleted(await(cluster.node("B").onNewOrder(buyLimit(clOrdId, 100, "190.00"))));
            long orderId = orderId("C", clOrdId);
            assertEquals(1, out("A").sentOrders.size(), "the owning node sends it to the exchange");
            assertTrue(out("B").sentOrders.isEmpty());

            assertCompleted(await(cluster.node("C").onExecutionReport(ExecutionReport.ack(orderId, "A-1", "X-1"))));
            assertCompleted(await(cluster.node("C").onExecutionReport(fill(orderId, "F-1", 30, "190.00"))));
            assertCompleted(await(cluster.node("B").onCancelRequest(new CancelRequest(clOrdId))));
            assertEquals(OrderStatus.PENDING_CANCEL, execution("A", orderId).status());
            assertEquals(1, out("A").sentCancels.size());

            assertCompleted(await(cluster.node("C").onExecutionReport(ExecutionReport.canceled(orderId, "CX-1", null))));

            for (String node : List.of("A", "B", "C")) {
                Execution e = execution(node, orderId);
                assertEquals(OrderStatus.CANCELED, e.status(), "same answer on node " + node);
                assertEquals(30, e.cumQty());
            }
        }

        @Test
        void everyNodeAnswersForEveryOrderAndIdsAreUniqueClusterWide() {
            cluster("A", "B", "C");
            List<CompletableFuture<WorkflowResult>> results = new ArrayList<>();
            String[] nodes = {"A", "B", "C"};
            for (int i = 0; i < 300; i++) {
                results.add(cluster.node(nodes[i % 3]).onNewOrder(buyLimit("C-" + i, 1, "190.00")));
            }
            results.forEach(r -> assertCompleted(await(r)));

            Set<Long> ids = new HashSet<>();
            for (int i = 0; i < 300; i++) {
                long id = orderId(nodes[(i + 1) % 3], "C-" + i);
                assertTrue(ids.add(id), "duplicate order id " + id);
                Order order = await(cluster.node(nodes[(i + 2) % 3]).order(id)).orElseThrow();
                assertEquals("C-" + i, order.clOrdId());
            }
            for (String node : nodes) {
                assertEquals(300, await(cluster.node(node).orderCount()));
                assertFalse(out(node).sentOrders.isEmpty(), node + " owns partitions, so it routes some orders");
            }
            assertEquals(300, nodesTotal(n -> out(n).sentOrders.size()));
        }

        @RepeatedTest(3)
        void sameClOrdIdOnDifferentNodesAtOnceIsAcceptedOnce() throws Exception {
            cluster("A", "B", "C");
            List<Callable<WorkflowResult>> tasks = new ArrayList<>();
            for (int t = 0; t < 9; t++) {
                String node = List.of("A", "B", "C").get(t % 3);
                tasks.add(() -> await(cluster.node(node).onNewOrder(buyLimit("SAME", 100, "190.00"))));
            }

            assertEquals(1, race(tasks).stream().filter(WorkflowResult::isCompleted).count());
            assertEquals(1, await(cluster.node("B").orderCount()));
        }

        @RepeatedTest(3)
        void sameFillResentThroughDifferentNodesIsAppliedOnce() throws Exception {
            cluster("A", "B", "C");
            assertCompleted(await(cluster.node("A").onNewOrder(buyLimit("C-1", 1_000, "190.00"))));
            long orderId = orderId("A", "C-1");
            List<Callable<WorkflowResult>> tasks = new ArrayList<>();
            for (int t = 0; t < 9; t++) {
                String node = List.of("A", "B", "C").get(t % 3);
                tasks.add(() -> await(cluster.node(node).onExecutionReport(fill(orderId, "F-1", 100, "190.00"))));
            }

            assertEquals(1, race(tasks).stream().filter(WorkflowResult::isCompleted).count());
            assertEquals(100, execution("C", orderId).cumQty());
        }
    }

    /**
     * Deterministic version of the race the stress test below can only hit by chance. An exchange session
     * on node B sends a FILL, then a CANCELED, for an order on A's partition. The FILL is stuck in the network
     * on its way to A while the partition moves to B; the CANCELED is sent after the move. The CANCELED
     * must not be applied before the FILL, or the fill would be refused and lost.
     */
    @Test
    void pipelinedReportsKeepTheirOrderAcrossAPartitionMove() throws Exception {
        InMemoryClusterTransport network = new InMemoryClusterTransport();
        cluster(TradingFixtures.systemConfig(PARTITIONS, 1 << 10, 100), network, "A", "B");
        String clOrdId = clOrdIdOwnedBy("A", "P-");
        int partition = PartitionMap.partitionOf(clOrdId, PARTITIONS);
        assertCompleted(await(cluster.node("A").onNewOrder(buyLimit(clOrdId, 100, "190.00"))));
        long orderId = orderId("A", clOrdId);
        assertCompleted(await(cluster.node("A").onExecutionReport(ExecutionReport.ack(orderId, "A-1", "X-1"))));

        InMemoryClusterTransport.Stall stall = network.stall("A");
        CompletableFuture<WorkflowResult> fillResult = cluster.node("B").onExecutionReport(fill(orderId, "F-1", 60,
                "190.00"));                                             // on its way to A ...
        awaitTrue("the FILL is stuck on the link to A", () -> stall.heldDeliveries() == 1);  // ... and stuck
        cluster.movePartition(partition, "B");                          // the move itself does not need B -> A
        CompletableFuture<WorkflowResult> cancelResult = cluster.node("B").onExecutionReport(
                ExecutionReport.canceled(orderId, "CX-1", "rest cancelled"));
        Thread.sleep(100);
        assertFalse(cancelResult.isDone(), "the CANCELED waits for the FILL sent before it");

        stall.release();                                                 // FILL reaches A, which relays it to B

        assertCompleted(await(fillResult));
        assertCompleted(await(cancelResult));
        Execution e = execution("B", orderId);
        assertEquals(OrderStatus.CANCELED, e.status());
        assertEquals(60, e.cumQty(), "the fill was applied before the cancel");
    }

    @Nested
    @DisplayName("Scaling out and in")
    class Scaling {

        @Test
        void addingANodeMovesPartitionsToItAndKeepsAllState() {
            cluster("A", "B");
            Map<Long, Execution> before = placeOrdersInEveryState(60);

            cluster.addNode("C");

            PartitionMap map = cluster.partitionMap();
            assertEquals(4, map.partitionsOf("A").size());
            assertEquals(4, map.partitionsOf("B").size());
            assertEquals(4, map.partitionsOf("C").size());
            assertEquals(5, map.epoch(), "one epoch per moved partition");
            assertEquals(before, executionsNow(before.keySet()), "no state lost or changed by the moves");
            assertTrue(cluster.node("C").offHeapBytes() > 0, "C now holds partitions");

            carryOnTradingAfterTheMove(before.keySet(), "C");
        }

        @Test
        void removingANodeMovesItsPartitionsAwayAndKeepsAllState() {
            cluster("A", "B", "C");
            Map<Long, Execution> before = placeOrdersInEveryState(60);

            cluster.removeNode("B");

            PartitionMap map = cluster.partitionMap();
            assertEquals(List.of(), map.partitionsOf("B"));
            assertEquals(6, map.partitionsOf("A").size());
            assertEquals(6, map.partitionsOf("C").size());
            assertEquals(List.of("A", "C"), cluster.nodeIds().stream().sorted().toList());
            assertEquals(before, executionsNow(before.keySet()));

            carryOnTradingAfterTheMove(before.keySet(), "A");
        }

        @Test
        void movingOnePartitionSwitchesWhichNodeTalksToTheExchange() {
            cluster("A", "B");
            String clOrdId = clOrdIdOwnedBy("A", "M-");
            int partition = PartitionMap.partitionOf(clOrdId, PARTITIONS);
            assertCompleted(await(cluster.node("B").onNewOrder(buyLimit(clOrdId, 100, "190.00"))));

            cluster.movePartition(partition, "B");

            assertEquals("B", cluster.partitionMap().ownerOf(partition));
            assertCompleted(await(cluster.node("A").onCancelRequest(new CancelRequest(clOrdId))));
            assertEquals(1, out("B").sentCancels.size(), "the new owner sends the cancel");
            assertTrue(out("A").sentCancels.isEmpty());
            cluster.movePartition(partition, "B");  // no-op
            assertEquals("B", cluster.partitionMap().ownerOf(partition));
        }

        @Test
        void invalidChangesAreRefused() {
            cluster("A");
            assertThrows(IllegalArgumentException.class, () -> cluster.addNode("A"));
            assertThrows(IllegalStateException.class, () -> cluster.removeNode("A"), "last node");
            assertThrows(IllegalArgumentException.class, () -> cluster.movePartition(0, "nobody"));
        }

        /** Orders in every lifecycle state, spread over all partitions; returns their executions. */
        private Map<Long, Execution> placeOrdersInEveryState(int count) {
            for (int i = 0; i < count; i++) {
                String node = cluster.nodeIds().get(i % cluster.nodeIds().size());
                assertCompleted(await(cluster.node(node).onNewOrder(buyLimit("S-" + i, 100, "190.00"))));
            }
            Map<Long, Execution> executions = new HashMap<>();
            for (int i = 0; i < count; i++) {
                long id = orderId("A", "S-" + i);
                switch (i % 5) {
                    case 0 -> { }                                                              // PENDING_NEW
                    case 1 -> report(id, ExecutionReport.ack(id, "A-" + id, "X-" + id));      // NEW
                    case 2 -> report(id, fill(id, "F-" + id, 40, "189.50"));                   // PARTIALLY_FILLED
                    case 3 -> {                                                                // PENDING_CANCEL
                        report(id, ExecutionReport.ack(id, "A-" + id, "X-" + id));
                        assertCompleted(await(cluster.node("A").onCancelRequest(new CancelRequest("S-" + i))));
                    }
                    default -> report(id, fill(id, "F-" + id, 100, "190.00"));                 // FILLED
                }
                executions.put(id, execution("A", id));
            }
            return executions;
        }

        private void report(long orderId, ExecutionReport report) {
            assertCompleted(await(cluster.node("A").onExecutionReport(report)));
        }

        private Map<Long, Execution> executionsNow(Set<Long> ids) {
            Map<Long, Execution> now = new HashMap<>();
            for (long id : ids) {
                now.put(id, execution(cluster.nodeIds().get(0), id));
            }
            return now;
        }

        /** Duplicates are still caught, lifecycles continue, and new orders work on the moved partitions. */
        private void carryOnTradingAfterTheMove(Set<Long> ids, String someOwner) {
            String entry = cluster.nodeIds().get(0);
            assertRejected(await(cluster.node(entry).onNewOrder(buyLimit("S-0", 1, "190.00"))),
                    "DuplicateOrderCheckStep", "S-0");
            for (long id : ids) {
                Execution e = execution(entry, id);
                if (e.status() == OrderStatus.PARTIALLY_FILLED) {
                    assertRejected(await(cluster.node(entry).onExecutionReport(fill(id, "F-" + id, 40, "189.50"))),
                            "DuplicateExecutionCheckStep", "F-" + id);
                    assertCompleted(await(cluster.node(entry).onExecutionReport(fill(id, "F2-" + id, 60, "190.00"))));
                    assertEquals(OrderStatus.FILLED, execution(entry, id).status());
                } else if (e.status() == OrderStatus.PENDING_CANCEL) {
                    assertCompleted(await(cluster.node(entry).onExecutionReport(ExecutionReport.canceled(id, "CX-" + id,
                            null))));
                    assertEquals(OrderStatus.CANCELED, execution(entry, id).status());
                }
            }
            String clOrdId = clOrdIdOwnedBy(someOwner, "NEW-");
            assertCompleted(await(cluster.node(entry).onNewOrder(buyLimit(clOrdId, 1, "190.00"))));
            assertTrue(out(someOwner).sentOrders.stream().anyMatch(o -> o.clOrdId().equals(clOrdId)));
        }
    }

    /**
     * The hardest case: partitions keep moving while clients place orders through random nodes and each
     * node's exchange session answers the orders it sent (ACK, fills, and for every third order a
     * CANCELED for the rest), through that same node, back to back without waiting. Nothing may be lost,
     * duplicated or reordered: a CANCELED overtaking a FILL would lose the fill. Node-to-node messages
     * are delayed at random (FIFO per target), as on a network; with instant delivery the old owner
     * relays too quickly for reordering bugs to show.
     */
    @RepeatedTest(3)
    void partitionsMoveWhileClientsAndExchangesAreTrading() throws Exception {
        String[] nodes = {"A", "B", "C"};
        cluster(TradingFixtures.systemConfig(8, 1 << 15, 2_000), new InMemoryClusterTransport(2_000), nodes);
        int clients = 3;
        int ordersPerClient = 200;
        int total = clients * ordersPerClient;
        long qty = 100;

        // Each node's exchange session: orders the node sent, answered through the same node.
        Map<String, ConcurrentLinkedQueue<Order>> sessions = new HashMap<>();
        AtomicInteger routed = new AtomicInteger();
        for (String node : nodes) {
            ConcurrentLinkedQueue<Order> session = new ConcurrentLinkedQueue<>();
            sessions.put(node, session);
            out(node).onSend = order -> {
                session.add(order);
                routed.incrementAndGet();
            };
        }
        Map<Long, Long> expectedCum = new ConcurrentHashMap<>();
        List<CompletableFuture<WorkflowResult>> reports = java.util.Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean ordersDone = new AtomicBoolean();
        AtomicInteger moves = new AtomicInteger();

        List<Callable<Void>> tasks = new ArrayList<>();
        for (int c = 0; c < clients; c++) {
            int client = c;
            tasks.add(() -> {
                ThreadLocalRandom random = ThreadLocalRandom.current();
                for (int i = 0; i < ordersPerClient; i++) {
                    String clOrdId = "T" + client + "-" + i;
                    String node = nodes[random.nextInt(nodes.length)];
                    assertCompleted(await(withRetry(() -> cluster.node(node).onNewOrder(buyLimit(clOrdId, qty,
                            "190.00")))));
                }
                return null;
            });
        }
        for (String node : nodes) {
            tasks.add(() -> {
                ThreadLocalRandom random = ThreadLocalRandom.current();
                ConcurrentLinkedQueue<Order> session = sessions.get(node);
                while (true) {
                    Order order = session.poll();
                    if (order == null) {
                        if (ordersDone.get() && session.isEmpty()) {
                            return null;
                        }
                        Thread.yield();  // let the threads we wait for run, even on one CPU
                        continue;
                    }
                    long id = order.orderId();
                    TradingNode via = cluster.node(node);
                    reports.add(via.onExecutionReport(ExecutionReport.ack(id, "A-" + id, "X-" + id)));
                    boolean cancelRest = id % 3 == 0;
                    long target = cancelRest ? random.nextLong(0, qty) : qty;
                    long filled = 0;
                    for (int f = 0; filled < target; f++) {
                        pauseBetweenReports(random);
                        long chunk = Math.min(target - filled, random.nextLong(1, 40));
                        reports.add(via.onExecutionReport(fill(id, "F-" + id + "-" + f, chunk, "190.00")));
                        filled += chunk;
                    }
                    if (cancelRest) {
                        pauseBetweenReports(random);
                        reports.add(via.onExecutionReport(ExecutionReport.canceled(id, "CX-" + id, null)));
                    }
                    expectedCum.put(id, target);
                }
            });
        }
        tasks.add(() -> {
            ThreadLocalRandom random = ThreadLocalRandom.current();
            while (!ordersDone.get()) {
                cluster.movePartition(random.nextInt(8), nodes[random.nextInt(nodes.length)]);
                moves.incrementAndGet();
                Thread.sleep(random.nextInt(1, 5));
            }
            return null;
        });
        Thread watcher = Thread.ofPlatform().start(() -> {
            while (routed.get() < total) {
                java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);  // don't burn a CPU just watching
            }
            ordersDone.set(true);
        });

        race(tasks);
        watcher.join();

        List<CompletableFuture<WorkflowResult>> all;
        synchronized (reports) {
            all = new ArrayList<>(reports);
        }
        all.forEach(r -> assertCompleted(await(r)));  // no retries: every report must succeed first time
        assertTrue(moves.get() > 0, "partitions moved during the run");
        assertEquals(total, await(cluster.node("A").orderCount()));
        assertEquals(total, expectedCum.size());
        assertEquals(total, nodesTotal(n -> out(n).sentOrders.size()), "every order sent exactly once");
        for (Map.Entry<Long, Long> e : expectedCum.entrySet()) {
            Execution execution = execution(nodes[(int) (e.getKey() % 3)], e.getKey());
            assertEquals(e.getValue(), execution.cumQty(), "order " + e.getKey());
            assertEquals(e.getKey() % 3 == 0 ? OrderStatus.CANCELED : OrderStatus.FILLED, execution.status(),
                    "order " + e.getKey());
        }
    }

    // ------------------------------------------------------------------ helpers

    /** Waits for a condition instead of assuming how fast other threads run. */
    private static void awaitTrue(String what, java.util.function.BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out waiting until " + what);
            }
            Thread.sleep(1);
        }
    }

    /** Real reports for one order arrive spread over time; sometimes a partition moves in between. */
    private static void pauseBetweenReports(ThreadLocalRandom random) {
        if (random.nextInt(4) == 0) {
            java.util.concurrent.locks.LockSupport.parkNanos(random.nextLong(1, 300_000));
        }
    }

    private int nodesTotal(java.util.function.ToIntFunction<String> perNode) {
        return outputs.keySet().stream().mapToInt(perNode).sum();
    }

    /** Retries while the cluster reports a transient condition (full buffer, partition moving). */
    private static CompletableFuture<WorkflowResult> withRetry(Supplier<CompletableFuture<WorkflowResult>> send) {
        while (true) {
            CompletableFuture<WorkflowResult> result = send.get();
            WorkflowResult r = await(result);
            if (r.isCompleted() || !(TradingNode.INPUT_STEP.equals(r.step())
                    || TradingNode.ROUTING_STEP.equals(r.step()))) {
                return result;
            }
            Thread.yield();  // let the threads we wait for run, even on one CPU
        }
    }

    private static <T> List<T> race(List<Callable<T>> tasks) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(tasks.size())) {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return task.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get());
            }
            return results;
        }
    }
}
