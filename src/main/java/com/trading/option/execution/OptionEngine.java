package com.trading.option.execution;

import com.trading.indicator.EmaCalculator;
import com.trading.indicator.SupertrendCalculator;
import com.trading.model.Candle;
import com.trading.option.execution.OptionBroker.Ticket;
import java.io.IOException;
import java.math.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** Strategy and portfolio policy. Adapters provide bars, authorization and fills only. */
abstract class OptionEngine {
    record Rules(LocalTime roll, LocalTime end, LocalTime exit, BigDecimal goal, BigDecimal maxDrawdown, OptionLimits limits) {
        static final Rules DEFAULT=parse("14:30","15:45","15:50","250");
        static Rules parse(String roll,String end,String exit,String goal) {
            return parse(roll,end,exit,goal,"100");
        }
        static Rules parse(String roll,String end,String exit,String goal,String maxDrawdown) {
            return new Rules(LocalTime.parse(roll),LocalTime.parse(end),LocalTime.parse(exit),
                    new BigDecimal(goal),new BigDecimal(maxDrawdown),OptionLimits.DEFAULT);
        }
        static Rules from(java.util.function.Function<String,String> lookup) {
            var defaults=DEFAULT;
            java.util.function.BiFunction<String,Object,String> read=(key,value)->
                    java.util.Objects.requireNonNullElse(lookup.apply(key),value.toString());
            return new Rules(LocalTime.parse(read.apply("roll-time",defaults.roll)),
                    LocalTime.parse(read.apply("entry-end",defaults.end)),
                    LocalTime.parse(read.apply("exit-time",defaults.exit)),
                    new BigDecimal(read.apply("daily-profit-goal",defaults.goal)),
                    new BigDecimal(read.apply("daily-max-drawdown",defaults.maxDrawdown)),new OptionLimits(lookup));
        }
        Rules {
            if (roll.isBefore(LocalTime.of(9,30)) || !limits.start.isBefore(end) || !roll.isBefore(end) || !end.isBefore(exit) || !exit.isBefore(LocalTime.of(16,0))
                    || maxDrawdown.signum()<=0 || maxDrawdown.stripTrailingZeros().scale()>2
                    || goal.signum()<=0 || goal.stripTrailingZeros().scale()>2)
                throw new IllegalArgumentException("Invalid options schedule or daily risk settings");
        }
        LocalTime adjust(LocalTime time,LocalTime close) {
            return time.minusMinutes(ChronoUnit.MINUTES.between(close,LocalTime.of(16,0)));
        }
        boolean expired(LocalDate expiry,Instant instant,LocalTime close) {
            var et=instant.atZone(ZoneId.of("America/New_York"));
            return expiry.isBefore(et.toLocalDate()) || (expiry.equals(et.toLocalDate())
                    && !et.toLocalTime().isBefore(adjust(roll,close)));
        }
    }
    volatile Rules rules=Rules.DEFAULT;
    boolean ema20Entry; // Default buy limit is the signal close.
    final Clock clock;
    final OptionMarketData market;
    OptionEngine(Clock clock,OptionMarketData market) {
        this.clock=clock.withZone(ZoneId.of("America/New_York"));
        this.market=market;
    }
    List<Candle> data(String symbol) { return market.bars(symbol); }
    final boolean unrestricted() { return paperUniverse() && !rules.limits().paperGuardrails; }
    boolean paperUniverse() { return false; }
    List<String> chain(String root, LocalDate expiry) { return market.chain(root,expiry); }
    private final Map<String,List<String>> chains=new HashMap<>();
    final void clearChains() { chains.clear(); contexts.clear(); continuationChecks.clear(); }
    private List<String> symbols(String root, LocalDate date) {
        return chains.computeIfAbsent(root+":"+date,k->chain(root,date));
    }
    boolean listed(String root, LocalDate day) { return day.equals(market.expiry(root,day)); }
    // Only an offline simulator supplies this. Never override broker expiry selection.
    LocalDate replayExpiry() { return null; }
    OptionPlan replayPlan(OptionPlan plan) { return plan; }
    final LocalDate selectedExpiry(String root, LocalDate day) {
        if(paperUniverse() && replayExpiry()!=null) {
            var pinned=replayExpiry();
            return !pinned.isBefore(day) && listed(root,pinned)?pinned:null;
        }
        if(!unrestricted() && rules.expired(day,clock.instant(),closeTime())) {
            var next=nextListed(root,day.plusDays(1));
            return next!=null && next.isAfter(day) ? next : null;
        }
        if(listed(root,day)) return day;
        if(rules.limits().nextDay.contains(root) && listed(root,day.plusDays(1)))
            return day.plusDays(1);
        return null;
    }
    LocalDate nextListed(String root, LocalDate from) { return market.expiry(root,from); }
    boolean regular(Instant time) {
        var z=time.atZone(clock.getZone());
        return tradingDay(z.toLocalDate()) && !z.toLocalTime().isBefore(LocalTime.of(9,30))
                && z.toLocalTime().isBefore(exchangeClose(z.toLocalDate()));
    }
    abstract void authorize(OptionPlan plan,int contracts);
    /** Live buying power for ticket sizing. Paper leaves this unset and uses strategy cash. */
    BigDecimal entryFunds() { return null; }
    abstract void arm(boolean entry);
    abstract boolean stopped();
    abstract LocalTime closeTime();
    // Published US equity calendar https://www.nyse.com/trade/hours-calendars
    private static final Set<LocalDate> HOLIDAYS=Set.of(
            "2026-01-01","2026-01-19","2026-02-16","2026-04-03","2026-05-25",
            "2026-06-19","2026-07-03","2026-09-07","2026-11-26","2026-12-25",
            "2027-01-01","2027-01-18","2027-02-15","2027-03-26","2027-05-31",
            "2027-06-18","2027-07-05","2027-09-06","2027-11-25","2027-12-24",
            "2028-01-17","2028-02-21","2028-04-14","2028-05-29","2028-06-19",
            "2028-07-04","2028-09-04","2028-11-23","2028-12-25"
    ).stream().map(LocalDate::parse).collect(java.util.stream.Collectors.toUnmodifiableSet());
    static boolean tradingDay(LocalDate day) {
        return day.getDayOfWeek().getValue()<=5 && !HOLIDAYS.contains(day);
    }
    static LocalTime exchangeClose(LocalDate day) {
        return switch(day.toString()) {
            case "2026-11-27","2026-12-24","2027-11-26","2028-07-03","2028-11-24" -> LocalTime.of(13,0);
            default -> LocalTime.of(16,0);
        };
    }
    static void require(boolean ok) {
        if (!ok) throw new IllegalStateException("Option execution check failed");
    }
    private int stockDirection(List<Candle> stock) {
        return OptionSignals.eligibleSide(stock,new HashMap<>());
    }
    final Map<String,List<Candle>> cache=new HashMap<>();
    private final Map<String,StockContext> contexts=new HashMap<>();
    private StockContext context(List<Candle> stock,OptionLimits limits) {
        var root=stock.get(0).ticker();
        return contexts.computeIfAbsent(root+(limits==rules.limits().call?"C":"P"),unused->{
            var quarters=limits.frames.stream().anyMatch(i->i%15==0)
                    ?cache.computeIfAbsent(root+":M15",k->quarterHours(root)):List.<Candle>of();
            return new StockContext(stock,quarters,limits);
        });
    }

