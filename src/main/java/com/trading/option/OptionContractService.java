package com.trading.option;

import com.trading.broker.BrokerClient;
import com.trading.config.AppProperties;
import com.trading.model.Candle;
import com.trading.option.OptionContract.Type;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Owns the OPTION-CONTRACT pipeline: turning each configured UNDERLYING (from
 * {@code option-tickers.txt}) into a set of generated OCC contracts, loading their bars,
 * and holding the result in memory for inspection and for the ST/EMA endpoints.
 *
 * <p>Both live and replay resolve the nearest actual listed expiry on or after their
 * reference session date through the same broker metadata resolver. Strikes remain ATM + OTM
 * using listed strikes for Webull and configured spacing for adapters without listings; bars and all existing signal gates are unchanged.</p>
 *
 * <p><b>Error isolation:</b> a problem with ONE underlying or ONE contract (bad OCC,
 * no spot, no bars) is logged against that symbol and recorded in the result — it never
 * aborts the whole load, so every other valid contract still loads. This matches the
 * requirement: wrong OCC → visible in the logs for that symbol; the rest work.</p>
 */
@Service
public class OptionContractService {

    private static final Logger log = LoggerFactory.getLogger(OptionContractService.class);

    private final AppProperties props;
    private final OptionUniverseLoader underlyings;
    private final OptionBarDataManager barDataManager;
    private final BrokerClient brokerClient;

    /** In-memory store of the last load, keyed by underlying symbol. */
    private final Map<String, UnderlyingContracts> store = new ConcurrentHashMap<>();

    public OptionContractService(AppProperties props,
                                 OptionUniverseLoader underlyings,
                                 OptionBarDataManager barDataManager,
                                 BrokerClient brokerClient) {
        this.props = props;
        this.underlyings = underlyings;
        this.barDataManager = barDataManager;
        this.brokerClient = brokerClient;
    }

    // -----------------------------------------------------------------------
    // In-memory records
    // -----------------------------------------------------------------------

    /** One generated contract plus the bars loaded for it (and any per-contract error). */
    public record LoadedContract(OptionContract contract, int barCount, String error) {
        public boolean loaded() { return error == null && barCount > 0; }
    }

    /** The full result for one underlying: the spot/expiry used and the per-contract outcomes. */
    public record UnderlyingContracts(
            String underlying,
            BigDecimal spot,
            LocalDate expiry,
            BigDecimal strikeIncrement,
            List<LoadedContract> contracts,
            String error,
            java.time.Instant loadedAt
    ) {}

    // -----------------------------------------------------------------------
    // Loading
    // -----------------------------------------------------------------------

    /** Loads option contracts for EVERY configured underlying, replacing the in-memory store. */
    public List<UnderlyingContracts> loadAllConfigured() {
        List<String> syms = underlyings.getUnderlyings();
        List<UnderlyingContracts> out = new ArrayList<>(syms.size());
        for (String underlying : syms) {
            out.add(loadUnderlying(underlying));
        }
        return out;
    }

    /**
     * Loads (or reloads) option contracts for a single underlying using the configured
     * {@code app.options.sides} (both CALL and PUT by default). Used by the manual load endpoint.
     * Never throws — any failure is captured in the returned record's {@code error} fields.
     */
    public UnderlyingContracts loadUnderlying(String underlyingRaw) {
        return loadUnderlying(underlyingRaw, configuredSides());
    }

