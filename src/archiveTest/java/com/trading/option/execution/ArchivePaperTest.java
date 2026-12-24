package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.archive.HistoryArchive;
import com.trading.model.Candle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import com.trading.option.OptionContract;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit local integration check. Only the isolated paper journal is writable. */
@EnabledIfEnvironmentVariable(named="ARCHIVE_PAPER_DAY", matches="\\d{4}-\\d{2}-\\d{2}")
class ArchivePaperTest {
    @TempDir Path dir;
    private final LocalDate date=LocalDate.parse(System.getenv("ARCHIVE_PAPER_DAY"));
    private final LocalDate requested=Optional.ofNullable(System.getenv("ARCHIVE_PAPER_EXPIRY"))
            .map(LocalDate::parse).orElse(null);
    private final ZoneId et=ZoneId.of("America/New_York");
    private final Map<String,List<Candle>> history=new HashMap<>();
    private final Map<String,NavigableMap<LocalDate,List<String>>> chains=new LinkedHashMap<>();
    private final ObjectMapper json=new ObjectMapper();
    private final class SessionClock extends Clock {
        Instant time=date.atTime(9,31,7).atZone(et).toInstant();
        public ZoneId getZone(){return et;}
        public Clock withZone(ZoneId zone){assertEquals(et,zone);return this;}
        public Instant instant(){return time;}
    }
    private void load(OptionLimits limits) throws Exception {
        if(requested!=null && requested.isBefore(date)) throw new IllegalArgumentException("Expiry precedes session");
        try(var db=new HistoryArchive()) {
            for(String root:limits.symbols) {
                var contracts=new TreeSet<String>();
                if(requested!=null && !System.getenv().containsKey("ARCHIVE_PAPER_SELECTIONS")) {
                    contracts.addAll(db.selection(root+"@"+requested+"-10",date));
                    if(contracts.isEmpty()) contracts.addAll(db.replayContracts(root,date,requested));
                } else {
                    for(var suffix:System.getenv().getOrDefault("ARCHIVE_PAPER_SELECTIONS","").split(",")) {
                        if(suffix.isBlank()) continue;
                        if(!suffix.matches("(audit|roll)-[0-9]+")) throw new IllegalArgumentException("Invalid archive selection");
                        var selection=db.selection(root+"@"+suffix,date);
                        assertFalse(selection.isEmpty(),root+" missing "+suffix);
                        contracts.addAll(selection);
                    }
                    if(contracts.isEmpty()) contracts.addAll(db.selection(root,date));
                    var next=date.plusDays(1);
                    while(!OptionEngine.tradingDay(next)) next=next.plusDays(1);
                    if(!System.getenv().containsKey("ARCHIVE_PAPER_SELECTIONS")) contracts.addAll(db.selection(root+"@"+next+"-10",date));
                }
                if(requested!=null) contracts.removeIf(symbol->!OptionContract.parse(symbol).expiry().equals(requested));
                if(contracts.isEmpty()) {
                    System.out.println("No archived selection for "+root);
                    continue;
                }
                var stock=db.read(root,"M1",date.minusDays(14),date);
                var quarters=db.read(root,"M15",date.minusDays(45),date);
                if(stock.isEmpty()) {
                    System.out.println("Insufficient stock history for "+root);
                    continue;
                }
                System.out.println("Coverage "+root+" "+stock.get(stock.size()-1).timestamp()+" M15 "+(quarters.isEmpty()?"missing":quarters.get(quarters.size()-1).timestamp()));
                history.put(root,stock);
                history.put(root+":M15",quarters);
                System.out.println("Stock RTH "+root+" "+stock.stream().filter(c->{
                    var time=c.timestamp().atZone(et);
                    return time.toLocalDate().equals(date) && !time.toLocalTime().isBefore(LocalTime.of(9,30))
                            && time.toLocalTime().isBefore(LocalTime.of(16,0));
                }).count());
                var byExpiry=new TreeMap<LocalDate,List<String>>();
                for(var symbol:contracts) {
                    var c=OptionContract.parse(symbol);
                    assertEquals(root,c.underlying());
                    assertFalse(c.expiry().isBefore(date));
                    if(requested!=null) assertEquals(requested,c.expiry());
                    byExpiry.computeIfAbsent(c.expiry(),k->new ArrayList<>()).add(symbol);
                    var bars=db.read(symbol,"M1",date.minusDays(14),date);
                    assertTrue(bars.stream().allMatch(bar->bar.high().compareTo(ReplayExitPolicy.INACTIVE_TARGET)<0));
                    history.put(symbol,bars);
                }
                System.out.println("Option coverage "+root+" "+contracts.stream().filter(symbol->history.get(symbol).stream()
                        .anyMatch(c->c.timestamp().atZone(et).toLocalDate().equals(date))).count()+"/"+contracts.size());
                if(contracts.stream().anyMatch(s->!history.get(s).isEmpty())) chains.put(root,byExpiry);
                System.out.println(root+" archived expiries "+byExpiry.keySet());
            }
        }
        assertFalse(chains.isEmpty(),"No archived data for journal symbols");
    }