    private final Map<String,ContinuationStockFilter.Result> continuationChecks=new HashMap<>();

    private ContinuationStockFilter.Result continuationCheck(List<Candle> stock,OptionLimits limits,int direction) {
        String root=stock.get(0).ticker();
        return continuationChecks.computeIfAbsent(root+(direction>0?"C":"P"),unused->{
            List<Candle> quarters=List.of();
            if(limits.continuationFrames.stream().anyMatch(i->i%15==0)) {
                try { quarters=Objects.requireNonNullElse(cache.computeIfAbsent(root+":M15",k->quarterHours(root)),List.of()); }
                catch(RuntimeException missing) { /* Unavailable frames cannot vote. */ }
            }
            return ContinuationStockFilter.check(stock,quarters,limits,direction);
        });
    }

    private List<Candle> bars(String symbol) {
        return cache.computeIfAbsent(symbol,this::data);
    }
    final LocalTime flattenAt() {
        // Leave one poll to settle the last completed minute before the market closes.
        return unrestricted() ? closeTime().minusMinutes(rules.limits().paperExitMinutes) : rules.adjust(rules.exit(),closeTime());
    }
    final boolean window() {
        var time=LocalTime.now(clock);
        return !time.isBefore(rules.limits().start) && time.isBefore(unrestricted() ? flattenAt() : rules.adjust(rules.end(),closeTime()));
    }
    static boolean expiredEntryWindow(LocalDate expiry, Instant instant) {
        return Rules.DEFAULT.expired(expiry,instant,LocalTime.of(16,0));
    }
    private boolean expired(LocalDate expiry) {
        return unrestricted() ? expiry.isBefore(LocalDate.now(clock)) : rules.expired(expiry,clock.instant(),closeTime());
    }

    final Instant lastBar() {
        return clock.instant().truncatedTo(ChronoUnit.MINUTES).minusSeconds(60);
    }

    private List<Candle> completed(List<Candle> bars, Instant last, int minimum) {
        var series = bars.stream().filter(b -> !b.timestamp().isAfter(last)).toList();
        require(series.size() >= minimum && last.equals(series.get(series.size()-1).timestamp()));
        for (int i=1; i<series.size(); i++)
            require(series.get(i).timestamp().isAfter(series.get(i-1).timestamp()));
        return series;
    }

    final BigDecimal breakoutLine(String symbol, Instant last) {
        var bars = completed(bars(symbol), last, 61);
        var points = OptionSignals.supertrend(bars,rules.limits().contract(symbol));
        var current = points.get(points.size()-1);
        var previous = points.get(points.size()-2);
        if (!(current.direction() == SupertrendCalculator.Direction.UP
                && previous.direction() == SupertrendCalculator.Direction.UP
                && current.supertrend().compareTo(previous.supertrend()) > 0
                && previous.candle().timestamp().equals(last.minusSeconds(60))
                && current.candle().volume() > 0)) return null;
        return current.supertrend();
    }

    /** True when the entry Supertrend is DOWN on any completed bar that closed after the fill. */
    static boolean trendBroken(List<Candle> bars,Instant last,long opened,OptionLimits limits) {
        var completed=bars.stream().filter(c->!c.timestamp().isAfter(last)).toList();
        if(completed.isEmpty()) return false;
        var points=OptionSignals.supertrend(completed,limits);
        for(int i=points.size()-1;i>=0;i--) {
            var point=points.get(i);
            if(point.candle().timestamp().getEpochSecond()+60<=opened) break;
            if(point.direction()==SupertrendCalculator.Direction.DOWN) return true;
        }
        return false;
    }
    static BigDecimal protectedPrice(BigDecimal fill, BigDecimal high, BigDecimal base) {
        return protectedPrice(fill,high,base,OptionLimits.DEFAULT);
    }