    /**
     * Loads (or reloads) option contracts for a single underlying, restricted to the given
     * {@code sides} (e.g. only CALL, only PUT, or both). Lets a caller (the vol+ST alert) load
     * just the side its stock-direction gate selected. Never throws.
     *
     * @param sides the option types to generate/load; {@code null}/empty → nothing generated
     */
    public UnderlyingContracts loadUnderlying(String underlyingRaw, java.util.Set<Type> sides) {
        String underlying = underlyingRaw == null ? "" : underlyingRaw.trim().toUpperCase();
        AppProperties.Options cfg = props.options();

        // 1. Spot price (same source as the stock price endpoint — non-throwing).
        BigDecimal spot;
        try {
            spot = brokerClient.fetchFillPrice(underlying, null);
        } catch (Exception e) {
            spot = null;
            log.warn("[OptionContractService] {} spot lookup threw: {}", underlying, e.getMessage());
        }
        if (spot == null || spot.compareTo(BigDecimal.ZERO) <= 0) {
            String err = "No spot price for underlying " + underlying + " — cannot generate strikes";
            log.info("[OptionContractService] {}", err);
            UnderlyingContracts uc = new UnderlyingContracts(
                    underlying, null, null, null, List.of(), err, java.time.Instant.now());
            store.put(underlying, uc);
            return uc;
        }

        // 2. Same metadata resolver as replay, relative to today's ET session.
        LocalDate expiry;
        try {
            expiry = resolveExpiry(underlying, LocalDate.now(java.time.ZoneId.of("America/New_York")));
        } catch (RuntimeException e) {
            String error = "Expiration discovery unavailable for " + underlying + ": " + e.getMessage();
            log.warn("[OptionContractService] {}", error);
            var result = new UnderlyingContracts(underlying, spot, null, null, List.of(), error, java.time.Instant.now());
            store.put(underlying, result);
            return result;
        }
        BigDecimal increment = strikeIncrementFor(underlying, cfg);

        // 3. Generate contracts for the requested side(s). A bad OCC for one side/strike
        //    is logged and skipped; other contracts still generate.
        List<OptionContract> generated = new ArrayList<>();
        java.util.Set<Type> sideSet = (sides == null) ? java.util.Set.of() : sides;
        for (Type type : sideSet) {
            try {
                generated.addAll(candidates(
                        underlying, spot, expiry, type, increment, cfg.strikesPerSide()));
            } catch (IllegalArgumentException e) {
                log.error("[OptionContractService] {} {} strike generation failed (spot={} incr={}): {}",
                        underlying, type, spot, increment, e.getMessage());
            }
        }

        if (generated.isEmpty()) {
            String err = "No contracts generated for " + underlying;
            log.info("[OptionContractService] {}", err);
            UnderlyingContracts uc = new UnderlyingContracts(
                    underlying, spot, expiry, increment, List.of(), err, java.time.Instant.now());
            store.put(underlying, uc);
            return uc;
        }

        // 4. Load bars for the generated OCC symbols (batched, 20/request).
        List<LoadedContract> loaded = loadBarsFor(underlying, generated, cfg);

        long ok = loaded.stream().filter(LoadedContract::loaded).count();
        log.info("[OptionContractService] {} spot={} expiry={} incr={} → {} contracts, {} with data, {} empty",
                underlying, spot, expiry, increment, loaded.size(), ok, loaded.size() - ok);

        UnderlyingContracts uc = new UnderlyingContracts(
                underlying, spot, expiry, increment, loaded, null, java.time.Instant.now());
        store.put(underlying, uc);
        return uc;
    }

    /** Fetches bars for the generated contracts and maps each to a {@link LoadedContract}. */
    private List<LoadedContract> loadBarsFor(String underlying, List<OptionContract> generated,
                                             AppProperties.Options cfg) {
        List<String> occSymbols = new ArrayList<>(generated.size());
        for (OptionContract c : generated) occSymbols.add(c.occSymbol());

        // Refresh the shared cache for all generated contracts in batched (20/chunk),
        // throttled, boundary-aware fetches — then read each contract through the cache.
        // Pulls at the configured app.options.timespan / bar-count.
        barDataManager.getBarsBatch(occSymbols, cfg.timespan(), cfg.barCount());

        List<LoadedContract> out = new ArrayList<>(generated.size());
        for (OptionContract c : generated) {
            List<Candle> bars = barDataManager.getBars(c.occSymbol(), cfg.timespan(), cfg.barCount());
            if (bars != null && !bars.isEmpty()) {
                out.add(new LoadedContract(c, bars.size(), null));
            } else {
                String err = "No option bars for " + c.occSymbol()
                        + " (strike " + c.strike().toPlainString() + " " + c.type()
                        + " exp " + c.expiry() + ")";
                out.add(new LoadedContract(c, 0, err));
            }
        }
        return out;
    }

    /**
     * The strike increment for {@code underlying}: the per-symbol value from
     * {@code option-tickers.txt} when present, else {@code app.options.default-strike-increment}.
     */
    public BigDecimal strikeIncrementFor(String underlying) {
        return strikeIncrementFor(underlying, props.options());
    }

    private BigDecimal strikeIncrementFor(String underlying, AppProperties.Options cfg) {
        BigDecimal fromFile = underlyings.strikeIncrementFor(underlying);
        if (fromFile != null && fromFile.compareTo(BigDecimal.ZERO) > 0) {
            return fromFile;
        }
        return cfg.defaultStrikeIncrement();
    }

    /**
     * Generates (but does NOT load bars for) the near-the-money contracts for {@code underlying}
     * off an EXPLICIT {@code spot} price and the given {@code sides}. Used by the replay, which
     * must pick strikes off the session OPEN price rather than the current spot. Strike errors are
     * isolated; unavailable expiry discovery throws so replay can report the affected underlying.
     */
    public List<OptionContract> generateContracts(String underlyingRaw, BigDecimal spot,
                                                  java.util.Set<Type> sides) {
        return generateContracts(underlyingRaw, spot, sides,
                LocalDate.now(java.time.ZoneId.of("America/New_York")));
    }

