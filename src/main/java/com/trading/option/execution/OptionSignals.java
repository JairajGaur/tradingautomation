package com.trading.option.execution;

import com.trading.indicator.EmaCalculator;
import com.trading.indicator.SupertrendCalculator;
import com.trading.model.Candle;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import static com.trading.indicator.SupertrendCalculator.Direction.UP;

/** Only completed one-minute candles are supplied here. PUTs also require rising premiums. */
final class OptionSignals {
    static List<SupertrendCalculator.Point> supertrend(List<Candle> bars) {
        return supertrend(bars,OptionLimits.DEFAULT);
    }
    static List<SupertrendCalculator.Point> supertrend(List<Candle> bars,OptionLimits limits) {
        return SupertrendCalculator.calculate(bars,limits.entryPeriod,limits.entryFactor);
    }
    // Stop levels are independent of the (7,3) setup, flip and breakout checks.
    static BigDecimal stopLine(List<Candle> bars) {
        return stopLine(bars,OptionLimits.DEFAULT);
    }
    static BigDecimal stopLine(List<Candle> bars,OptionLimits limits) {
        var point=SupertrendCalculator.latest(bars,limits.stopPeriod,limits.stopFactor);
        return point.direction()==UP && point.candle().volume()>0 ? point.supertrend() : null;
    }

    // Input is the same sorted, completed extended-hours stock history used by the entry plan.
    record BreakConfirmation(int side, Instant referenceEnd, BigDecimal high, BigDecimal low, Instant confirmed) {}
    // With no change of side this session an established direction needs no breakout.
    static int eligibleSide(List<Candle> stock,Map<Instant,Integer> observed) {
        if(stock.size()<600) return 0;
        var confirmed=confirmedBreak(stock,observed);
        if(confirmed!=null) return confirmed.side();
        var zone=java.time.ZoneId.of("America/New_York");
        var start=stock.get(stock.size()-1).timestamp().atZone(zone).toLocalDate()
                .atTime(4,0).atZone(zone).toInstant();
        int side=observed.getOrDefault(stock.get(stock.size()-1).timestamp(),0);
        if(side==0) return 0;
        for(int i=stock.size()-1;i>=0;i--) {
            var at=stock.get(i).timestamp();
            if(observed.getOrDefault(at,0)!=side) return 0;
            if(at.isBefore(start)) return side;
        }
        return 0;
    }

    static BreakConfirmation confirmedBreak(List<Candle> stock) {
        return confirmedBreak(stock,new java.util.HashMap<>());
    }
    static BreakConfirmation confirmedBreak(List<Candle> stock,Map<Instant,Integer> observed) {
        int size=stock.size();
        if(size<600) return null;
        var eastern=java.time.ZoneId.of("America/New_York");
        var day=stock.get(size-1).timestamp().atZone(eastern).toLocalDate();
        var start=day.atTime(4,0).atZone(eastern).toInstant();
        // A direction is valid only for this EMA seed and completed candle history.
        // A rolling window or corrected close can change even an overlapping minute.
        observed.clear();
        BigDecimal ema=stock.get(0).close();
        int previous=0, beforeQuarter=0, side=0, consecutive=0;
        BreakConfirmation result=null;
        for(int i=1;i<size;i++) {
            var bar=stock.get(i);
            ema=EmaCalculator.update(bar.close(),ema,600);
            int current=bar.close().compareTo(ema);
            if(i>=599) observed.put(bar.timestamp(),current);
            if(!observed.containsKey(stock.get(i-1).timestamp()) || bar.timestamp().isBefore(start)) {
                previous=current;
                continue;
            }
            if(!stock.get(i-1).timestamp().plusSeconds(60).equals(bar.timestamp())) {
                side=0;
                result=null;
                consecutive=0;
            }
            if(bar.timestamp().getEpochSecond()%900==0) beforeQuarter=previous;
            consecutive++;
            if(current!=side) {
                side=0;
                result=null;
            }
            var end=bar.timestamp().plusSeconds(60);
            if(end.getEpochSecond()%900==0 && consecutive>=15 && current!=0) {
                var first=stock.get(i-14);
                if(beforeQuarter*current<=0 && bar.close().compareTo(first.open())==current) {
                    BigDecimal high=first.high(), low=first.low();
                    for(int j=i-13;j<=i;j++) {
                        high=high.max(stock.get(j).high());
                        low=low.min(stock.get(j).low());
                    }
                    side=current;
                    result=new BreakConfirmation(side,end,high,low,null);
                }
            }
            previous=current;
            if(result!=null && result.confirmed()==null && end.isAfter(result.referenceEnd())) {
                if(end.isAfter(result.referenceEnd().plusSeconds(1800))) {
                    side=0;
                    result=null;
                } else if(end.getEpochSecond()%300==0 &&
                        bar.close().compareTo(side>0?result.high():result.low())==side) {
                    result=new BreakConfirmation(side,result.referenceEnd(),result.high(),result.low(),end);
                }
            }
        }
        return result!=null && result.confirmed()!=null ? result : null;
    }

