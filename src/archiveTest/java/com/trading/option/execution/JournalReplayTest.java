package com.trading.option.execution;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.archive.HistoryArchive;
import com.trading.model.Candle;
import com.trading.option.OptionContract;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.*;
import java.util.*;

/**
 * Paper replay of one regular session through the production engine with the active journal's saved
 * settings ("journal" profile), recording every qualified setup and why it was or was not entered.
 * Explicit local tool: runs only when REPLAY_DAY is set. Use scripts/app/replay.sh, which builds in a
 * separate worktree so DevTools never restarts the running app.
 *
 * <p>Environment:
 * <ul>
 *   <li>REPLAY_DAY (required) session date, e.g. 2026-12-21</li>
 *   <li>REPLAY_OUT JSON output (default build/replay/&lt;day&gt;.json)</li>
 *   <li>REPLAY_SET journal overrides, "key=value;key=value", e.g. "max-positions-per-symbol=SPY=3"</li>
 *   <li>REPLAY_DATA directory of app-API bars (&lt;ROOT&gt;.M1.json, &lt;ROOT&gt;.M15.json, opt/&lt;OCC&gt;.json) that
 *       add to or replace archive data; REPLAY_SOURCE=files skips the archive (same day, before the
 *       nightly archive)</li>
 *   <li>REPLAY_ENV application .env path (default .env)</li>
 * </ul>
 * Only an isolated temporary paper ledger is written. No broker, journal or archive writes.
 */
@EnabledIfEnvironmentVariable(named="REPLAY_DAY", matches="\\d{4}-\\d{2}-\\d{2}")
class JournalReplayTest {
    @TempDir Path dir;
    private final LocalDate date=LocalDate.parse(System.getenv("REPLAY_DAY"));
    private final ZoneId et=ZoneId.of("America/New_York");
    private final Map<String,List<Candle>> history=new HashMap<>();
    private final Map<String,TreeMap<LocalDate,List<String>>> chains=new TreeMap<>();
    private final ObjectMapper json=new ObjectMapper();
    private static final Set<String> AFTER_SETUP=Set.of("ADX unavailable","Flip or premium","Invalid data","Low ADX",
            "Missing stop","New flip required");

    private final class SessionClock extends Clock {
        Instant time=date.atTime(9,31,7).atZone(et).toInstant();
        public ZoneId getZone(){return et;}
        public Clock withZone(ZoneId zone){return this;}
        public Instant instant(){return time;}
    }

    private static String env(String name) {
        var value=System.getenv(name);
        return value==null || value.isBlank() ? null : value;
    }
    private static boolean afterSetup(String reason) {
        return AFTER_SETUP.contains(reason) || reason.startsWith("Continuation") || reason.startsWith("Underlying");
    }

    private List<Candle> readFile(String symbol,Path file) throws Exception {
        var out=new ArrayList<Candle>();
        for(var n:json.readTree(file.toFile())) {
            var t=Instant.parse(n.get("timestamp").asText());
            if(t.atZone(et).toLocalDate().isAfter(date)) continue;
            out.add(new Candle(symbol,t,new BigDecimal(n.get("open").asText()),new BigDecimal(n.get("high").asText()),
                    new BigDecimal(n.get("low").asText()),new BigDecimal(n.get("close").asText()),n.get("volume").asLong()));
        }
        return out;
    }

