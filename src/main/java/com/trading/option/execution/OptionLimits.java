package com.trading.option.execution;

import java.math.BigDecimal;
import java.time.LocalTime;
import java.util.*;
import java.util.function.Function;

/** Immutable per-engine settings. No routing or broker authorization is derived from these values. */
final class OptionLimits {
    static final OptionLimits DEFAULT=new OptionLimits(k->null);
    final List<String> symbols,nextDay,setups;
    final LocalTime start,reversalIntradayStart;
    final boolean paperGuardrails,autoDistance,freshStockStop;
    final boolean rangeGate,orbFade,levels,levelExits,reconcileExternal;
    final int rangeMinutes,orbFadeRangeMinutes,confirmationMinutes;
    final List<Integer> frames;
    final BigDecimal rewardRisk;
    final int minStockAdx,continuationAdx,continuationAgreement,continuationStPeriod,continuationEstablishMinutes,
            continuationSwingWidth,continuationSwingLookback;
    final boolean continuationStockGate,continuationStSlope;
    final boolean continuationPriceStructure,optionStrongConfirmation,optionFlipStop,paperFreshAddons,reversalReentryAfterStop,reversalIntradayWickPullback;
    final boolean stockM1CrossoverConfirmation,stockM1ReversalNoRetest;
    final int freshCrossSeparationMinutes,reversalCrossSeparationMinutes,stockM1SwingWidth,stockM1SwingLookback;
    final BigDecimal optionMinBody,optionMaxInitialRisk;
    final BigDecimal continuationStFactor,continuationMaxPullback;
    final List<Integer> continuationFrames;
    final String continuationMethod,continuationStAnchor;
    final boolean requireNewFlipAfterLoss;
    final boolean stopAfterTarget,sizeByRisk;
    final int dailyTrades,lossStreak;
    final BigDecimal dailyLoss;
    final int depth,itm,positions,contracts,holdMinutes,quoteAge,active,minVolume,lastVolume,paperExitMinutes,orderSeconds,lateRetries;
    final boolean volumeFilter;
    final BigDecimal initial,minPremium,maxPremium,target,buffer,waitGap,skipGap,relativeVolume;
    record Step(int gain,int lock) {}
    final List<Step> steps;

    final OptionLimits call,put;
    final Map<String,Integer> symbolLimits;
    /** Minimum gain of the most recent position, as a fraction of its fill, before another is added. */
    final BigDecimal addMinProfit;
    /** Open positions allowed for one underlying, never more than max-positions. */
    int symbolLimit(String root) { return Math.min(symbolLimits.getOrDefault(root,1),positions); }
    final String mode,entryPrice;
    final boolean stockEma,stockBreak,stockTrend,plain,stockFilters,stockStDirection;
    final int stockStMinutes,orbStMinutes,orbFadeStMinutes;
    final int entryPeriod,stopPeriod,fast,slow,greenBars;
    final BigDecimal entryFactor,stopFactor;
    OptionLimits side(int direction) { return direction>0?call:put; }
    OptionLimits contract(String symbol) {
        return com.trading.option.OptionContract.parse(symbol).type()==com.trading.option.OptionContract.Type.CALL?call:put;
    }
    boolean enabled() { return !mode.equals("off") && (plain || !setups.isEmpty()); }
    boolean paused() { return !call.enabled() && !put.enabled(); }
    int adxFor(String key,String symbol) {
        return stockFilters && key.startsWith(symbol+"-continuation-") && continuationAdx>=0
                ?continuationAdx:minStockAdx;
    }
    boolean useEmaPrice(boolean fallback) { return entryPrice.equals("default")?fallback:entryPrice.equals("ema"); }

