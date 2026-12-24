package com.trading.option.execution;

import com.trading.alert.OrbBacktester;
import com.trading.alert.OrbSupport;
import com.trading.indicator.EmaCalculator;
import com.trading.indicator.SupertrendCalculator;
import com.trading.model.Candle;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import static com.trading.indicator.SupertrendCalculator.Direction.UP;

/** Pure snapshot of completed underlying M1 bars, shared by every strike in a scan. */
final class StockContext {
    private static final ZoneId ET=ZoneId.of("America/New_York");
    record Opening(int side, BigDecimal boundary, String leg, String pattern) {
        String key() { return pattern==null?null:leg+"-"+pattern; }
        String keyFor(int direction) { return side==direction ? key() : null; }
    }
    static final Opening INSIDE=new Opening(0,null,null,null);

    static Instant m1Crossover(List<Candle> stock,OptionLimits limits,int side) {
        if(stock.size()<Math.max(20,limits.stockM1SwingLookback)) return null;
        int n=stock.size();
        for(int i=n-limits.stockM1SwingLookback;i<n;i++) {
            if(stock.get(i).volume()<=0 || i>n-limits.stockM1SwingLookback
                    && !stock.get(i).timestamp().equals(stock.get(i-1).timestamp().plusSeconds(60))) return null;
        }
        BigDecimal fast=stock.get(0).close(),slow=fast;
        int crossover=0;
        Instant crossedAt=null;
        for(int i=1;i<n;i++) {
            var close=stock.get(i).close();int previous=fast.compareTo(slow);
            fast=EmaCalculator.update(close,fast,9);
            slow=EmaCalculator.update(close,slow,20);
            int current=fast.compareTo(slow);
            if(current!=0 && previous!=current && i>=19) {
                crossover=current;
                crossedAt=stock.get(i).timestamp();
            }
        }
        var latest=stock.get(n-1);
        return crossover==side && fast.compareTo(slow)==side && latest.close().compareTo(slow)==side
                && ContinuationStockFilter.swingStructure(stock,limits.stockM1SwingWidth,limits.stockM1SwingLookback,side)?crossedAt:null;
    }

    // Keep the 09:30 anchor even for a range spanning an hour boundary.
    static Candle aggregate(List<Candle> bars) {
        var first=bars.get(0);
        return new Candle(first.ticker(),first.timestamp(),first.open(),
                bars.stream().map(Candle::high).max(BigDecimal::compareTo).orElseThrow(),
                bars.stream().map(Candle::low).min(BigDecimal::compareTo).orElseThrow(),
                bars.get(bars.size()-1).close(),bars.stream().mapToLong(Candle::volume).sum());
    }

    static Opening opening(List<Candle> bars,OptionLimits cfg) {
        var last=bars.get(bars.size()-1);
        var day=last.timestamp().atZone(ET).toLocalDate();
        var start=day.atTime(9,30).atZone(ET).toInstant();
        var session=bars.stream().filter(c->!c.timestamp().isBefore(start)).toList();
        int range=cfg.rangeMinutes, step=cfg.confirmationMinutes;
        if(session.size()<=range) return INSIDE;
        for(int i=0;i<session.size();i++)
            if(!session.get(i).timestamp().equals(start.plusSeconds(60L*i)) || session.get(i).volume()<=0) return INSIDE;
        var levels=OrbBacktester.openingRange(List.of(aggregate(session.subList(0,range))),day);
        int side=OrbSupport.closesAbove(last,levels.high())?1:OrbSupport.closesBelow(last,levels.low())?-1:0;
        if(side==0) return INSIDE;
        var line=side>0?levels.high():levels.low();
        var outside=new Opening(side,line,null,null);
        Candle prior=null;
        int leg=-1;
        Opening confirmed=outside;
        // Read complete confirmation buckets only. A confirmed leg remains a stock
        // entry condition until price returns to the range or crosses the other side.
        for(int i=range;i+step<=session.size();i+=step) {
            var bar=aggregate(session.subList(i,i+step));
            if(bar.close().compareTo(line)!=side) {
                prior=null;
                leg=-1;
                confirmed=outside;
                continue;
            }
            if(prior==null) leg=i;
            else if(confirmed.key()==null && bar.close().compareTo(bar.open())==side) {
                boolean retest=(side>0?bar.low():bar.high()).compareTo(line)!=side;
                boolean follow=i==leg+step && bar.close().compareTo(side>0?prior.high():prior.low())==side;
                if(retest || follow) confirmed=new Opening(side,line,bar.ticker()+"-"+side+"-"+start.plusSeconds(leg*60L),
                        retest?"retest":"continuation");
            }
            prior=bar;
        }
        // A current M1 close back inside invalidates confluence even if the next
        // configured confirmation bucket has not finished yet.
        int completeEnd=range+((session.size()-range)/step)*step;
        for(int i=completeEnd;i<session.size();i++)
            if(session.get(i).close().compareTo(line)!=side) return outside;
        return confirmed;
    }

