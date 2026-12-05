package lld.workflow.trading;

import static lld.workflow.trading.TradingFixtures.SECURITY_MASTER;
import static lld.workflow.trading.TradingFixtures.T0;
import static lld.workflow.trading.TradingFixtures.assertCompleted;
import static lld.workflow.trading.TradingFixtures.assertFailed;
import static lld.workflow.trading.TradingFixtures.assertRejected;
import static lld.workflow.trading.TradingFixtures.buyLimit;
import static lld.workflow.trading.TradingFixtures.fill;
import static lld.workflow.trading.TradingFixtures.systemConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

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

/** The multi-threaded system: async facade, partitions, ordering, backpressure, shutdown, concurrency. */
@Timeout(60)
class TradingSystemTest {

    private final MutableClock clock = new MutableClock(T0);
    private final RecordingOutputFacade output = new RecordingOutputFacade();
    private final List<TradingSystem> systems = new ArrayList<>();

    private TradingSystem system(int partitions, int ringBufferSize, int orderCapacity) {
        TradingSystem system = new TradingSystem(systemConfig(partitions, ringBufferSize, orderCapacity),
                SECURITY_MASTER, output, clock);
        systems.add(system);
        return system;
    }

    private TradingSystem started(int partitions) {
        TradingSystem system = system(partitions, 1024, 1_000);
        system.start();
        return system;
    }

    @AfterEach
    void closeSystems() {
        for (TradingSystem system : systems) {
            system.close();
        }
    }