    OptionLimits(Function<String,String> lookup) { this(lookup,""); }
    private OptionLimits(Function<String,String> lookup,String side) {
        boolean shared=side.isEmpty();
        call=shared?new OptionLimits(DirectionRules.resolve(lookup,"call"),"call"):this;
        put=shared?new OptionLimits(DirectionRules.resolve(lookup,"put"),"put"):this;
        var config=new Settings(lookup);
        symbols=config.list("symbols","SPY,QQQ,IWM,SPCX,TSLA,NVDA",false);
        nextDay=config.list("next-day-eligible","SPCX,TSLA,NVDA",true).stream().filter(symbols::contains).toList();
        mode=shared?"stock":config.get("mode","stock");
        if(!Set.of("stock","option","custom","plain","off").contains(mode)) throw new IllegalArgumentException("mode");
        entryPrice=shared?"default":config.get("entry-price","default");
        if(!Set.of("default","ema","close").contains(entryPrice)) throw new IllegalArgumentException("entry-price");
        plain=mode.equals("plain");
        stockFilters=!plain && !mode.equals("option");
        boolean custom=mode.equals("custom");
        stockEma=(config.flag("stock-ema","true") || !custom) && stockFilters;
        stockBreak=(config.flag("stock-break","true") || !custom) && stockEma;
        stockTrend=(config.flag("stock-trend","true") || !custom) && stockFilters;
        stockStDirection=config.flag("stock-st-direction","false") && stockFilters;
        stockStMinutes=config.number("stock-st-minutes",5,1,60);
        if(60%stockStMinutes!=0) throw new IllegalArgumentException("stock-st-minutes");
        orbStMinutes=config.number("orb-st-minutes",5,1,60);
        if(60%orbStMinutes!=0) throw new IllegalArgumentException("orb-st-minutes");
        orbFadeStMinutes=config.number("orb-fade-st-minutes",5,1,60);
        if(60%orbFadeStMinutes!=0) throw new IllegalArgumentException("orb-fade-st-minutes");
        entryPeriod=config.number("entry-st-period",7,1,50);
        stopPeriod=config.number("stop-st-period",7,1,50);
        entryFactor=config.decimal("entry-st-factor","3");
        stopFactor=config.decimal("stop-st-factor","2");
        greenBars=config.number("green-bars",2,2,15);
        fast=config.number("ema-fast",9,1,59);
        slow=config.number("ema-slow",20,2,60);
        if(fast>=slow || entryFactor.signum()<=0 || stopFactor.signum()<=0)
            throw new IllegalArgumentException("Option indicators");
        var configuredSetups=config.list("setups","fresh,reversal,continuation,wick",true);
        setups=configuredSetups.stream()
                .filter(k->!k.equals("orb"))
                .filter(k->!k.equals("wick") || stockFilters && !side.equals("call"))
                .filter(k->!plain).toList();
        // Legacy journals selected ORB as a setup or used the outside-range switch.
        // An explicit directional ORB setting takes precedence over both.
        boolean legacyGate=config.flag("range-gate","false") || configuredSetups.contains("orb");
        boolean orbGate=switch(config.get("orb-gate","legacy").toLowerCase(Locale.ROOT)) {
            case "legacy" -> legacyGate;
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("orb-gate");
        };
        rangeGate=stockFilters && orbGate;
        orbFade=config.flag("orb-fade","false") && stockFilters;
        rangeMinutes=config.number("range-minutes",5,1,60);
        String fadeRange=lookup.apply("orb-fade-range-minutes");
        orbFadeRangeMinutes=fadeRange==null || fadeRange.isBlank() || fadeRange.equals("inherit")
                ?rangeMinutes:config.number("orb-fade-range-minutes",rangeMinutes,1,60);
        confirmationMinutes=config.number("confirmation-minutes",1,1,30);
        if(rangeMinutes%confirmationMinutes!=0 || orbFadeRangeMinutes%confirmationMinutes!=0)
            throw new IllegalArgumentException("Confirmation must divide opening range");
        levels=config.flag("st-levels","false") && stockFilters;
        levelExits=config.flag("st-exits","false") && stockFilters;
        reconcileExternal=config.flag("external-closures","false");
        rewardRisk=config.decimal("min-reward-risk","1.5");
        frames=Arrays.stream(config.get("st-frames","1,5,15,30,60").split(",",-1))
                .map(String::trim).map(Integer::parseInt).distinct().sorted().toList();
        if(!frames.contains(1) || frames.stream().anyMatch(i->i<1 || 60%i!=0) || rewardRisk.signum()<=0)
            throw new IllegalArgumentException("Invalid ST timeframes or risk ratio");
        start=LocalTime.parse(config.get("entry-start","09:30"));
        paperGuardrails=config.flag("paper-guardrails","false");
        int adx=config.number("min-stock-adx",20,0,100);
        minStockAdx=stockFilters?adx:0;
        continuationStockGate=config.flag("continuation-stock-gate","false") && stockFilters;
        continuationMethod=config.get("continuation-method","opening");
        continuationStAnchor=config.get("continuation-st-anchor","either");
        continuationEstablishMinutes=config.number("continuation-establish-minutes",15,1,60);
        continuationPriceStructure=config.flag("continuation-price-structure","false");
        continuationSwingWidth=config.number("continuation-swing-width",2,1,5);
        continuationSwingLookback=config.number("continuation-swing-lookback",30,continuationSwingWidth*4+1,100);
        optionStrongConfirmation=config.flag("option-strong-confirmation","false");
        optionMinBody=config.decimal("option-min-body-pct","0").movePointLeft(2);
        optionFlipStop=config.flag("option-flip-stop","false");
        optionMaxInitialRisk=config.decimal("option-max-initial-risk-pct","0").movePointLeft(2);
        paperFreshAddons=config.flag("paper-fresh-addons","false");
        reversalReentryAfterStop=config.flag("reversal-reentry-after-stop","false");
        reversalIntradayWickPullback=config.flag("reversal-intraday-wick-pullback","false");
        reversalIntradayStart=LocalTime.parse(config.get("reversal-intraday-start","09:45"));
        freshCrossSeparationMinutes=config.number("fresh-cross-separation-minutes",3,0,60);
        reversalCrossSeparationMinutes=config.number("reversal-cross-separation-minutes",5,0,60);
        stockM1CrossoverConfirmation=config.flag("stock-m1-crossover-confirmation","false") && stockFilters;
        stockM1ReversalNoRetest=config.flag("stock-m1-reversal-no-retest","false") && stockM1CrossoverConfirmation;
        stockM1SwingWidth=config.number("stock-m1-swing-width",2,1,5);
        stockM1SwingLookback=config.number("stock-m1-swing-lookback",30,stockM1SwingWidth*4+1,100);
        if(reversalIntradayStart.isBefore(LocalTime.of(9,30)) || !reversalIntradayStart.isBefore(LocalTime.of(16,0))
                || reversalIntradayStart.getSecond()!=0 || reversalIntradayStart.getNano()!=0)
            throw new IllegalArgumentException("Invalid intraday Reversal start");
        if(optionMinBody.compareTo(BigDecimal.ONE)>0 || optionMaxInitialRisk.compareTo(BigDecimal.ONE)>0)
            throw new IllegalArgumentException("Invalid option confirmation or initial risk percentage");
        if(!Set.of("opening","sustained-st").contains(continuationMethod)
                || !Set.of("either","m3","m5","both").contains(continuationStAnchor))
            throw new IllegalArgumentException("Invalid Continuation confirmation method or ST anchor");
        continuationFrames=Arrays.stream(config.get("continuation-frames","3,5,15,30,60").split(",",-1))
                .map(String::trim).map(Integer::parseInt).distinct().sorted().toList();
        if(continuationFrames.stream().anyMatch(i->i<3 || 60%i!=0))
            throw new IllegalArgumentException("Continuation stock timeframes must divide 60 and be at least 3");
        if(continuationMethod.equals("sustained-st") && !continuationAnchorAgrees(continuationFrames))
            throw new IllegalArgumentException("Continuation timeframes must include the selected M3/M5 ST anchor");
        int majority=continuationFrames.size()/2+1;
        int agreement=config.number("continuation-min-agree",0,0,continuationFrames.size());
        if(agreement!=0 && agreement<majority) throw new IllegalArgumentException("Continuation requires a majority");
        continuationAgreement=agreement==0?majority:agreement;
        continuationStPeriod=config.number("continuation-st-period",7,1,50);
        continuationStFactor=config.decimal("continuation-st-factor","2");
        continuationStSlope=config.flag("continuation-st-slope","true");
        continuationMaxPullback=config.decimal("continuation-max-pullback-pct","30").movePointLeft(2);
        continuationAdx=config.number("continuation-min-stock-adx",-1,-1,100);
        if(continuationStFactor.signum()<=0 || continuationMaxPullback.compareTo(BigDecimal.ONE)>0)
            throw new IllegalArgumentException("Invalid continuation stock trend settings");
        requireNewFlipAfterLoss=config.flag("require-new-flip-after-loss","true");
        autoDistance=config.flag("auto-distance","false");
        freshStockStop=config.flag("fresh-stock-stop","true") && stockFilters;
        dailyTrades=config.number("daily-trade-limit",0,0,Integer.MAX_VALUE);
        lossStreak=config.number("max-consecutive-losses",0,0,Integer.MAX_VALUE);
        dailyLoss=config.decimal("daily-loss-limit","0");
        stopAfterTarget=config.flag("stop-after-target","false");
        sizeByRisk=config.flag("size-by-risk","false");
        depth=config.number("max-otm",2,0,20);
        itm=config.number("itm-strikes",0,0,com.trading.option.OptionContract.MAX_ITM_STRIKES); // in-the-money strikes scanned inside the at-the-money strike
        positions=config.number("max-positions",3,1,100);
        contracts=config.number("contracts",1,1,100);
        // Per-symbol position limit, e.g. "SPY=3,QQQ=2". Unlisted symbols allow 1; max-positions caps every value.
        var perSymbol=new LinkedHashMap<String,Integer>();
        for(String item:config.get("max-positions-per-symbol","").split(",",-1)) {
            if(item.isBlank()) continue;
            var parts=item.trim().split("=",-1);
            String root=parts[0].trim().toUpperCase(Locale.ROOT);
            if(parts.length!=2 || !root.matches("[A-Z]{1,6}") || !parts[1].trim().matches("[0-9]{1,3}")
                    || Integer.parseInt(parts[1].trim())<1 || perSymbol.containsKey(root))
                throw new IllegalArgumentException("Expected SYMBOL=count pairs for max-positions-per-symbol");
            perSymbol.put(root,Integer.parseInt(parts[1].trim()));
        }
        symbolLimits=Map.copyOf(perSymbol);
        addMinProfit=config.decimal("add-min-profit-pct","10").movePointLeft(2);
        if(addMinProfit.signum()<0 || addMinProfit.compareTo(BigDecimal.TEN)>0)
            throw new IllegalArgumentException("add-min-profit-pct must be 0 to 1000");
        holdMinutes=config.number("max-hold-minutes",30,1,390);
        quoteAge=config.number("max-quote-age-ms",5000,1,60000);
        active=config.number("min-active-bars",12,0,15);
        minVolume=config.number("min-volume-15m",100,0,Integer.MAX_VALUE);
        lastVolume=config.number("min-volume-1m",10,1,Integer.MAX_VALUE);
        volumeFilter=config.flag("volume-filter","true");
        paperExitMinutes=config.number("research-exit-minutes",1,1,209);
        orderSeconds=config.number("entry-timeout-seconds",60,1,60);
        // Rescans of the same bar while the stock or a strike is missing its latest minute. 0 disables.
        lateRetries=config.number("late-bar-retries",3,0,6);
        initial=config.decimal("initial-balance","1000");
        minPremium=config.decimal("min-premium","0.20");
        maxPremium=config.decimal("max-premium","2.00");
        target=config.decimal("target-pct","50").movePointLeft(2);
        buffer=config.decimal("stop-buffer-pct","5").movePointLeft(2);
        waitGap=config.decimal("max-entry-gap-pct","20").movePointLeft(2);
        skipGap=config.decimal("skip-gap-pct","25").movePointLeft(2);
        relativeVolume=config.decimal("min-relative-volume","1");
        steps=parseSteps(config.get("protection-steps","20/0,30/10,40/20"));
        if(start.isBefore(LocalTime.of(9,30)) || start.getSecond()!=0 || start.getNano()!=0
                || initial.signum()==0 || minPremium.signum()==0 || maxPremium.compareTo(minPremium)<0
                || target.signum()==0 || buffer.compareTo(BigDecimal.ONE)>=0
                || waitGap.compareTo(skipGap)>0 || skipGap.compareTo(BigDecimal.ONE)>0)
            throw new IllegalArgumentException("Invalid option time, price or risk limits");
    }

