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

/** Explicit local integration check. No Spring context, broker, account settings or live journal. */
@EnabledIfEnvironmentVariable(named="ARCHIVE_PAPER_DAY", matches="\\d{4}-\\d{2}-\\d{2}")
class ArchivePaperTest {
    @TempDir Path dir;
    private final LocalDate date=LocalDate.parse(System.getenv("ARCHIVE_PAPER_DAY"));
    private final ZoneId et=ZoneId.of("America/New_York");
    private final Map<String,List<Candle>> history=new HashMap<>();
    private final Map<String,List<String>> chains=new LinkedHashMap<>();
    private final ObjectMapper json=new ObjectMapper();
    private final class SessionClock extends Clock {
        Instant time=date.atTime(9,31,7).atZone(et).toInstant();
        public ZoneId getZone(){return et;}
        public Clock withZone(ZoneId zone){assertEquals(et,zone);return this;}
        public Instant instant(){return time;}
    }
    @Test void compare() throws Exception {
        try(var db=new HistoryArchive()) {
            for(String root:OptionLimits.DEFAULT.symbols) {
                var contracts=db.selection(root,date).stream().filter(c->OptionContract.parse(c).expiry().equals(date)).toList();
                if(contracts.isEmpty()) continue;
                var stock=db.read(root,"M1",date.minusDays(14),date);
                var quarters=db.read(root,"M15",date.minusDays(45),date);
                if(stock.size()<600 || quarters.size()<20) continue;
                history.put(root,stock);
                history.put(root+":M15",quarters);
                for(var symbol:contracts) history.put(symbol,db.read(symbol,"M1",date.minusDays(14),date));
                if(contracts.stream().anyMatch(s->!history.get(s).isEmpty())) chains.put(root,contracts);
            }
        }
        assertTrue(chains.containsKey("SPY"),"Missing archived SPY data");
        for(String profile:List.of("baseline","range","all")) replay(profile);
    }

    private void replay(String profile) throws Exception {
        var timer=new SessionClock();
        var path=dir.resolve(profile);
        var engine=new PaperMain(timer,path,null,json,m->true) {
            @Override boolean listed(String root,LocalDate day){return date.equals(day);}
            @Override LocalDate nextListed(String root,LocalDate from){return null;}
            @Override List<String> chain(String root,LocalDate day){return chains.get(root);}
            @Override List<Candle> quarterHours(String root){return history.get(root+":M15");}
            @Override List<Candle> data(String symbol){
                var all=history.get(symbol);
                int end=all.size();
                while(end>0 && all.get(end-1).timestamp().isAfter(lastBar())) end--;
                return all.subList(Math.max(0,end-1200),end);
            }
        };
        var settings=new HashMap<>(Map.of("paper-guardrails","true","initial-balance","500","symbols",String.join(",",chains.keySet())));
        if(!profile.equals("baseline")) settings.putAll(Map.of("range-gate","true","auto-distance","true",
                "max-positions","1","daily-max-drawdown","30","max-premium","1.50"));
        if(profile.equals("all")) settings.putAll(Map.of("setups","fresh,reversal,continuation,wick,orb",
                "st-levels","true","st-exits","true"));
        engine.rules=OptionEngine.Rules.from(settings::get);
        Set<String> signals=new HashSet<>();
        try(var book=new OptionLedger(path,date,json,engine.rules.limits().initial)) {
            var s=book.state;
            s.mode="PAPER";
            var broker=new PaperOptionBroker(s,engine.rules);
            assertFalse(s.research());
            assertEquals(500,s.initial.intValueExact());
            var end=date.atTime(engine.closeTime()).atZone(et).toInstant();
            int reservations=0;
            while(timer.time.isBefore(end)) {
                engine.cycle(book,broker,true,true,true);
                for(int i=0;i<4;i++) for(var p:List.copyOf(s.positions.values()))
                    if(p.flatten || !p.cancellations.isEmpty())
                        new OptionLifecycle(book,broker,p).reconcile(timer.time.getEpochSecond(),p.flatten,true,false,()->null);
                for(var p:s.positions.values()) if(p.submitted==timer.time.getEpochSecond()) reservations++;
                timer.time=timer.time.plusSeconds(60);
            }
            for(var trade:s.trades) assertTrue(signals.add(trade.signal()));
            var wins=s.trades.stream().filter(t->t.pnl().signum()>0).toList();
            var grossWins=wins.stream().map(OptionLedger.Trade::pnl).reduce(java.math.BigDecimal.ZERO,java.math.BigDecimal::add);
            var losses=grossWins.subtract(s.realized());
            System.out.printf("winRate=%s profitFactor=%s%n",s.trades.isEmpty()?"n/a":(double)wins.size()/s.trades.size(),
                    losses.signum()==0?"n/a":grossWins.divide(losses,java.math.MathContext.DECIMAL32));
            System.out.printf("%s %s %s contracts=%d scans=%d gaps=%d reservations=%d trades=%d gross=%s drawdown=%s open=%d%n",
                    chains.keySet(),date,profile,chains.values().stream().mapToInt(List::size).sum(),s.checks,s.gaps,reservations,s.trades.size(),s.realized(),s.drawdown,s.positions.size());
            assertTrue(s.checks>0);
            assertTrue(s.positions.isEmpty());
            for(var t:s.trades) System.out.println(OptionReport.setup(t.signal())+" "+t.ticket().plan().symbol()+" "+t.reason()+" "+t.pnl());
        }
    }
}