    static BigDecimal protectedPrice(BigDecimal fill, BigDecimal high, BigDecimal base, OptionLimits limits) {
        for(var step:limits.steps) {
            if(high.compareTo(fill.multiply(BigDecimal.valueOf(100+step.gain(),2)))>=0)
                return base.max(fill.multiply(BigDecimal.valueOf(100+step.lock(),2)).setScale(2,RoundingMode.CEILING));
        }
        return base;
    }

    final BigDecimal nextStop(OptionLedger.Position p,Instant last) {
        var symbol=p.active.plan().symbol();
        var limits=rules.limits().contract(symbol);
        var line=OptionSignals.stopLine(completed(bars(symbol),last,61),limits);
        var base=line==null?p.stop:p.stop.max(OptionPlan.protectiveStop(line,limits));
        if(p.fill==null || p.opened==0) return base;
        // Paper confirms the prior minute's fill at the following poll.
        long first=p.simulated.isEmpty() ? (p.opened+59)/60*60 : p.opened/60*60;
        var high=bars(symbol).stream().filter(c->c.timestamp().getEpochSecond()>=first
                && !c.timestamp().isAfter(last) && regular(c.timestamp()) && c.volume()>0)
                .map(Candle::high).max(BigDecimal::compareTo).orElse(BigDecimal.ZERO);
        return protectedPrice(p.fill,high,base,limits);
    }

    synchronized OptionPlan preview(String symbol, BigDecimal limit) {
        cache.clear(); clearChains();
        return plan(symbol,limit,"",null);
    }

    static void checkDistance(OptionPlan plan, String key, OptionLedger.State state, Candle optionBar) {
        checkDistance(plan,key,state,optionBar,OptionLimits.DEFAULT);
    }

    static void checkDistance(OptionPlan plan,String key,OptionLedger.State state,Candle optionBar,OptionLimits limits) {
        for(String setup:List.of("fresh","reversal","continuation","wick","plain"))
            if(!limits.autoDistance && key.startsWith(plan.symbol()+"-"+setup+"-")) return;
        var limit=plan.limit();
        var gap=limit.subtract(plan.stop());
        if (gap.compareTo(limit.multiply(limits.skipGap))>0
                || (state!=null && state.skippedEntries.contains(key))) {
            if(state!=null) state.skippedEntries.add(key);
            throw new IllegalArgumentException("Skip this signal: initial stop distance exceeded "+limits.skipGap.movePointRight(2)+"%");
        }
        if (gap.compareTo(limit.multiply(limits.waitGap))>0) {
            if(state!=null) state.waitingPremiums.putIfAbsent(key,limit);
            throw new IllegalArgumentException("Wait for a pullback to "+limits.waitGap.movePointRight(2)+"% stop distance or less");
        }
        // Only reconsider on an independently qualifying bar, never park an order.
        if(state!=null && state.waitingPremiums.containsKey(key)) {
            if(limit.compareTo(state.waitingPremiums.get(key))>=0)
                throw new IllegalArgumentException("Waiting for a lower entry premium");
            if(optionBar==null || !plan.symbol().equals(optionBar.ticker())
                    || optionBar.close().compareTo(optionBar.open())<=0)
                throw new IllegalArgumentException("Waiting for a completed green M1 option candle");
        }
    }

    List<Candle> quarterHours(String root) { return market.stockQuarterHours(root); }

    private OptionSignals.StockTrend trend(String root,Instant last) {
        return OptionSignals.stockTrend(root,cache.computeIfAbsent(root+":M15",k->quarterHours(root)),last);
    }

    private static Candle flipReference(List<Candle> stock,String symbol,String key,Instant last,int freshMinutes) {
        var flip=Instant.parse(key.substring((symbol+"-fresh-").length()));
        require(flip.isBefore(last) && !flip.isBefore(last.minusSeconds(freshMinutes*60L)));
        return stock.stream().filter(b->b.timestamp().equals(flip)).findFirst()
                .orElseThrow(()->new IllegalArgumentException("Missing stock minute at option flip"));
    }

    static String stockPlayBlock(OptionLimits limits,int direction,StockContext.Opening opening,StockContext.Opening fade) {
        boolean breakout=opening!=null && opening.keyFor(direction)!=null;
        boolean reversed=fade!=null && fade.keyFor(direction)!=null;
        if(limits.rangeGate && limits.orbFade) return breakout || reversed?null:"Stock ORB not confirmed";
        if(limits.rangeGate && !breakout) return "Stock ORB not confirmed";
        if(limits.orbFade && !reversed) return "Stock ORB fade not confirmed";
        return null;
    }
    static String stockPlayPrefix(OptionLimits limits,int direction,StockContext.Opening opening,StockContext.Opening fade) {
        if(fadeStockPlay(limits,direction,opening,fade))
            return "Stock ORB fade confirmed · ";
        return limits.rangeGate?"Stock ORB confirmed · ":"";
    }
    static boolean fadeStockPlay(OptionLimits limits,int direction,StockContext.Opening opening,StockContext.Opening fade) {
        return limits.orbFade && fade!=null && fade.keyFor(direction)!=null
                && !(limits.rangeGate && opening!=null && opening.keyFor(direction)!=null);
    }
    static int stockStMinutesFor(OptionLimits limits,int direction,StockContext.Opening opening,StockContext.Opening fade) {
        if(fadeStockPlay(limits,direction,opening,fade)) return limits.orbFadeStMinutes;
        if(limits.rangeGate && opening!=null && opening.keyFor(direction)!=null) return limits.orbStMinutes;
        return limits.stockStMinutes;
    }

