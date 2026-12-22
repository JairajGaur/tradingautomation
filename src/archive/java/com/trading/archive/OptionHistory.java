package com.trading.archive;

import com.trading.broker.BrokerException;
import com.trading.model.Candle;
import com.trading.option.OptionContract;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.*;
import java.util.*;

import static com.trading.archive.StockHistory.ET;

/** After-hours only. Use the archived session open and the corresponding listed OCC chain. */
final class OptionHistory {
    // The closest listed strike is ATM even when the spot lies between two strikes.
    // Walk actual strikes rather than assuming every root has a fixed interval.
    static final int OTM_STRIKES = 3;
    /** Contracts in a complete daily selection: ITM, ATM and OTM strikes on both sides. */
    static final int COMPLETE = 2 * (OptionContract.MAX_ITM_STRIKES + 1 + OTM_STRIKES);
    static List<String> select(String root, BigDecimal open, List<String> chain) {
        if (chain.isEmpty()) return List.of();
        var expiry = OptionContract.parse(chain.get(0)).expiry();
        var selected = new ArrayList<String>();
        for (var side : OptionContract.Type.values()) {
            OptionContract.nearby(chain, root, expiry, side, open, OTM_STRIKES, OptionContract.MAX_ITM_STRIKES).stream()
                    .map(OptionContract::occSymbol).forEach(selected::add);
        }
        return selected;
    }

    static int sync(HistoryArchive db, StockHistory source) throws InterruptedException, IOException {
        return sync(db,source,StockHistory.universe(Path.of("src/main/resources/universe.txt")));
    }

    static int sync(HistoryArchive db, StockHistory source, List<String> roots) throws InterruptedException {
        int failures = 0;
        var contracts = new ArrayList<String>();
        for (String root : roots) {
            var day = db.latest(root,"M1");
            if (day == null || day.isBefore(LocalDate.now(ET).minusDays(7))) {
                System.err.println(root+" missing recent archived stock data");
                failures++;
                continue;
            }
            var open = db.read(root,"M1",day,day).stream()
                    .filter(c -> c.timestamp().atZone(ET).toLocalTime().equals(LocalTime.of(9,30)))
                    .map(Candle::open).findFirst();
            if (open.isEmpty()) {
                System.err.println(root+" missing 09:30 open for "+day);
                failures++;
                continue;
            }
            List<String> selection;
            try {
                selection = select(root,open.get(),source.nearestChain(root,day));
            } catch (IllegalArgumentException | IllegalStateException | BrokerException e) {
                if (!StockHistory.allowed(ZonedDateTime.now(ET))) throw e;
                System.err.println(root+" metadata unavailable "+e.getClass().getSimpleName());
                failures++;
                continue;
            }
            if (selection.size() != COMPLETE) failures++;
            if (!selection.isEmpty()) db.saveSelection(root,day,open.get(),selection);
            contracts.addAll(selection);
            System.out.println(root+" "+day+" contracts="+selection.size());
        }
        for (String frame : ArchiveJob.FRAMES) {
            int total = 0, pre = 0, empty = 0;
            for (int i=0; i<contracts.size(); i+=20) {
                var group = contracts.subList(i,Math.min(i+20,contracts.size()));
                Map<String,List<Candle>> batch;
                try {
                    batch = source.options(group,frame);
                } catch (BrokerException e) {
                    System.err.println("Options "+frame+" HTTP "+e.statusCode()+" batch="+i);
                    if (e.statusCode()!=400 && e.statusCode()!=417) return failures+1;
                    failures++;
                    continue;
                }
                for (var occ : group) {
                    var now = ZonedDateTime.now(ET);
                    LocalDate cutoff = now.toLocalDate().minusDays(now.getHour()<20?1:0);
                    // Once expired, the final weekly, monthly and annual buckets cannot change.
                    var expiry = OptionContract.parse(occ).expiry();
                    var rows = ArchiveJob.completed(batch.getOrDefault(occ,List.of()),
                            expiry.isAfter(cutoff) ? frame : "D",now).stream()
                            .filter(c -> !c.timestamp().atZone(ET).toLocalDate().isAfter(expiry)).toList();
                    if (rows.isEmpty()) { empty++; continue; }
                    db.save(occ,frame,rows);
                    if (frame.equals("M1")) {
                        for (int n : List.of(2,3)) db.save(occ,"M"+n,ArchiveJob.synthetic(rows,n));
                        pre += (int)rows.stream().filter(c -> c.timestamp().atZone(ET).toLocalTime()
                                .isBefore(LocalTime.of(9,30))).count();
                    }
                    total += rows.size();
                }
            }
            System.out.println("Options "+frame+" bars="+total+" empty="+empty+(frame.equals("M1")?" PRE="+pre:""));
            if (frame.equals("M1")) failures+=empty;
        }
        System.out.println("Option archive failures="+failures);
        return failures;
    }
}