    // Fade is an inside-range play. CALL reversal tests ORL and closes back
    // inside. PUT rejection tests ORH and closes back inside. A close outside
    // the range ends the fade so the breakout ORB play can take over.
    static boolean insideRange(BigDecimal close,BigDecimal low,BigDecimal high) {
        return close.compareTo(low)>=0 && close.compareTo(high)<=0;
    }
    static Opening fade(List<Candle> bars,OptionLimits cfg,int direction) {
        if(direction!=1 && direction!=-1) throw new IllegalArgumentException("direction");
        var last=bars.get(bars.size()-1);
        var day=last.timestamp().atZone(ET).toLocalDate();
        var start=day.atTime(9,30).atZone(ET).toInstant();
        var session=bars.stream().filter(c->!c.timestamp().isBefore(start)).toList();
        int range=cfg.orbFadeRangeMinutes, step=cfg.confirmationMinutes;
        if(session.size()<=range) return INSIDE;
        for(int i=0;i<session.size();i++)
            if(!session.get(i).timestamp().equals(start.plusSeconds(60L*i)) || session.get(i).volume()<=0) return INSIDE;
        var levels=OrbBacktester.openingRange(List.of(aggregate(session.subList(0,range))),day);
        var line=direction>0?levels.low():levels.high();
        var waiting=new Opening(direction,line,null,null);
        Opening confirmed=waiting;
        for(int i=range;i+step<=session.size();i+=step) {
            var bar=aggregate(session.subList(i,i+step));
            if(!insideRange(bar.close(),levels.low(),levels.high())) {
                confirmed=waiting;
                continue;
            }
            boolean tested=direction>0?bar.low().compareTo(line)<=0:bar.high().compareTo(line)>=0;
            boolean turned=bar.close().compareTo(bar.open())==direction;
            boolean held=direction>0?bar.close().compareTo(line)>0:bar.close().compareTo(line)<0;
            if(confirmed.key()==null && tested && turned && held)
                confirmed=new Opening(direction,line,bar.ticker()+"-fade-"+direction+"-"+bar.timestamp(),
                        direction>0?"reversal":"rejection");
        }
        int completeEnd=range+((session.size()-range)/step)*step;
        for(int i=completeEnd;i<session.size();i++)
            if(!insideRange(session.get(i).close(),levels.low(),levels.high())) return waiting;
        if(!insideRange(last.close(),levels.low(),levels.high())) return waiting;
        return confirmed;
    }

    record Level(int minutes,int support,BigDecimal price,BigDecimal broken,long breakout,int rejection,long confirmedAt) {}
    private final BigDecimal spot;
    private final List<Level> levels=new ArrayList<>();

    StockContext(List<Candle> bars,List<Candle> quarters,OptionLimits cfg) {
        var last=bars.get(bars.size()-1);
        spot=last.close();
        long end=last.timestamp().getEpochSecond()+60;
        for(int minutes:cfg.frames) {
            boolean nativeQuarter=minutes%15==0;
            levels.add(level(nativeQuarter?quarters:bars,minutes,nativeQuarter?15:1,end));
        }
    }

    // Resampler accepts partial buckets. Only complete, aligned windows are eligible for ST.
    static List<Candle> completedBuckets(List<Candle> bars,int minutes,int source,long end,long anchor) {
        long period=60L*minutes;
        long boundary=end-Math.floorMod(end-anchor,period);
        int count=minutes/source;
        var input=new ArrayList<Candle>();
        for(int i=0;i+count<=bars.size();i++) {
            long start=bars.get(i).timestamp().getEpochSecond();
            if(Math.floorMod(start-anchor,period)!=0 || start+period>boundary) continue;
            boolean complete=true;
            for(int j=0;j<count;j++) {
                var part=bars.get(i+j);
                if(part.timestamp().getEpochSecond()!=start+j*source*60L || part.volume()<=0) complete=false;
            }
            if(!complete) continue;
            input.add(count==1?bars.get(i):aggregate(bars.subList(i,i+count)));
            i+=count-1;
        }
        return input;
    }