    private OptionPlan plan(String symbol, BigDecimal limit, String key, OptionLedger.State state) {
        var today=LocalDate.now(clock);
        boolean laterReplay=paperUniverse() && replayExpiry()!=null && replayExpiry().isAfter(today);
        var c = OptionPlan.contract(symbol,today,paperUniverse(),expired(today) || laterReplay,rules.limits());
        var last = lastBar();
        if (expired(c.expiry()))
            throw new IllegalArgumentException("Same-day entry window closed");
        require(c.expiry().equals(selectedExpiry(c.underlying(),LocalDate.now(clock))));
        var limits=rules.limits().contract(symbol);
        if(!limits.enabled()) throw new IllegalArgumentException("Direction disabled");
        if(key.startsWith(symbol+"-orb-")) throw new IllegalArgumentException("ORB requires an option setup");
        var stock=completed(bars(c.underlying()),last,limits.stockEma?600:1);
        if(stock.get(stock.size()-1).close().signum()<=0) throw new IllegalArgumentException("Invalid spot");
        int direction=c.type()==com.trading.option.OptionContract.Type.CALL ? 1 : -1;
        var opening=limits.rangeGate?StockContext.opening(stock,limits):null;
        var fade=limits.orbFade?StockContext.fade(stock,limits,direction):null;
        String stockPlay=stockPlayBlock(limits,direction,opening,fade);
        if(stockPlay!=null) throw new IllegalArgumentException(stockPlay);
        if(limits.stockStDirection) {
            int stockSt=StockContext.stDirection(stock,stockStMinutesFor(limits,direction,opening,fade));
            if(stockSt==0) throw new IllegalArgumentException("Stock ST unavailable");
            if(stockSt!=direction) throw new IllegalArgumentException("Stock ST direction");
        }
        if(limits.continuationStockGate && key.startsWith(symbol+"-continuation-")) {
            var result=continuationCheck(stock,limits,direction);
            if(!result.accepted()) throw new IllegalArgumentException(result.reason());
        }
        if(limits.levels && !context(stock,limits).permits(direction,limits.rangeGate || key.contains("-continuation-"),
                opening==null?null:opening.boundary(),limits.rewardRisk))
            throw new IllegalArgumentException("Underlying ST confirmation or room insufficient");
        var closes=stock.stream().map(Candle::close).toList();
        if(limits.stockFilters && key.startsWith(symbol+"-fresh-")) {
            var ref=flipReference(stock,symbol,key,last,limits.freshCrossSeparationMinutes);
            require(ref.ticker().equals(c.underlying()) && ref.volume()>0
                    && ref.low().signum()>0 && ref.high().compareTo(ref.low())>=0);
        }
        boolean wick=key.startsWith(symbol+"-wick-");
        if(wick) {
            var rejection=OptionSignals.rejection(stock);
            require(rejection!=null && key.equals(symbol+"-wick-"+rejection));
        } else if (!key.isEmpty() && !key.startsWith("manual-")) {
            int side=c.type()==com.trading.option.OptionContract.Type.CALL ? 1 : -1;
            if(limits.stockBreak && stockDirection(stock)!=side)
                throw new IllegalArgumentException("Stock EMA600 breakout needs M15 and M5 confirmation");
            if(limits.stockTrend && trend(c.underlying(),last).direction()!=side)
                throw new IllegalArgumentException("Underlying M15 EMA9/20 direction does not confirm this setup");
        }
        var breakout=breakoutLine(symbol,last);
        if(breakout==null || limit==null || limit.compareTo(breakout)<=0)
            throw new IllegalArgumentException("Option Supertrend breakout unavailable for "+symbol);
        var optionBars=completed(bars(symbol),last,61);
        var line=OptionSignals.stopLine(optionBars,limits);
        if(line==null) throw new IllegalArgumentException("Missing Supertrend stop for "+symbol);
        var proposed=OptionPlan.create(c,limit,line,closes.get(closes.size()-1),
                limits.stockEma?EmaCalculator.calculate(closes,600):null,wick,symbols(c.underlying(),c.expiry()),unrestricted(),limits);
        boolean freshOrReversal=key.startsWith(symbol+"-fresh-") || key.startsWith(symbol+"-reversal-");
        if(limits.optionFlipStop && freshOrReversal) {
            var points=OptionSignals.supertrend(optionBars,limits);
            var flip=points.stream().filter(SupertrendCalculator.Point::flip).reduce((earlier,later)->later)
                    .orElseThrow(()->new IllegalArgumentException("Missing option Supertrend flip candle"));
            proposed=proposed.withFlipStop(flip.candle().low(),limits.optionMaxInitialRisk);
        }
        if(paperUniverse() && market==null) proposed=replayPlan(proposed);
        if(!unrestricted()) checkDistance(proposed,key,state,optionBars.get(optionBars.size()-1),limits);
        return proposed;
    }

    final Ticket enter(OptionBroker broker, OptionLedger book, String symbol, BigDecimal limit,
                         String signal, Instant last) throws IOException {
        require(!paperUniverse() || broker instanceof PaperOptionBroker);
        arm(true);
        book.state.configure(rules,closeTime());
        require(!book.state.entriesHalted() && last.equals(lastBar()));
        var plan=plan(symbol,limit,signal,book.state);
        var funds=entryFunds();
        int contracts=book.state.entryContracts(plan,funds);
        require(contracts>=1);
        authorize(plan,contracts);
        if(!(broker.supportsIndependentAddons() && book.state.canAdd(symbol,signal)))
            broker.checkExposure(com.trading.option.OptionContract.parse(symbol));
        else broker.checkAddonExposure(com.trading.option.OptionContract.parse(symbol),book.state.openSymbols());
        var ticket=Ticket.newTicket(plan,contracts);
        require(book.state.fitsEntry(ticket,funds));
        arm(true);
        require(last.equals(lastBar()));
        var expiry=com.trading.option.OptionContract.parse(symbol).expiry();
        require(!expired(expiry));
        String root=OptionLedger.root(ticket);
        var reference=rules.limits().contract(symbol).freshStockStop && signal.startsWith(symbol+"-fresh-")
                ? flipReference(bars(root),symbol,signal,last,rules.limits().contract(symbol).freshCrossSeparationMinutes) : null;
        var position=book.state.reserve(ticket,signal,clock.instant().getEpochSecond());
        if(reference!=null) setStockStop(position,reference);
        book.save();
        try {
            arm(true);
            require(last.equals(lastBar()) && !expired(expiry));
        } catch (RuntimeException beforeSubmission) {
            // Only release a reservation when the broker has never been called.
            book.state.release(position,true);
            book.save();
            throw beforeSubmission;
        }
        broker.place(ticket);
        return ticket;
    }

