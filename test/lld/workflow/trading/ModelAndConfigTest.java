package lld.workflow.trading;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import lld.workflow.trading.model.Execution;
import lld.workflow.trading.model.FieldLimits;
import lld.workflow.trading.model.OrderStatus;
import lld.workflow.trading.model.Price;
import lld.workflow.trading.refdata.Security;
import lld.workflow.trading.refdata.SecurityMaster;
import lld.workflow.trading.store.OrderIdScheme;

import org.junit.jupiter.api.Test;

/** Value types, reference data and configuration. */
class ModelAndConfigTest {

    @Test
    void pricesAreFixedPointWithFourDecimals() {
        assertEquals(1_012_500, Price.of("101.25"));
        assertEquals(1, Price.of("0.0001"));
        assertEquals("101.2500", Price.format(1_012_500));
        assertEquals(new BigDecimal("0.0100"), Price.toBigDecimal(100));
        assertThrows(ArithmeticException.class, () -> Price.of("1.00001"), "too many decimals");
        assertThrows(NumberFormatException.class, () -> Price.of("abc"));
    }

    @Test
    void onlyFilledCanceledAndRejectedAreTerminal() {
        Set<OrderStatus> terminal = EnumSet.of(OrderStatus.FILLED, OrderStatus.CANCELED, OrderStatus.REJECTED);
        for (OrderStatus s : OrderStatus.values()) {
            assertEquals(terminal.contains(s), s.isTerminal(), s.name());
            assertEquals(s, OrderStatus.fromOrdinal(s.ordinal()));
        }
    }

    @Test
    void averagePriceIsExactlyTheVolumeWeightedMean() {
        // 1 @ 10.00 + 2 @ 10.01 = 30.02 / 3 = 10.00666...
        Execution e = new Execution(1, OrderStatus.PARTIALLY_FILLED, 5, 3, 2, 2, Price.of("10.01"),
                Price.of("30.02"), 2, null, null, 0);
        assertEquals(new BigDecimal("10.00666667"), e.avgPrice());
    }

    @Test
    void textFieldValidation() {
        assertTrue(FieldLimits.isValidText("AB-1_x", 6));
        assertFalse(FieldLimits.isValidText("ABCDEFG", 6));
        assertFalse(FieldLimits.isValidText(null, 6));
        assertFalse(FieldLimits.isValidText("  ", 6));
        assertFalse(FieldLimits.isValidText("é", 6));
        assertFalse(FieldLimits.isValidText("a\nb", 6));
    }

    @Test
    void securityMasterLooksUpBySymbol() {
        Security aapl = TradingFixtures.AAPL;
        SecurityMaster master = SecurityMaster.of(aapl);

        assertEquals(Optional.of(aapl), master.find("AAPL"));
        assertEquals(Optional.empty(), master.find("aapl"));
        assertEquals(Optional.empty(), master.find(null));
        assertThrows(IllegalStateException.class, () -> new SecurityMaster(List.of(aapl, aapl)), "duplicate symbol");
    }

    @Test
    void invalidSecuritiesAreRefused() {
        assertThrows(NullPointerException.class, () -> new Security(null, "XNAS", "USD", 1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new Security("AAPL", "XNAS", "USDX", 1, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new Security("AAPL", "XNAS", "USD", 0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new Security("AAPL", "XNAS", "USD", 1, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new Security("AAPL", "XNAS", "USD", 1, 1, -1));
    }

    @Test
    void defaultConfig() {
        TradingConfig defaults = TradingConfig.defaults();
        assertEquals(4, defaults.partitions());
        assertEquals(25_000, defaults.orderCapacity());
        assertEquals(16_384, defaults.ringBufferSize());
        assertEquals(Price.of("10000000"), defaults.maxOrderNotional());
    }

    @Test
    void invalidConfigIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new TradingConfig(0, 1, 1, 1, 1, 2));
        assertThrows(IllegalArgumentException.class, () -> new TradingConfig(1, 0, 1, 1, 1, 2));
        assertThrows(IllegalArgumentException.class, () -> new TradingConfig(1, 1, 0, 1, 1, 2));
        assertThrows(IllegalArgumentException.class, () -> new TradingConfig(1, 1, 1, -1, 1, 2));
        assertThrows(IllegalArgumentException.class, () -> new TradingConfig(1, 1, 1, 1, 0, 2), "partitions");
        assertThrows(IllegalArgumentException.class, () -> new TradingConfig(1, 1, 1, 1, 1, 1), "ring too small");
        assertThrows(IllegalArgumentException.class, () -> new TradingConfig(1, 1, 1, 1, 1, 100), "not a power of 2");
    }

    @Test
    void nullCollaboratorsAreRefused() {
        RecordingOutputFacade out = new RecordingOutputFacade();
        Clock clock = Clock.systemUTC();
        TradingConfig config = TradingFixtures.config();
        SecurityMaster master = TradingFixtures.SECURITY_MASTER;
        assertThrows(NullPointerException.class, () -> new TradingEngine(null, master, out, clock));
        assertThrows(NullPointerException.class, () -> new TradingEngine(config, null, out, clock));
        assertThrows(NullPointerException.class, () -> new TradingEngine(config, master, null, clock));
        assertThrows(NullPointerException.class, () -> new TradingEngine(config, master, out, null));
        assertThrows(NullPointerException.class, () -> new TradingSystem(null, master, out, clock));
        assertThrows(NullPointerException.class, () -> new TradingSystem(config, master, null, clock));
    }

    @Test
    void orderIdSchemeInterleavesPartitions() {
        OrderIdScheme p1of3 = new OrderIdScheme(3, 1);

        assertEquals(List.of(2L, 5L, 8L), List.of(p1of3.orderId(0), p1of3.orderId(1), p1of3.orderId(2)));
        assertEquals(1, p1of3.slotOf(5));
        assertEquals(-1, p1of3.slotOf(4), "belongs to partition 0");
        assertEquals(-1, p1of3.slotOf(0));
        assertEquals(-1, p1of3.slotOf(-7));
        for (long id = 1; id <= 30; id++) {
            int owner = OrderIdScheme.partitionOf(id, 3);
            assertEquals(id, new OrderIdScheme(3, owner).orderId((int) new OrderIdScheme(3, owner).slotOf(id)));
        }
        assertEquals(0, OrderIdScheme.partitionOf(-1, 3), "impossible ids go to partition 0 to be rejected");
        assertEquals(List.of(1L, 2L, 3L), List.of(OrderIdScheme.SINGLE.orderId(0), OrderIdScheme.SINGLE.orderId(1),
                OrderIdScheme.SINGLE.orderId(2)));
        assertThrows(IllegalArgumentException.class, () -> new OrderIdScheme(3, 3));
        assertThrows(IllegalArgumentException.class, () -> new OrderIdScheme(0, 0));
    }
}