    private static <T> T await(CompletableFuture<T> future) {
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new AssertionError("future did not complete normally", e);
        }
    }

    private static long orderIdOf(TradingSystem system, String clOrdId) {
        return await(system.orderIdOf(clOrdId)).orElseThrow();
    }

    private static Execution execution(TradingSystem system, long orderId) {
        return await(system.execution(orderId)).orElseThrow();
    }

    @Nested
    @DisplayName("End to end through the asynchronous facade")
    class EndToEnd {

        @Test
        void orderIsAckedAndFilledByAnExchangeThatAnswersImmediately() {
            TradingSystem system = started(4);
            // The "exchange" answers from inside sendOrder, i.e. on a consumer thread: its reports are
            // published to the ring like any other message.
            output.onSend = order -> {
                system.onExecutionReport(ExecutionReport.ack(order.orderId(), "A-1", "X-1"));
                system.onExecutionReport(fill(order.orderId(), "F-1", 60, "189.00"));
                system.onExecutionReport(fill(order.orderId(), "F-2", 40, "189.50"));
            };

            assertCompleted(await(system.onNewOrder(buyLimit("C-1", 100, "190.00"))));

            Execution e = execution(system, orderIdOf(system, "C-1"));  // queued after the reports
            assertEquals(OrderStatus.FILLED, e.status());
            assertEquals("X-1", e.exchangeOrderId());
            assertEquals(List.of(OrderStatus.NEW, OrderStatus.PARTIALLY_FILLED, OrderStatus.FILLED),
                    output.publishedExecutions.stream().map(Execution::status).toList());
        }

        @Test
        void cancelIsConfirmedByTheExchange() {
            TradingSystem system = started(4);
            output.onCancel = order -> system.onExecutionReport(ExecutionReport.canceled(order.orderId(), "CX-1", null));
            assertCompleted(await(system.onNewOrder(buyLimit("C-1", 100, "190.00"))));
            long orderId = orderIdOf(system, "C-1");
            assertCompleted(await(system.onExecutionReport(ExecutionReport.ack(orderId, "A-1", "X-1"))));

            assertCompleted(await(system.onCancelRequest(new CancelRequest("C-1"))));

            assertEquals(OrderStatus.CANCELED, execution(system, orderId).status());
            assertEquals(1, output.sentCancels.size());
        }

        @Test
        void exchangeRejectAndRoutingFailureAreReported() {
            TradingSystem system = started(2);
            assertCompleted(await(system.onNewOrder(buyLimit("C-1", 100, "190.00"))));
            long orderId = orderIdOf(system, "C-1");

            assertCompleted(await(system.onExecutionReport(ExecutionReport.reject(orderId, "R-1", "halted"))));
            assertEquals(OrderStatus.REJECTED, execution(system, orderId).status());

            output.failSends = true;
            assertFailed(await(system.onNewOrder(buyLimit("C-2", 100, "190.00"))), "RouteOrderStep", "session down");
            assertEquals(OrderStatus.REJECTED, execution(system, orderIdOf(system, "C-2")).status());
        }

        @Test
        void workflowRejectionsComeBackThroughTheFuture() {
            TradingSystem system = started(2);

            assertRejected(await(system.onNewOrder(buyLimit("C-1", 0, "190.00"))), "ValidateOrderStep", "quantity");
            assertRejected(await(system.onCancelRequest(new CancelRequest("nope"))), "CancelLookupStep", "unknown");
            assertRejected(await(system.onExecutionReport(ExecutionReport.ack(999, "A-1", "X"))), "OrderLookupStep",
                    "unknown orderId 999");
        }

        @Test
        void ordersAreSpreadOverPartitionsWithUniqueIds() {
            TradingSystem system = started(4);
            List<CompletableFuture<WorkflowResult>> results = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                results.add(system.onNewOrder(buyLimit("C-" + i, 1, "190.00")));
            }
            results.forEach(f -> assertCompleted(await(f)));

            Set<Long> ids = new HashSet<>();
            Set<Integer> partitionsUsed = new HashSet<>();
            for (int i = 0; i < 200; i++) {
                long id = orderIdOf(system, "C-" + i);
                assertTrue(ids.add(id), "duplicate order id " + id);
                int partition = system.partitionOf("C-" + i);
                assertEquals(partition, (int) ((id - 1) % 4), "the id encodes the partition that owns it");
                partitionsUsed.add(partition);
                assertEquals("C-" + i, await(system.order(id)).orElseThrow().clOrdId());
            }
            assertEquals(4, partitionsUsed.size());
            assertEquals(200, await(system.orderCount()));
        }

        @Test
        void messagesForOneOrderAreHandledInPublishOrder() {
            TradingSystem system = started(4);
            assertCompleted(await(system.onNewOrder(buyLimit("C-1", 1_000, "190.00"))));
            long orderId = orderIdOf(system, "C-1");

            // Published back to back without waiting: ACK, 9 fills, then CANCELED. With competing
            // consumers the CANCELED could overtake a fill, which would then be refused and lost.
            List<CompletableFuture<WorkflowResult>> results = new ArrayList<>();
            results.add(system.onExecutionReport(ExecutionReport.ack(orderId, "A-1", "X-1")));
            for (int i = 0; i < 9; i++) {
                results.add(system.onExecutionReport(fill(orderId, "F-" + i, 100, "190.00")));
            }
            results.add(system.onExecutionReport(ExecutionReport.canceled(orderId, "CX-1", "rest cancelled")));

            results.forEach(f -> assertCompleted(await(f)));
            Execution e = execution(system, orderId);
            assertEquals(OrderStatus.CANCELED, e.status());
            assertEquals(900, e.cumQty());
        }

        @Test
        void queryQueuedAfterAMessageSeesItsEffect() {
            TradingSystem system = started(4);

            system.onNewOrder(buyLimit("C-1", 1, "190.00"));  // not awaited

            assertTrue(await(system.orderIdOf("C-1")).isPresent());
        }

        @Test
        void unknownOrdersAndBadKeysQueryAsEmpty() {
            TradingSystem system = started(3);

            assertTrue(await(system.order(42)).isEmpty());
            assertTrue(await(system.execution(-1)).isEmpty());
            assertTrue(await(system.orderIdOf(null)).isEmpty());
            assertEquals(0, await(system.orderCount()));
        }

        @Test
        void nullMessagesAreProgrammingErrors() {
            TradingSystem system = started(1);

            assertThrows(NullPointerException.class, () -> system.onNewOrder(null));
            assertThrows(NullPointerException.class, () -> system.onCancelRequest(null));
            assertThrows(NullPointerException.class, () -> system.onExecutionReport(null));
        }

        @Test
        void defaultConfigurationRunsFourPartitions() {
            try (TradingSystem system = new TradingSystem(SECURITY_MASTER, output)) {
                system.start();
                assertEquals(4, system.partitions());
                assertCompleted(await(system.onNewOrder(buyLimit("C-1", 100, "190.00"))));
                assertTrue(system.offHeapBytes() > 0);
                assertEquals(List.of("ValidateCancelStep", "CancelLookupStep", "CancelableCheckStep",
                        "MarkCancelPendingStep", "RouteCancelStep"), system.cancelWorkflowSteps());
                assertEquals(7, system.orderWorkflowSteps().size());
                assertEquals(7, system.executionWorkflowSteps().size());
            }
        }

        @Test
        void aCrashingMessageDoesNotStopItsPartition() {
            TradingSystem system = started(1);
            AtomicBoolean crashOnce = new AtomicBoolean(true);
            output.onSend = order -> {
                if (crashOnce.getAndSet(false)) {
                    throw new AssertionError("an Error escapes the workflow's exception handling");
                }
            };

            ExecutionException crash = assertThrows(ExecutionException.class,
                    () -> system.onNewOrder(buyLimit("C-1", 1, "190.00")).get(10, TimeUnit.SECONDS));
            assertInstanceOf(AssertionError.class, crash.getCause());

            assertCompleted(await(system.onNewOrder(buyLimit("C-2", 1, "190.00"))));
        }
    }

    @Nested
    @DisplayName("Backpressure and shutdown")
    class Lifecycle {

        @Test
        void fullRingRejectsAtOnceInsteadOfBlocking() {
            TradingSystem system = system(1, 4, 100);  // not started: nothing is consumed
            List<CompletableFuture<WorkflowResult>> accepted = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                accepted.add(system.onNewOrder(buyLimit("C-" + i, 1, "190.00")));
            }
            accepted.forEach(f -> assertFalse(f.isDone()));

            CompletableFuture<WorkflowResult> overflow = system.onNewOrder(buyLimit("C-9", 1, "190.00"));
            assertTrue(overflow.isDone(), "a full ring must not block the producer");
            assertRejected(overflow.join(), TradingSystem.INPUT_STEP, "input ring buffer is full (size 4)");
            ExecutionException query = assertThrows(ExecutionException.class, () -> system.orderCount().get());
            assertInstanceOf(RejectedExecutionException.class, query.getCause());

            system.start();
            accepted.forEach(f -> assertCompleted(await(f)));
        }

        @Test
        void closeFinishesAcceptedMessagesThenRefusesNewOnes() {
            TradingSystem system = system(2, 64, 100);  // never started
            List<CompletableFuture<WorkflowResult>> accepted = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                accepted.add(system.onNewOrder(buyLimit("C-" + i, 1, "190.00")));
            }

            system.close();

            accepted.forEach(f -> assertCompleted(f.getNow(null)));
            assertRejected(system.onNewOrder(buyLimit("C-X", 1, "190.00")).getNow(null), TradingSystem.INPUT_STEP,
                    "is closed");
            ExecutionException query = assertThrows(ExecutionException.class, () -> system.order(1).get());
            assertInstanceOf(RejectedExecutionException.class, query.getCause());
            system.close();  // idempotent
        }

        @Test
        void startIsIdempotent() {
            TradingSystem system = started(2);
            system.start();
            assertCompleted(await(system.onNewOrder(buyLimit("C-1", 1, "190.00"))));
        }
    }

    @Nested
    @DisplayName("Many producer threads")
    class Concurrency {

        private static final int THREADS = 8;

        /** Runs the tasks on their own threads, released together to maximise contention. */
        private <T> List<T> race(List<Callable<T>> tasks) throws Exception {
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

        /** Publishes, retrying while the ring is full: how a producer handles backpressure. */
        private CompletableFuture<WorkflowResult> publish(Supplier<CompletableFuture<WorkflowResult>> message) {
            while (true) {
                CompletableFuture<WorkflowResult> result = message.get();
                WorkflowResult now = result.getNow(null);
                if (now == null || !TradingSystem.INPUT_STEP.equals(now.step())) {
                    return result;
                }
                Thread.yield();  // let the threads we wait for run, even on one CPU
            }
        }

        /**
         * Client threads send orders while exchange threads answer them (ACK, fills, and for every third
         * order a CANCELED for the rest), all through a small ring so backpressure is exercised. Every
         * message must complete, and every order must end exactly as its exchange script says.
         */
        @RepeatedTest(3)
        void clientsAndExchangeThreadsPublishConcurrently() throws Exception {
            int clients = 4;
            int ordersPerClient = 250;
            int totalOrders = clients * ordersPerClient;
            long qty = 100;
            TradingSystem system = system(4, 256, totalOrders);
            ConcurrentLinkedQueue<Order> routed = new ConcurrentLinkedQueue<>();
            AtomicInteger routedCount = new AtomicInteger();
            output.onSend = order -> {
                routed.add(order);
                routedCount.incrementAndGet();  // counted only once the exchange can see it
            };
            system.start();

            Map<Long, Long> expectedCum = new ConcurrentHashMap<>();
            List<CompletableFuture<WorkflowResult>> all = java.util.Collections.synchronizedList(new ArrayList<>());
            AtomicBoolean clientsDone = new AtomicBoolean();

            List<Callable<Void>> tasks = new ArrayList<>();
            for (int c = 0; c < clients; c++) {
                int client = c;
                tasks.add(() -> {
                    for (int i = 0; i < ordersPerClient; i++) {
                        String clOrdId = "T" + client + "-" + i;
                        all.add(publish(() -> system.onNewOrder(buyLimit(clOrdId, qty, "190.00"))));
                    }
                    return null;
                });
            }
            for (int x = 0; x < 3; x++) {
                tasks.add(() -> {
                    ThreadLocalRandom random = ThreadLocalRandom.current();
                    while (true) {
                        Order order = routed.poll();
                        if (order == null) {
                            if (clientsDone.get() && routed.isEmpty()) {
                                return null;
                            }
                            Thread.yield();  // let the threads we wait for run, even on one CPU
                            continue;
                        }
                        long id = order.orderId();
                        all.add(publish(() -> system.onExecutionReport(ExecutionReport.ack(id, "A-" + id, "X-" + id))));
                        boolean cancelRest = id % 3 == 0;
                        long target = cancelRest ? random.nextLong(0, qty) : qty;
                        long filled = 0;
                        for (int f = 0; filled < target; f++) {
                            long chunk = Math.min(target - filled, random.nextLong(1, 40));
                            String execId = "F-" + id + "-" + f;
                            all.add(publish(() -> system.onExecutionReport(fill(id, execId, chunk, "190.00"))));
                            filled += chunk;
                        }
                        if (cancelRest) {
                            all.add(publish(() -> system.onExecutionReport(
                                    ExecutionReport.canceled(id, "CX-" + id, null))));
                        }
                        expectedCum.put(id, target);
                    }
                });
            }
            Thread clientsWatcher = Thread.ofPlatform().start(() -> {
                try {
                    while (routedCount.get() < totalOrders) {
                        Thread.sleep(1);
                    }
                } catch (InterruptedException ignored) {
                    return;
                }
                clientsDone.set(true);
            });
            race(tasks);
            clientsWatcher.join();

            List<CompletableFuture<WorkflowResult>> snapshot;
            synchronized (all) {
                snapshot = new ArrayList<>(all);
            }
            snapshot.forEach(f -> assertCompleted(await(f)));
            assertEquals(totalOrders, await(system.orderCount()));
            assertEquals(totalOrders, expectedCum.size());
            for (Map.Entry<Long, Long> expected : expectedCum.entrySet()) {
                long id = expected.getKey();
                Execution e = execution(system, id);
                assertEquals(expected.getValue(), e.cumQty(), "order " + id);
                assertEquals(id % 3 == 0 ? OrderStatus.CANCELED : OrderStatus.FILLED, e.status(), "order " + id);
            }
        }

        @RepeatedTest(3)
        void racingOrdersWithTheSameClOrdIdAreAcceptedOnce() throws Exception {
            TradingSystem system = started(4);
            List<Callable<WorkflowResult>> tasks = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                tasks.add(() -> await(system.onNewOrder(buyLimit("SAME", 100, "190.00"))));
            }

            long accepted = race(tasks).stream().filter(WorkflowResult::isCompleted).count();

            assertEquals(1, accepted);
            assertEquals(1, await(system.orderCount()));
        }

        @RepeatedTest(3)
        void racingResendsOfTheSameFillAreAppliedOnce() throws Exception {
            TradingSystem system = started(4);
            await(system.onNewOrder(buyLimit("C-1", 1_000, "190.00")));
            long orderId = orderIdOf(system, "C-1");
            List<Callable<WorkflowResult>> tasks = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                tasks.add(() -> await(system.onExecutionReport(fill(orderId, "F-1", 100, "190.00"))));
            }

            long applied = race(tasks).stream().filter(WorkflowResult::isCompleted).count();

            assertEquals(1, applied);
            assertEquals(100, execution(system, orderId).cumQty());
        }

        @RepeatedTest(3)
        void racingCancelsOfTheSameOrderSendOneCancel() throws Exception {
            TradingSystem system = started(4);
            await(system.onNewOrder(buyLimit("C-1", 1_000, "190.00")));
            List<Callable<WorkflowResult>> tasks = new ArrayList<>();
            for (int t = 0; t < THREADS; t++) {
                tasks.add(() -> await(system.onCancelRequest(new CancelRequest("C-1"))));
            }

            long accepted = race(tasks).stream().filter(WorkflowResult::isCompleted).count();

            assertEquals(1, accepted);
            assertEquals(1, output.sentCancels.size());
            assertEquals(OrderStatus.PENDING_CANCEL, execution(system, orderIdOf(system, "C-1")).status());
        }
    }
}
