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
        return match(wick,bars,ema20,flip,cross,false).setup();
    }

    record Match(String setup,int reversalPullbackIndex) {}
    record Timing(int freshMinutes,int reversalMinutes,boolean stockFreshTiming,boolean stockReversalTiming,
                  boolean stockReversalBreakout) {}

    static Match match(boolean wick, List<Candle> bars, BigDecimal[] ema20, int flip, int cross,
                       boolean intradayWickReversal) {
        return match(wick,bars,ema20,flip,cross,intradayWickReversal,new Timing(3,5,false,false,false));
    }

    static Match match(boolean wick,List<Candle> bars,BigDecimal[] ema20,int flip,int cross,
                       boolean intradayWickReversal,Timing timing) {
        if (wick) return new Match("wick",-1);
        int n = bars.size() - 1;
        var current = bars.get(n);
        long flipTime = bars.get(flip).timestamp().getEpochSecond();
        long age = current.timestamp().getEpochSecond() - flipTime;
        long separation = Math.abs(bars.get(cross).timestamp().getEpochSecond() - flipTime);
        boolean freshTiming=separation<=timing.freshMinutes()*60L || timing.stockFreshTiming();
        boolean reversalTiming=separation<=timing.reversalMinutes()*60L || timing.stockReversalTiming();

        // Reversal takes precedence when both timing windows match.
        if (age > 0 && age <= 900 && reversalTiming
                && bars.get(n - 2).close().compareTo(ema20[n - 2]) <= 0) return new Match("reversal",n-2);
        // One Fresh window bounds both the flip age and the EMA crossover separation (default 3 minutes).
        long freshAge = timing.freshMinutes() * 60L;
        if (age > 0 && age <= freshAge && freshTiming) return new Match("fresh",-1);

        if (age >= 300 && current.close().compareTo(bars.get(n - 1).high()) > 0) {
            // Only offsets 2 through 5, at or after both the flip and the crossover.
            int first = Math.max(n - 5, Math.max(flip, cross));
            for (int i = n - 2; i >= first; i--) {
                var pullback = bars.get(i);
                if (pullback.low().compareTo(ema20[i]) <= 0
                        && current.close().compareTo(pullback.high()) > 0) {
                    // A recent option flip and EMA cross with a confirmed retest
                    // can form an independent intraday Reversal.
                    if(age<=900 && (intradayWickReversal && reversalTiming || timing.stockReversalBreakout()))
                        return new Match("reversal",i);
                    return new Match("continuation",-1);
                }
            }
        }
        if(age>freshAge && age<=900 && timing.stockReversalBreakout()
                && current.close().compareTo(bars.get(n-1).high())>0) return new Match("reversal",-1);
        return new Match("none",-1);
    }
}