    @Test void replay() throws Exception {
        if(Boolean.parseBoolean(System.getenv("ARCHIVE_PAPER_TRAILING_COMPARE"))) {
            run("directional-fixed");
            run("directional-trailing");
        } else if(Boolean.parseBoolean(System.getenv("ARCHIVE_PAPER_COMPARE"))) {
            run("baseline");
            run("directional");
        } else run("standard");
    }
    private void run(String profile) throws Exception {
        System.out.println("Paper profile "+profile);
        var timer=new SessionClock();
        var path=dir.resolve(profile);
        var engine=new PaperMain(timer,path,null,json,m->true) {
            @Override LocalDate replayExpiry(){return requested;}
            @Override OptionPlan replayPlan(OptionPlan plan) {
                return profile.startsWith("directional-")?ReplayExitPolicy.plan(plan,profile.endsWith("trailing")):plan;
            }
            @Override boolean listed(String root,LocalDate day){
                return chains.containsKey(root) && chains.get(root).containsKey(day);
            }
            @Override LocalDate nextListed(String root,LocalDate from){
                return chains.containsKey(root)?chains.get(root).ceilingKey(from):null;
            }
            @Override List<String> chain(String root,LocalDate day){return chains.get(root).get(day);}
            @Override List<Candle> quarterHours(String root){return history.get(root+":M15");}
            @Override List<Candle> data(String symbol){
                var all=history.get(symbol);
                int end=all.size();
                while(end>0 && all.get(end-1).timestamp().isAfter(lastBar())) end--;
                return all.subList(Math.max(0,end-1200),end);
            }
        };
        ReplaySettings.apply(ReplaySettings.environment(Path.of(".env")),engine,profile);
        var rules=engine.rules;
        var limits=rules.limits();
        if(profile.startsWith("directional-")) for(var side:List.of(limits.call,limits.put)) {
            assertFalse(side.rangeGate || side.stockEma || side.stockTrend || side.stockBreak);
            assertTrue(side.continuationStockGate && side.setups.containsAll(List.of("fresh","reversal","continuation")));
            assertEquals(10,side.depth);
            System.out.printf("DIRECTION setups=%s ORB=%s EMA600=%s M15=%s ADX=%d continuationADX=%d frames=%s continuationMethod=%s anchor=%s slope=%s%n",
                    side.setups,side.rangeGate,side.stockEma,side.stockTrend,side.minStockAdx,side.continuationAdx,side.continuationFrames,
                    side.continuationMethod,side.continuationStAnchor,side.continuationStSlope);
        }
        if(chains.isEmpty()) load(limits);
        System.out.printf("Replay symbols=%s setups=%s autoDistance=%s maxOTM=%d range=%s levels=%s exits=%s positions=%d drawdown=%s roll=%s%n",
                limits.symbols,limits.setups,limits.autoDistance,limits.depth,limits.rangeGate,limits.levels,limits.levelExits,
                limits.positions,rules.maxDrawdown(),rules.roll());
        if(profile.equals("standard")) {
            assertEquals(10,limits.depth);
            assertTrue(OptionPlan.validPremium(new java.math.BigDecimal("0.01"),false,limits));
            assertTrue(OptionPlan.validPremium(new java.math.BigDecimal("5.00"),false,limits));
        }
        Set<String> signals=new HashSet<>();
        try(var book=new OptionLedger(path,date,json,engine.rules.limits().initial)) {
            var s=book.state;
            s.mode="PAPER";
            var broker=new PaperOptionBroker(s,engine.rules);
            assertEquals(!limits.paperGuardrails,s.research());
            assertEquals(profile.equals("standard")?500:1000,s.initial.intValueExact());
            var end=date.atTime(engine.closeTime()).atZone(et).toInstant();
            int reservations=0,maxConcurrent=0;
            var maxCommitted=java.math.BigDecimal.ZERO;
            var minimumCash=s.initial;
            var counts=new TreeMap<String,Integer>();
            var seen=new HashMap<Instant,Integer>();
            while(timer.time.isBefore(end)) {
                engine.cycle(book,broker,true,true,true);
                if(profile.equals("standard") && chains.containsKey("SPY") && engine.lastBar().equals(date.atTime(9,46).atZone(et).toInstant())) {
                    var expiry=engine.selectedExpiry("SPY",date);
                    if(expiry!=null && engine.data("SPY").size()>=600)
                        ReplayTrace.inspect(engine,engine.chain("SPY",expiry));
                }
                var rootBars=engine.cache.get("SPY");
                if(rootBars!=null && rootBars.size()>=600 && !engine.lastBar().isAfter(date.atTime(9,46).atZone(et).toInstant())) {
                    int direction=OptionSignals.eligibleSide(rootBars,seen);
                    if(engine.lastBar().equals(date.atTime(9,46).atZone(et).toInstant())) {
                        var turns=new ArrayList<LocalTime>();
                        int previous=0;
                        for(var entry:new TreeMap<>(seen).entrySet()) {
                            if(previous!=entry.getValue()) turns.add(entry.getKey().atZone(et).toLocalTime());
                            previous=entry.getValue();
                        }
                        System.out.printf("Rolling SPY direction=%d turns=%s callsFetched=%s%n",direction,turns,
                                engine.cache.keySet().stream().anyMatch(k->k.startsWith("SPY26")));
                    }
                }
                for(var row:engine.cache.entrySet()) {
                    if(!HistoryArchive.isOption(row.getKey())) continue;
                    var bars=row.getValue();
                    var last=engine.lastBar();
                    String outcome;
                    if(bars.size()<61 || !bars.get(bars.size()-1).timestamp().equals(last)) outcome="missing";
                    else outcome=ReplayTrace.firstGate(bars,limits.contract(row.getKey()),engine.ema20Entry);
                    counts.merge(outcome,1,Integer::sum);
                }
                for(int i=0;i<4;i++) for(var p:List.copyOf(s.positions.values()))
                    if(p.flatten || !p.cancellations.isEmpty())
                        new OptionLifecycle(book,broker,p).reconcile(timer.time.getEpochSecond(),p.flatten,true,false,()->null);
                for(var p:s.positions.values()) if(p.submitted==timer.time.getEpochSecond()) reservations++;

                var committed=s.positions.values().stream()
                        .map(p->OptionLedger.notional(p.fill==null?p.active.plan().limit():p.fill,p.active.contracts()))
                        .reduce(java.math.BigDecimal.ZERO,java.math.BigDecimal::add);
                minimumCash=minimumCash.min(s.initial.add(s.realized()).subtract(committed));
                maxCommitted=maxCommitted.max(committed);
                maxConcurrent=Math.max(maxConcurrent,s.positions.size());
                s.markEquity();
                timer.time=timer.time.plusSeconds(60);
            }
            System.out.println("Peak committed="+maxCommitted+" minimum cash="+minimumCash+" concurrent="+maxConcurrent);
            System.out.println("Option bar diagnostics "+counts+" alerts="+s.alerted.size()+" peak="+s.peak+" halted="+s.drawdownHalt);
            for(var trade:s.trades) {
                assertTrue(signals.add(trade.signal()));
                if(requested!=null) assertEquals(requested,OptionContract.parse(trade.ticket().plan().symbol()).expiry());
                if(profile.endsWith("trailing")) assertNotEquals("target",trade.reason());
            }
            var wins=s.trades.stream().filter(t->t.pnl().signum()>0).toList();
            var grossWins=wins.stream().map(OptionLedger.Trade::pnl).reduce(java.math.BigDecimal.ZERO,java.math.BigDecimal::add);
            var losses=grossWins.subtract(s.realized());
            System.out.printf("winRate=%s profitFactor=%s%n",s.trades.isEmpty()?"n/a":(double)wins.size()/s.trades.size(),
                    losses.signum()==0?"n/a":grossWins.divide(losses,java.math.MathContext.DECIMAL32));
            System.out.printf("%s %s contracts=%d scans=%d gaps=%d reservations=%d trades=%d gross=%s drawdown=%s open=%d%n",
                    chains.keySet(),date,chains.values().stream().flatMap(m->m.values().stream()).mapToInt(List::size).sum(),s.checks,s.gaps,reservations,s.trades.size(),s.realized(),s.drawdown,s.positions.size());
            if(!limits.paused()) assertTrue(s.checks>0);
            System.out.println("Unresolved "+s.positions.keySet());
            assertTrue(s.positions.isEmpty());
            for(var t:s.trades) System.out.println(OptionReport.setup(t.signal())+" "+t.ticket().plan().symbol()+" "+OptionReport.time(t.opened())+" "+OptionReport.time(t.closed())+" "+t.entry()+"->"+t.exit()+" "+t.reason()+" "+t.pnl());
        }
    }
}