    private void load(List<String> roots) throws Exception {
        var contracts=new TreeSet<String>();
        if(!"files".equals(env("REPLAY_SOURCE"))) {
            try(var db=new HistoryArchive()) {
                var next=date.plusDays(1);
                while(!OptionEngine.tradingDay(next)) next=next.plusDays(1);
                for(var root:roots) {
                    history.put(root,db.read(root,"M1",date.minusDays(14),date));
                    history.put(root+":M15",db.read(root,"M15",date.minusDays(45),date));
                    contracts.addAll(db.selection(root,date));
                    contracts.addAll(db.replayContracts(root,date,date));
                    contracts.addAll(db.replayContracts(root,date,next));
                }
                for(var s:contracts) history.put(s,db.read(s,"M1",date.minusDays(14),date));
            }
        }
        var data=env("REPLAY_DATA");
        if(data!=null) {
            var base=Path.of(data);
            for(var root:roots) {
                if(Files.exists(base.resolve(root+".M1.json"))) history.put(root,readFile(root,base.resolve(root+".M1.json")));
                if(Files.exists(base.resolve(root+".M15.json"))) history.put(root+":M15",readFile(root,base.resolve(root+".M15.json")));
            }
            if(Files.isDirectory(base.resolve("opt"))) try(var files=Files.list(base.resolve("opt"))) {
                for(var f:files.sorted().toList()) {
                    var s=f.getFileName().toString().replace(".json","");
                    if(!HistoryArchive.isOption(s) || !roots.contains(OptionContract.parse(s).underlying())) continue;
                    contracts.add(s);
                    history.put(s,readFile(s,f));
                }
            }
        }
        for(var s:contracts) {
            if(history.getOrDefault(s,List.of()).isEmpty()) continue;
            var c=OptionContract.parse(s);
            if(c.expiry().isBefore(date)) continue;
            chains.computeIfAbsent(c.underlying(),k->new TreeMap<>()).computeIfAbsent(c.expiry(),k->new ArrayList<>()).add(s);
        }
    }

    @Test void replay() throws Exception {
        var timer=new SessionClock();
        var seen=new ArrayList<OptionSignals.Signal>();
        var engine=new PaperMain(timer,dir.resolve("journal"),null,json,m->true) {
            @Override LocalDate replayExpiry(){return null;}
            @Override boolean listed(String root,LocalDate day){return chains.containsKey(root) && chains.get(root).containsKey(day);}
            @Override LocalDate nextListed(String root,LocalDate from){return chains.containsKey(root)?chains.get(root).ceilingKey(from):null;}
            @Override List<String> chain(String root,LocalDate day){return chains.get(root).get(day);}
            @Override List<Candle> quarterHours(String root){return history.get(root+":M15");}
            @Override List<Candle> data(String symbol){
                var all=history.get(symbol);
                if(all==null) return List.of();
                int end=all.size();
                while(end>0 && all.get(end-1).timestamp().isAfter(lastBar())) end--;
                return all.subList(Math.max(0,end-1200),end);
            }
            @Override boolean includeSetup(OptionSignals.Signal signal){ seen.add(signal); return true; }
        };
        ReplaySettings.apply(ReplaySettings.environment(Path.of(Objects.toString(env("REPLAY_ENV"),".env"))),engine,"journal");
        var limits=engine.rules.limits();
        load(limits.symbols);
        if(chains.isEmpty()) throw new IllegalStateException("No option data for "+limits.symbols+" on "+date);
        var planMethod=OptionEngine.class.getDeclaredMethod("plan",String.class,BigDecimal.class,String.class,OptionLedger.State.class);
        planMethod.setAccessible(true);

        var minutes=new ArrayList<Map<String,Object>>();
        var events=new ArrayList<Map<String,Object>>();
        var edges=new TreeMap<String,Integer>();
        try(var book=new OptionLedger(dir.resolve("journal"),date,json,limits.initial)) {
            var s=book.state;
            s.mode="PAPER";
            var broker=new PaperOptionBroker(s,engine.rules);
            var end=date.atTime(engine.closeTime()).atZone(et).toInstant();
            while(timer.time.isBefore(end)) {
                seen.clear();
                var alertedBefore=new HashSet<>(s.alerted);
                engine.cycle(book,broker,true,true,true);
                for(int i=0;i<4;i++) for(var p:List.copyOf(s.positions.values()))
                    if(p.flatten || !p.cancellations.isEmpty())
                        new OptionLifecycle(book,broker,p).reconcile(timer.time.getEpochSecond(),p.flatten,true,false,()->null);
                var scan=new LinkedHashMap<>(engine.lastScan);
                var row=new LinkedHashMap<String,Object>();
                row.put("time",timer.time.atZone(et).toLocalTime().toString());
                row.put("bar",engine.lastBar().atZone(et).toLocalTime().toString());
                row.put("scan",scan);
                row.put("positions",s.positions.values().stream().map(p->p.active.plan().symbol()+"|"+p.signal).toList());
                minutes.add(row);
                coverageEdges(engine,limits,edges);
                for(var sig:seen) events.add(outcome(sig,s,alertedBefore,scan,seen,engine,planMethod));
                s.markEquity();
                timer.time=timer.time.plusSeconds(60);
            }
            var out=new LinkedHashMap<String,Object>();
            out.put("day",date.toString());
            out.put("symbols",limits.symbols);
            out.put("policy",policy(engine));
            out.put("overrides",Objects.toString(env("REPLAY_SET"),""));
            out.put("dataSource",Objects.toString(env("REPLAY_SOURCE"),"archive")+(env("REPLAY_DATA")!=null?" + "+env("REPLAY_DATA"):""));
            out.put("stock",stockSummary(limits.symbols));
            out.put("coverage",coverage());
            out.put("coverageEdgeMinutes",edges);
            out.put("trades",trades(s));
            out.put("events",events);
            out.put("minutes",minutes);
            out.put("summary",Map.of("realized",s.realized(),"peak",s.peak,"drawdown",s.drawdown,"drawdownHalt",s.drawdownHalt,
                    "profitHalt",s.profitHalt,"targetHalt",s.targetHalt,"checks",s.checks,"open",s.positions.size(),"alerts",s.alerted.size()));
            var target=Path.of(Objects.toString(env("REPLAY_OUT"),"build/replay/"+date+".json"));
            if(target.getParent()!=null) Files.createDirectories(target.getParent());
            Files.writeString(target,json.writerWithDefaultPrettyPrinter().writeValueAsString(out));
            System.out.println("REPLAY "+date+" symbols="+limits.symbols+" trades="+s.trades.size()+" gross="+s.realized()
                    +" drawdown="+s.drawdown+" setups="+events.stream().map(e->e.get("key")).distinct().count()
                    +" coverageEdgeMinutes="+edges+" out="+target.toAbsolutePath());
        }
    }