    record Signal(String symbol, String key, BigDecimal premium, long volume, Instant bar, Instant flip,
                  Instant reversalPullback) {
        Signal(String symbol,String key,BigDecimal premium,long volume,Instant bar,Instant flip) {
            this(symbol,key,premium,volume,bar,flip,key.contains("-reversal-")?bar.minusSeconds(120):null);
        }
    }

    // First cent strictly above the option EMA20, never above the signal close.
    static BigDecimal entryLimit(BigDecimal ema, BigDecimal close) {
        var limit=ema.setScale(2,java.math.RoundingMode.FLOOR).add(new BigDecimal("0.01"));
        return limit.compareTo(close)<=0 ? limit : null;
    }

    record StockTrend(Instant closedAt,BigDecimal ema9,BigDecimal ema20) {
        int direction() { return ema9.compareTo(ema20); }
    }

    // Webull timestamps are bar starts. Use the M1 signal close as the as-of boundary.
    static StockTrend stockTrend(String root,List<Candle> history,Instant lastMinute) {
        long boundary=Math.floorDiv(lastMinute.getEpochSecond()+60,900)*900;
        var expected=Instant.ofEpochSecond(boundary-900);
        var closes=new ArrayList<BigDecimal>();
        Instant previous=null;
        for(var bar:history) {
            Instant start=bar.timestamp();
            if(start.isAfter(expected)) continue;
            if(!root.equals(bar.ticker()) || start.getEpochSecond()%900!=0 || start.getNano()!=0
                    || (previous!=null && !start.isAfter(previous)))
                throw new IllegalArgumentException("Invalid underlying M15 history");
            closes.add(bar.close());
            previous=start;
        }
        if(closes.size()<20 || !expected.equals(previous))
            throw new IllegalArgumentException("Missing completed underlying M15 history");
        return new StockTrend(expected.plusSeconds(900),EmaCalculator.calculate(closes,9),
                EmaCalculator.calculate(closes,20));
    }

    static Instant rejection(List<Candle> stock) {
        int n=stock.size()-1;
        // Each candidate ends on a five-minute boundary. Require a subsequent M1 break.
        for(int end=n-1;end>=n-3 && end>=599;end--) {
            var last=stock.get(end);
            if((last.timestamp().getEpochSecond()+60)%300!=0) continue;
            int first=end-4;
            var open=stock.get(first);
            var previous=stock.subList(first-50,first);
            var current=stock.get(n);
            if(!previous.get(0).timestamp().plusSeconds((n-first+50)*60L).equals(current.timestamp()))
                continue;
            var resistance=previous.stream().map(Candle::high).max(BigDecimal::compareTo).orElseThrow();
            var group=stock.subList(first,end+1);
            var high=group.stream().map(Candle::high).max(BigDecimal::compareTo).orElseThrow();
            var low=group.stream().map(Candle::low).min(BigDecimal::compareTo).orElseThrow();
            var intervening=stock.subList(end+1,n+1).stream().map(Candle::high)
                    .max(BigDecimal::compareTo).orElseThrow();
            var ema=EmaCalculator.calculate(stock.subList(0,end+1).stream().map(Candle::close).toList(),600);
            if (SetupEvaluator.rejection(open.open(), high, low, last.close(), resistance, ema,
                    current.close(), intervening)) return open.timestamp();
        }
        return null;
    }

