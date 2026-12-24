package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.model.Candle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class OptionPortfolioTest {
    @TempDir Path directory;
    private final LocalDate day=LocalDate.of(2026,12,18);
    private final Instant start=Instant.parse("2026-12-18T17:00:00Z");
    private final ObjectMapper json=new ObjectMapper();

    static int stockPrice(int i,int end,int side) {
        return end-side*(i< -31?100:i<=-30?110:i< -15?50:0);
    }
    private Candle bar(String symbol,int minute,int cents) {
        var value=cents==405?new BigDecimal("0.405"):BigDecimal.valueOf(cents,2);
        return new Candle(symbol,start.plusSeconds(60L*minute),value,value,value,value,minute==-1?200:10);
    }
    private OptionEngine engine(int minute) { return engine(minute,false); }
    private OptionEngine engine(int minute,boolean stocks) {
        return new TestPaperEngine(Clock.fixed(start.plusSeconds(60L*minute+7),ZoneOffset.UTC),directory) {
            @Override List<String> chain(String root,LocalDate date) {
                return List.of(root+"261218C00100000",root+"261218P00098000");
            }
            @Override boolean listed(String root, LocalDate date) { return (root.length()==4)==stocks; }
            @Override List<Candle> data(String symbol) {
                var list=new ArrayList<Candle>();
                if(symbol.length()<=4) {
                    for(int i=-660;i<minute;i++) {
                        int priorSessions=i< -540?2:i< -150?1:0;
                        list.add(bar(symbol,i-priorSessions*1050,stockPrice(i,10000,1)));
                    }
                } else if(symbol.endsWith("C00100000")) {
                    for(int i=-75;i<minute;i++) list.add(bar(symbol,i,i< -2?40:i==-2?405:
                            i==1 && symbol.startsWith("SPY")?80:41));
                }
                return list;
            }
        };
    }
    /** Test clock that only moves when the test advances it. The engine re-zones its clock to New York. */
    private static final class MovingClock extends Clock {
        private final ZoneId zone;
        private final java.util.concurrent.atomic.AtomicReference<Instant> time;
        MovingClock(ZoneId zone,java.util.concurrent.atomic.AtomicReference<Instant> time) { this.zone=zone; this.time=time; }
        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId other) { return new MovingClock(other,time); }
        @Override public Instant instant() { return time.get(); }
    }
    @Test void lateLatestMinuteIsRescannedWithoutCountingANewCheckOrStackingGaps() throws Exception {
        var base=engine(0,true);
        var fetches=new java.util.concurrent.atomic.AtomicInteger();
        var published=new java.util.concurrent.atomic.AtomicBoolean(false);
        var latest=start.minusSeconds(60);
        var time=new java.util.concurrent.atomic.AtomicReference<>(base.clock.instant());
        Clock moving=new MovingClock(ZoneOffset.UTC,time);
        var late=new TestPaperEngine(moving,directory) {
            @Override List<String> chain(String root,LocalDate date) { return base.chain(root,date); }
            @Override boolean listed(String root,LocalDate date) { return base.listed(root,date); }
            @Override List<Candle> data(String symbol) {
                var list=new ArrayList<>(base.data(symbol));
                if(symbol.endsWith("C00100000") && symbol.length()>4) {
                    fetches.incrementAndGet();
                    if(!published.get()) list.removeIf(c->c.timestamp().equals(latest)); // broker is late
                }
                return list;
            }
        };
        try(var book=new OptionLedger(directory,day,json)) {
            book.state.mode="PAPER";
            var broker=new PaperOptionBroker(book.state);
            late.cycle(book,broker,true,true,true);
            assertEquals(1,book.state.checks);
            int stillMissing=book.state.gaps;
            assertTrue(stillMissing>0);
            var firstScan=late.lastScan;
            late.cycle(book,broker,true,true,true);          // too soon: rescans are spaced, not burst
            assertSame(firstScan,late.lastScan);
            time.set(time.get().plusSeconds(10));
            late.cycle(book,broker,true,true,true);          // first rescan, still missing
            assertEquals(1,book.state.checks);
            assertEquals(stillMissing,book.state.gaps);      // replaced, not accumulated
            assertTrue(book.state.positions.isEmpty());      // no signal without the latest minute
            published.set(true);
            time.set(time.get().plusSeconds(10));
            late.cycle(book,broker,true,true,true);          // second rescan, minute published
            assertEquals(1,book.state.checks);
            assertEquals(0,book.state.gaps);                 // every late strike recovered
            assertFalse(book.state.positions.isEmpty());     // the signal is no longer lost
            var scan=late.lastScan;
            long scanned=book.state.scanned;
            late.cycle(book,broker,true,true,true);          // nothing late, so no further scan
            assertSame(scan,late.lastScan);
            assertEquals(scanned,book.state.scanned);
            assertEquals(1,book.state.checks);
        }
    }
    @Test void premarketCanBlockAnOtherwiseValidCall() {
        var e=engine(0,true);
        String call="SPCX261218C00100000";
        var limit=new BigDecimal("0.41");
        assertNotNull(e.preview(call,limit));
        var stock=e.data("SPCX");
        for(int i=-480;i< -150;i++) stock.add(bar("SPCX",i,11000));
        stock.sort(Comparator.comparing(Candle::timestamp));
        var withPre=new TestPaperEngine(e.clock,directory) {
            @Override boolean listed(String root, LocalDate date) { return true; }
            @Override List<String> chain(String root,LocalDate date) { return List.of(call); }
            @Override List<Candle> data(String symbol) { return symbol.equals("SPCX")?stock:e.data(symbol); }
        };
        var failure=assertThrows(IllegalArgumentException.class,()->withPre.preview(call,limit));
        assertTrue(failure.getMessage().contains("EMA600"));
    }

    @Test void breakoutKeepsThreeAndStopsUseTwoWithoutLoosening() {
        var engine=engine(0,true);
        String symbol="SPCX261218C00100000";
        var bars=engine.data(symbol);
        var last=start.minusSeconds(60);
        var slow=com.trading.indicator.SupertrendCalculator.latest(bars,7,BigDecimal.valueOf(3)).supertrend();
        var fast=com.trading.indicator.SupertrendCalculator.latest(bars,7,BigDecimal.valueOf(2)).supertrend();
        assertNotEquals(slow,fast);
        assertEquals(slow,engine.breakoutLine(symbol,last));
        var plan=engine.preview(symbol,new BigDecimal("0.41"));
        assertEquals(fast,OptionSignals.stopLine(bars));
        assertEquals(OptionPlan.protectiveStop(fast),plan.stop());
        var p=new OptionLedger.Position();
        p.active=OptionBroker.Ticket.newTicket(plan);
        p.stop=BigDecimal.ZERO;
        assertEquals(plan.stop(),engine.nextStop(p,last));
        p.stop=new BigDecimal("0.40");
        assertEquals(p.stop,engine.nextStop(p,last));
        assertEquals(new BigDecimal("0.48"),OptionPlan.protectiveStop(new BigDecimal("0.50584692")));
    }

    @Test void fiveMinuteWickNeedsCompletedBreakAndContinuousHistory() {
        var list=new ArrayList<Candle>();
        for(int i=-600;i< -55;i++) list.add(bar("SPY",i,9000));
        for(int i=-55;i<0;i++)
            list.add(bar("SPY",i,i< -5?10000:i==-3?10300:i==-1?9850:9900));
        assertNull(OptionSignals.rejection(list));
        list.add(bar("SPY",0,9800));
        assertEquals(start.minusSeconds(300),OptionSignals.rejection(list));
        var below=new ArrayList<>(list);
        for(int i=0;i<545;i++) below.set(i,bar("SPY",i-600,11000));
        assertNull(OptionSignals.rejection(below));
        list.add(bar("SPY",1,10400));
        list.add(bar("SPY",2,9700));
        assertNull(OptionSignals.rejection(list));
        list.remove(601);
        list.remove(600);
        assertNull(OptionSignals.rejection(list));
    }

    @Test void confirmedWickCanEnterPutAboveEmaButManualPutCannot() throws Exception {
        var e=new TestPaperEngine(Clock.fixed(start.plusSeconds(67),ZoneOffset.UTC),directory) {
            @Override List<String> chain(String root,LocalDate date) {
                return List.of(root+"261218C00100000",root+"261218P00098000");
            }
            @Override boolean listed(String root,LocalDate date) { return root.equals("SPY"); }
            @Override List<Candle> data(String symbol) {
                var bars=new ArrayList<Candle>();
                if(symbol.equals("SPY")) {
                    for(int i=-600;i<=0;i++) {
                        int prior=i< -540?2:i< -150?1:0;
                        bars.add(bar(symbol,i-prior*1050,i< -55?9000:i< -5?10000:i==-3?10300:i==-1?9850:i==0?9800:9900));
                    }
                } else if(symbol.equals("SPY261218P00098000")) {
                    for(int i=-74;i<=0;i++) bars.add(bar(symbol,i,i< -1?40:i==-1?405:41));
                    var b=bars.remove(74);
                    bars.add(new Candle(symbol,start,b.open(),b.high(),b.low(),b.close(),200));
                }
                return bars;
            }
        };
        assertThrows(IllegalArgumentException.class,()->e.preview("SPY261218P00098000",new BigDecimal("0.41")));
        try(var book=new OptionLedger(directory,day,json)) {
            book.state.mode="PAPER";
            e.cycle(book,new PaperOptionBroker(book.state),true,true,true);
            assertTrue(book.state.positions.get("SPY").signal.contains("-wick-"));
            assertTrue(book.state.messages.get(0).contains("Whack-a-Mole 5M"));
            assertTrue(book.state.messages.get(0).contains("15M exempt"));
        }
    }

    @Test void researchAllowsAllSixSymbols() throws Exception {
        try(var book=new OptionLedger(directory,day,json)) {
            var s=book.state;
            s.mode="PAPER";
            var broker=new PaperOptionBroker(s);
            for(String root:List.of("SPY","QQQ","IWM")) {
                var plan=OptionExecutionTest.plan();
                var ticket=OptionBroker.Ticket.newTicket(new OptionPlan(root+plan.symbol().substring(3),
                        plan.limit(),plan.target(),plan.stop()));
                s.reserve(ticket,root,start.getEpochSecond());
                broker.place(ticket);
            }
            engine(0,true).cycle(book,broker,true,true,true);
            assertEquals(Set.copyOf(OptionPlan.roots(true)),s.positions.keySet());
            for(String root:List.of("SPCX","TSLA","NVDA"))
                assertTrue(s.messages.stream().anyMatch(m->m.startsWith("PAPER SIGNAL |") && m.contains(root)));
            assertEquals(3,s.alerted.size());
            assertTrue(s.trades.isEmpty());
        }
    }

    @Test void oneCalendarDayFallbackOnlyForStocks() {
        var next=day.plusDays(1);
        var e=new TestPaperEngine(Clock.fixed(start,ZoneOffset.UTC),directory) {
            @Override List<String> chain(String root,LocalDate date) {
                return List.of(root+"261218C00100000",root+"261218P00098000");
            }
            @Override boolean listed(String root,LocalDate date) {
                return root.equals("TSLA") || (!root.equals("NVDA") && next.equals(date));
            }
        };
        assertEquals(day,e.selectedExpiry("TSLA",day));
        assertEquals(next,e.selectedExpiry("SPCX",day));
        assertNull(e.selectedExpiry("NVDA",day));
        assertNull(e.selectedExpiry("QQQ",day));
        assertEquals(next,OptionPlan.contract("SPCX261219P00150000",day,true).expiry());
        assertEquals(next,OptionPlan.contract("TSLA261219C00375000",day,false).expiry());
        assertThrows(IllegalArgumentException.class,()->OptionPlan.contract("SPY261219C00700000",day,true));
        assertThrows(IllegalArgumentException.class,()->OptionPlan.contract("NVDA261221P00130000",day,true));
    }

    @Test void sameDayEntryCutoffTracksEasternTimeAndAllowsLaterExpiry() {
        for(String date:List.of("2026-12-18","2026-07-15")) {
            LocalDate d=LocalDate.parse(date);
            Instant cutoff=d.atTime(14,30).atZone(ZoneId.of("America/New_York")).toInstant();
            assertFalse(OptionEngine.expiredEntryWindow(d,cutoff.minusSeconds(1)));
            assertTrue(OptionEngine.expiredEntryWindow(d,cutoff));
            assertFalse(OptionEngine.expiredEntryWindow(d.plusDays(1),cutoff.plusSeconds(60)));
        }
    }

    @Test void irregularChain() {
        var symbols=List.of("NVDA261218C00138000","NVDA261218C00139000","NVDA261218C00141000",
                "NVDA261218C00145000","NVDA261218P00140000","NVDA261219C00140000","SPCX261218C00140000");
        var picks=com.trading.option.OptionContract.nearby(symbols,"NVDA",day,
                com.trading.option.OptionContract.Type.CALL,new BigDecimal("138.5"),2);
        assertEquals(symbols.subList(1,4),picks.stream().map(c->c.occSymbol()).toList());
        assertTrue(com.trading.option.OptionContract.nearby(List.of(),"NVDA",day,
                com.trading.option.OptionContract.Type.PUT,BigDecimal.TEN,2).isEmpty());
    }
    @Test void itmStrikesAddTheInTheMoneySideWithoutChangingTheOtmLadder() {
        var C=com.trading.option.OptionContract.Type.CALL;
        var P=com.trading.option.OptionContract.Type.PUT;
        var symbols=new ArrayList<String>();
        for(int k=724;k<=731;k++) { symbols.add("SPY261218C00"+k+"000"); symbols.add("SPY261218P00"+k+"000"); }
        java.util.function.Function<List<com.trading.option.OptionContract>,List<Integer>> strikes=
                l->l.stream().map(c->c.strike().intValueExact()).toList();
        var spot=new BigDecimal("727.62");
        // Default is unchanged: nearest strike (728) and outward only.
        assertEquals(List.of(728,729,730),strikes.apply(com.trading.option.OptionContract.nearby(symbols,"SPY",day,C,spot,2)));
        assertEquals(List.of(728,729,730),strikes.apply(com.trading.option.OptionContract.nearby(symbols,"SPY",day,C,spot,2,0)));
        // One in-the-money strike adds the 727 call ahead of the same OTM ladder.
        assertEquals(List.of(727,728,729,730),strikes.apply(com.trading.option.OptionContract.nearby(symbols,"SPY",day,C,spot,2,1)));
        assertEquals(List.of(726,727,728,729,730),strikes.apply(com.trading.option.OptionContract.nearby(symbols,"SPY",day,C,spot,2,2)));
        // PUTs mirror it: the in-the-money side is above the ATM strike.
        assertEquals(List.of(728,727,726),strikes.apply(com.trading.option.OptionContract.nearby(symbols,"SPY",day,P,spot,2)));
        assertEquals(List.of(729,728,727,726),strikes.apply(com.trading.option.OptionContract.nearby(symbols,"SPY",day,P,spot,2,1)));
        // When 727 is already nearest (SPY 727.44), one ITM strike adds 726.
        assertEquals(List.of(726,727,728),strikes.apply(com.trading.option.OptionContract.nearby(symbols,"SPY",day,C,new BigDecimal("727.44"),1,1)));
        // The chain edge limits it; no strikes are invented.
        assertEquals(List.of(724,725),strikes.apply(com.trading.option.OptionContract.nearby(symbols,"SPY",day,C,new BigDecimal("724.1"),1,3)));
        // A plan for the ITM strike is eligible only when the side allows it.
        var limits=OptionEngine.Rules.from(Map.of("call-itm-strikes","1","call-mode","custom")::get).limits();
        assertEquals(1,limits.call.itm);
        assertEquals(0,limits.put.itm);
        assertEquals(0,OptionEngine.Rules.from(k->null).limits().call.itm);
    }
    @Test void oneMissingProtectiveLineSkipsOnlyThatStrike() throws Exception {
        String invalid="SPY261218C00100000", valid="SPY261218C00101000";
        var fixture=engine(0);
        var e=new TestPaperEngine(Clock.fixed(start.plusSeconds(7),ZoneOffset.UTC),directory) {
            @Override boolean listed(String r,LocalDate d) { return r.equals("SPY") && day.equals(d); }
            @Override List<String> chain(String r,LocalDate d) { return List.of(invalid,valid); }
            @Override List<Candle> data(String s) {
                if(!s.equals(valid)) return fixture.data(s);
                return fixture.data(invalid).stream().map(b->new Candle(valid,b.timestamp(),b.open(),
                        b.high(),b.low(),b.close(),b.volume())).toList();
            }
        };
        try(var mock=org.mockito.Mockito.mockStatic(OptionSignals.class, invocation->{
            if(invocation.getMethod().getName().equals("stopLine")) {
                List<Candle> candles=invocation.getArgument(0);
                if(candles.get(0).ticker().equals(invalid)) return null;
            }
            return invocation.callRealMethod();
        });var book=new OptionLedger(directory,day,json)) {
            book.state.mode="PAPER";
            e.cycle(book,new PaperOptionBroker(book.state),true,true,true);
            assertEquals(1,book.state.alerted.size());
            assertEquals(1,book.state.missingStopLines);
            assertTrue(book.state.alerted.iterator().next().startsWith(valid));
            assertEquals(valid,book.state.positions.get("SPY").active.plan().symbol());
        }
    }

    @Test void stockUniverseIsSharedAndPaperAllowsAdditionalSlots() throws Exception {
        try(var book=new OptionLedger(directory,day,json)) {
            book.state.mode="PAPER";
            engine(0,true).cycle(book,new PaperOptionBroker(book.state),true,true,true);
            assertEquals(Set.of("SPCX","TSLA","NVDA"),book.state.positions.keySet());
            assertFalse(book.state.full());
            for(var root:book.state.positions.keySet()) {
                assertEquals(root,OptionPlan.contract(root+"261218C00100000",day).underlying());
                assertTrue(OptionReport.render(List.of(book.state)).contains(root+" |"));
            }
            book.state.reserve(OptionBroker.Ticket.newTicket(OptionExecutionTest.plan()),"fourth",1);
            assertEquals(4,book.state.positions.size());
        }
    }
    @Test void identicalDecisionsForIdenticalFillsAndIndependentPositionsAcrossRestarts() throws Exception {
        String baseline=null;
        for(String mode:List.of("PAPER","SANDBOX","LIVE")) {
            var path=directory.resolve(mode);
            for(int i=0;i<=2;i++) try(var book=new OptionLedger(path,day,json)) {
                var s=book.state;
                s.mode=mode;
                engine(i).cycle(book,new PaperOptionBroker(s),true,true,true);
                assertEquals(i==2?2:3,s.positions.size());
                if(i==0) assertEquals(3,s.messages.size());
                if(i==1) assertEquals(6,s.messages.size());
                if(i==2) {
                    assertEquals(Set.of("QQQ","IWM"),s.positions.keySet());
                    assertEquals(21,s.realized().intValueExact());
                    assertEquals(7,s.messages.size());
                    var result=(s.messages+OptionReport.render(List.of(s))).replace(mode,"MODE");
                    if(baseline==null) baseline=result;
                    else assertEquals(baseline,result);
                    var sent=new ArrayList<String>();
                    OptionReport.publish(book,m->false);
                    assertEquals(7,s.messages.size());
                    OptionReport.publish(book,sent::add);
                    assertEquals(7,sent.size());
                    assertFalse(Files.exists(path.resolve(day+".html")));
                    assertFalse(Files.exists(path.resolve(day+".md")));
                    assertFalse(Files.exists(path.resolve("final.md")));
                    assertTrue(s.messages.isEmpty());
                }
            }
        }
    }
    @Test void profitableCallUsesExistingStopThenSupervisedRejectionExit() throws Exception {
        var cfg=OptionEngine.Rules.from(Map.of("st-exits","true","st-frames","1",
                "paper-guardrails","true","initial-balance","500")::get);
        var ticket=OptionBroker.Ticket.newTicket(OptionExecutionTest.plan());
        try(var book=new OptionLedger(directory,day,json,cfg.limits().initial)) {
            var s=book.state;
            s.mode="PAPER";
            s.configure(cfg,LocalTime.of(16,0));
            var broker=new PaperOptionBroker(s,cfg);
            s.reserve(ticket,"play",start.minusSeconds(180).getEpochSecond());
            broker.place(ticket);
            var p=s.positions.get("SPY");
            p.opened=p.submitted;
            p.fill=BigDecimal.ONE;
            p.simulated.put(ticket.entry(),new OptionBroker.Detail("entry","FILLED",p.fill,BigDecimal.ONE,"MASTER",p.fill));
            for(int i=0;i<2;i++) {
                int minute=i;
                var worker=new TestPaperEngine(engine(i).clock,directory) {
                    @Override List<Candle> data(String symbol) {
                        var bars=new ArrayList<Candle>();
                        for(int m=-650;m<minute;m++) {
                            var price=BigDecimal.valueOf(100);
                            if(!symbol.equals("SPY")) bars.add(bar(symbol,m,110));
                            else if(m==0) bars.add(new Candle(symbol,start,BigDecimal.valueOf(104),
                                    BigDecimal.valueOf(107),BigDecimal.valueOf(99),BigDecimal.valueOf(103),100));
                            else bars.add(new Candle(symbol,start.plusSeconds(60L*m),price,
                                    BigDecimal.valueOf(101),BigDecimal.valueOf(99),price,100));
                        }
                        return bars;
                    }
                };
                worker.rules=cfg;
                worker.cycle(book,broker,false,true,true);
                if(i==0) {
                    assertEquals(0,BigDecimal.ONE.compareTo(p.stop));
                    assertFalse(p.flatten);
                }
            }
            assertTrue(p.levelExit && p.flatten);
            for(int i=0;i<3;i++) new OptionLifecycle(book,broker,p).reconcile(start.getEpochSecond()+70,true,true,false,()->null);
            assertTrue(s.positions.isEmpty());
            assertEquals(1,s.trades.size());
            assertEquals("ST rejection",s.trades.get(0).reason());
            assertEquals(10,s.realized().intValueExact());
        }
    }

    @Test void stockSessionGateRejectsContinuationButLeavesFreshAndReversalAvailable() throws Exception {
        var worker=engine(0,true);
        String symbol="SPCX261218C00100000";
        worker.rules=OptionEngine.Rules.from(Map.of("symbols","SPCX","call-continuation-stock-gate","true",
                "call-setups","continuation,reversal,fresh","call-continuation-min-stock-adx","0")::get);
        try(var book=new OptionLedger(directory,day,json)) {
            book.state.mode="PAPER";
            var broker=new PaperOptionBroker(book.state,worker.rules);
            var error=assertThrows(IllegalArgumentException.class,()->worker.enter(broker,book,symbol,new BigDecimal("0.41"),
                    symbol+"-continuation-"+start.minusSeconds(300),worker.lastBar()));
            assertTrue(error.getMessage().startsWith("Continuation"),error.getMessage());
            assertTrue(book.state.positions.isEmpty());
            worker.enter(broker,book,symbol,new BigDecimal("0.41"),
                    symbol+"-reversal-"+start.minusSeconds(120),worker.lastBar());
            assertTrue(book.state.positions.get("SPCX").signal.contains("-reversal-"));
        }
        // The optional Continuation filter never reclassifies or suppresses a Fresh entry.
        try(var book=new OptionLedger(directory.resolve("fresh"),day,json)) {
            book.state.mode="PAPER";
            var broker=new PaperOptionBroker(book.state,worker.rules);
            worker.enter(broker,book,symbol,new BigDecimal("0.41"),
                    symbol+"-fresh-"+start.minusSeconds(120),worker.lastBar());
            assertTrue(book.state.positions.get("SPCX").signal.contains("-fresh-"));
        }
    }

    @Test void stockStDirectionGatePlaysCallOnUpAndPutOnDown() throws Exception {
        var fixture=engine(0,true);
        for(boolean gate:List.of(false,true)) {
            var dir=Files.createTempDirectory(directory,"stock-st");
            var worker=new TestPaperEngine(fixture.clock,dir) {
                @Override boolean listed(String root,LocalDate d) { return true; }
                @Override List<String> chain(String root,LocalDate d) { return fixture.chain(root,d); }
                @Override List<Candle> data(String symbol) {
                    if(symbol.length()<=4) return fixture.data(symbol);
                    return fixture.data("SPY261218C00100000").stream().map(b->new Candle(symbol,b.timestamp(),
                            b.open(),b.high(),b.low(),b.close(),b.volume())).toList();
                }
            };
            worker.rules=OptionEngine.Rules.from(Map.ofEntries(Map.entry("symbols","SPY"),
                    Map.entry("call-mode","custom"),Map.entry("put-mode","custom"),
                    Map.entry("call-stock-ema","false"),Map.entry("put-stock-ema","false"),
                    Map.entry("call-stock-trend","false"),Map.entry("put-stock-trend","false"),
                    Map.entry("call-min-stock-adx","0"),Map.entry("put-min-stock-adx","0"),
                    Map.entry("call-stock-st-direction",Boolean.toString(gate)),
                    Map.entry("put-stock-st-direction",Boolean.toString(gate)))::get);
            assertEquals(1,StockContext.stDirection(worker.data("SPY"),5));
            assertNotNull(worker.preview("SPY261218C00100000",new BigDecimal("0.41")));
            if(gate) assertThrows(IllegalArgumentException.class,()->worker.preview("SPY261218P00098000",new BigDecimal("0.41")));
            else assertNotNull(worker.preview("SPY261218P00098000",new BigDecimal("0.41")));
            try(var book=new OptionLedger(dir,day,json)) {
                book.state.mode="PAPER";
                worker.cycle(book,new PaperOptionBroker(book.state,worker.rules),true,true,true);
                assertTrue(book.state.positions.containsKey("SPY"));
                assertTrue(book.state.positions.get("SPY").signal.contains("C00100000"));
                if(gate) assertEquals("Stock ST direction",worker.lastScan.get("SPY PUT"));
            }
        }
        var option=new TestPaperEngine(fixture.clock,directory) {
            @Override boolean listed(String root,LocalDate d) { return true; }
            @Override List<String> chain(String root,LocalDate d) { return fixture.chain(root,d); }
            @Override List<Candle> data(String symbol) {
                if(symbol.length()<=4) return fixture.data(symbol);
                return fixture.data("SPY261218C00100000").stream().map(b->new Candle(symbol,b.timestamp(),
                        b.open(),b.high(),b.low(),b.close(),b.volume())).toList();
            }
        };
        option.rules=OptionEngine.Rules.from(Map.of("symbols","SPY","put-mode","option",
                "put-stock-st-direction","true")::get);
        assertNotNull(option.preview("SPY261218P00098000",new BigDecimal("0.41")));
    }

    @Test void stockOrbGateBlocksInsideRangeCallOnlyWhenEnabled() throws Exception {
        var fixture=engine(0);
        for(boolean gate:List.of(false,true)) {
            var dir=Files.createTempDirectory(directory,"range");
            var worker=new TestPaperEngine(fixture.clock,dir) {
                @Override boolean listed(String root,LocalDate d) { return true; }
                @Override List<String> chain(String root,LocalDate d) { return fixture.chain(root,d); }
                @Override List<Candle> data(String symbol) {
                    var bars=fixture.data(symbol);
                    if(symbol.equals("SPY")) {
                        var b=bars.get(510); // 09:30 ET
                        bars.set(510,new Candle(symbol,b.timestamp(),b.open(),BigDecimal.valueOf(101),
                                b.low(),b.close(),b.volume()));
                    }
                    return bars;
                }
            };
            worker.rules=OptionEngine.Rules.from(Map.of("symbols","SPY","setups","fresh,reversal,continuation,orb",
                    "call-orb-gate",Boolean.toString(gate))::get);
            assertEquals(0,StockContext.opening(worker.data("SPY"),worker.rules.limits()).side());
            String call="SPY261218C00100000";
            if(gate) assertThrows(IllegalArgumentException.class,()->worker.preview(call,new BigDecimal("0.41")));
            else assertNotNull(worker.preview(call,new BigDecimal("0.41")));
            try(var book=new OptionLedger(dir,day,json)) {
                book.state.mode="PAPER";
                worker.cycle(book,new PaperOptionBroker(book.state,worker.rules),true,true,true);
                assertEquals(!gate,book.state.positions.containsKey("SPY"));
                if(!gate) assertFalse(book.state.positions.get("SPY").signal.contains("-orb-"));
            }
        }
    }

    @Test void confirmedOrbStillNeedsAnEnabledOptionSetupOnEitherSide() throws Exception {
        var fixture=engine(0);
        for(int direction:List.of(1,-1)) {
            String side=direction>0?"call":"put";
            String other=direction>0?"put":"call";
            String symbol="SPY261218"+(direction>0?"C00100000":"P00098000");
            for(String selected:List.of("reversal","continuation","")) {
                var dir=Files.createTempDirectory(directory,"orb-parent");
                var worker=new TestPaperEngine(fixture.clock,dir) {
                    @Override boolean listed(String root,LocalDate date) { return true; }
                    @Override List<String> chain(String root,LocalDate date) { return List.of(symbol); }
                    @Override List<Candle> quarterHours(String root) { return quarters(root,clock,direction); }
                    @Override List<Candle> data(String name) {
                        if(!name.equals("SPY")) {
                            return fixture.data("SPY261218C00100000").stream().map(b->new Candle(name,b.timestamp(),
                                    b.open(),b.high(),b.low(),b.close(),b.volume())).toList();
                        }
                        var stock=new ArrayList<>(fixture.data(name));
                        var b=stock.get(stock.size()-1);
                        stock.set(stock.size()-1,new Candle(name,b.timestamp(),new BigDecimal("99.99"),
                                b.high(),BigDecimal.valueOf(99),b.close(),200));
                        if(direction>0) return stock;
                        var pivot=BigDecimal.valueOf(200);
                        return stock.stream().map(c->new Candle(name,c.timestamp(),pivot.subtract(c.open()),
                                pivot.subtract(c.low()),pivot.subtract(c.high()),pivot.subtract(c.close()),c.volume())).toList();
                    }
                };
                worker.rules=OptionEngine.Rules.from(Map.of("symbols","SPY",side+"-setups",selected,
                        side+"-orb-gate","true",other+"-mode","off")::get);
                assertNotNull(StockContext.opening(worker.data("SPY"),worker.rules.limits().side(direction)).keyFor(direction));
                try(var book=new OptionLedger(dir,day,json)) {
                    book.state.mode="PAPER";
                    worker.cycle(book,new PaperOptionBroker(book.state,worker.rules),true,true,true);
                    assertEquals(selected.equals("reversal"),book.state.positions.containsKey("SPY"),side+" "+selected);
                    if(selected.equals("reversal")) {
                        assertTrue(book.state.positions.get("SPY").signal.contains("-reversal-"));
                        assertTrue(book.state.messages.stream().anyMatch(m->m.contains("Stock ORB confirmed")));
                    }
                }
            }
        }
    }

    @Test void guardedFiveHundredDollarOrbAndReversalFillAndSettleExactlyOnce() throws Exception {
        var settings=Map.of("symbols","SPY","setups","reversal,orb","paper-guardrails","true","initial-balance","500",
                "max-positions","1","daily-max-drawdown","30","auto-distance","true");
        var rules=OptionEngine.Rules.from(settings::get);
        for(int minute=0;minute<=2;minute++) try(var book=new OptionLedger(directory,day,json,rules.limits().initial)) {
            var s=book.state;
            s.mode="PAPER";
            var underlying=engine(minute);
            var worker=new TestPaperEngine(underlying.clock,directory) {
                @Override boolean listed(String root,LocalDate day) { return true; }
                @Override List<String> chain(String root,LocalDate d) { return underlying.chain(root,d); }
                @Override List<Candle> data(String symbol) {
                    var data=new ArrayList<>(underlying.data(symbol));
                    if(symbol.equals("SPY")) {
                        var b=bar(symbol,-1,10000);
                        data.set(659,new Candle(symbol,b.timestamp(),new BigDecimal("99.99"),b.high(),
                                BigDecimal.valueOf(99),b.close(),200));
                    }
                    return data;
                }
            };
            worker.rules=rules;
            var broker=new PaperOptionBroker(s,rules);
            worker.cycle(book,broker,true,true,true);
            assertFalse(s.research());
            assertEquals(500,s.initial.intValueExact());
            if(minute<2) {
                var p=s.positions.get("SPY");
                assertNotNull(p,s.messages.toString());
                assertTrue(p.signal.contains("-reversal-"));
                assertTrue(p.stop.signum()>0 && p.stop.compareTo(p.active.plan().limit())<0);
                if(minute==1) assertNotNull(p.fill);
            } else {
                assertTrue(s.positions.isEmpty());
                assertEquals(1,s.trades.size());
                assertEquals("target",s.trades.get(0).reason());
                assertEquals(21,s.realized().intValueExact());
            }
        }
    }

    @Test void onlyAvailableCashLimitsPortfolioAllocation() throws Exception {
        var s=new OptionLedger.State();
        for(String name:List.of("SPY","QQQ")) {
            var plan=OptionExecutionTest.plan();
            s.reserve(OptionBroker.Ticket.newTicket(new OptionPlan(name+plan.symbol().substring(3),
                    plan.limit(),plan.target(),plan.stop())),name,1);
        }
        assertTrue(s.affordable(OptionExecutionTest.plan()));
        s.initial=BigDecimal.valueOf(210);
        assertFalse(s.affordable(new OptionPlan("IWM261218C00260000",new BigDecimal("0.20"),
                new BigDecimal("0.30"),new BigDecimal("0.19"))));
    }

    @Test void protectionStepsRoundUpAndNeverLoosen() {
        for(int[] pair:new int[][]{{119,75},{120,100},{129,100},{130,110},{139,110},{140,120}}) {
            assertEquals(pair[1],OptionEngine.protectedPrice(BigDecimal.ONE,BigDecimal.valueOf(pair[0],2),
                    new BigDecimal("0.75")).movePointRight(2).intValueExact());
        }
        assertEquals(new BigDecimal("1.25"),OptionEngine.protectedPrice(BigDecimal.ONE,
                new BigDecimal("1.40"),new BigDecimal("1.25")));
        assertEquals(new BigDecimal("1.11"),OptionEngine.protectedPrice(new BigDecimal("0.92"),
                new BigDecimal("1.34"),new BigDecimal("0.84")));
    }

    @Test void optionOnlyRequiresNamedSetupWhilePlainStillRequiresRealBars() {
        String symbol="SPY261218P00100000";
        var bars=new ArrayList<Candle>();
        for(int i=-75;i<0;i++) bars.add(bar(symbol,i,i< -3?40:i==-3?45:i==-2?50:60));
        var l=new OptionLimits(Map.of("call-setups","fresh,orb","put-setups","continuation,orb",
                "put-mode","option","range-gate","true")::get);
        assertTrue(l.call.rangeGate);
        assertFalse(l.put.rangeGate);
        assertEquals(List.of("continuation"),l.put.setups);
        assertNull(OptionSignals.evaluate(symbol,bars,null,false,l.put));
        var plain=new OptionLimits(Map.of("put-mode","plain","setups","")::get);
        assertFalse(plain.paused());
        assertFalse(plain.call.enabled());
        assertTrue(OptionSignals.evaluate(symbol,bars,null,false,plain.put).key().contains("-plain-"));
        bars.remove(70);
        assertNull(OptionSignals.evaluate(symbol,bars,null,false,plain.put));
    }

    @Test void volumeFilterCanBeDisabledWithoutSkippingMissingMinutes() {
        String symbol="SPY261218C00100000";
        var bars=new ArrayList<Candle>();
        for(int i=-75;i<0;i++) bars.add(bar(symbol,i,i< -3?40:i==-3?45:i==-2?50:60));
        var last=bars.get(74);
        bars.set(74,new Candle(symbol,last.timestamp(),last.open(),last.high(),last.low(),last.close(),1));
        assertNull(OptionSignals.evaluate(symbol,bars,null,false));
        var off=new OptionLimits(Map.of("volume-filter","false")::get);
        assertFalse(off.volumeFilter);
        assertNotNull(OptionSignals.evaluate(symbol,bars,null,false,off));
        var putOff=new OptionLimits(Map.of("put-volume-filter","false")::get);
        assertTrue(putOff.call.volumeFilter);
        assertFalse(putOff.put.volumeFilter);
        bars.remove(70);
        assertNull(OptionSignals.evaluate(symbol,bars,null,false,off));
    }

    @Test void freshBreakoutForEachSideAndUnderlying() {
        for(String root:OptionPlan.roots(true)) for(String side:List.of("C","P")) {
            String symbol=root+"261218"+side+"00100000";
            var bars=new ArrayList<Candle>();
            for(int i=-75;i<0;i++) bars.add(bar(symbol,i,i< -3?40:i==-3?45:i==-2?50:60));
            var signal=OptionSignals.evaluate(symbol,bars,null,false);
            assertNotNull(signal);
            assertEquals(symbol+"-fresh-"+start.minusSeconds(180),signal.key());
            assertEquals("Fresh Supertrend breakout",OptionReport.setup(signal.key()));
            var weak=new ArrayList<>(bars);
            weak.set(74,bar(symbol,-1,45));
            assertNull(OptionSignals.evaluate(symbol,weak,null,false));
            bars.add(bar(symbol,0,65));
            bars.add(new Candle(symbol,start.plusSeconds(60),BigDecimal.ONE,BigDecimal.ONE,
                    BigDecimal.ONE,BigDecimal.ONE,400));
            assertNull(OptionSignals.evaluate(symbol,bars,null,false));
        }
    }

    @Test void onlyFreshSignalsFreezeUnderlyingReferenceBeforeSubmission() throws Exception {
        for(String name:List.of("fresh","continuation","reversal")) {
            var e=engine(0);
            String symbol="SPY261218C00100000";
            try(var book=new OptionLedger(directory.resolve(name),day,json)) {
                book.state.mode="PAPER";
                e.enter(new PaperOptionBroker(book.state),book,symbol,new BigDecimal("0.41"),
                        symbol+"-"+name+"-"+start.minusSeconds(120),e.lastBar());
            }
            try(var book=new OptionLedger(directory.resolve(name),day,json)) {
                var p=book.state.positions.get("SPY");
                if(name.equals("fresh")) {
                    assertEquals(start.getEpochSecond()-120,p.stockReference);
                    assertEquals(0,p.stockStop.compareTo(BigDecimal.valueOf(100)));
                } else assertNull(p.stockStop);
            }
        }
    }

    @Test void stockStopsRequireCompletedStrictCloseOnCorrectSide() throws Exception {
        for(String root:OptionPlan.roots(true)) for(boolean call:List.of(true,false)) {
            var p=new OptionLedger.Position();
            var symbol=root+"261218"+(call?"C":"P")+"00100000";
            p.active=OptionBroker.Ticket.newTicket(new OptionPlan(symbol,BigDecimal.ONE,
                    new BigDecimal("1.50"),new BigDecimal("0.85")));
            p.signal=symbol+"-fresh-"+start;
            p.submitted=start.getEpochSecond()+8;
            var reference=new Candle(root,start.minusSeconds(60),BigDecimal.valueOf(100),BigDecimal.valueOf(101),
                    BigDecimal.valueOf(99),BigDecimal.valueOf(100),100);
            OptionEngine.setStockStop(p,reference);
            p=json.readValue(json.writeValueAsBytes(p),OptionLedger.Position.class);
            assertEquals(BigDecimal.valueOf(call?99:101),p.stockStop);
            var wick=new Candle(root,start,BigDecimal.valueOf(100),BigDecimal.valueOf(102),
                    BigDecimal.valueOf(98),p.stockStop,100);
            var broken=bar(root,1,call?9899:10101);
            var history=List.of(reference,wick,broken,bar(root,2,10000));
            assertFalse(OptionEngine.stockCrossed(p,history,start));
            assertTrue(OptionEngine.stockCrossed(p,history,start.plusSeconds(60)));
            assertTrue(OptionEngine.stockCrossed(p,history,start.plusSeconds(120)));
            assertFalse(OptionEngine.stockCrossed(p,List.of(bar(root,1,call?10101:9899)),start.plusSeconds(60)));
            p.stockStop=null;
            assertFalse(OptionEngine.stockCrossed(p,history,start.plusSeconds(120)));
        }
    }

    @Test void reversalAfterSeparateExitRequiresNewBar() {
        var state=new OptionLedger.State();
        var plan=OptionExecutionTest.plan();
        var symbol=plan.symbol();
        var flip=start.minusSeconds(180);
        state.trades.add(new OptionLedger.Trade(OptionBroker.Ticket.newTicket(plan),symbol+"-fresh-"+flip,
                start.getEpochSecond()-60,start.getEpochSecond(),BigDecimal.ONE,new BigDecimal("0.90"),
                "stock stop",BigDecimal.TEN.negate()));
        for(String setup:List.of("fresh","continuation","reversal","wick"))
            for(int offset:List.of(-60,0,60)) {
                var sig=new OptionSignals.Signal(symbol,symbol+"-"+setup+"-"+flip,BigDecimal.ONE,
                        200,start.plusSeconds(offset),flip);
                assertEquals(setup.equals("reversal") && offset>0,OptionEngine.eligibleFlip(state,sig));
            }
    }

    @Test void automatedSetupsIgnoreOldDistanceFlags() {
        var state=new OptionLedger.State();
        for(String setup:List.of("fresh","continuation","reversal","wick")) {
            var plan=distancePlan(100,60);
            var key=plan.symbol()+"-"+setup+"-"+start;
            state.waitingPremiums.put(key,BigDecimal.ONE);
            state.skippedEntries.add(key);
            for(int stop:List.of(60,78,85))
                OptionEngine.checkDistance(distancePlan(100,stop),key,state,null);
        }
    }

    @Test void stoppedContractRequiresLaterFlip() {
        var state=new OptionLedger.State();
        var plan=OptionExecutionTest.plan();
        var ticket=OptionBroker.Ticket.newTicket(plan);
        state.trades.add(new OptionLedger.Trade(ticket,"old",10,100,BigDecimal.ONE,
                new BigDecimal("0.80"),"stop",BigDecimal.valueOf(-20)));
        for(long time:new long[]{60,120}) {
            var flip=Instant.ofEpochSecond(time);
            var s=new OptionSignals.Signal(plan.symbol(),plan.symbol()+"-fresh-"+flip,BigDecimal.ONE,500,
                    Instant.ofEpochSecond(180),flip);
            assertEquals(time>100,OptionEngine.eligibleFlip(state,s));
        }
    }

    @Test void independentReversalCanReenterAfterStopWithNewPullbackWhenEnabled() {
        var state=new OptionLedger.State();
        var plan=OptionExecutionTest.plan();
        var ticket=OptionBroker.Ticket.newTicket(plan);
        var flip=Instant.ofEpochSecond(60);
        var original=plan.symbol()+"-reversal-"+flip;
        state.trades.add(new OptionLedger.Trade(ticket,original,100,200,BigDecimal.ONE,
                new BigDecimal("0.80"),"stop",BigDecimal.valueOf(-20)));
        var newSignal=new OptionSignals.Signal(plan.symbol(),original,BigDecimal.ONE,500,Instant.ofEpochSecond(360),flip);
        var oldPullback=new OptionSignals.Signal(plan.symbol(),original,BigDecimal.ONE,500,Instant.ofEpochSecond(300),flip);
        assertFalse(OptionEngine.eligibleFlip(state,newSignal));
        assertEquals(original,OptionEngine.reversalAfterStop(state,newSignal).key());
        state.configure(OptionEngine.Rules.from(Map.of("call-reversal-reentry-after-stop","true")::get),LocalTime.of(16,0));
        assertFalse(OptionEngine.eligibleFlip(state,oldPullback));
        assertTrue(OptionEngine.eligibleFlip(state,newSignal));
        var reentry=OptionEngine.reversalAfterStop(state,newSignal);
        assertEquals(original+"-after-stop-200",reentry.key());
        assertTrue(EntryGuardrails.canReenter(state.trades,reentry));
        var wickBeforeStop=new OptionSignals.Signal(plan.symbol(),original,BigDecimal.ONE,500,newSignal.bar(),flip,Instant.ofEpochSecond(180));
        assertFalse(OptionEngine.eligibleFlip(state,wickBeforeStop));
        for(var setup:List.of("fresh","continuation")) {
            var other=new OptionSignals.Signal(plan.symbol(),plan.symbol()+"-"+setup+"-"+flip,BigDecimal.ONE,500,newSignal.bar(),flip);
            assertFalse(OptionEngine.eligibleFlip(state,other));
        }
        // A breakeven stop follows the same rule. Reusing the signal key for the
        // next qualifying candle would collide with the prior closed ticket.
        state.trades.add(new OptionLedger.Trade(OptionBroker.Ticket.newTicket(plan),reentry.key(),360,420,BigDecimal.ONE,BigDecimal.ONE,"stop",BigDecimal.ZERO));
        var later=new OptionSignals.Signal(plan.symbol(),original,BigDecimal.ONE,500,Instant.ofEpochSecond(600),flip);
        assertTrue(OptionEngine.eligibleFlip(state,later));
        assertEquals(original+"-after-stop-420",OptionEngine.reversalAfterStop(state,later).key());
    }

    @Test void strongConfirmationAndFlipStopRespectWickAndRiskCap() {
        var plan=OptionExecutionTest.plan();
        var strong=new Candle(plan.symbol(),start,new BigDecimal("1.00"),new BigDecimal("1.35"),new BigDecimal("0.98"),new BigDecimal("1.20"),100);
        var weak=new Candle(plan.symbol(),start,new BigDecimal("1.00"),new BigDecimal("1.50"),new BigDecimal("0.98"),new BigDecimal("1.20"),100);
        assertTrue(OptionSignals.strongConfirmation(strong,BigDecimal.ZERO));
        assertFalse(OptionSignals.strongConfirmation(weak,BigDecimal.ZERO));
        assertEquals(new BigDecimal("0.89"),plan.withFlipStop(new BigDecimal("0.90"),new BigDecimal("0.20")).stop());
        assertEquals(new BigDecimal("0.80"),plan.withFlipStop(new BigDecimal("0.50"),new BigDecimal("0.20")).stop());
        assertEquals(plan.target(),plan.withFlipStop(new BigDecimal("0.50"),new BigDecimal("0.20")).target());
    }

    @Test void paperAddonsUseIndependentTicketsAndRequireActiveSameDirectionFresh() throws Exception {
        var rules=OptionEngine.Rules.from(Map.of("call-paper-fresh-addons","true","put-paper-fresh-addons","true",
                "paper-guardrails","false")::get);
        var plan=OptionExecutionTest.plan();
        var primary=OptionBroker.Ticket.newTicket(plan);
        var reversal=OptionBroker.Ticket.newTicket(plan);
        var continuation=OptionBroker.Ticket.newTicket(plan);
        long now=start.getEpochSecond();
        try(var book=new OptionLedger(directory,day,json)) {
            var s=book.state;
            s.mode="PAPER";
            s.configure(rules,LocalTime.of(16,0));
            var broker=new PaperOptionBroker(s,rules);
            var base=s.reserve(primary,plan.symbol()+"-fresh-test",now);
            broker.place(primary);
            assertFalse(s.canAdd(plan.symbol(),plan.symbol()+"-reversal-test"));
            broker.observe(base,List.of(bar(plan.symbol(),0,100)),start);
            new OptionLifecycle(book,broker,base).reconcile(now+7,false,true,false,()->null);
            assertTrue(s.canAdd(plan.symbol(),plan.symbol()+"-reversal-test"));
            var add=s.reserve(reversal,plan.symbol()+"-reversal-test",now+60);
            broker.place(reversal);
            assertFalse(s.canAdd(plan.symbol(),plan.symbol()+"-reversal-next"));
            assertTrue(s.canAdd(plan.symbol(),plan.symbol()+"-continuation-test"));
            var next=s.reserve(continuation,plan.symbol()+"-continuation-test",now+60);
            broker.place(continuation);
            broker.observe(add,List.of(bar(plan.symbol(),1,100)),start.plusSeconds(60));
            broker.observe(next,List.of(bar(plan.symbol(),1,100)),start.plusSeconds(60));
            assertEquals(1,broker.held(add.active));
            assertEquals(1,broker.held(next.active));
            assertEquals(3,s.positions.size());
            book.save();
        }
        try(var book=new OptionLedger(directory,day,json)) {
            var s=book.state;
            s.configure(rules,LocalTime.of(16,0));
            var broker=new PaperOptionBroker(s,rules);
            var base=s.position(primary);
            var add=s.position(reversal);
            assertEquals(primary.group(),add.parentGroup);
            broker.observe(base,List.of(bar(plan.symbol(),2,50)),start.plusSeconds(120));
            new OptionLifecycle(book,broker,base).reconcile(now+127,false,true,false,()->null);
            assertNull(s.position(primary));
            assertEquals(1,broker.held(reversal));
            assertEquals(1,broker.held(continuation));
            assertFalse(s.canAdd(plan.symbol(),plan.symbol()+"-continuation-again"));
            s.mode="LIVE";
            assertFalse(s.canAdd(plan.symbol(),plan.symbol()+"-reversal-live"));
        }
    }

    @Test void unfilledPaperAddonCanCancelWhileFreshRemainsOpen() throws Exception {
        var rules=OptionEngine.Rules.from(Map.of("call-paper-fresh-addons","true","paper-guardrails","false")::get);
        var plan=OptionExecutionTest.plan();
        var primary=OptionBroker.Ticket.newTicket(plan);
        var extra=OptionBroker.Ticket.newTicket(plan);
        long now=start.getEpochSecond();
        try(var book=new OptionLedger(directory,day,json)) {
            var s=book.state;s.mode="PAPER";s.configure(rules,LocalTime.of(16,0));
            var broker=new PaperOptionBroker(s,rules);
            var base=s.reserve(primary,plan.symbol()+"-fresh-base",now);broker.place(primary);
            broker.observe(base,List.of(bar(plan.symbol(),0,100)),start);
            new OptionLifecycle(book,broker,base).reconcile(now+7,false,true,false,()->null);
            var addon=s.reserve(extra,plan.symbol()+"-reversal-first",now+60);broker.place(extra);
            var lifecycle=new OptionLifecycle(book,broker,addon);
            lifecycle.reconcile(now+125,false,true,false,()->null);
            lifecycle.reconcile(now+125,false,true,false,()->null);
            assertNull(s.position(extra));
            assertEquals(1,broker.held(primary));
            assertTrue(s.canAdd(plan.symbol(),plan.symbol()+"-reversal-second"));
        }
    }

    @Test void livePriceRatchetsPersistAndGapSettlesOnce() throws Exception {
        long now=start.toEpochMilli()+10000;
        var t=OptionBroker.Ticket.newTicket(OptionExecutionTest.plan());
        try(var book=new OptionLedger(directory,day,json)) {
            book.state.mode="PAPER";
            book.state.reserve(t,"test",start.getEpochSecond());
            var broker=new PaperOptionBroker(book.state);
            broker.place(t);
            var p=book.state.positions.get("SPY");
            broker.observe(p,List.of(bar(t.plan().symbol(),0,100)),start);
            new OptionLifecycle(book,broker,p).reconcile(now/1000,false,true,false,()->null);
            assertFalse(broker.quote(p,"wrong",now,BigDecimal.TEN,now));
            assertFalse(broker.quote(p,t.plan().symbol(),now,BigDecimal.TEN,now+6000));
            for(int step=0;step<3;step++) {
                var value=BigDecimal.valueOf(120+step*10,2);
                assertTrue(broker.quote(p,t.plan().symbol(),now+step,value,now+step));
                assertEquals(100+step*10,p.stop.movePointRight(2).intValueExact());
                assertEquals(t.target(),broker.snapshot(t).target().id());
                assertFalse(broker.quote(p,t.plan().symbol(),now+step,value,now+step));
            }
            assertEquals(3,book.state.messages.stream().filter(m->m.startsWith("PAPER PROTECT")).count());
            book.save();
        }
        try(var book=new OptionLedger(directory,day,json)) {
            var p=book.state.positions.get("SPY");
            var broker=new PaperOptionBroker(book.state);
            assertTrue(broker.quote(p,t.plan().symbol(),now+1000,new BigDecimal("1.07"),now+1000));
            new OptionLifecycle(book,broker,p).reconcile(now/1000+1,false,true,false,()->null);
            assertEquals(7,book.state.realized().intValueExact());
            assertTrue(book.state.positions.isEmpty());
        }
    }

    private OptionPlan distancePlan(int entry,int stop) {
        return new OptionPlan("SPY261218C00727000",BigDecimal.valueOf(entry,2),
                new BigDecimal("1.50"),BigDecimal.valueOf(stop,2));
    }

    @Test void distanceBoundariesAndPullback() throws Exception {
        var state=new OptionLedger.State();
        for(int stop:new int[]{85,84,80}) OptionEngine.checkDistance(distancePlan(100,stop),"ok",state,null);
        for(int stop:new int[]{79,75})
            assertThrows(IllegalArgumentException.class,()->OptionEngine.checkDistance(distancePlan(100,stop),"wait",state,null));
        assertEquals(1,state.waitingPremiums.size());
        var restored=json.readValue(json.writeValueAsBytes(state),OptionLedger.State.class);
        assertThrows(IllegalArgumentException.class,()->OptionEngine.checkDistance(distancePlan(100,81),"wait",restored,null));
        var plan=distancePlan(95,76);
        for(String symbol:List.of(plan.symbol(),"SPY261218P00727000")) {
            var next=new OptionPlan(symbol,plan.limit(),plan.target(),plan.stop());
            for(int open:new int[]{96,95,94}) {
                var bar=new Candle(symbol,start,BigDecimal.valueOf(open,2),new BigDecimal("0.96"),
                        new BigDecimal("0.94"),next.limit(),100);
                if(open<95) OptionEngine.checkDistance(next,"wait",restored,bar);
                else assertTrue(assertThrows(IllegalArgumentException.class,
                        ()->OptionEngine.checkDistance(next,"wait",restored,bar)).getMessage().contains("green"));
            }
        }
    }

    @Test void wideGapSkipsOnlyThisSignal() {
        var state=new OptionLedger.State();
        assertThrows(IllegalArgumentException.class,()->OptionEngine.checkDistance(distancePlan(100,74),"skip",state,null));
        assertThrows(IllegalArgumentException.class,()->OptionEngine.checkDistance(distancePlan(90,74),"skip",state,null));
        OptionEngine.checkDistance(distancePlan(90,74),"new",state,null);
        assertThrows(IllegalArgumentException.class,()->OptionEngine.checkDistance(distancePlan(69,40),"",null,null));
    }

    @Test void fridayRollSkipsWeekendAndEndStopsEntries() {
        var next=day.plusDays(3);
        for(String time:List.of("14:29","14:30","15:44","15:45","15:50")) {
            var at=day.atTime(LocalTime.parse(time)).atZone(ZoneId.of("America/New_York")).toInstant();
            var e=new TestPaperEngine(Clock.fixed(at,ZoneOffset.UTC),directory) {
                @Override boolean paperUniverse() { return false; }
                @Override boolean listed(String root,LocalDate date) { return day.equals(date); }
                @Override LocalDate nextListed(String root,LocalDate from) {
                    assertEquals(day.plusDays(1),from);
                    return next;
                }
            };
            assertEquals(time.equals("14:29")?day:next,e.selectedExpiry("SPY",day));
            assertEquals(time.compareTo("15:45")<0,e.window());
            assertEquals(time.compareTo("15:45")>=0,new OptionLedger.State().cancelPending(next,at));
        }
        assertEquals(next,OptionPlan.contract("SPY261221C00727000",day,false,true).expiry());
    }

    @Test void runningConfigControlsPaperPolicy() {
        var env=new org.springframework.mock.env.MockEnvironment()
                .withProperty("app.option-execution.daily-profit-goal","275")
                .withProperty("app.option-execution.roll-time","14:10");
        var policy=new OptionSessionPolicy(env,null).policy();
        assertEquals("PAPER",policy.get("mode"));
        assertEquals("OFF",policy.get("goal"));
        assertEquals("OFF",policy.get("roll"));
        env.setProperty("app.option-execution.enabled","true");
        var live=new OptionSessionPolicy(env,null).policy();
        assertEquals("BROKER",live.get("mode"));
        assertEquals("275",live.get("goal"));
        assertEquals("14:10",live.get("roll"));
        assertThrows(IllegalArgumentException.class,()->OptionEngine.Rules.parse("14:30","15:50","15:45","250"));
    }

    @Test void entryWindowStartsAtOpeningBellEastern() {
        for (var date:List.of(day,LocalDate.of(2026,7,15))) {
            var open=date.atTime(9,30).atZone(ZoneId.of("America/New_York")).toInstant();
            var before=new TestPaperEngine(Clock.fixed(open.minusSeconds(1),ZoneOffset.UTC),directory);
            var at=new TestPaperEngine(Clock.fixed(open,ZoneOffset.UTC),directory);
            assertFalse(before.window());
            assertTrue(at.window());
            assertEquals(open.minusSeconds(60),at.lastBar());
        }
    }

    @Test void onlyClosedQuarterHoursCountIncludingBeforeTheBell() {
        var open=Instant.parse("2026-12-18T14:30:00Z");
        var history=new ArrayList<>(TestPaperEngine.quarters("SPY",Clock.fixed(open,ZoneOffset.UTC),1));
        var low=new BigDecimal("10");
        history.add(new Candle("SPY",open,low,low,low,low,100));
        var trend=OptionSignals.stockTrend("SPY",history,open.minusSeconds(60));
        assertEquals(open,trend.closedAt());
        assertEquals(1,trend.direction());
        assertEquals(trend,OptionSignals.stockTrend("SPY",history,open.plusSeconds(13*60)));
        assertEquals(-1,OptionSignals.stockTrend("SPY",history,open.plusSeconds(14*60)).direction());
        assertThrows(IllegalArgumentException.class,()->OptionSignals.stockTrend("SPY",history,open.plusSeconds(29*60)));
        assertThrows(IllegalArgumentException.class,()->OptionSignals.stockTrend("SPY",history.subList(12,31),open.plusSeconds(14*60)));
        assertThrows(IllegalArgumentException.class,()->OptionSignals.stockTrend("QQQ",history,open.minusSeconds(60)));
    }

    @Test void rollingEmaSeedMatchesRestartWithIdenticalCompletedBars() {
        for(int side:new int[]{1,-1}) {
            var bars=new ArrayList<Candle>();
            bars.add(bar("TSLA",-1201,10000+side*9000));
            for(int i=-1200;i<0;i++) bars.add(bar("TSLA",i,10000+side*((i+1200)/10)));
            var seen=new HashMap<Instant,Integer>();
            assertEquals(-side,OptionSignals.eligibleSide(bars.subList(0,1200),seen));
            var rolled=bars.subList(1,1201);
            assertEquals(side,OptionSignals.eligibleSide(rolled,new HashMap<>()));
            assertEquals(side,OptionSignals.eligibleSide(rolled,seen));
        }
    }

    @Test void correctedHistoryMatchesFreshEmaWindowForBothSides() {
        for(int side:new int[]{1,-1}) {
            var bars=new ArrayList<Candle>();
            for(int i=-1200;i<0;i++) bars.add(bar("SPY",i,10000+side*(i+1200)));
            var seen=new HashMap<Instant,Integer>();
            var stale=new ArrayList<>(bars);
            stale.set(1199,bar("SPY",-1,10000-side*100));
            assertEquals(0,OptionSignals.eligibleSide(stale,seen));
            assertEquals(side,OptionSignals.eligibleSide(bars,new HashMap<>()));
            assertEquals(side,OptionSignals.eligibleSide(bars,seen));
        }
    }

    @Test void establishedDirectionsNeedNoNewCrossButRecrossesMustConfirm() {
        for(int side:new int[]{1,-1}) {
            var a=new ArrayList<Candle>();
            for(int i=-1200;i<0;i++) a.add(bar("SPY",i,10000+side*(i+1200)));
            var seen=new HashMap<Instant,Integer>();
            assertNull(OptionSignals.confirmedBreak(a));
            assertEquals(side,OptionSignals.eligibleSide(a,seen));
            a.add(bar("SPY",0,10000-side*100));
            assertEquals(0,OptionSignals.eligibleSide(a,seen));
            a.add(bar("SPY",1,10000+side*1200));
            assertEquals(0,OptionSignals.eligibleSide(a,seen));
        }
    }

    @Test void breakoutWindowAndReset() {
        for(int side:new int[]{1,-1}) {
            var bars=new ArrayList<Candle>();
            for(int i=-660;i<0;i++) bars.add(bar("XYZ",i,stockPrice(i-15,10000,side)));
            int level=10000-side*50;
            for(int i=0;i<29;i++) bars.add(bar("XYZ",i,i%5==4?level:10000));
            assertNull(OptionSignals.confirmedBreak(bars));
            var late=new ArrayList<>(bars);
            for(int i=29;i<35;i++) late.add(bar("XYZ",i,i==29?level:10000));
            assertNull(OptionSignals.confirmedBreak(late));
            assertEquals(0,OptionSignals.eligibleSide(late,new HashMap<>()));
            bars.add(bar("XYZ",29,10000));
            assertEquals(start.plusSeconds(1800),OptionSignals.confirmedBreak(bars).confirmed());
            var gap=new ArrayList<>(bars);
            gap.remove(gap.size()-3);
            assertNull(OptionSignals.confirmedBreak(gap));
            for(int i=30;i<90;i++) bars.add(bar("XYZ",i,level));
            assertEquals(side,OptionSignals.confirmedBreak(bars).side());
            var tomorrow=new ArrayList<>(bars);
            tomorrow.add(bar("XYZ",1440,10000));
            assertNull(OptionSignals.confirmedBreak(tomorrow));
            bars.add(bar("XYZ",90,10000-side*200));
            bars.add(bar("XYZ",91,10000));
            assertNull(OptionSignals.confirmedBreak(bars));
        }
    }

    @Test void continuationRiskStillRequiresPullback() {
        var price=new BigDecimal("0.34");
        var stop=OptionPlan.protectiveStop(new BigDecimal("0.28120415"));
        assertEquals(new BigDecimal("0.26"),stop);
        var plan=new OptionPlan("SPCX261218C00155000",price,new BigDecimal("0.51"),stop);
        assertTrue(assertThrows(IllegalArgumentException.class,()->OptionEngine.checkDistance(plan,"setup",null,null))
                .getMessage().contains("pullback"));
    }

    @Test void premiumAndUnderlyingMustAgreeOnBothSides() throws Exception {
        for(int side:new int[]{1,-1}) for(int scenario:new int[]{-1,0,1,2,3,4}) {
            int bias=scenario>=3?side:scenario;
            String contract=side==1?"SPY261218C00100000":"SPY261218P00100000";
            var e=new TestPaperEngine(Clock.fixed(start.plusSeconds(7),ZoneOffset.UTC),directory) {
                @Override boolean listed(String root,LocalDate date) { return root.equals("SPY"); }
                @Override List<String> chain(String root,LocalDate date) { return List.of(contract); }
                @Override List<Candle> quarterHours(String root) {
                    return bias==2 ? List.of() : quarters(root,clock,bias);
                }
                @Override List<Candle> data(String symbol) {
                    var list=new ArrayList<Candle>();
                    if(symbol.equals("SPY")) {
                        for(int i=-660;i<0;i++) list.add(bar(symbol,i,scenario==4?(i< -1?10000-side*100:10000):stockPrice(i,10000,side)));
                    } else if(symbol.equals(contract)) {
                        for(int i=-75;i<0;i++) list.add(bar(symbol,i,scenario==3 || i< -2?40:i==-2?405:41));
                    }
                    return list;
                }
            };
            try(var book=new OptionLedger(directory.resolve("direction-"+side+"-"+scenario),day,json)) {
                book.state.mode="PAPER";
                e.cycle(book,new PaperOptionBroker(book.state),true,true,true);
                assertEquals(side==scenario,book.state.positions.containsKey("SPY"));
                assertEquals(side==scenario,!book.state.alerted.isEmpty());
                if(side==scenario) assertTrue(book.state.messages.get(0).contains("Stock 15M EMA9"));
            }
        }
    }
}