    /** Minutes where the strike ladder ran past the loaded contracts, so a scanned strike had no data. */
    private void coverageEdges(PaperMain engine,OptionLimits limits,Map<String,Integer> edges) {
        for(var root:limits.symbols) {
            var bars=engine.data(root);
            if(bars.isEmpty() || !chains.containsKey(root)) continue;
            var spot=bars.get(bars.size()-1).close();
            var expiry=engine.selectedExpiry(root,date);
            if(expiry==null || !chains.get(root).containsKey(expiry)) { edges.merge(root+" expiry",1,Integer::sum); continue; }
            for(var type:OptionContract.Type.values()) {
                var side=limits.side(type==OptionContract.Type.CALL?1:-1);
                var ladder=OptionContract.nearby(chains.get(root).get(expiry),root,expiry,type,spot,side.depth,side.itm);
                if(ladder.size()<side.depth+1+side.itm) edges.merge(root+" "+type,1,Integer::sum);
            }
        }
    }

    private Map<String,Object> outcome(OptionSignals.Signal sig,OptionLedger.State s,Set<String> alertedBefore,Map<String,String> scan,
                                       List<OptionSignals.Signal> seen,PaperMain engine,java.lang.reflect.Method planMethod) throws Exception {
        var e=new LinkedHashMap<String,Object>();
        var c=OptionContract.parse(sig.symbol());
        String root=c.underlying();
        String side=root+(c.type()==OptionContract.Type.CALL?" CALL":" PUT");
        e.put("scanTime",engine.clock.instant().atZone(et).toLocalTime().toString());
        e.put("bar",sig.bar().atZone(et).toLocalTime().toString());
        e.put("flip",sig.flip().atZone(et).toLocalTime().toString());
        e.put("symbol",sig.symbol());
        e.put("key",sig.key());
        e.put("setup",OptionReport.setup(sig.key()));
        e.put("premium",sig.premium());
        String outcome,reason;
        boolean entered=s.positions.values().stream().anyMatch(p->sig.key().equals(p.signal))
                || s.trades.stream().anyMatch(t->t.signal().equals(sig.key()));
        if(entered) { outcome="TAKEN"; reason=""; }
        else if(s.alerted.contains(sig.key())) {
            outcome=alertedBefore.contains(sig.key())?"ALERTED EARLIER, NOT ENTERED":"ALERTED, NOT ENTERED";
            if(s.entriesHalted()) reason="Session entries halted (profit goal, target exit, drawdown or limits)";
            else if(s.rootOccupied(root) && !s.canAdd(sig.symbol(),sig.key())) reason=root+" position already open: "+
                    s.positions.values().stream().filter(p->OptionLedger.root(p.active).equals(root))
                            .map(p->p.active.plan().symbol().substring(root.length())+" "+OptionReport.setup(p.signal)).toList();
            else if(s.full()) reason="Maximum simultaneous positions reached";
            else {
                try {
                    var plan=(OptionPlan)planMethod.invoke(engine,sig.symbol(),sig.premium(),sig.key(),s);
                    reason=s.affordable(plan)?"Not entered in that scan (another strike took the slot)":"Insufficient strategy cash for $"+plan.limit();
                } catch(java.lang.reflect.InvocationTargetException x) { reason="Plan rejected: "+x.getCause().getMessage(); }
            }
        } else {
            outcome="REJECTED AFTER SETUP";
            var detail=Objects.toString(scan.get(side),"");
            var later=Arrays.stream(detail.split(" · ")).map(x->x.replaceAll(" ×\\d+$","")).filter(JournalReplayTest::afterSetup).toList();
            long sameSide=seen.stream().filter(x->OptionContract.parse(x.symbol()).underlying().equals(root)
                    && OptionContract.parse(x.symbol()).type()==c.type()).count();
            String group=sameSide>1?" (one of "+sameSide+" setups this minute)":"";
            if(detail.contains("Signal candidate")) {
                try {
                    planMethod.invoke(engine,sig.symbol(),sig.premium(),sig.key(),s);
                    reason=later.isEmpty()?"Not alerted (no rule identified)":String.join(" / ",later)+group;
                } catch(java.lang.reflect.InvocationTargetException x) { reason="Plan rejected: "+x.getCause().getMessage(); }
            } else reason=later.isEmpty()?"Rejected after setup (no rule identified)":String.join(" / ",later)+group;
        }
        e.put("outcome",outcome);
        e.put("reason",reason);
        return e;
    }