    static Signal evaluate(String symbol, List<Candle> bars, Instant wick, boolean ema20Entry) {
        return evaluate(symbol,bars,wick,ema20Entry,OptionLimits.DEFAULT);
    }
    static Signal evaluate(String symbol,List<Candle> bars,Instant wick,boolean ema20Entry,OptionLimits limits) {
        return evaluate(symbol,bars,wick,ema20Entry,limits,false);
    }
    static Signal evaluate(String symbol,List<Candle> bars,Instant wick,boolean ema20Entry,OptionLimits limits,
                           boolean rejection) {
        return evaluate(symbol,bars,wick,ema20Entry,limits,rejection,ignored->{});
    }
    static Signal evaluate(String symbol,List<Candle> bars,Instant wick,boolean ema20Entry,OptionLimits limits,
                           boolean rejection,java.util.function.Consumer<String> reject) {
        return evaluate(symbol,bars,wick,ema20Entry,limits,rejection,null,reject);
    }
    static Signal evaluate(String symbol,List<Candle> bars,Instant wick,boolean ema20Entry,OptionLimits limits,
                           boolean rejection,Instant stockCrossover,java.util.function.Consumer<String> reject) {
        int n=bars.size()-1;
        if (n<60) return blocked(reject,"Short option history");
        var b=bars.get(n);
        var time=b.timestamp();
        long volume=0;
        int active=0;
        for (int i=n;i>n-15;i--) {
            var c=bars.get(i);
            if (!time.equals(c.timestamp().plusSeconds((n-i)*60L))) return blocked(reject,"Missing option minutes");
            volume+=c.volume();
            if (c.volume()>0) active++;
        }
        if (limits.volumeFilter && (active<limits.active || volume<limits.minVolume || b.volume()<limits.lastVolume
                || BigDecimal.valueOf(b.volume()).multiply(BigDecimal.valueOf(15))
                .compareTo(BigDecimal.valueOf(volume).multiply(limits.relativeVolume))<=0)) return blocked(reject,"Volume");
        var st=supertrend(bars,limits);
        if (st.get(n).direction()!=UP || st.get(n-1).direction()!=UP
                || st.get(n).supertrend().compareTo(st.get(n-1).supertrend())<=0) return blocked(reject,"Supertrend direction or slope");
        for(int i=2;i<limits.greenBars;i++)
            if(st.get(n-i).direction()!=UP) return blocked(reject,"Green bar count");
        int flip=n;
        while (flip>0 && !st.get(flip).flip()) flip--;
        if (flip==0 || b.close().compareTo(bars.get(flip).high())<=0) return blocked(reject,"Flip high");
        BigDecimal[] fast=new BigDecimal[n+1], slow=new BigDecimal[n+1];
        fast[0]=slow[0]=bars.get(0).close();
        int cross=0;
        for (int i=1;i<=n;i++) {
            fast[i]=EmaCalculator.update(bars.get(i).close(),fast[i-1],limits.fast);
            slow[i]=EmaCalculator.update(bars.get(i).close(),slow[i-1],limits.slow);
            if (fast[i].compareTo(slow[i])>0 && fast[i-1].compareTo(slow[i-1])<=0) cross=i;
        }
        if (cross==0 || fast[n].compareTo(slow[n])<=0 || slow[n].compareTo(slow[n-1])<=0
                || b.close().compareTo(slow[n])<=0 || bars.get(n-1).close().compareTo(slow[n-1])<=0) return blocked(reject,"Option EMA");
        var at=bars.get(flip).timestamp();
        var eastern=java.time.ZoneId.of("America/New_York");
        var flipLocal=at.atZone(eastern);
        boolean intradayWickReversal=limits.reversalIntradayWickPullback && limits.setups.contains("reversal")
                && flipLocal.toLocalDate().equals(time.atZone(eastern).toLocalDate())
                && !flipLocal.toLocalTime().isBefore(limits.reversalIntradayStart)
                && strongConfirmation(b,limits.optionMinBody);
        boolean stockConfirmed=stockCrossover!=null && !stockCrossover.isAfter(at) && strongConfirmation(b,limits.optionMinBody);
        boolean stockFreshTiming=stockConfirmed && limits.setups.contains("fresh");
        boolean stockReversalTiming=stockConfirmed && limits.setups.contains("reversal");
        var timing=new SetupEvaluator.Timing(limits.freshCrossSeparationMinutes,limits.reversalCrossSeparationMinutes,
                stockFreshTiming,stockReversalTiming,stockReversalTiming && limits.stockM1ReversalNoRetest);
        var match=limits.plain?new SetupEvaluator.Match("plain",-1):SetupEvaluator.match(wick!=null,bars,slow,flip,cross,intradayWickReversal,timing);
        var setup=match.setup();
        if(wick==null && rejection && limits.setups.contains("reversal")) setup="reversal";
        if (!limits.plain && !limits.setups.contains(setup)) return blocked(reject,"No enabled setup");
        if(limits.optionStrongConfirmation && (setup.equals("fresh") || setup.equals("reversal"))
                && !(strongConfirmation(bars.get(flip+1),limits.optionMinBody)
                && bars.get(flip+1).close().compareTo(bars.get(flip).high())>0)
                && !strongConfirmation(b,limits.optionMinBody))
            return blocked(reject,"Wait for strong option confirmation");
        String key=setup+"-"+(wick!=null ? wick : at);
        var limit=limits.useEmaPrice(ema20Entry) ? entryLimit(slow[n],b.close()) : b.close();
        if(limit==null || limit.compareTo(st.get(n).supertrend())<=0) return blocked(reject,"Entry below Supertrend");
        Instant reversalPullback=null;
        if(setup.equals("reversal")) {
            if(match.reversalPullbackIndex()>=0) reversalPullback=bars.get(match.reversalPullbackIndex()).timestamp();
            else if(!match.setup().equals("reversal")) reversalPullback=bars.get(n-2).timestamp();
        }
        return new Signal(symbol,symbol+"-"+key,limit,volume,time,at,reversalPullback);
    }

    static boolean strongConfirmation(Candle candle,BigDecimal minimumBody) {
        var body=candle.close().subtract(candle.open());
        var range=candle.high().subtract(candle.low());
        var upperWick=candle.high().subtract(candle.close());
        return body.signum()>0 && range.signum()>0 && body.compareTo(range.multiply(minimumBody))>=0
                && upperWick.compareTo(body)<=0;
    }
    private static Signal blocked(java.util.function.Consumer<String> reject,String reason) {
        reject.accept(reason);
        return null;
    }
}
