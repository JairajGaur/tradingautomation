package com.trading.archive;

import com.trading.broker.BrokerException;
import com.trading.model.Candle;
import com.trading.option.OptionContract;
import com.trading.service.TimeframeSupport;

import java.nio.file.Path;
import java.time.*;
import java.util.*;

import static com.trading.archive.StockHistory.ET;

/** One durable queue item per ET session. A checkpoint always follows its data writes. */
final class RecoveryJob {
    private final HistoryArchive db;
    private final StockHistory source;
    private final LocalDate day;
    private final ZonedDateTime now;
    private final Set<String> done;

    RecoveryJob(HistoryArchive db, StockHistory source, LocalDate day, ZonedDateTime now) {
        this.db=db;
        this.source=source;
        this.day=day;
        this.now=now.withZoneSameInstant(ET);
        done=db.checkpoints(day); // authenticated DB check before any Webull request
    }

    enum Session { OPEN, CLOSED, UNKNOWN }

    // Require agreement and a later session before treating a missing weekday as a holiday.
    static Session session(LocalDate day, List<Candle> daily) {
        boolean before=false, after=false;
        for (Candle c : daily) {
            var date=c.timestamp().atZone(ET).toLocalDate();
            if (date.equals(day)) return Session.OPEN;
            if (date.isBefore(day)) before=true;
            if (date.isAfter(day)) after=true;
        }
        return before && after ? Session.CLOSED : Session.UNKNOWN;
    }

    boolean run(List<String> roots) throws InterruptedException {
        if (!StockHistory.allowed(now) || now.isBefore(day.atTime(20,20).atZone(ET))) return false;
        if (done.contains("complete") || done.contains("closed")) return true;
        if (day.isBefore(now.toLocalDate().minusDays(179))) {
            System.err.println(day+" outside minute data lookback, left pending");
            return false;
        }
        if (!done.contains("open")) {
            var benchmarks=List.of("SPY","QQQ");
            var calendar=source.fetch(benchmarks,"D",200);
            var states=benchmarks.stream().map(s -> session(day,calendar.getOrDefault(s,List.of()))).toList();
            if (states.stream().allMatch(s -> s==Session.CLOSED)) {
                db.checkpoint(day,"closed");
                return true;
            }
            if (states.contains(Session.UNKNOWN) || states.contains(Session.CLOSED)) return false;
            db.checkpoint(day,"open");
        }

        boolean ok=writeFrames(roots,false);
        var contracts=new ArrayList<String>();
        for (var root : roots) {
            var selected=db.selection(root,day);
            if (selected.size()!=OptionHistory.COMPLETE) {
                var open=db.read(root,"M1",day,day).stream()
                        .filter(c -> c.timestamp().atZone(ET).toLocalTime().equals(LocalTime.of(9,30)))
                        .map(Candle::open).findFirst();
                if (open.isEmpty()) {
                    System.err.println(day+" missing open "+root);
                    ok=false;
                    continue;
                }
                try {
                    selected=OptionHistory.select(root,open.get(),source.nearestChain(root,day));
                } catch (IllegalStateException | IllegalArgumentException | BrokerException error) {
                    if (!StockHistory.allowed(ZonedDateTime.now(ET))) throw error;
                    System.err.println(day+" missing chain "+root);
                    ok=false;
                    continue;
                }
                if (!selected.isEmpty()) db.saveSelection(root,day,open.get(),selected);
            }
            if (selected.size()!=OptionHistory.COMPLETE) {
                System.err.println(day+" incomplete strike selection "+root);
                ok=false;
            }
            contracts.addAll(selected);
        }
        ok &= writeFrames(contracts,true);
        if (ok) db.checkpoint(day,"complete");
        return ok;
    }

