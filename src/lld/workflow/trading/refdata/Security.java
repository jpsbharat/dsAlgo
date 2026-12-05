package lld.workflow.trading.refdata;

import lld.workflow.trading.model.FieldLimits;
import lld.workflow.trading.model.Price;

import java.util.Objects;

/**
 * Reference data for one equity.
 *
 * @param symbol         ticker, e.g. {@code "AAPL"}
 * @param exchange       exchange the symbol trades on (e.g. MIC {@code "XNAS"}); orders are routed there
 * @param currency       ISO currency code, e.g. {@code "USD"}
 * @param lotSize        order quantity must be a multiple of this
 * @param tickSize       fixed-point limit prices must be a multiple of this (see {@link Price})
 * @param referencePrice fixed-point last known price; used to value market orders for risk checks
 */
public record Security(String symbol, String exchange, String currency, long lotSize, long tickSize,
                       long referencePrice) {

    public Security {
        requireText(symbol, FieldLimits.SYMBOL, "symbol");
        requireText(exchange, FieldLimits.EXCHANGE, "exchange");
        requireText(currency, FieldLimits.CURRENCY, "currency");
        requirePositive(lotSize, "lotSize");
        requirePositive(tickSize, "tickSize");
        requirePositive(referencePrice, "referencePrice");
    }

    private static void requireText(String value, int maxLength, String field) {
        Objects.requireNonNull(value, field);
        if (!FieldLimits.isValidText(value, maxLength)) {
            throw new IllegalArgumentException(field + " must be 1.." + maxLength + " printable ASCII chars: " + value);
        }
    }

    private static void requirePositive(long value, String field) {
        if (value <= 0) {
            throw new IllegalArgumentException(field + " must be positive: " + value);
        }
    }
}