    static boolean eligibleFlip(OptionLedger.State state,OptionSignals.Signal signal) {
        for(var trade:state.trades) {
            if(!signal.symbol().equals(trade.ticket().plan().symbol())
                    || signal.flip().getEpochSecond()>trade.closed()) continue;
            if("stop".equals(trade.reason()) && !newReversalAfterStop(state,signal,trade)) return false;
            if("stock stop".equals(trade.reason())) {
                // Only an independent Reversal bar wholly after the confirmed exit can reuse the flip.
                if(!trade.signal().startsWith(signal.symbol()+"-fresh-")
                        || !signal.key().startsWith(signal.symbol()+"-reversal-")
                        || signal.bar().getEpochSecond()<=trade.closed()) return false;
            }
        }
        return !signal.key().contains("-fresh-")
                || !state.alerted.contains(signal.symbol()+"-reversal-"+signal.flip());
    }

    private static boolean newReversalAfterStop(OptionLedger.State state,OptionSignals.Signal signal,OptionLedger.Trade prior) {
        // Reversal must use a fresh, independently confirmed pullback after exit.
        return state.limits().contract(signal.symbol()).reversalReentryAfterStop
                && signal.key().startsWith(signal.symbol()+"-reversal-")
                && signal.reversalPullback()!=null && signal.reversalPullback().getEpochSecond()>prior.closed();
    }

    static OptionSignals.Signal reversalAfterStop(OptionLedger.State state,OptionSignals.Signal signal) {
        if(!state.limits().contract(signal.symbol()).reversalReentryAfterStop
                || !signal.key().startsWith(signal.symbol()+"-reversal-")) return signal;
        var prior=state.trades.stream().filter(t->t.ticket().plan().symbol().equals(signal.symbol())
                        && "stop".equals(t.reason()) && signal.flip().getEpochSecond()<=t.closed())
                .max(Comparator.comparingLong(OptionLedger.Trade::closed)).orElse(null);
        if(prior==null || !newReversalAfterStop(state,signal,prior)) return signal;
        return new OptionSignals.Signal(signal.symbol(),signal.key()+"-after-stop-"+prior.closed(),
                signal.premium(),signal.volume(),signal.bar(),signal.flip(),signal.reversalPullback());
    }

    static OptionSignals.Signal reentry(OptionLedger.State state,OptionSignals.Signal signal,
                                         StockContext context,int side) {
        boolean reversal=signal.key().contains("-reversal-");
        if(!reversal && !signal.key().contains("-continuation-")) return signal;
        long event=context.event(side,reversal);
        if(event==0 || state.trades.stream().noneMatch(t->t.signal().equals(signal.key()) && t.closed()<event))
            return signal;
        return new OptionSignals.Signal(signal.symbol(),signal.key()+"-st-"+event,signal.premium(),
                signal.volume(),signal.bar(),signal.flip(),signal.reversalPullback());
    }

    boolean includeSetup(OptionSignals.Signal signal) { return true; }

