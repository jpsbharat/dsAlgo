package lld.workflow.trading.model;

import java.math.BigDecimal;

/**
 * Prices are fixed-point {@code long}s with {@value #DECIMALS} decimal places
 * ({@code 101.25 -> 1_012_500}). This avoids floating-point rounding and stores a price in 8 bytes.
 */
public final class Price {

    public static final int DECIMALS = 4;
    public static final long SCALE = 10_000L;

    private Price() {
    }

    /**
     * Parses a decimal price such as {@code "101.25"}.
     *
     * @throws ArithmeticException if it has more than {@value #DECIMALS} decimal places or does not fit
     */
    public static long of(String price) {
        return of(new BigDecimal(price));
    }

    public static long of(BigDecimal price) {
        return price.movePointRight(DECIMALS).longValueExact();
    }

    public static BigDecimal toBigDecimal(long price) {
        return BigDecimal.valueOf(price, DECIMALS);
    }

    public static String format(long price) {
        return toBigDecimal(price).toPlainString();
    }
}
