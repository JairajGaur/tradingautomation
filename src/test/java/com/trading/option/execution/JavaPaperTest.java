package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.broker.BrokerResponse;
import com.trading.option.*;
import com.trading.service.*;
import com.trading.webull.WebullV3Client;
import java.nio.file.*;
import java.time.*;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JavaPaperTest {
    @TempDir Path dir;
    private final Clock clock=Clock.fixed(Instant.parse("2026-12-18T17:00:07Z"),ZoneOffset.UTC);
    private final LocalDate today=LocalDate.of(2026,12,18);
    private final ObjectMapper mapper=new ObjectMapper();
    private final WebullV3Client client=mock(WebullV3Client.class);
    private final OptionContractService contracts=mock(OptionContractService.class);
    private final MarketDataService stocks=mock(MarketDataService.class);
    private final OptionBarDataManager bars=mock(OptionBarDataManager.class);
    private final OptionMarketData data=new OptionMarketData(stocks,bars,contracts,client);

    @Test void sharedAdapterUsesExistingStockOptionAndChainServices() {
        data.bars("NVDA");
        data.stockQuarterHours("NVDA");
        data.bars("SPY");
        data.bars("NVDA261218P00140000");
        data.expiry("QQQ",today.plusDays(1));
        data.chain("SPY",today);
        verify(stocks).fetchHistoricalBars("NVDA",600,"M15","PRE,RTH,ATH");
        verify(stocks).fetchHistoricalBars("NVDA",1200,"M1","PRE,RTH,ATH");
        verify(stocks).fetchHistoricalBars("SPY",1200,"M1","PRE,RTH,ATH");
        verify(bars).getBars("NVDA261218P00140000","M1",1200);
        verify(contracts).resolveExpiry("QQQ",today.plusDays(1));
        verify(contracts).listedSymbols("SPY",today);
        verifyNoInteractions(client);
    }

    @Test void pausedPaperWorkerSkipsScans() throws Exception {
        Files.createFile(PaperMain.pauseFile(dir));
        var paper=new PaperMain(clock,dir,data,mapper,m->false);
        paper.poll();
        verifyNoInteractions(client,contracts,stocks,bars);
        try(var book=new OptionLedger(dir,today,mapper)) {
            assertTrue(book.state.positions.isEmpty());
            assertEquals(0,book.state.checks);
        }
    }

    @Test void simulatedQuoteProtectionDoesNotWriteToBroker() throws Exception {
        var ticket=OptionBroker.Ticket.newTicket(OptionExecutionTest.plan());
        var symbol=ticket.plan().symbol();
        try(var book=new OptionLedger(dir,today,mapper)) {
            var s=book.state;
            s.mode="PAPER";
            s.reserve(ticket,"entry",clock.instant().getEpochSecond()-60);
            var p=s.positions.get("SPY");
            new PaperOptionBroker(s).place(ticket);
            var old=p.simulated.get(ticket.entry());
            p.simulated.put(ticket.entry(),new OptionBroker.Detail(old.id(),"FILLED",BigDecimal.ONE,
                    BigDecimal.ONE,"MASTER",BigDecimal.ONE));
            p.fill=BigDecimal.ONE;
            p.opened=p.submitted;
            p.targetId=ticket.target();
            book.save();
        }
        var rows=List.of(
            Map.of("symbol",symbol,"delay_minutes",15,"price","1.51","last_trade_time",clock.millis()),
            Map.of("symbol",symbol,"delay_minutes",0,"price","1.51","last_trade_time",clock.millis()-6000),
            Map.of("symbol",symbol,"delay_minutes",0,"price","1.31","last_trade_time",clock.millis()));
        when(client.optionSnapshot(List.of(symbol),"US_OPTION"))
                .thenReturn(new BrokerResponse(200,true,mapper.valueToTree(rows),""));
        var paper=new PaperMain(clock,dir,data,mapper,m->false);
        Files.createFile(PaperMain.pauseFile(dir));
        assertTrue(paper.protect(false));
        try(var book=new OptionLedger(dir,today,mapper)) {
            assertEquals(new BigDecimal("1.10"),book.state.positions.get("SPY").stop);
            assertTrue(book.state.trades.isEmpty());
            assertFalse(book.state.messages.isEmpty());
        }
        verify(client).optionSnapshot(List.of(symbol),"US_OPTION");
        verifyNoMoreInteractions(client);
    }

    @Test void paperSchedulerPollsOncePerCompletedBarWithoutAutomaticReports() throws Exception {
        when(contracts.resolveExpiry(anyString(),any())).thenReturn(today);
        var paper=new PaperMain(clock,dir,data,mapper,m->false);
        paper.poll();
        paper.poll();
        for(String root:OptionPlan.roots(true)) verify(stocks).fetchHistoricalBars(root,1200,"M1","PRE,RTH,ATH");
        assertFalse(Files.exists(dir.resolve(today+".html")));
        assertFalse(Files.exists(dir.resolve(today+".md")));
        try(var book=new OptionLedger(dir,today,mapper)) {
            assertEquals(1,book.state.checks);
            assertEquals("PAPER",book.state.mode);
        }
        verifyNoInteractions(client);
    }

    @Test void failedOrUnpinnedTelegramStaysQueued() throws Exception {
        var sender=mock(TelegramChannelSender.class);
        String message="PAPER ENTRY | example";
        assertFalse(PaperMonitor.send(dir,"chat",sender,message));
        var hash=java.security.MessageDigest.getInstance("SHA-256").digest("chat".getBytes());
        Files.writeString(dir.resolve("channel.sha256"),HexFormat.of().formatHex(hash));
        assertFalse(PaperMonitor.send(dir,"different",sender,message));
        assertFalse(PaperMonitor.send(dir,"chat",sender,"LIVE ENTRY"));
        verifyNoInteractions(sender);
        when(sender.sendConfirmed("chat",message)).thenReturn(false,true);
        assertFalse(PaperMonitor.send(dir,"chat",sender,message));
        assertTrue(PaperMonitor.send(dir,"chat",sender,message));
    }

    @Test void missingInterpreterCannotCreateAnEntry() {
        assertThrows(SetupEvaluator.Unavailable.class,()->SetupEvaluator.classify(Map.of(),"/missing/python"));
    }

    @Test void setupPrecedenceAndContinuationBoundaries() {
        var features=new HashMap<String,Object>();
        features.put("wick",false);
        features.put("age",180);
        features.put("cross_offset",-180);
        features.put("close2",1);
        features.put("ema2",1);
        assertEquals("reversal",SetupEvaluator.classify(features));
        features.put("close2",2);
        assertEquals("fresh",SetupEvaluator.classify(features));
        features.put("wick",true);
        assertEquals("wick",SetupEvaluator.classify(features));
        features.put("wick",false);
        features.put("age",300);
        features.put("previous_high",2);
        features.put("close",3);
        features.put("since_flip",5);
        features.put("since_cross",5);
        features.put("bars",List.of(List.of(5,1,2,1)));
        assertEquals("continuation",SetupEvaluator.classify(features));
        features.put("since_cross",4);
        assertEquals("none",SetupEvaluator.classify(features));
        features.put("age",900);
        features.put("close2",1);
        features.put("cross_offset",300);
        assertEquals("reversal",SetupEvaluator.classify(features));
        features.put("age",901);
        assertEquals("none",SetupEvaluator.classify(features));
    }

    @Test void researchMeasuresProfitAndDrawdownWithoutBlockingOrChangingLiveLimits() throws Exception {
        var s=new OptionLedger.State();
        s.mode="PAPER";
        s.profitHalt=s.drawdownHalt=true;
        new PaperOptionBroker(s);
        s.configure(OptionEngine.Rules.DEFAULT,LocalTime.of(16,0));
        var ticket=OptionBroker.Ticket.newTicket(OptionExecutionTest.plan());
        for(int i=0;i<2;i++) {
            s.reserve(ticket,"order"+i,100+i*10);
            var p=s.positions.get("SPY");
            p.fill=i==0?BigDecimal.ONE:BigDecimal.valueOf(3);
            s.finish(p,i==0?BigDecimal.valueOf(4):BigDecimal.ONE,101+i*10,"exit");
            assertFalse(s.entriesHalted());
        }
        assertEquals(200,s.drawdown.intValueExact());
        s.initial=BigDecimal.ZERO;
        var pricey=new OptionPlan("SPY261218C00727000",BigDecimal.TEN,BigDecimal.valueOf(15),BigDecimal.ONE);
        assertTrue(s.affordable(pricey));
        assertTrue(OptionPlan.validPremium(BigDecimal.TEN,true));
        assertFalse(OptionPlan.validPremium(BigDecimal.TEN,false));
        var live=mapper.readValue(mapper.writeValueAsBytes(s),OptionLedger.State.class);
        live.mode="LIVE";
        live.configure(OptionEngine.Rules.DEFAULT,LocalTime.of(16,0));
        assertFalse(live.research());
        assertTrue(live.drawdownHalt);
        assertFalse(live.affordable(pricey));
    }

    @Test void researchKeepsSameDayThroughLastEntryMinute() {
        when(contracts.resolveExpiry("SPY",today)).thenReturn(today);
        var at=Instant.parse("2026-12-18T20:58:07Z");
        var paper=new PaperMain(Clock.fixed(at,ZoneOffset.UTC),dir,data,mapper,m->false);
        assertEquals(today,paper.selectedExpiry("SPY",today));
        assertTrue(paper.window());
        var s=new OptionLedger.State();
        s.mode="PAPER";
        new PaperOptionBroker(s);
        assertFalse(s.cancelPending(today,at));
        assertTrue(s.cancelPending(today,at.plusSeconds(60)));
        assertFalse(new PaperMain(Clock.fixed(at.plusSeconds(60),ZoneOffset.UTC),dir,data,mapper,m->false).window());
        verifyNoInteractions(client);
    }

    @Test void sixPaperHoldingsKeepProtectionBeyondThirtyMinutes() throws Exception {
        var now=clock.instant().getEpochSecond();
        try(var book=new OptionLedger(dir,today,mapper)) {
            var s=book.state;
            s.mode="PAPER";
            var broker=new PaperOptionBroker(s);
            for(String root:OptionPlan.roots(true)) {
                var plan=OptionExecutionTest.plan();
                var ticket=OptionBroker.Ticket.newTicket(new OptionPlan(root+plan.symbol().substring(3),
                        plan.limit(),plan.target(),plan.stop()));
                s.reserve(ticket,root,now-1900);
                broker.place(ticket);
                var p=s.positions.get(root);
                p.simulated.put(ticket.entry(),new OptionBroker.Detail(ticket.entry(),"FILLED",BigDecimal.ONE,
                        BigDecimal.ONE,"MASTER",BigDecimal.ONE));
                new OptionLifecycle(book,broker,p).reconcile(now,false,true,false,()->null);
                assertFalse(p.flatten || p.timeExit);
                assertTrue(broker.read(ticket,ticket.stop()).working());
            }
            book.save();
        }
        when(client.optionSnapshot(anyList(),eq("US_OPTION")))
                .thenReturn(new BrokerResponse(200,true,mapper.createArrayNode(),""));
        assertTrue(new PaperMain(clock,dir,data,mapper,m->false).protect(false));
        verify(client,times(2)).optionSnapshot(argThat(names->names.size()==3),eq("US_OPTION"));
        verifyNoMoreInteractions(client);
    }
}
