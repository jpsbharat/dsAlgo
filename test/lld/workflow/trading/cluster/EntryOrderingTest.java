package lld.workflow.trading.cluster;

import static lld.workflow.trading.TradingFixtures.SECURITY_MASTER;
import static lld.workflow.trading.TradingFixtures.T0;
import static lld.workflow.trading.TradingFixtures.buyLimit;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import lld.workflow.trading.MutableClock;
import lld.workflow.trading.RecordingOutputFacade;
import lld.workflow.trading.TradingConfig;
import lld.workflow.trading.TradingEngine;
import lld.workflow.trading.TradingFixtures;
import lld.workflow.trading.model.CancelRequest;
import lld.workflow.trading.workflow.WorkflowResult;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The entry node's ordering rule, made deterministic with a transport that only delivers when the test
 * says so: after a partition's owner changes, a node must not send to the new owner while a message it
 * sent to the old owner is still unprocessed.
 */
@Timeout(30)
class EntryOrderingTest {

    /** One captured transport call. */
    private record Sent(String node, ClusterRequest<?> request, int hops, CompletableFuture<?> result) {
    }

    /** Records what nodes send; the test decides when (and whether) to complete it. */
    private static final class ManualTransport implements ClusterTransport {
        final BlockingQueue<Sent> sent = new LinkedBlockingQueue<>();

        @Override
        public <R> void forward(String node, ClusterRequest<R> request, int hops, CompletableFuture<R> result) {
            sent.add(new Sent(node, request, hops, result));
        }

        @Override
        public void transfer(String node, int partition, TradingEngine.Snapshot snapshot,
                             CompletableFuture<Void> installed) {
            throw new UnsupportedOperationException();
        }

        Sent next() throws InterruptedException {
            Sent s = sent.poll(5, TimeUnit.SECONDS);
            if (s == null) {
                throw new AssertionError("nothing was sent");
            }
            return s;
        }
    }

    private final ManualTransport transport = new ManualTransport();
    private TradingNode entry;

    @AfterEach
    void close() {
        if (entry != null) {
            entry.close();
        }
    }

    @Test
    void laterMessagesWaitUntilTheOldOwnerHasProcessedEarlierOnes() throws Exception {
        TradingConfig config = TradingFixtures.systemConfig(1, 64, 10);
        PartitionMap v1 = PartitionMap.singleNode(1, "A");  // entry node E owns nothing; A owns partition 0
        entry = new TradingNode("E", config, 1, v1, SECURITY_MASTER, new RecordingOutputFacade(),
                new MutableClock(T0), transport);
        entry.start();

        CompletableFuture<WorkflowResult> first = entry.onNewOrder(buyLimit("C-1", 100, "190.00"));
        Sent toOldOwner = transport.next();
        assertEquals("A", toOldOwner.node());

        entry.updateMap(v1.withOwner(0, "B"));  // partition 0 moves from A to B
        CompletableFuture<WorkflowResult> second = entry.onCancelRequest(new CancelRequest("C-1"));

        assertTrue(transport.sent.poll(200, TimeUnit.MILLISECONDS) == null,
                "the cancel must be held while the order is still unprocessed at the old owner");
        assertFalse(second.isDone());

        // The old owner finishes the first message (here: it processed it before handing off).
        complete(toOldOwner, WorkflowResult.completed("order"));

        Sent toNewOwner = transport.next();
        assertEquals("B", toNewOwner.node(), "released to the new owner once the earlier message is done");
        assertTrue(toNewOwner.request() instanceof ClusterRequest.Cancel);
        assertEquals(WorkflowResult.completed("order"), first.get(5, TimeUnit.SECONDS));
    }

