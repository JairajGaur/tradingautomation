package com.trading.archive;

import com.trading.model.Candle;
import com.trading.option.OptionContract;
import java.time.*;
import java.util.*;
import static com.trading.archive.StockHistory.ET;

/** Explicit, after-hours M1 repair. Preserve original selections and every existing bar. */
public final class ReplayHistory {
    static List<Candle> missing(String ticker,LocalDate from,LocalDate to,List<Candle> stored,List<Candle> incoming) {
        var seen=new HashSet<Instant>();
        stored.forEach(c->seen.add(c.timestamp()));
        return incoming.stream().filter(c->{
            var t=c.timestamp().atZone(ET);
            return ticker.equals(c.ticker()) && !t.toLocalDate().isBefore(from) && !t.toLocalDate().isAfter(to)
                    && t.getSecond()==0 && t.getNano()==0 && t.getDayOfWeek().getValue()<6
                    && c.high().compareTo(c.open().max(c.close()))>=0 && c.low().compareTo(c.open().min(c.close()))<=0
                    && c.low().signum()>0 && c.volume()>=0 && seen.add(c.timestamp());
        }).toList();
    }

    private static void merge(HistoryArchive db,List<String> tickers,LocalDate from,LocalDate to,
                              Map<String,List<Candle>> input) {
        for(var ticker:tickers) {
            var existing=db.read(ticker,"M1",from,to);
            var add=missing(ticker,from,to,existing,input.getOrDefault(ticker,List.of()));
            if(!add.isEmpty()) db.save(ticker,"M1",add);
            var bars=db.read(ticker,"M1",from,to);
            long current=bars.stream().filter(c->c.timestamp().atZone(ET).toLocalDate().equals(to)).count();
            System.out.printf("%s %s added=%d verified=%d session=%d%n",ticker,to,add.size(),bars.size(),current);
        }
    }

    static List<String> ladder(String root,LocalDate expiry,List<String> chain,List<Candle> stock,int depth) {
        var result=new TreeSet<String>();
        for(var bar:stock) {
            var time=bar.timestamp().atZone(ET).toLocalTime();
            if(time.isBefore(LocalTime.of(9,30)) || !time.isBefore(LocalTime.of(16,0))) continue;
            for(var side:OptionContract.Type.values()) {
                for(var contract:OptionContract.nearby(chain,root,expiry,side,bar.close(),depth,OptionContract.MAX_ITM_STRIKES))
                    result.add(contract.occSymbol());
            }
        }
        return List.copyOf(result);
    }

    public static void main(String[] args) throws Exception {
        if(args.length<3) throw new IllegalArgumentException("Expected session, expiry and symbols");
        var day=LocalDate.parse(args[0]);
        var expiry=LocalDate.parse(args[1]);
        var roots=Arrays.asList(args).subList(2,args.length);
        var now=ZonedDateTime.now(ET);
        if(!StockHistory.allowed(now) || day.atTime(20,0).atZone(ET).isAfter(now) || expiry.isBefore(day)
                || roots.isEmpty() || roots.size()>10 || roots.stream().anyMatch(s->!s.matches("[A-Z]{1,6}")))
            throw new IllegalArgumentException("Expected completed session, expiry and up to ten stock symbols after hours");
        var source=new StockHistory();
        try(var db=new HistoryArchive()) {
            for(int i=0;i<=3;i++) {
                var d=day.minusDays(i);
                if(d.getDayOfWeek().getValue()>5) continue;
                try { merge(db,roots,d,d,source.session(roots,"M1",d,false)); }
                catch(RuntimeException error) { System.err.println("Stock history failed "+d+" "+error.getClass().getSimpleName()); }
            }
            // Re-query the original expiry too, even if its listing is no longer available.
            var original=roots.stream().flatMap(root->db.selection(root,day).stream()).distinct().toList();
            for(int i=0;i<original.size();i+=20) {
                var group=original.subList(i,Math.min(original.size(),i+20));
                try { merge(db,group,day,day,source.session(group,"M1",day,true)); }
                catch(RuntimeException e) { System.err.println("Original contract repair failed "+e.getClass().getSimpleName()); }
            }
            if(expiry.equals(day)) return;
            for(String root:roots) {
                try {
                    var open=db.read(root,"M1",day,day).stream().filter(c->c.timestamp().equals(day.atTime(9,30).atZone(ET).toInstant()))
                            .findFirst().orElseThrow().open();
                    var chain=source.exactChain(root,expiry);
                    var selected=ladder(root,expiry,chain,db.read(root,"M1",day,day),10);
                    if(selected.size()<2*(10+1+OptionContract.MAX_ITM_STRIKES)) {
                        System.err.println("No complete listed selection "+root+" "+expiry);
                        continue;
                    }
                    for(int i=0;i<selected.size();i+=20) {
                        var batch=selected.subList(i,Math.min(i+20,selected.size()));
                        merge(db,batch,day.minusDays(14),day,source.options(batch,"M1"));
                        merge(db,batch,day,day,source.session(batch,"M1",day,true));
                    }
                    // Store metadata even for a zero-trade contract so the ATM cannot silently shift.
                    db.saveSelection(root+"@"+expiry+"-10",day,open,selected);
                    System.out.println("LADDER "+root+" "+expiry+" contracts="+selected.size());
                } catch(RuntimeException e) { System.err.println("Option history failed "+root+" "+e.getClass().getSimpleName()); }
            }
        }
    }
}
