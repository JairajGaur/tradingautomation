package com.trading.option.execution;

import com.trading.indicator.SupertrendCalculator;
import com.trading.model.Candle;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;

/** Directional session confluence for option Continuation entries only. */
final class ContinuationStockFilter {
    private static final ZoneId ET=ZoneId.of("America/New_York");

    record Result(boolean accepted,String reason,List<Integer> agreeing) {}
    private static Result fail(String reason,List<Integer> agreeing) {
        return new Result(false,reason,List.copyOf(agreeing));
    }

    /**
     * Opening mode measures the directional move from the session open. Sustained
     * mode counts stock Supertrend directions established during the regular session.
     */
    static Result check(List<Candle> stock,List<Candle> quarters,OptionLimits limits,int side) {
        if(stock.isEmpty())return fail("Continuation stock data unavailable",List.of());
        var last=stock.get(stock.size()-1);
        var start=last.timestamp().atZone(ET).toLocalDate().atTime(9,30).atZone(ET).toInstant();
        var end=last.timestamp().plusSeconds(60);
        var session=stock.stream().filter(c->!c.timestamp().isBefore(start)).toList();
        int required=limits.continuationAgreement;
        int earliest=limits.continuationFrames.get(required-1);
        boolean sustained=limits.continuationMethod.equals("sustained-st");
        if(session.size()<earliest) return fail("Continuation opening timeframes incomplete",List.of());
        for(int i=0;i<session.size();i++) {
            var bar=session.get(i);
            if(!bar.timestamp().equals(start.plusSeconds(i*60L)) || bar.volume()<=0)
                return fail("Continuation stock session missing minutes",List.of());
        }
        if(!sustained) {
            // The opening mode keeps its directional candle and session-open retracement rules.
            int firstFrame=limits.continuationFrames.get(0);
            var openingCandle=StockContext.aggregate(session.subList(0,firstFrame));
            if(openingCandle.close().compareTo(openingCandle.open())!=side)
                return fail("Continuation opening M"+firstFrame+" direction",List.of());
            var open=session.get(0).open();
            if(last.close().compareTo(open)!=side) return fail("Continuation stock against session open",List.of());
            if(limits.continuationMaxPullback.signum()>0
                    && !withinPullback(session,side,earliest,limits.continuationMaxPullback))
                return fail("Continuation stock pullback exceeded limit",List.of());
        }

        var agreeing=new ArrayList<Integer>();
        for(int minutes:limits.continuationFrames) {
            if(session.size()<minutes) continue;
            if(!sustained) {
                var first=StockContext.aggregate(session.subList(0,minutes));
                if(first.close().compareTo(first.open())!=side) continue;
            }
            int source=minutes%15==0?15:1;
            var input=StockContext.completedBuckets(source==15?quarters:stock,minutes,source,
                    end.getEpochSecond(),start.getEpochSecond());
            long period=60L*minutes;
            long expected=end.getEpochSecond()-Math.floorMod(end.getEpochSecond()-start.getEpochSecond(),period)-period;
            if(input.size()<=limits.continuationStPeriod || input.get(input.size()-1).timestamp().getEpochSecond()!=expected)
                continue;
            var series=SupertrendCalculator.calculate(input,limits.continuationStPeriod,limits.continuationStFactor);
            var current=series.get(series.size()-1);
            var prior=series.get(series.size()-2);
            var trend=side>0?SupertrendCalculator.Direction.UP:SupertrendCalculator.Direction.DOWN;
            var bar=current.candle();
            if((!sustained && bar.close().compareTo(bar.open())!=side) || current.direction()!=trend || prior.direction()!=trend
                    || last.close().compareTo(current.supertrend())!=side) continue;
            long establishBy=minutes==3 || minutes==5
                    ?start.plusSeconds(limits.continuationEstablishMinutes*60L).getEpochSecond():Long.MAX_VALUE;
            if(sustained && !unbrokenDirection(series,start,period,trend,establishBy)) continue;
            if(limits.continuationPriceStructure && !swingStructure(input,limits.continuationSwingWidth,
                    limits.continuationSwingLookback,side)) continue;
            if(limits.continuationStSlope && current.supertrend().compareTo(prior.supertrend())!=side) continue;
            agreeing.add(minutes);
        }
        if(sustained && !limits.continuationAnchorAgrees(agreeing))
            return fail("Continuation sustained M3/M5 Supertrend not confirmed within opening deadline or later broken",agreeing);
        if(agreeing.size()<required)
            return fail("Continuation stock timeframes "+agreeing.size()+"/"+required,agreeing);
        return new Result(true,"Continuation stock trend confirmed",List.copyOf(agreeing));
    }

    static boolean swingStructure(List<Candle> input,int width,int lookback,int side) {
        var bars=input.subList(Math.max(0,input.size()-lookback),input.size());
        BigDecimal high=null,priorHigh=null,low=null,priorLow=null;
        for(int i=width;i+width<bars.size();i++) {
            var candle=bars.get(i);
            boolean peak=true,trough=true;
            for(int j=i-width;j<=i+width;j++) {
                if(j==i) continue;
                peak &= candle.high().compareTo(bars.get(j).high())>0;
                trough &= candle.low().compareTo(bars.get(j).low())<0;
            }
            if(peak) {priorHigh=high;high=candle.high();}
            if(trough) {priorLow=low;low=candle.low();}
        }
        return priorHigh!=null && priorLow!=null && high.compareTo(priorHigh)==side && low.compareTo(priorLow)==side;
    }

    // A frame can establish its first directional state after the open. Any
    // subsequent opposite completed ST state disqualifies it until the next session.
    private static boolean unbrokenDirection(List<SupertrendCalculator.Point> series,Instant start,long period,
                                             SupertrendCalculator.Direction trend,long establishBy) {
        boolean established=false;
        long expected=start.getEpochSecond();
        for(var point:series) {
            long at=point.candle().timestamp().getEpochSecond();
            if(at<start.getEpochSecond()) continue;
            if(at!=expected || point.direction()==null) return false;
            expected+=period;
            if(point.direction()==trend) {
                if(!established && at+period>establishBy) return false;
                established=true;
            }
            else if(established) return false;
        }
        return established;
    }

    // Evaluate each completed close after enough opening timeframes can exist.
    // Excursion is measured from the regular-session open toward the favorable extreme.
    private static boolean withinPullback(List<Candle> session,int side,int earliest,BigDecimal maximum) {
        var open=session.get(0).open();
        var best=BigDecimal.ZERO;
        for(int i=0;i<session.size();i++) {
            var bar=session.get(i);
            var extreme=side>0?bar.high().subtract(open):open.subtract(bar.low());
            best=best.max(extreme);
            if(i<earliest-1) continue;
            var move=side>0?bar.close().subtract(open):open.subtract(bar.close());
            if(best.signum()<=0 || move.signum()<=0 || best.subtract(move).compareTo(best.multiply(maximum))>0)
                return false;
        }
        return true;
    }
}
