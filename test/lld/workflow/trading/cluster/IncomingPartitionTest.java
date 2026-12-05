package lld.workflow.trading.cluster;

import static lld.workflow.trading.TradingFixtures.SECURITY_MASTER;
import static lld.workflow.trading.TradingFixtures.T0;
import static lld.workflow.trading.TradingFixtures.assertCompleted;
import static lld.workflow.trading.TradingFixtures.buyLimit;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import lld.workflow.trading.MutableClock;
import lld.workflow.trading.RecordingOutputFacade;
import lld.workflow.trading.TradingConfig;
import lld.workflow.trading.TradingEngine;
import lld.workflow.trading.TradingFixtures;
import lld.workflow.trading.store.OrderIdScheme;
import lld.workflow.trading.workflow.WorkflowResult;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A node whose consumer thread is behind its partition map. The map already names this node as the
 * owner, but the "partition incoming" notice is still further down its ring. Messages it reaches in
 * that state must be held for the arriving partition, not rejected.
 *
 * <p>This happens for real when a consumer lags (e.g. on a machine with one CPU). Here it is made
 * deterministic by queueing everything before the node's consumer starts.
 */
@Timeout(30)
class IncomingPartitionTest {

    private TradingNode node;

    @AfterEach
    void close() {
        if (node != null) {
            node.close();
        }
    }

    @Test
    void messagesAheadOfThePrepareNoticeAreHeldNotRejected() throws Exception {
        TradingConfig config = TradingFixtures.systemConfig(1, 64, 10);
        PartitionMap v1 = PartitionMap.singleNode(1, "A");                 // partition 0 is on A
        node = new TradingNode("B", config, 1, v1, SECURITY_MASTER, new RecordingOutputFacade(),
                new MutableClock(T0), ClusterTransport.NONE);

        // Ring order on B: [new order] [Prepare] [Install]. The map changes before the consumer runs.
        CompletableFuture<WorkflowResult> order = node.onNewOrder(buyLimit("C-1", 100, "190.00"));
        node.prepareIncoming(0);
        node.updateMap(v1.withOwner(0, "B"));
        TradingEngine.Snapshot emptyPartition = new TradingEngine(config, new OrderIdScheme(1, 0), SECURITY_MASTER,
                new RecordingOutputFacade(), new MutableClock(T0)).snapshot();
        CompletableFuture<Void> installed = new CompletableFuture<>();
        node.install(0, emptyPartition, installed);
        assertFalse(order.isDone());

        node.start();  // the consumer meets the order while its map already says "B owns partition 0"

        installed.get(10, TimeUnit.SECONDS);
        assertCompleted(order.get(10, TimeUnit.SECONDS));
        assertEquals(OptionalLong.of(1), node.orderIdOf("C-1").get(10, TimeUnit.SECONDS));
    }
}
