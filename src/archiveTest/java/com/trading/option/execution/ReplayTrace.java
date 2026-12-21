package com.trading.option.execution;

import com.trading.indicator.EmaCalculator;
import com.trading.model.Candle;
import com.trading.option.OptionContract;
import java.math.BigDecimal;
import java.time.ZoneId;
import java.util.*;
import static com.trading.indicator.SupertrendCalculator.Direction.UP;

/** Offline observations only. The paper engine never uses this output to make decisions. */
final class ReplayTrace {
    static String firstGate(List<Candle> bars,OptionLimits limits,boolean ema20Entry) {
        int n=bars.size()-1,active=0;
        var last=bars.get(n);
        long volume=0;
        for(int i=n;i>n-15;i--) {
            var c=bars.get(i);
            if(!c.timestamp().equals(last.timestamp().minusSeconds(60L*(n-i)))) return "nonconsecutive";
            if(c.volume()>0) active++;
            volume+=c.volume();
        }
        if(active<limits.active || volume<limits.minVolume || last.volume()<limits.lastVolume) return "volume";
        if(BigDecimal.valueOf(last.volume()).multiply(BigDecimal.valueOf(15))
                .compareTo(BigDecimal.valueOf(volume).multiply(limits.relativeVolume))<=0) return "relativeVolume";
        var st=OptionSignals.supertrend(bars);
        if(st.get(n).direction()!=UP || st.get(n-1).direction()!=UP) return "notTwoGreen";
        if(st.get(n).supertrend().compareTo(st.get(n-1).supertrend())<=0) return "notRising";
        int flip=n;
        while(flip>0 && !st.get(flip).flip()) flip--;
        if(flip==0 || last.close().compareTo(bars.get(flip).high())<=0) return "flipHigh";
        return OptionSignals.evaluate(last.ticker(),bars,null,ema20Entry,limits)==null?"emaOrBaseSetup":"baseSignal";
    }

    static void inspect(OptionEngine engine,List<String> chain) {
        var last=engine.lastBar();
        var stock=engine.data("SPY");
        var q=engine.quarterHours("SPY");
        var cfg=engine.rules.limits();
        var spot=stock.get(stock.size()-1).close();
        var opening=StockContext.opening(stock,cfg);
        var directions=new TreeMap<java.time.Instant,Integer>();
        OptionSignals.eligibleSide(stock,directions);
        var et=ZoneId.of("America/New_York");
        var start=last.atZone(et).toLocalDate().atTime(9,30).atZone(et).toInstant();
        var quarter=stock.stream().filter(c->!c.timestamp().isBefore(start) && c.timestamp().isBefore(start.plusSeconds(900))).toList();
        if(quarter.size()!=15 || !stock.get(stock.size()-1).timestamp().equals(last)) return;
        System.out.printf("SPY before0930=%s firstOpen=%s M15high=%s M15close=%s nextM5close=%s%n",
                directions.get(start.minusSeconds(60)),quarter.get(0).open(),quarter.stream().map(Candle::high).max(BigDecimal::compareTo).orElseThrow(),
                quarter.get(quarter.size()-1).close(),start.plusSeconds(1200).atZone(et).toLocalTime());
        var nearby=OptionContract.nearby(chain,"SPY",OptionContract.parse(chain.get(0)).expiry(),
                OptionContract.Type.CALL,spot,cfg.depth).stream().map(OptionContract::occSymbol).toList();
        System.out.printf("SPY %s bars=%d spot=%s ema600=%s side=%d break=%s M15=%s ADX=%s range=%s calls=%s%n",
                last,stock.size(),spot,EmaCalculator.calculate(stock.stream().map(Candle::close).toList(),600),
                OptionSignals.eligibleSide(stock,new HashMap<>()),OptionSignals.confirmedBreak(stock),
                OptionSignals.stockTrend("SPY",q,last),EntryGuardrails.stockAdx(stock,last),opening,nearby);
        try {
            var levels=new StockContext(stock,q,cfg);
            System.out.println("levelRoom="+levels.permits(1,false,null,cfg.rewardRisk)+" continuation="+
                    levels.permits(1,true,null,cfg.rewardRisk)+" rejection="+levels.rejected(1,last.getEpochSecond()));
        } catch(IllegalArgumentException missing) {System.out.println(missing.getMessage());}
        for(var symbol:chain) {
            if(!nearby.contains(symbol) && !symbol.endsWith("C00717000")) continue;
            if(OptionContract.parse(symbol).type()!=OptionContract.Type.CALL) continue;
            var bars=engine.data(symbol);
            int n=bars.size()-1;
            if(n<60 || !bars.get(n).timestamp().equals(last)) {
                System.out.println(symbol+" missing current bar or history, count="+bars.size());
                continue;
            }
            var b=bars.get(n);
            var points=OptionSignals.supertrend(bars);
            int flip=n;
            while(flip>0 && !points.get(flip).flip()) flip--;
            var ema=new BigDecimal[n+1];
            var fast=ema[0]=bars.get(0).close();
            int cross=0;
            for(int i=1;i<=n;i++) {
                var prior=fast;
                fast=EmaCalculator.update(bars.get(i).close(),prior,9);
                ema[i]=EmaCalculator.update(bars.get(i).close(),ema[i-1],20);
                if(prior.compareTo(ema[i-1])<=0 && fast.compareTo(ema[i])>0) cross=i;
            }
            var stop=OptionSignals.stopLine(bars);
            var zone=ZoneId.of("America/New_York");
            long total=bars.subList(n-14,n+1).stream().mapToLong(Candle::volume).sum();
            var missing=new ArrayList<String>();
            for(int i=14;i>=0;i--) {
                var time=last.minusSeconds(60L*i);
                if(bars.stream().noneMatch(c->c.timestamp().equals(time))) missing.add(time.atZone(zone).toLocalTime().toString());
            }
            System.out.printf("%s bars=%d close=%s vol=%d avg=%.1f missing=%s ST=%s/%s -> %s/%s flip=%s high=%s EMA9=%.4f EMA20=%.4f->%.4f priorClose=%s cross=%s setup=%s stop=%s first=%s actual=%s%n",
                    symbol,bars.size(),b.close(),b.volume(),total/15d,missing,points.get(n-1).direction(),points.get(n-1).supertrend(),
                    points.get(n).direction(),points.get(n).supertrend(),bars.get(flip).timestamp().atZone(zone).toLocalTime(),
                    bars.get(flip).high(),fast,ema[n-1],ema[n],bars.get(n-1).close(),bars.get(cross).timestamp().atZone(zone).toLocalDateTime(),
                    SetupEvaluator.classify(false,bars,ema,flip,cross),stop==null?null:OptionPlan.protectiveStop(stop,cfg),
                    firstGate(bars,cfg,engine.ema20Entry),OptionSignals.evaluate(symbol,bars,null,engine.ema20Entry,cfg,opening.keyFor(1),false));
        }
    }
}