    private Map<String,Object> policy(PaperMain engine) {
        var limits=engine.rules.limits();
        var policy=new LinkedHashMap<String,Object>();
        for(var side:List.of("call","put")) {
            var l=side.equals("call")?limits.call:limits.put;
            policy.put(side,Map.ofEntries(Map.entry("setups",l.setups),Map.entry("maxOtm",l.depth),Map.entry("itm",l.itm),
                    Map.entry("freshSep",l.freshCrossSeparationMinutes),Map.entry("reversalSep",l.reversalCrossSeparationMinutes),
                    Map.entry("minStockAdx",l.minStockAdx),Map.entry("minPremium",l.minPremium),Map.entry("maxPremium",l.maxPremium),
                    Map.entry("target",l.target),Map.entry("flipStop",l.optionFlipStop),Map.entry("maxInitialRisk",l.optionMaxInitialRisk),
                    Map.entry("strongConfirmation",l.optionStrongConfirmation),Map.entry("continuationGate",l.continuationStockGate),
                    Map.entry("continuationMinAgree",l.continuationAgreement),Map.entry("stockEma",l.stockEma),Map.entry("stockTrend",l.stockTrend),
                    Map.entry("rangeGate",l.rangeGate),Map.entry("orbFade",l.orbFade),Map.entry("rangeMinutes",l.rangeMinutes),Map.entry("orbFadeRangeMinutes",l.orbFadeRangeMinutes),Map.entry("orbStMinutes",l.orbStMinutes),Map.entry("orbFadeStMinutes",l.orbFadeStMinutes),Map.entry("freshStockStop",l.freshStockStop),Map.entry("newFlipAfterLoss",l.requireNewFlipAfterLoss),
                    Map.entry("entrySt",l.entryPeriod+"/"+l.entryFactor),Map.entry("steps",l.steps.toString()),
                    Map.entry("volumeFilter",l.volumeFilter),Map.entry("stockStDirection",l.stockStDirection),
                    Map.entry("stockStMinutes",l.stockStMinutes)));
        }
        var perSymbol=new TreeMap<String,Integer>();
        for(var root:limits.symbols) perSymbol.put(root,limits.symbolLimit(root));
        var portfolio=new LinkedHashMap<String,Object>();
        portfolio.put("positions",limits.positions);
        portfolio.put("contracts",limits.contracts);
        portfolio.put("perSymbol",perSymbol);
        portfolio.put("addMinProfit",limits.addMinProfit);
        portfolio.put("holdMinutes",limits.holdMinutes);
        portfolio.put("maxDrawdown",engine.rules.maxDrawdown());
        portfolio.put("goal",engine.rules.goal());
        portfolio.put("roll",engine.rules.roll().toString());
        portfolio.put("entryEnd",engine.rules.end().toString());
        portfolio.put("exit",engine.rules.exit().toString());
        portfolio.put("initial",limits.initial);
        policy.put("portfolio",portfolio);
        return policy;
    }

