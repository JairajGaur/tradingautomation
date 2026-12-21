package com.trading.alert;

import com.trading.config.AppProperties;
import com.trading.indicator.SwiftTrendScanner;
import com.trading.indicator.SwiftTrendScanner.Decision;
import com.trading.model.Candle;
import com.trading.service.BarDataManager;
import com.trading.service.MarketDataService;
import com.trading.service.TimeframeSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Swift Trend Scanner alert. Scans the universe for a <b>fresh Supertrend direction flip
 * backed by strong, ATR-normalised momentum</b> (pure Supertrend + momentum, no EMA).
 *
 * <p>All detection + the "fire once per flip" cooldown live in the shared
 * {@link SwiftTrendScanner}. The shared alert engine handles scheduling and delivery.
 */
@Component
public class SwiftTrendAlert implements Alert {

    private static final Logger log = LoggerFactory.getLogger(SwiftTrendAlert.class);

    private final AppProperties props;
    private final BarDataManager barData;
    private final SwiftTrendScanner scanner;

    public SwiftTrendAlert(AppProperties props, BarDataManager barData, SwiftTrendScanner scanner) {
        this.props = props;
        this.barData = barData;
        this.scanner = scanner;
    }

    @Override
    public String id() { return "swift-trend"; }

    @Override
    public boolean isEnabled() {
        return cfg() != null && cfg().enabled();
    }

    @Override
    public String messagePrefix() {
        String p = cfg().messagePrefix();
        return p == null ? "" : p;
    }

    /**
     * Scan cadence is DERIVED from the configured timeframe so the two can never drift: a
     * new completed bar only appears once per timeframe interval, so scanning more often is
     * wasted work and scanning less often misses bars. M1 → every 1 min, M5 → every 5 min,
     * M15 → 15, etc. (Day/Week/etc. fall back to 1.)
     */
    @Override
    public int scanIntervalMinutes() {
        return Math.max(1, timeframeMinutes(timeframe()));
    }

    /**
     * Minutes per bar for a minute-timeframe; 1 for non-minute timeframes. Parses any
     * {@code M<n>} form generically via {@link TimeframeSupport} (single source of truth), so
     * synthetic timeframes (M2/M3/…) derive the correct cadence — e.g. M3 scans every 3 min,
     * matching when a new M3 bar completes — instead of defaulting to every minute.
     */
    private static int timeframeMinutes(String tf) {
        return Math.max(1, TimeframeSupport.minutesOf(tf));   // M3 → 3; D/W/M/Y (-1) → 1
    }

    private AppProperties.Alerts.SwiftScanCfg cfg() {
        return scanner.config();
    }

    private String timeframe() {
        return MarketDataService.normaliseTimespan(cfg().timeframe());
    }

    @Override
    public List<String> timeframesNeeded() {
        try { return List.of(timeframe()); }
        catch (Exception e) {
            log.warn("[SwiftTrendAlert] invalid timeframe '{}' — nothing to prefetch", cfg().timeframe());
            return List.of();
        }
    }

    @Override
    public List<AlertHit> evaluate(List<String> universe) {
        AppProperties.Alerts.SwiftScanCfg c = cfg();
        if (c == null) return List.of();

        final String tf;
        try { tf = timeframe(); }
        catch (IllegalArgumentException e) {
            log.warn("[SwiftTrendAlert] invalid timeframe config: {}", e.getMessage());
            return List.of();
        }

        int warmup = props.engine().warmupBars();
        long now = System.currentTimeMillis();
        var hits = new java.util.ArrayList<AlertHit>();

        for (String symbol : universe) {
            try {
                List<Candle> bars = barData.getBars(symbol, tf, warmup);
                // Single source of truth: detection + cooldown both live in the scanner.
                Decision d = scanner.evaluate(symbol, bars, now);
                // Per-evaluation audit (DEBUG): logs the inputs + decision for EVERY scan,
                // whether it fires or not, so a live run can be diffed against the swift-scan
                // backtest trace bar-for-bar. This is the only way to see WHY live skipped a bar
                // the backtest fired (the scanner otherwise just `continue`s silently). Fields:
                //   bars   — size of the series fed to the detector (resolves "fed stale/short")
                //   lastBar— the newest bar's ET time (the in-progress bar the detector drops)
                //   swift/fire/reason/flip — the detector result + decide() outcome
                // Enable with logging.level.com.trading.alert.SwiftTrendAlert: DEBUG.
                if (log.isDebugEnabled()) {
                    var r = d.result();
                    Candle lastBar = bars.isEmpty() ? null : bars.get(bars.size() - 1);
                    log.debug("[SwiftScanEval] {} tf={} bars={} lastBar={} swift={} dir={} fire={} flip={} reason=\"{}\"",
                            symbol, tf, bars.size(),
                            lastBar == null ? "?" : com.trading.api.TimeFormat.toEt(lastBar.timestamp()),
                            r.swift(), r.direction(), d.fire(),
                            r.flipTime() == null ? "?" : r.flipTime(), d.reason());
                }
                if (!d.fire()) continue;

                String text = scanner.formatMessage(c, symbol, d.result());
                AlertMessageFormat.Dir dir =
                        d.result().direction() == com.trading.indicator.SupertrendCalculator.Direction.UP
                                ? AlertMessageFormat.Dir.UP : AlertMessageFormat.Dir.DOWN;
                String state = "flip@" + (d.result().flipTime() == null ? "?" : d.result().flipTime());
                hits.add(new AlertHit(id(), symbol, state, text, dir, d.result().close(), tf));
            } catch (Exception e) {
                log.warn("[SwiftTrendAlert] {} failed (ignored): {}", symbol, e.getMessage());
            }
        }
        return hits;
    }

    @Override
    public String channelId() {
        var c = cfg();
        if (c != null && c.telegramChatId() != null && !c.telegramChatId().isBlank()) {
            return c.telegramChatId().trim();
        }
        AppProperties.Notifications n = props.notifications();
        return (n != null && n.telegramChatId() != null) ? n.telegramChatId().trim() : null;
    }
}
