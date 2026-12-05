package lld.workflow.trading.cluster;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

class PartitionMapTest {

    @Test
    void assignsRoundRobinAtEpochOne() {
        PartitionMap map = PartitionMap.assign(5, List.of("A", "B"));

        assertEquals(1, map.epoch());
        assertEquals(5, map.partitions());
        assertEquals(List.of("A", "B", "A", "B", "A"), List.of(map.ownerOf(0), map.ownerOf(1), map.ownerOf(2),
                map.ownerOf(3), map.ownerOf(4)));
        assertEquals(List.of(0, 2, 4), map.partitionsOf("A"));
        assertEquals(Set.of("A", "B"), map.nodes());
    }

    @Test
    void changesProduceANewerMapAndLeaveTheOldOneAlone() {
        PartitionMap v1 = PartitionMap.assign(4, List.of("A", "B"));

        PartitionMap v2 = v1.withOwner(1, "C");

        assertEquals(2, v2.epoch());
        assertEquals("C", v2.ownerOf(1));
        assertEquals("B", v1.ownerOf(1));
        assertNotEquals(v1, v2);
        assertEquals(v2, v1.withOwner(1, "C"));
    }

    @Test
    void routingIsAPureFunctionOfTheMessage() {
        for (int i = 0; i < 1_000; i++) {
            String clOrdId = "C-" + i;
            int p = PartitionMap.partitionOf(clOrdId, 16);
            assertEquals(p, PartitionMap.partitionOf(new String(clOrdId), 16), "same on every node");
            assertEquals(true, p >= 0 && p < 16);
        }
        assertEquals(0, PartitionMap.partitionOf((String) null, 16));
        assertEquals(1, PartitionMap.partitionOf(7L, 5), "order ids encode their partition: (7 - 1) % 5");
    }

    @Test
    void invalidMapsAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> PartitionMap.assign(0, List.of("A")));
        assertThrows(IllegalArgumentException.class, () -> PartitionMap.assign(4, List.of()));
        assertThrows(IllegalArgumentException.class, () -> PartitionMap.assign(4, List.of("A", "A")));
        assertThrows(IllegalArgumentException.class, () -> PartitionMap.singleNode(4, "A").ownerOf(4));
        assertThrows(IllegalArgumentException.class, () -> PartitionMap.singleNode(4, "A").withOwner(-1, "B"));
    }
}
