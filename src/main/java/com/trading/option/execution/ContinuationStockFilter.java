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
     * A vote needs a directional first and latest complete RTH candle, plus stock ST
     * on the same side for the last two completed bars. Optional slope and maximum
     * session retracement strengthen the vote without consulting future candles.
     */
    static Result check(List<Candle> stock,List<Candle> quarters,OptionLimits limits,int side) {
        if(stock.isEmpty())return fail("Continuation stock data unavailable",List.of());
        var last=stock.get(stock.size()-1);
        var start=last.timestamp().atZone(ET).toLocalDate().atTime(9,30).atZone(ET).toInstant();
        var end=last.timestamp().plusSeconds(60);
        var session=stock.stream().filter(c->!c.timestamp().isBefore(start)).toList();
        int required=limits.continuationAgreement;
        int earliest=limits.continuationFrames.get(required-1);
        if(session.size()<earliest) return fail("Continuation opening timeframes incomplete",List.of());
        for(int i=0;i<session.size();i++) {
            var bar=session.get(i);
            if(!bar.timestamp().equals(start.plusSeconds(i*60L)) || bar.volume()<=0)
                return fail("Continuation stock session missing minutes",List.of());
        }
        // Establish direction from the shortest configured opening candle.
        // A session that opens against this direction is a reversal candidate,
        // even if a majority of later higher timeframes subsequently turns.
        int firstFrame=limits.continuationFrames.get(0);
        var openingCandle=StockContext.aggregate(session.subList(0,firstFrame));
        if(openingCandle.close().compareTo(openingCandle.open())!=side)
            return fail("Continuation opening M"+firstFrame+" direction",List.of());
        var open=session.get(0).open();
        if(last.close().compareTo(open)!=side) return fail("Continuation stock against session open",List.of());

        if(limits.continuationMaxPullback.signum()>0
                && !withinPullback(session,side,earliest,limits.continuationMaxPullback))
            return fail("Continuation stock pullback exceeded limit",List.of());

        var agreeing=new ArrayList<Integer>();
        for(int minutes:limits.continuationFrames) {
            if(session.size()<minutes) continue;
            var first=StockContext.aggregate(session.subList(0,minutes));
            if(first.close().compareTo(first.open())!=side) continue;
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
            if(bar.close().compareTo(bar.open())!=side || current.direction()!=trend || prior.direction()!=trend
                    || last.close().compareTo(current.supertrend())!=side) continue;
            if(limits.continuationStSlope && current.supertrend().compareTo(prior.supertrend())!=side) continue;
            agreeing.add(minutes);
        }
        if(agreeing.size()<required)
            return fail("Continuation stock timeframes "+agreeing.size()+"/"+required,agreeing);
        return new Result(true,"Continuation stock trend confirmed",List.copyOf(agreeing));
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