    volatile Map<String,String> lastScan=Map.of();
    // Same-bar rescans. The broker can publish a just-closed minute seconds after the first scan.
    // Only signals not seen earlier for this bar are acted on, so a rescan never repeats an entry.
    private static final int LATE_RETRY_UNTIL_SECOND=45, LATE_RETRY_SPACING_SECONDS=10;
    private long lateBar, lateAt;
    private int lateTries, lateMissing, lateGaps;
    private boolean lateRescan;
    private final Set<String> lateKeys=new HashSet<>();
    private List<OptionSignals.Signal> scan(Instant last, OptionLedger.State state) {
        var signals=new ArrayList<OptionSignals.Signal>();
        int before=state.gaps, shortHistory=0, missingMinute=0, late=0;
        var day=LocalDate.now(clock);
        var diagnostics=new LinkedHashMap<String,String>();
        diagnostics.put("bar",last.atZone(clock.getZone()).toLocalDateTime().toString());
        for(String etf:rules.limits().symbols) {
            for(int direction:new int[]{-1,1}) {
                String label=etf+(direction>0?" CALL":" PUT");
                var limits=rules.limits().side(direction);
                if(!limits.enabled()){diagnostics.put(label,"Disabled");continue;}
                try {
                    var expiry=selectedExpiry(etf,day);
                    if(expiry==null || expired(expiry)) {diagnostics.put(label,"Expiry unavailable");continue;}
                    if(bars(etf).stream().noneMatch(c->last.equals(c.timestamp()))) late++;
                    var stock=completed(bars(etf),last,limits.stockEma?600:1);
                    var spot=stock.get(stock.size()-1).close();
                    require(spot.signum()>0);
                    var opening=limits.rangeGate?StockContext.opening(stock,limits):null;
                    var fade=limits.orbFade?StockContext.fade(stock,limits,direction):null;
                    String stockPlay=stockPlayBlock(limits,direction,opening,fade);
                    if(stockPlay!=null) {diagnostics.put(label,stockPlay);continue;}
                    if(limits.stockStDirection) {
                        int stockSt=StockContext.stDirection(stock,stockStMinutesFor(limits,direction,opening,fade));
                        if(stockSt==0) {diagnostics.put(label,"Stock ST unavailable");continue;}
                        if(stockSt!=direction) {diagnostics.put(label,"Stock ST direction");continue;}
                    }
                    BigDecimal stockAdx=null;
                    boolean adxChecked=false;
                    var rejection=limits.setups.contains("wick") ? OptionSignals.rejection(stock) : null;
                    if(rejection==null && limits.stockEma && direction!=spot.compareTo(EmaCalculator.calculate(stock.stream().map(Candle::close).toList(),600))){
                        diagnostics.put(label,"EMA600 side");continue;
                    }
                    var type=direction>0 ? com.trading.option.OptionContract.Type.CALL : com.trading.option.OptionContract.Type.PUT;
                    var wick=direction<0 ? rejection : null;
                    if(wick==null && limits.stockBreak && stockDirection(stock)!=direction){
                        diagnostics.put(label,"EMA600 break unconfirmed");continue;
                    }
                    if(wick==null && limits.stockTrend && trend(etf,last).direction()!=direction){
                        diagnostics.put(label,"M15 trend");continue;
                    }
                    var stockCrossover=limits.stockM1CrossoverConfirmation?StockContext.m1Crossover(stock,limits,direction):null;
                    var reasons=new LinkedHashMap<String,Integer>();
                    java.util.function.Consumer<String> reject=reason->reasons.merge(reason,1,Integer::sum);
                    var nearby=com.trading.option.OptionContract.nearby(symbols(etf,expiry),etf,expiry,type,spot,limits.depth,limits.itm);
                    if (nearby.isEmpty()) state.gaps++;
                    if(market!=null) {
                        var wanted=nearby.stream().map(com.trading.option.OptionContract::occSymbol)
                                .filter(symbol->!cache.containsKey(symbol)).toList();
                        if(lateRescan) market.prefetchLate(wanted,last); else market.prefetch(wanted,last);
                    }
                    for (var contract : nearby) {
                        String symbol=contract.occSymbol();
                        List<Candle> raw;
                        try { raw=bars(symbol); }
                        catch(RuntimeException unavailable) { reject.accept("Unavailable");state.gaps++; continue; }
                        if (raw.size()<61 || raw.stream().noneMatch(c->last.equals(c.timestamp()))) {
                            reject.accept("Incomplete history");
                            if(raw.size()<61) shortHistory++;
                            else {
                                missingMinute++;
                                if(raw.stream().anyMatch(c->last.minusSeconds(60).equals(c.timestamp()))) late++;
                            }
                            state.gaps++;
                            continue;
                        }
                        OptionSignals.Signal signal;
                        try {
                            var bars=completed(raw,last,61);
                            signal=OptionSignals.evaluate(symbol,bars,wick,ema20Entry,limits,
                                    limits.levels && context(stock,limits).rejected(direction,last.getEpochSecond()),stockCrossover,reject);
                            if(signal==null || !includeSetup(signal)) continue;
                            if(limits.continuationStockGate && signal.key().startsWith(symbol+"-continuation-")) {
                                var result=continuationCheck(stock,limits,direction);
                                if(!result.accepted()) {reject.accept(result.reason());continue;}
                            }
                            if(limits.levels) signal=reentry(state,signal,context(stock,limits),direction);
                            if(OptionSignals.stopLine(bars,limits)==null) {
                                reject.accept("Missing stop");
                                state.missingStopLines++;
                                continue;
                            }
                        } catch (RuntimeException invalid) {
                            reject.accept("Invalid data");
                            // Bad candles for one strike must not suppress the remaining strikes.
                            state.gaps++;
                            continue;
                        }
                        signal=reversalAfterStop(state,signal);
                        if (!eligibleFlip(state,signal) || !OptionPlan.validPremium(signal.premium(),unrestricted(),limits)) {reject.accept("Flip or premium");continue;}
                        if (limits.requireNewFlipAfterLoss && !EntryGuardrails.canReenter(state.trades,signal)) {reject.accept("New flip required");continue;}
                        int minAdx=limits.adxFor(signal.key(),symbol);
                        if (wick==null && minAdx>0) {
                            if(!adxChecked){stockAdx=EntryGuardrails.stockAdx(stock,last);adxChecked=true;}
                            if (stockAdx==null) {
                                reject.accept("ADX unavailable");
                                state.gaps++;
                                if(limits.continuationAdx<0) break;
                                continue;
                            }
                            if (stockAdx.compareTo(BigDecimal.valueOf(minAdx))<0) {
                                reject.accept("Low ADX");
                                if(limits.continuationAdx<0) break;
                                continue;
                            }
                        }
                        reject.accept("Signal candidate");
                        signals.add(signal);
                    }
                    String detail=reasons.isEmpty()?"No eligible contracts":String.join(" · ",reasons.entrySet().stream().map(e->e.getKey()+" ×"+e.getValue()).toList());
                    diagnostics.put(label,stockPlayPrefix(limits,direction,opening,fade)+detail);
                } catch(RuntimeException unavailable) { diagnostics.put(label,"Data unavailable");state.gaps++; }
            }
        }
        lateMissing=late;
        lastScan=Map.copyOf(diagnostics);
        if(market!=null) System.getLogger(OptionEngine.class.getName()).log(System.Logger.Level.INFO,
                "Options scan finished bar={0} scan={1} gaps={2} shortOptionHistory={3} missingOptionMinute={4}",
                last,state.checks,state.gaps-before,shortHistory,missingMinute);
        signals.sort(Comparator.comparingLong(OptionSignals.Signal::volume).reversed()
                .thenComparing(OptionSignals.Signal::symbol));
        return signals;
    }