    boolean continuationAnchorAgrees(List<Integer> frames) {
        return switch(continuationStAnchor) {
            case "m3" -> frames.contains(3);
            case "m5" -> frames.contains(5);
            case "both" -> frames.contains(3) && frames.contains(5);
            default -> frames.contains(3) || frames.contains(5);
        };
    }

    private static List<Step> parseSteps(String value) {
        if(value.equalsIgnoreCase("OFF")) return List.of();
        var result=new ArrayList<Step>();
        // Floors are percentages of the fill and may start below entry, e.g. 10/-10 raises a -20% stop to -10%.
        int last=0,floor=-100;
        for(String item:value.split(",",-1)) {
            var parts=item.trim().split("/",-1);
            if(parts.length!=2) throw new IllegalArgumentException("Expected gain/lock");
            int gain=Integer.parseInt(parts[0]),lock=Integer.parseInt(parts[1]);
            if(gain<=last || lock<=floor || lock>=gain || gain>100000)
                throw new IllegalArgumentException("Invalid protection steps");
            result.add(new Step(gain,lock));
            last=gain;
            floor=lock;
        }
        Collections.reverse(result);
        return List.copyOf(result);
    }

    private record Settings(Function<String,String> lookup) {
        String get(String name,String fallback) {
            return Objects.requireNonNullElse(lookup.apply(name),fallback).trim();
        }
        boolean flag(String name,String fallback) {
            return switch(get(name,fallback).toLowerCase(Locale.ROOT)) {
                case "true" -> true;
                case "false" -> false;
                default -> throw new IllegalArgumentException(name);
            };
        }
        int number(String name,int fallback,int min,int max) {
            int n=Integer.parseInt(get(name,Integer.toString(fallback)));
            if(n<min || n>max) throw new IllegalArgumentException(name);
            return n;
        }
        BigDecimal decimal(String name,String fallback) {
            String value=get(name,fallback);
            if(!value.matches("[0-9]{1,9}([.][0-9]{1,2})?")) throw new IllegalArgumentException(name);
            return new BigDecimal(value);
        }
        List<String> list(String name,String fallback,boolean optional) {
            var value=get(name,fallback);
            if(optional && value.isEmpty()) return List.of();
            boolean strategies=name.equals("setups");
            return Arrays.stream(value.split(",",-1)).map(String::trim)
                    .map(s->strategies?s.toLowerCase(Locale.ROOT):s.toUpperCase(Locale.ROOT))
                    .peek(s->{
                        if(!s.matches(strategies?"fresh|reversal|continuation|wick|orb":"[A-Z]{1,6}"))
                            throw new IllegalArgumentException(name);
                    }).distinct().toList();
        }
    }
}