    private boolean writeFrames(List<String> symbols, boolean options) throws InterruptedException {
        int size=options?20:10;
        boolean ok=true;
        for (var frame : ArchiveJob.FRAMES) {
            for (int i=0;i<symbols.size();i+=size) {
                var group=symbols.subList(i,Math.min(i+size,symbols.size()));
                String key=frame+":"+String.join(",",group);
                if (done.contains(key)) continue;
                if (writeGroup(group,frame,options)) db.checkpoint(day,key);
                else ok=false;
            }
        }
        return ok;
    }

    private boolean writeGroup(List<String> group, String frame, boolean options) throws InterruptedException {
        // Keep the usual warmup history, then repair any intraday window cut off by the row limit.
        var recent=options ? source.options(group,frame) : source.fetch(group,frame,1200);
        boolean minute=TimeframeSupport.minutesOf(frame)>0;
        var start=day.atTime(4,0).atZone(ET).toInstant();
        var repair=group.stream().filter(symbol -> {
            var series=recent.getOrDefault(symbol,List.of());
            return minute && (series.isEmpty() || series.size()>=1200 &&
                    series.stream().noneMatch(c -> !c.timestamp().isAfter(start))
                    || series.stream().noneMatch(c -> onDay(c)));
        }).toList();
        var dated=repair.isEmpty() ? Map.<String,List<Candle>>of() : source.session(repair,frame,day,options);
        boolean ok=true;
        for (String symbol : group) {
            var input=new ArrayList<>(recent.getOrDefault(symbol,List.of()));
            if (repair.contains(symbol)) {
                var exact=dated.get(symbol);
                if (exact==null || exact.stream().anyMatch(c -> !onDay(c))) {
                    System.err.println(day+" incomplete dated response "+symbol+" "+frame);
                    ok=false;
                    continue;
                }
                input.addAll(exact);
            }
            if (input.isEmpty() && (!options || !dated.containsKey(symbol))) {
                System.err.println(day+" missing response "+symbol+" "+frame);
                ok=false;
                continue;
            }
            var expiry=options?OptionContract.parse(symbol).expiry():LocalDate.MAX;
            var cutoff=now.toLocalDate().minusDays(now.getHour()<20?1:0);
            var rows=ArchiveJob.completed(input,expiry.isAfter(cutoff)?frame:"D",now).stream()
                    .filter(c -> !c.timestamp().atZone(ET).toLocalDate().isAfter(expiry)).toList();
            if (!options && (minute || frame.equals("D")) && rows.stream().noneMatch(this::onDay)) {
                System.err.println(day+" missing stock bars "+symbol+" "+frame);
                ok=false;
                continue;
            }
            db.save(symbol,frame,rows);
            if (frame.equals("M1") && !rows.isEmpty()) {
                // Never combine a truncated recent bucket with a non-contiguous older session.
                for (var n : List.of(2,3)) {
                    var latest=ArchiveJob.completed(recent.getOrDefault(symbol,List.of()),frame,now);
                    if (!latest.isEmpty()) db.save(symbol,"M"+n,ArchiveJob.synthetic(latest,n));
                    var session=rows.stream().filter(this::onDay).toList();
                    if (!session.isEmpty()) db.save(symbol,"M"+n,ArchiveJob.synthetic(session,n));
                }
            }
        }
        return ok;
    }

    private boolean onDay(Candle c) {
        return c.timestamp().atZone(ET).toLocalDate().equals(day);
    }

    public static void main(String[] args) {
        int status=1;
        try (var db=new HistoryArchive()) {
            var path=Path.of(args[0]);
            var day=LocalDate.parse(path.getFileName().toString().substring(0,10));
            var job=new RecoveryJob(db,new StockHistory(),day,ZonedDateTime.now(ET));
            status=job.run(StockHistory.universe(path))?0:2;
        } catch (BrokerException e) {
            System.err.println("Webull history unavailable HTTP "+e.statusCode());
        } catch (Exception e) {
            System.err.println("Recovery deferred: "+e.getClass().getSimpleName());
        }
        System.exit(status);
    }
}