    /** Completed-bucket stock ST(7,2) direction: 1 UP, -1 DOWN, 0 unavailable. */
    static int stDirection(List<Candle> m1,int minutes) {
        if(m1.isEmpty() || minutes<1 || 60%minutes!=0) return 0;
        var last=m1.get(m1.size()-1);
        long end=last.timestamp().getEpochSecond()+60;
        long anchor=last.timestamp().atZone(ET).toLocalDate().atTime(9,30).atZone(ET).toEpochSecond();
        var buckets=completedBuckets(m1,minutes,1,end,anchor);
        if(buckets.size()<8) return 0;
        long period=60L*minutes;
        long expected=end-Math.floorMod(end-anchor,period)-period;
        if(buckets.get(buckets.size()-1).timestamp().getEpochSecond()!=expected) return 0;
        var point=SupertrendCalculator.latest(buckets,7,BigDecimal.valueOf(2));
        if(point==null || point.candle().volume()<=0) return 0;
        return point.direction()==UP?1:-1;
    }

    static Level level(List<Candle> bars,int minutes,int source,long end) {
        long period=60L*minutes;
        long boundary=Math.floorDiv(end,period)*period;
        var input=completedBuckets(bars,minutes,source,end,0);
        if(input.size()<8 || input.get(input.size()-1).timestamp().getEpochSecond()!=boundary-period)
            throw new IllegalArgumentException("Missing completed M"+minutes+" stock history");
        var series=SupertrendCalculator.calculate(input,7,BigDecimal.valueOf(3));
        int n=series.size()-1;
        var current=series.get(n);
        var prior=series.get(n-1);
        var bar=current.candle();
        int side=current.direction()==UP?1:-1;
        // Freeze the band that existed before the flip, until another flip supersedes it.
        BigDecimal broken=null;
        long breakout=0;
        for(int i=n;i>6;i--) if(series.get(i).flip()) {
            broken=series.get(i-1).supertrend();
            for(int j=i;j<=n;j++) {
                var confirmation=series.get(j).candle();
                if(confirmation.close().compareTo(broken)==side) {
                    breakout=confirmation.timestamp().getEpochSecond()+period;
                    break;
                }
            }
            break;
        }
        var line=prior.supertrend();
        var wick=side>0?bar.open().min(bar.close()).subtract(bar.low()):bar.high().subtract(bar.open().max(bar.close()));
        // A repeat test of the same frozen band also qualifies when the close
        // clears the prior rejection candle in the direction of the bounce.
        boolean repeat=false;
        for(int i=n-1;i>=Math.max(6,n-5);i--) {
            var point=series.get(i);
            if(point.direction()!=current.direction() || point.supertrend().compareTo(line)!=0) break;
            var previous=point.candle();
            if((side>0?previous.low():previous.high()).compareTo(line)!=side
                    && previous.close().compareTo(line)==side
                    && bar.close().compareTo(side>0?previous.high():previous.low())==side) {
                repeat=true;
                break;
            }
        }
        boolean rejection=!current.flip() && (side>0?bar.low():bar.high()).compareTo(line)!=side
                && bar.close().compareTo(line)==side && bar.close().compareTo(bar.open())==side
                && (repeat || wick.compareTo(bar.close().subtract(bar.open()).abs())>=0) && bar.volume()>0;
        return new Level(minutes,side,current.supertrend(),broken,breakout,rejection?side:0,boundary);
    }

    boolean rejected(int side,long after) {
        return levels.stream().anyMatch(l->l.rejection()==side && l.confirmedAt()>after);
    }

    // Only a distinct confirmed event after a completed trade can re-arm the same setup.
    long event(int side,boolean reversal) {
        return levels.stream().filter(l->reversal?l.rejection()==side:l.support()==side)
                .mapToLong(l->reversal?l.confirmedAt():l.breakout()).max().orElse(0);
    }

    boolean permits(int side,boolean continuation,BigDecimal orb,BigDecimal ratio) {
        var one=levels.get(0);
        if(one.support()!=side || spot.compareTo(one.price())!=side) return false;
        if(continuation && orb!=null && one.price().compareTo(orb)!=side) return false;
        var required=spot.subtract(one.price()).abs().multiply(ratio);
        for(var level:levels) {
            if(level.support()!=side) {
                // Includes price already beyond an unconfirmed higher-timeframe band.
                if(level.price().compareTo(spot)!=side || level.price().subtract(spot).abs().compareTo(required)<0)
                    return false;
            } else if(level.broken()!=null && (level.breakout()==0
                    || continuation && one.price().compareTo(level.broken())!=side)) return false;
        }
        return true;
    }
}