    // Do not overwrite completed candles or change the indicator-based stop calculation.
    final void sampleRiskQuotes(OptionLedger.State s) {
        if(paperUniverse() || s.drawdownHalt) return;
        var held=s.positions.values().stream().filter(p->p.fill!=null && !p.flatten).toList();
        if(held.isEmpty()) return;
        try {
            var names=held.stream().map(p->p.active.plan().symbol()).toList();
            var quotes=new ArrayList<OptionMarketData.Quote>();
            for(int i=0;i<names.size();i+=3)
                quotes.addAll(market.quotes(names.subList(i,Math.min(i+3,names.size()))));
            long now=clock.millis();
            for(var p:held) for(var q:quotes) {
                if(!p.active.plan().symbol().equals(q.symbol()) || q.price().signum()<=0
                        || q.millis()<=p.riskQuoteMillis || q.millis()<p.submitted*1000
                        || q.millis()>now || now-q.millis()>rules.limits().quoteAge) continue;
                p.riskQuote=q.price();
                p.riskQuoteMillis=q.millis();
            }
        } catch(RuntimeException missing) {
            // Completed marks remain available when the snapshot service fails.
            s.gaps++;
        }
    }

    final void enforceDrawdown(OptionLedger book,OptionBroker broker,boolean liquidation) throws IOException {
        var s=book.state;
        s.markEquity();
        book.save(); // Persist the latch before requesting any broker changes.
        if(!s.drawdownHalt || !liquidation) return;
        RuntimeException failure=null;
        for(var p:List.copyOf(s.positions.values())) {
            if(p.flatten) continue; // Existing exit is already supervised by the regular cycle.
            try {
                new OptionLifecycle(book,broker,p).reconcile(clock.instant().getEpochSecond(),
                        true,true,false,()->null);
            } catch(RuntimeException problem) {
                // One unresolved sibling must not prevent attempts on other strategy tickets.
                failure=problem;
            }
        }
        if(failure!=null) throw failure;
    }

    static void setStockStop(OptionLedger.Position p,Candle reference) {
        var contract=com.trading.option.OptionContract.parse(p.active.plan().symbol());
        require(reference.ticker().equals(contract.underlying()) && reference.low().signum()>0
                && reference.high().compareTo(reference.low())>=0);
        p.stockStop=contract.type()==com.trading.option.OptionContract.Type.CALL ? reference.low() : reference.high();
        p.stockReference=reference.timestamp().getEpochSecond();
    }

    static boolean stockCrossed(OptionLedger.Position p,List<Candle> history,Instant last) {
        if(p.stockStop==null) return false;
        var contract=com.trading.option.OptionContract.parse(p.active.plan().symbol());
        int beyond=contract.type()==com.trading.option.OptionContract.Type.CALL ? -1 : 1;
        // Catch up after a missed poll. The reference and all pre-entry bars are ineligible.
        return history.stream().anyMatch(b->b.ticker().equals(contract.underlying())
                && b.timestamp().getEpochSecond()>p.stockReference
                && b.timestamp().plusSeconds(60).getEpochSecond()>p.submitted
                && !b.timestamp().isAfter(last) && b.volume()>0 && b.close().signum()>0
                && b.close().compareTo(p.stockStop)==beyond);
    }

