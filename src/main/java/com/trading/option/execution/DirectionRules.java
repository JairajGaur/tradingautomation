package com.trading.option.execution;

import java.util.*;
import java.util.function.Function;

/** Single scope registry. New strategy fields are directional unless explicitly portfolio-wide. */
final class DirectionRules {
    private DirectionRules() {}
    static final Set<String> GLOBAL=Set.of("symbols","next-day-eligible","external-closures",
            "paper-guardrails","initial-balance","max-positions","daily-profit-goal","daily-max-drawdown","stop-after-target",
            "max-positions-per-symbol","add-min-profit-pct","daily-trade-limit","daily-loss-limit","max-consecutive-losses","entry-start","roll-time",
            "entry-end","exit-time","research-exit-minutes","max-quote-age-ms","protection-steps","contracts","size-by-risk");
    static final Map<String,String> DEFAULTS=Map.ofEntries(
            Map.entry("mode","stock"),Map.entry("orb-gate","legacy"),Map.entry("stock-ema","true"),Map.entry("stock-break","true"),
            Map.entry("stock-trend","true"),Map.entry("entry-st-period","7"),Map.entry("entry-st-factor","3"),
            Map.entry("stop-st-period","7"),Map.entry("stop-st-factor","2"),Map.entry("ema-fast","9"),
            Map.entry("ema-slow","20"),Map.entry("green-bars","2"),Map.entry("entry-price","default"),
            Map.entry("continuation-stock-gate","false"),Map.entry("continuation-frames","3,5,15,30,60"),
            Map.entry("continuation-method","opening"),Map.entry("continuation-st-anchor","either"),
            Map.entry("continuation-establish-minutes","15"),
            Map.entry("continuation-price-structure","false"),
            Map.entry("continuation-swing-width","2"),Map.entry("continuation-swing-lookback","30"),
            Map.entry("option-strong-confirmation","false"),Map.entry("option-min-body-pct","0"),
            Map.entry("option-flip-stop","false"),Map.entry("option-max-initial-risk-pct","0"),
            Map.entry("paper-fresh-addons","false"),
            Map.entry("reversal-reentry-after-stop","false"),
            Map.entry("reversal-intraday-wick-pullback","false"),Map.entry("reversal-intraday-start","09:45"),
            Map.entry("fresh-cross-separation-minutes","3"),Map.entry("reversal-cross-separation-minutes","5"),
            Map.entry("stock-m1-crossover-confirmation","false"),Map.entry("stock-m1-reversal-no-retest","false"),
            Map.entry("stock-m1-swing-width","2"),Map.entry("stock-m1-swing-lookback","30"),
            Map.entry("continuation-min-agree","0"),Map.entry("continuation-st-period","7"),
            Map.entry("continuation-st-factor","2"),Map.entry("continuation-st-slope","true"),
            Map.entry("continuation-max-pullback-pct","30"),Map.entry("continuation-min-stock-adx","-1"),
            Map.entry("stock-st-direction","false"),Map.entry("stock-st-minutes","5"),
            Map.entry("orb-fade","false"),Map.entry("orb-st-minutes","5"),
            Map.entry("orb-fade-st-minutes","5"),Map.entry("orb-fade-range-minutes","5"));
    static List<String> fields(List<String> base) {
        var result=new ArrayList<>(base);
        result.addAll(DEFAULTS.keySet());
        return result.stream().filter(k->!GLOBAL.contains(k)).toList();
    }
    static List<String> keys(List<String> base) {
        var result=new ArrayList<>(base);
        for(String side:List.of("call","put"))
            for(String key:fields(base)) result.add(side+"-"+key);
        return List.copyOf(result);
    }
    static Function<String,String> resolve(Function<String,String> lookup,String side) {
        return key->{
            if(GLOBAL.contains(key)) return lookup.apply(key);
            String value=lookup.apply(side+"-"+key);
            if(value!=null && !value.equals("inherit")) return value;
            // An unset fade range keeps the side's current opening range until it is saved separately.
            if(key.equals("orb-fade-range-minutes")) {
                String shared=lookup.apply(key);
                if(shared!=null && !shared.equals("inherit")) return shared;
                return resolve(lookup,side).apply("range-minutes");
            }
            return DEFAULTS.containsKey(key)?DEFAULTS.get(key):lookup.apply(key);
        };
    }
}
