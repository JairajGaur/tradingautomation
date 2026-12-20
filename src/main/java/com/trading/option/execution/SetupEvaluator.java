package com.trading.option.execution;

import com.trading.model.Candle;
import java.math.BigDecimal;
import java.util.List;

/** Pure classification of completed bars. The caller applies the enabled setup list afterward. */
final class SetupEvaluator {
    private SetupEvaluator() {}

    static boolean rejection(BigDecimal open, BigDecimal high, BigDecimal low, BigDecimal close,
                             BigDecimal resistance, BigDecimal ema600, BigDecimal latest,
                             BigDecimal interveningHigh) {
        var wick = high.subtract(open);
        var body = open.subtract(close);
        return high.compareTo(resistance) > 0 && resistance.compareTo(close) > 0
                && close.compareTo(ema600) > 0 && body.signum() >= 0
                && wick.compareTo(body.add(body)) >= 0
                && wick.add(wick).compareTo(high.subtract(low)) >= 0
                && latest.compareTo(low) < 0 && interveningHigh.compareTo(high) <= 0;
    }

    static String classify(boolean wick, List<Candle> bars, BigDecimal[] ema20, int flip, int cross) {
        if (wick) return "wick";
        int n = bars.size() - 1;
        var current = bars.get(n);
        long flipTime = bars.get(flip).timestamp().getEpochSecond();
        long age = current.timestamp().getEpochSecond() - flipTime;
        long separation = Math.abs(bars.get(cross).timestamp().getEpochSecond() - flipTime);

        // Reversal takes precedence when both timing windows match.
        if (age > 0 && age <= 900 && separation <= 300
                && bars.get(n - 2).close().compareTo(ema20[n - 2]) <= 0) return "reversal";
        if (age > 0 && age <= 180 && separation <= 180) return "fresh";

        if (age >= 300 && current.close().compareTo(bars.get(n - 1).high()) > 0) {
            // Only offsets 2 through 5, at or after both the flip and the crossover.
            int first = Math.max(n - 5, Math.max(flip, cross));
            for (int i = n - 2; i >= first; i--) {
                var pullback = bars.get(i);
                if (pullback.low().compareTo(ema20[i]) <= 0
                        && current.close().compareTo(pullback.high()) > 0) return "continuation";
            }
        }
        return "none";
    }
}