    final void cycle(OptionLedger book, OptionBroker broker, boolean entries, boolean trail,
                     boolean liquidation) throws IOException {
        cache.clear(); clearChains();
        var s=book.state;
        s.configure(rules,closeTime());
        var last=lastBar();
        var now=LocalTime.now(clock);
        boolean cutoff=!now.isBefore(flattenAt());
        boolean stale=false;
        for(var p:s.positions.values()) {
            try {
                p.markTime=last.getEpochSecond();
                var candles=bars(p.active.plan().symbol());
                broker.observe(p,candles.stream().filter(c->regular(c.timestamp())).toList(),last);
                if(p.fill!=null && !p.trendBroken)
                    p.trendBroken=trendBroken(candles,last,p.opened,rules.limits().contract(p.active.plan().symbol()));
                p.mark=candles.stream().filter(c->last.equals(c.timestamp()) && c.volume()>0)
                        .map(Candle::close).findFirst().orElseThrow();
            } catch(RuntimeException missing) {
                p.markTime=0;
                stale=true;
                s.gaps++;
            }
        }
        // Resting exits may already have filled before this candle closed.
        // Settle them before recording portfolio equity at the new marks.
        RuntimeException failure=null;
        var occupied=s.positions.values().stream().map(p->OptionLedger.root(p.active)).collect(java.util.stream.Collectors.toSet());
        for(var p:List.copyOf(s.positions.values())) {
            try {
                var lifecycle=new OptionLifecycle(book,broker,p);
                boolean protect=false;
                var limits=rules.limits().contract(p.active.plan().symbol());
                if(liquidation && limits.levelExits && !p.flatten && !cutoff && !s.drawdownHalt
                        && p.fill!=null && p.markTime==last.getEpochSecond() && p.mark.compareTo(p.fill)>0) {
                    try {
                        var contract=com.trading.option.OptionContract.parse(p.active.plan().symbol());
                        int adverse=contract.type()==com.trading.option.OptionContract.Type.CALL?-1:1;
                        var stock=completed(bars(contract.underlying()),last,600);
                        var levels=context(stock,limits);
                        if(levels.rejected(adverse,Math.max(p.opened,last.getEpochSecond()))) p.levelExit=true;
                        else protect=!levels.permits(-adverse,true,null,limits.rewardRisk);
                    } catch(RuntimeException missing) { s.gaps++; }
                }
                if(liquidation && p.stockStop!=null && !p.flatten && !cutoff && !s.drawdownHalt) {
                    try {
                        var stock=bars(OptionLedger.root(p.active));
                        if(stockCrossed(p,stock,last)) p.stockExit=true;
                        else if(stock.stream().noneMatch(b->last.equals(b.timestamp()))) s.gaps++;
                    } catch(RuntimeException unavailable) {
                        s.gaps++; // Keep supervising the option bracket during stock data outages.
                    }
                }
                var floor=protect?p.fill.setScale(2,RoundingMode.DOWN):p.stop;
                lifecycle.reconcile(clock.instant().getEpochSecond(),
                        liquidation && (cutoff || stopped() || s.drawdownHalt || p.stockExit || p.levelExit),liquidation,trail && !stopped() && !s.drawdownHalt,()->{
                            // A sparse paper series cannot advance protection without a current mark.
                            if(broker instanceof PaperOptionBroker && p.markTime==0) return p.stop;
                            var next=nextStop(p,last).max(floor);
                            require(last.equals(lastBar()));
                            return next;
                        });
            } catch(RuntimeException problem) {
                if (!paperUniverse()) {
                    var trace=problem.getStackTrace();
                    String location=Arrays.stream(trace)
                            .filter(f->f.getClassName().startsWith("com.trading.option.execution."))
                            .map(f->f.getMethodName()+" line "+f.getLineNumber()).findFirst().orElse("unknown");
                    System.getLogger(OptionEngine.class.getName()).log(System.Logger.Level.ERROR,
                            "Options reconciliation failed for {0} at {1}, pending stop {2}, flattening {3}, closing {4}",
                            p.active.plan().symbol(),location,p.pendingStop,p.flatten,p.closeId!=null);
                }
                failure=problem;
            }
        }
        sampleRiskQuotes(s);
        enforceDrawdown(book,broker,liquidation);
        if(failure!=null) throw failure;
        boolean rescan=s.scanned==last.getEpochSecond() && lateBar==s.scanned && lateMissing>0
                && lateTries<rules.limits().lateRetries && now.getSecond()<LATE_RETRY_UNTIL_SECOND
                && clock.instant().getEpochSecond()-lateAt>=LATE_RETRY_SPACING_SECONDS; // same cadence in live (10s) and paper (2s)
        if(s.entriesHalted() || !entries || !liquidation || !trail || stopped() || !window()
                || now.getSecond()<5 || (s.scanned>=last.getEpochSecond() && !rescan)) return;
        long previous=s.scanned;
        s.scanned=last.getEpochSecond();
        if(rescan) {
            s.gaps-=lateGaps; // Count only the latest pass, not every retry of the same bar.
            lateTries++;
        } else {
            s.checks++;
            lateBar=s.scanned;
            lateTries=0;
            lateKeys.clear();
        }
        lateRescan=rescan;
        lateAt=clock.instant().getEpochSecond();
        book.save();
        var log=System.getLogger(OptionEngine.class.getName());
        if(market!=null && previous>0 && s.scanned-previous>60)
            log.log(System.Logger.Level.WARNING,"Options scan interval {0} to {1}, {2} minutes without a scan",
                    Instant.ofEpochSecond(previous),last,(s.scanned-previous)/60-1);
        if(rescan) log.log(System.Logger.Level.INFO,"Options rescan {0}/{1} bar={2}: {3} still missing the latest minute",
                lateTries,rules.limits().lateRetries,last,lateMissing);
        int gapsBefore=s.gaps;
        var found=scan(last,s);
        lateGaps=s.gaps-gapsBefore;
        lateRescan=false;
        if(rescan && lateMissing==0) log.log(System.Logger.Level.INFO,"Options rescan {0} recovered all latest minutes for bar={1}",lateTries,last);
        var candidates=rescan ? found.stream().filter(c->!lateKeys.contains(c.key())).toList() : found;
        found.forEach(c->lateKeys.add(c.key()));
        for(var candidate:candidates) {
            if(s.alerted.contains(candidate.key())) continue;
            OptionPlan proposed;
            try { proposed=plan(candidate.symbol(),candidate.premium(),candidate.key(),s); }
            catch(IllegalArgumentException invalid) { continue; }
            s.alerted.add(candidate.key());
            var root=com.trading.option.OptionContract.parse(candidate.symbol()).underlying();
            var confirmation=candidate.key().contains("-wick-") || !rules.limits().contract(candidate.symbol()).stockTrend ? null : trend(root,candidate.bar());
            s.messages.add(OptionReport.signal(s.mode,candidate,proposed,confirmation,
                    rules.limits().contract(candidate.symbol()).rangeGate));
        }
        book.save();
        var funds=s.limits().sizeByRisk?entryFunds():null;
        for(var candidate:candidates) {
            if((stale && !s.research()) || s.full()) break;
            var root=com.trading.option.OptionContract.parse(candidate.symbol()).underlying();
            if((occupied.contains(root) || s.rootOccupied(root)) && !(broker.supportsIndependentAddons() && s.canAdd(candidate.symbol(),candidate.key()))
                    || s.trades.stream().anyMatch(t->t.signal().equals(candidate.key()))) continue;
            OptionPlan proposed;
            try { proposed=plan(candidate.symbol(),candidate.premium(),candidate.key(),s); }
            catch(IllegalArgumentException invalid) { continue; }
            if(s.limits().sizeByRisk ? s.entryContracts(proposed,funds)<1 : !s.affordable(proposed)) continue;
            enter(broker,book,candidate.symbol(),candidate.premium(),candidate.key(),candidate.bar());
        }
        book.save();
    }
}