    @Test
    void heldMessagesAreReleasedInOrder() throws Exception {
        PartitionMap v1 = PartitionMap.singleNode(1, "A");
        entry = startEntryNode(v1);

        entry.onNewOrder(buyLimit("C-1", 100, "190.00"));
        Sent pending = transport.next();
        entry.updateMap(v1.withOwner(0, "B"));
        entry.onCancelRequest(new CancelRequest("C-1"));
        entry.onCancelRequest(new CancelRequest("C-2"));
        assertTrue(transport.sent.poll(200, TimeUnit.MILLISECONDS) == null, "both held");

        complete(pending, WorkflowResult.completed("order"));

        Sent first = transport.next();
        Sent second = transport.next();
        assertEquals(List.of("B", "B"), List.of(first.node(), second.node()));
        assertEquals(new CancelRequest("C-1"), ((ClusterRequest.Cancel) first.request()).request(), "order kept");
        assertEquals(new CancelRequest("C-2"), ((ClusterRequest.Cancel) second.request()).request());
    }

    @Test
    void noWaitWhenTheDestinationSwitchesBackToTheSameNode() throws Exception {
        PartitionMap v1 = PartitionMap.singleNode(1, "A");
        entry = startEntryNode(v1);

        entry.onNewOrder(buyLimit("C-1", 100, "190.00"));
        transport.next();  // still pending at A
        entry.updateMap(v1.withOwner(0, "B"));
        entry.onCancelRequest(new CancelRequest("C-1"));  // held: B must not overtake A
        entry.updateMap(v1.withOwner(0, "B").withOwner(0, "A"));

        // Back to A: messages to one node stay in order anyway, so the held cancel goes at once.
        Sent released = transport.next();
        assertEquals("A", released.node());
    }

    private TradingNode startEntryNode(PartitionMap map) {
        TradingNode node = new TradingNode("E", TradingFixtures.systemConfig(1, 64, 10), 1, map, SECURITY_MASTER,
                new RecordingOutputFacade(), new MutableClock(T0), transport);
        node.start();
        return node;
    }

    @Test
    void relayedMessagesAreNeverHeld() throws Exception {
        TradingConfig config = TradingFixtures.systemConfig(1, 64, 10);
        PartitionMap v1 = PartitionMap.singleNode(1, "A");
        entry = new TradingNode("E", config, 1, v1, SECURITY_MASTER, new RecordingOutputFacade(),
                new MutableClock(T0), transport);
        entry.start();
        entry.onNewOrder(buyLimit("C-1", 100, "190.00"));
        transport.next();  // own message pending at A
        entry.updateMap(v1.withOwner(0, "B"));

        // A message relayed from another node (hops = 1) is not part of this node's own stream.
        CompletableFuture<WorkflowResult> relayed = new CompletableFuture<>();
        entry.receive(new ClusterRequest.Cancel(new CancelRequest("C-9")), 1, relayed);

        Sent s = transport.next();
        assertEquals("B", s.node());
        assertEquals(2, s.hops());
    }

    @Test
    void aMessageThatKeepsBouncingIsRejectedForRetry() throws Exception {
        TradingConfig config = TradingFixtures.systemConfig(1, 64, 10);
        entry = new TradingNode("E", config, 1, PartitionMap.singleNode(1, "A"), SECURITY_MASTER,
                new RecordingOutputFacade(), new MutableClock(T0), transport);
        entry.start();
        CompletableFuture<WorkflowResult> result = new CompletableFuture<>();

        entry.receive(new ClusterRequest.Cancel(new CancelRequest("C-1")), TradingNode.MAX_HOPS, result);

        WorkflowResult r = result.get(5, TimeUnit.SECONDS);
        assertEquals(WorkflowResult.Status.REJECTED, r.status());
        assertEquals(TradingNode.ROUTING_STEP, r.step());
        assertTrue(r.reason().contains("ownership is changing; retry"), r.reason());
        assertEquals(List.of(), List.copyOf(transport.sent));
    }

    @SuppressWarnings("unchecked")
    private static void complete(Sent sent, WorkflowResult result) {
        ((CompletableFuture<WorkflowResult>) sent.result()).complete(result);
    }
}