    private Map<String,Object> stockSummary(List<String> roots) {
        var out=new TreeMap<String,Object>();
        for(var root:roots) {
            var rth=history.getOrDefault(root,List.of()).stream().filter(c->c.timestamp().atZone(et).toLocalDate().equals(date)
                    && !c.timestamp().atZone(et).toLocalTime().isBefore(LocalTime.of(9,30))
                    && c.timestamp().atZone(et).toLocalTime().isBefore(LocalTime.of(16,0))).toList();
            if(rth.isEmpty()) continue;
            out.put(root,Map.of("open",rth.get(0).open(),"high",rth.stream().map(Candle::high).max(Comparator.naturalOrder()).get(),
                    "low",rth.stream().map(Candle::low).min(Comparator.naturalOrder()).get(),"close",rth.get(rth.size()-1).close(),"bars",rth.size()));
        }
        return out;
    }

    private Map<String,Long> coverage() {
        var out=new TreeMap<String,Long>();
        for(var byExpiry:chains.values()) for(var list:byExpiry.values()) for(var s:list)
            out.put(s,history.get(s).stream().filter(c->c.timestamp().atZone(et).toLocalDate().equals(date)).count());
        return out;
    }

    private List<Map<String,Object>> trades(OptionLedger.State s) {
        var trades=new ArrayList<Map<String,Object>>();
        for(var t:s.trades) {
            var plan=t.ticket().plan();
            var from=Instant.ofEpochSecond(t.opened()).minusSeconds(60).truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
            var to=Instant.ofEpochSecond(t.closed());
            var peak=history.get(plan.symbol()).stream().filter(c->!c.timestamp().isBefore(from) && !c.timestamp().isAfter(to))
                    .map(Candle::high).max(Comparator.naturalOrder()).orElse(null);
            trades.add(new LinkedHashMap<>(Map.ofEntries(Map.entry("symbol",plan.symbol()),Map.entry("setup",OptionReport.setup(t.signal())),
                    Map.entry("signal",t.signal()),
                    Map.entry("opened",Instant.ofEpochSecond(t.opened()).atZone(et).toLocalTime().toString()),
                    Map.entry("closed",Instant.ofEpochSecond(t.closed()).atZone(et).toLocalTime().toString()),
                    Map.entry("limit",plan.limit()),Map.entry("target",plan.target()),Map.entry("initialStop",plan.stop()),
                    Map.entry("entry",t.entry()),Map.entry("exit",t.exit()),Map.entry("reason",t.reason()),Map.entry("pnl",t.pnl()),
                    Map.entry("peak",peak==null?"":peak.toPlainString()))));
        }
        return trades;
    }
}
