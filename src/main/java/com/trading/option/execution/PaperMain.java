package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.List;
import java.util.function.Predicate;

/** Simulated orders only. Spring supplies a read-only market adapter and the report sink. */
class PaperMain extends OptionEngine {
    private final ObjectMapper json;
    private final Path directory;
    private final Predicate<String> send;
    private Instant processed;
    private LocalDate finished;
    PaperMain(Clock clock, Path directory, OptionMarketData market, ObjectMapper json, Predicate<String> send) {
        super(clock,market);
        rules=Rules.from(k->System.getenv("OPTIONS_"+k.replace('-','_').toUpperCase(java.util.Locale.ROOT)));
        this.json=json;
        this.directory=directory;
        this.send=send;
        ema20Entry=Files.isRegularFile(directory.resolve("EMA20_ENTRY"));
    }
    @Override boolean stopped() { return !Files.notExists(directory.resolve("HALT")); }
    @Override void arm(boolean entry) {
        require(regular(clock.instant()) && (!entry || window() && !stopped()));
    }
    @Override boolean paperUniverse() { return true; }
    @Override void authorize(OptionPlan plan,int contracts) { /* Measure signals independently of simulated buying power. */ }
    @Override LocalTime closeTime() { return exchangeClose(LocalDate.now(clock)); }
    static Path pauseFile(Path directory) { return directory.resolve("PAPER_ENTRIES_PAUSED"); }

    void tick(boolean finalDay) throws IOException {
        try(var book=new OptionLedger(directory,LocalDate.now(clock),json,rules.limits().initial)) {
            var s=book.state;
            require(s.mode==null || "PAPER".equals(s.mode));
            s.mode="PAPER";
            s.entriesPaused=!Files.notExists(pauseFile(directory));
            var broker=new PaperOptionBroker(s,rules);
            boolean done=!LocalTime.now(clock).isBefore(flattenAt());
            try {
                if(regular(clock.instant())) {
                    cycle(book,broker,true,true,true);
                    // Simulated cancel acknowledgements are immediate. Use the same state machine.
                    for(int i=0;i<4;i++) for(var p:List.copyOf(s.positions.values())) {
                        if(p.flatten || !p.cancellations.isEmpty())
                            new OptionLifecycle(book,broker,p).reconcile(clock.instant().getEpochSecond(),
                                    p.flatten,true,false,()->null);
                    }
                }
            } finally {
                s.markEquity();
                s.done=done && s.positions.isEmpty();
                OptionReport.publish(book,send);
                if(s.done && s.messages.isEmpty()) finished=LocalDate.now(clock);
            }
        }
    }
    // The fast path has no indicator calculations or entry logic.
    boolean protect(boolean finalDay) throws IOException {
        if(!regular(clock.instant())) return false;
        try(var book=new OptionLedger(directory,LocalDate.now(clock),json,rules.limits().initial)) {
            var s=book.state;
            require("PAPER".equals(s.mode));
            var broker=new PaperOptionBroker(s,rules);
            s.configure(rules,closeTime());
            var symbols=s.positions.values().stream().filter(p->p.fill!=null && !p.flatten)
                    .map(p->p.active.plan().symbol()).distinct().toList();
            if(symbols.isEmpty()) return false;
            var rows=new java.util.ArrayList<OptionMarketData.Quote>();
            for(int i=0;i<symbols.size();i+=3)
                rows.addAll(market.quotes(symbols.subList(i,Math.min(i+3,symbols.size()))));
            long now=clock.millis();
            boolean changed=false;
            for(var p:List.copyOf(s.positions.values())) {
                for(var row:rows) {
                    if(!broker.quote(p,row.symbol(),row.millis(),row.price(),now)) continue;
                    changed=true;
                    if(broker.held(p.active)==0)
                        new OptionLifecycle(book,broker,p).reconcile(now/1000,false,true,false,()->null);
                    break;
                }
            }
            if(changed) s.markEquity();
            if(!s.messages.isEmpty()) OptionReport.publish(book,send);
            else if(changed) book.save();
            return !s.positions.isEmpty();
        }
    }

    synchronized void poll() throws IOException {
        var now=clock.instant();
        var day=LocalDate.now(clock);
        if(!regular(now) || day.equals(finished)) return;
        var last=lastBar();
        boolean finalDay=day.equals(LocalDate.of(2026,12,28));
        if(!last.equals(processed) && LocalTime.now(clock).getSecond()>=6) {
            ema20Entry=Files.isRegularFile(directory.resolve("EMA20_ENTRY"));
            // Avoid repeatedly entering a failed signal scan in the same minute.
            processed=last;
            tick(finalDay);
        }
        if(processed!=null && processed.atZone(clock.getZone()).toLocalDate().equals(day)
                && !day.equals(finished)) protect(finalDay);
    }
}
