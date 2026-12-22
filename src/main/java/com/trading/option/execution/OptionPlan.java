package com.trading.option.execution;

import com.trading.option.OptionContract;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;

/** One long option, quoted in dollars per share. Only the server computes exits. */
public record OptionPlan(String symbol, BigDecimal limit, BigDecimal target, BigDecimal stop) {
    static OptionContract contract(String symbol, LocalDate date) {
        return contract(symbol,date,false);
    }

    static List<String> roots(boolean paper) {
        return OptionLimits.DEFAULT.symbols;
    }

    static boolean allowsNextDay(String root, boolean paper) {
        return OptionLimits.DEFAULT.nextDay.contains(root);
    }

    static OptionContract contract(String symbol, LocalDate date, boolean paper) {
        return contract(symbol,date,paper,false);
    }
    static OptionContract contract(String symbol, LocalDate date, boolean paper, boolean rolled) {
        return contract(symbol,date,paper,rolled,OptionLimits.DEFAULT);
    }
    static OptionContract contract(String symbol, LocalDate date, boolean paper, boolean rolled, OptionLimits limits) {
        var c = OptionContract.parse(symbol);
        boolean nextDay=(rolled && c.expiry().isAfter(date)) || limits.nextDay.contains(c.underlying()) && date.plusDays(1).equals(c.expiry());
        if (!limits.symbols.contains(c.underlying()) || (!date.equals(c.expiry()) && !nextDay)
                || !OptionContract.of(c.underlying(), c.expiry(), c.type(), c.strike(), null).occSymbol().equals(symbol)) {
            throw new IllegalArgumentException("Expected a canonical eligible option");
        }
        return c;
    }

    static BigDecimal protectiveStop(BigDecimal trend) {
        return protectiveStop(trend,OptionLimits.DEFAULT);
    }
    static BigDecimal protectiveStop(BigDecimal trend,OptionLimits limits) {
        return trend.multiply(BigDecimal.ONE.subtract(limits.buffer)).setScale(2, RoundingMode.DOWN);
    }

    OptionPlan withFlipStop(BigDecimal flipLow,BigDecimal maximumRisk) {
        var initialStop=flipLow.setScale(2,RoundingMode.CEILING).subtract(new BigDecimal("0.01"));
        if(maximumRisk.signum()>0)
            initialStop=initialStop.max(limit.multiply(BigDecimal.ONE.subtract(maximumRisk)).setScale(2,RoundingMode.CEILING));
        if(initialStop.signum()<=0 || initialStop.compareTo(limit)>=0)
            throw new IllegalArgumentException("Invalid stop below option ST flip candle");
        return new OptionPlan(symbol,limit,target,initialStop);
    }

    static OptionPlan create(OptionContract c, BigDecimal limit, BigDecimal trend,
                             BigDecimal spot, BigDecimal ema, boolean confirmedWick, java.util.List<String> symbols) {
        return create(c,limit,trend,spot,ema,confirmedWick,symbols,false);
    }

    static boolean validPremium(BigDecimal price, boolean research) {
        return validPremium(price,research,OptionLimits.DEFAULT);
    }
    static boolean validPremium(BigDecimal price,boolean research,OptionLimits limits) {
        return price!=null && price.signum()>0 && price.stripTrailingZeros().scale()<=2
                && (research || (price.compareTo(limits.minPremium)>=0
                && price.compareTo(limits.maxPremium)<=0));
    }

    static OptionPlan create(OptionContract c, BigDecimal limit, BigDecimal trend,
                             BigDecimal spot, BigDecimal ema, boolean confirmedWick, List<String> symbols,
                             boolean research) {
        return create(c,limit,trend,spot,ema,confirmedWick,symbols,research,OptionLimits.DEFAULT);
    }
    static OptionPlan create(OptionContract c, BigDecimal limit, BigDecimal trend,
                             BigDecimal spot, BigDecimal ema, boolean confirmedWick, List<String> symbols,
                             boolean research, OptionLimits limits) {
        if (!validPremium(limit,research,limits)) {
            throw new IllegalArgumentException("Invalid limit premium");
        }
        int side = c.type() == OptionContract.Type.CALL ? 1 : -1;
        boolean eligible=OptionContract.nearby(symbols,c.underlying(),c.expiry(),c.type(),spot,limits.depth,limits.itm)
                .stream().anyMatch(x->x.occSymbol().equals(c.occSymbol()));
        if (!eligible || (confirmedWick ? side!=-1 : limits.stockEma && spot.compareTo(ema)!=side)) {
            throw new IllegalArgumentException("Strike or underlying EMA600 direction not eligible");
        }
        BigDecimal stop = protectiveStop(trend,limits);
        if (stop.signum() <= 0 || trend.compareTo(limit) >= 0) {
            throw new IllegalArgumentException("Invalid protective level");
        }
        return new OptionPlan(c.occSymbol(), limit.setScale(2),
                limit.multiply(BigDecimal.ONE.add(limits.target)).setScale(2, RoundingMode.CEILING), stop);
    }
}