    /** Replay expiry must be resolved relative to the session, not the request date. */
    public List<OptionContract> generateContracts(String underlyingRaw, BigDecimal spot,
                                                  java.util.Set<Type> sides, LocalDate sessionDate) {
        String underlying = underlyingRaw == null ? "" : underlyingRaw.trim().toUpperCase();
        List<OptionContract> out = new ArrayList<>();
        if (spot == null || spot.compareTo(BigDecimal.ZERO) <= 0 || sides == null || sides.isEmpty()) {
            return out;
        }
        AppProperties.Options cfg = props.options();
        LocalDate expiry = resolveExpiry(underlying, sessionDate);
        BigDecimal increment = strikeIncrementFor(underlying, cfg);
        for (Type type : sides) {
            try {
                out.addAll(candidates(underlying, spot, expiry, type, increment, cfg.strikesPerSide()));
            } catch (IllegalArgumentException e) {
                log.error("[OptionContractService] {} {} replay strike generation failed (spot={} incr={}): {}",
                        underlying, type, spot, increment, e.getMessage());
            }
        }
        return out;
    }

    private record Chain(java.util.Optional<List<String>> symbols, java.time.Instant until) {}
    private final Map<String,Chain> chains = new ConcurrentHashMap<>();

    private java.util.Optional<List<String>> lookup(String root, LocalDate expiry) {
        var now = java.time.Instant.now();
        return chains.compute(root + ":" + expiry, (key, old) -> {
            if (old != null && now.isBefore(old.until())) return old;
            try {
                return new Chain(brokerClient.listedOptions(root,expiry),now.plusSeconds(600));
            } catch (RuntimeException failure) {
                log.warn("Contract lookup unavailable for {} {}, retry in one minute ({})",
                        root, expiry, failure.getClass().getSimpleName());
                return new Chain(java.util.Optional.of(List.of()),now.plusSeconds(60));
            }
        }).symbols();
    }

    public List<String> listedSymbols(String root, LocalDate expiry) {
        return lookup(root,expiry).orElse(List.of());
    }

    private List<OptionContract> candidates(String root, BigDecimal spot, LocalDate expiry,
                                              Type type, BigDecimal step, int depth) {
        return lookup(root,expiry).map(symbols -> OptionContract.nearby(symbols,root,expiry,type,spot,depth)
                .stream().filter(c -> c.moneyness()!=OptionContract.Moneyness.ITM).toList())
                .orElseGet(() -> OccSymbolGenerator.generate(root,spot,expiry,type,step,depth));
    }

    private record ExpiryLookup(LocalDate expiry, String error, java.time.Instant retryAt) {}
    private final Map<String, ExpiryLookup> expiryCache = new ConcurrentHashMap<>();

    /** Nearest actual expiry on/after the reference session. Success cached for this ET day;
     * failures retry after one minute. No guessed calendar dates or bar-based expiry fallback. */
    public LocalDate resolveExpiry(String underlyingRaw, LocalDate sessionDate) {
        if (sessionDate == null) throw new IllegalArgumentException("Reference session date is required");
        String underlying = underlyingRaw.trim().toUpperCase(java.util.Locale.ROOT);
        var now = java.time.Instant.now();
        var today = now.atZone(java.time.ZoneId.of("America/New_York")).toLocalDate();
        String key = underlying + "|" + sessionDate + "|" + today;
        // Keep daily metadata bounded, including historical replay session keys.
        expiryCache.keySet().removeIf(k -> !k.endsWith("|" + today));
        ExpiryLookup lookup = expiryCache.compute(key, (ignored, prior) -> {
            if (prior != null && now.isBefore(prior.retryAt())) return prior;
            try {
                var dates = brokerClient.fetchOptionExpirations(underlying, sessionDate);
                var expiry = dates.stream().filter(d -> !d.isBefore(sessionDate)).min(LocalDate::compareTo)
                        .orElseThrow(() -> new IllegalStateException("No listed expiration on/after " + sessionDate));
                return new ExpiryLookup(expiry, null, today.plusDays(1).atStartOfDay(java.time.ZoneId.of("America/New_York")).toInstant());
            } catch (RuntimeException ex) {
                return new ExpiryLookup(null, ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage(), now.plusSeconds(60));
            }
        });
        if (lookup.error() != null) throw new IllegalStateException(lookup.error());
        return lookup.expiry();
    }

    /** Parses {@code app.options.sides} into a set of {@link Type} (invalid tokens logged + skipped). */
    private java.util.Set<Type> configuredSides() {
        java.util.Set<Type> out = java.util.EnumSet.noneOf(Type.class);
        for (String sideStr : props.options().sides()) {
            try {
                out.add(Type.valueOf(sideStr.trim().toUpperCase()));
            } catch (Exception e) {
                log.error("[OptionContractService] invalid side '{}' in app.options.sides — skipping", sideStr);
            }
        }
        return out;
    }

    // -----------------------------------------------------------------------
    // Inspection
    // -----------------------------------------------------------------------

    /** The stored result for one underlying, or {@code null} if never loaded. */
    public UnderlyingContracts get(String underlying) {
        if (underlying == null) return null;
        return store.get(underlying.trim().toUpperCase());
    }

    /** All stored results, keyed by underlying. */
    public Map<String, UnderlyingContracts> all() {
        return Collections.unmodifiableMap(store);
    }
}
