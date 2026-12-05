package lld.workflow.trading.refdata;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Read-only lookup of {@link Security} reference data by symbol. Immutable, so thread-safe. */
public final class SecurityMaster {

    private final Map<String, Security> bySymbol;

    public SecurityMaster(Collection<Security> securities) {
        this.bySymbol = Map.copyOf(securities.stream()
                .collect(Collectors.toMap(Security::symbol, Function.identity())));  // throws on duplicate symbols
    }

    public static SecurityMaster of(Security... securities) {
        return new SecurityMaster(java.util.List.of(securities));
    }

    public Optional<Security> find(String symbol) {
        return symbol == null ? Optional.empty() : Optional.ofNullable(bySymbol.get(symbol));
    }
}
