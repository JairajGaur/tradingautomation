package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.option.execution.OptionBroker.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OptionLifecycleTest {
    @TempDir Path dir;
    private final ObjectMapper mapper=new ObjectMapper();
    private final LocalDate day=LocalDate.of(2026,12,18);
    private final Ticket t=Ticket.newTicket(OptionExecutionTest.plan());
    private final WebullOptionOrders broker=mock(WebullOptionOrders.class);
    private OptionLedger book;
    private OptionLifecycle engine;

    private Detail detail(String role,String status,String price) {
        boolean filled=status.equals("FILLED");
        return new Detail(role+"-id",status,new BigDecimal(price),filled?BigDecimal.ONE:BigDecimal.ZERO,
                role,filled?new BigDecimal(price):null);
    }
    private void orders(String target,String stop) {
        when(broker.read(t,t.entry())).thenReturn(detail("MASTER","FILLED","1.00"));
        when(broker.read(t,t.target())).thenReturn(detail("STOP_PROFIT",target,"1.50"));
        when(broker.read(t,t.stop())).thenReturn(detail("STOP_LOSS",stop,"0.76"));
    }
    private void restart() throws Exception {
        if (book!=null) book.close();
        book=new OptionLedger(dir,day,mapper);
        engine=new OptionLifecycle(book,broker,book.state.positions.get("SPY"));
    }
    @BeforeEach void setup() throws Exception {
        restart();
        book.state.reserve(t,"signal",100);
        book.save();
        restart();
        when(broker.held(t)).thenReturn(1);
        orders("WORKING","WORKING");
    }
    @Test void externalCloseWaitsForEvidenceAndBothCancelsAcrossRestart() throws Exception {
        var rules=OptionEngine.Rules.from(k->"external-closures".equals(k)?"true":null);
        book.state.configure(rules,java.time.LocalTime.of(16,0));
        when(broker.held(t)).thenReturn(0);
        assertThrows(IllegalStateException.class,()->engine.reconcile(140,false,true,true,()->null));
        assertTrue(book.state.entriesHalted());
        verify(broker,never()).cancelLeg(any());
        var fill=new ExternalFill("entry","sale","exec",110,130,new BigDecimal("1.35"));
        when(broker.externalFill(eq(t),any(),any(),anyLong(),anyLong())).thenReturn(fill);
        engine.reconcile(141,false,true,true,()->null);
        verify(broker).cancelLeg(t.target());
        restart();
        assertTrue(book.state.entriesHalted());
        book.state.configure(rules,java.time.LocalTime.of(16,0));
        orders("CANCELLED","WORKING");
        engine.reconcile(142,false,true,true,()->null);
        verify(broker).cancelLeg(t.stop());
        orders("CANCELLED","CANCELLED");
        engine.reconcile(143,false,true,true,()->null);
        restart();
        assertTrue(book.state.positions.isEmpty());
        assertEquals(1,book.state.trades.size());
        assertEquals(fill,book.state.externalFills.get(t.entry()));
        assertEquals("Manual broker closure",book.state.trades.get(0).reason());
        assertEquals(35,book.state.realized().intValueExact());
        assertTrue(OptionReport.html(book.state).contains("Full · 1 contract · 20s"));
        verify(broker,never()).closeLong(any(),any());
    }

    @Test void liveCanEnterThirdTradeAfterRestart() throws Exception {
        book.state.mode="LIVE";

        for(int i=0;i<2;i++) {
            var p=book.state.positions.get("SPY");
            p.fill=BigDecimal.ONE;
            p.opened=110+i*60;
            assertFalse(book.state.full());
            book.state.finish(p,BigDecimal.ONE,120+i*60,"target");
            book.save();
            restart();

            if(i==0) book.state.reserve(Ticket.newTicket(OptionExecutionTest.plan()),"second",160);
        }
        assertTrue(book.state.positions.isEmpty());
        assertFalse(book.state.full());
        book.state.reserve(Ticket.newTicket(OptionExecutionTest.plan()),"third",220);
    }

    @Test void profitHaltSurvivesRestartAndResetsTomorrow() throws Exception {
        var p=book.state.positions.get("SPY");
        p.fill=BigDecimal.ONE;
        book.state.finish(p,new BigDecimal("3.50"),150,"target");
        assertTrue(book.state.goalReached());
        String page=OptionReport.html(book.state);
        assertTrue(page.contains("$250.00") && page.contains("Profit halt reached"));
        assertTrue(page.contains("Exit minus entry") && page.contains("$2.50"));
        assertTrue(OptionReport.render(java.util.List.of(book.state)).contains("|$3.50|$2.50|"));
        assertFalse(page.contains(t.entry()));
        book.save();
        restart();
        assertTrue(book.state.profitHalt);
        assertThrows(IllegalStateException.class,()->book.state.reserve(t,"later",160));
        book.close();
        book=new OptionLedger(dir,day.plusDays(1),mapper);
        assertFalse(book.state.goalReached());
        assertEquals(0,book.state.realized().signum());
    }
    @Test void goalCancelsUnfilledEntry() throws Exception {
        when(broker.read(t,t.entry())).thenReturn(detail("MASTER","WORKING","1"));
        book.state.profitHalt=true;
        long now=java.time.Instant.parse("2026-12-18T16:00:00Z").getEpochSecond();
        book.state.positions.get("SPY").submitted=now-1;
        engine.reconcile(now,false,true,false,()->null);
        verify(broker).cancelLeg(t.entry());
    }
    @AfterEach void stop() throws Exception { book.close(); }

    @Test void unfilledSameDayEntryIsCancelledAtCutoffButExistingExitsRemain() throws Exception {
        var at=java.time.Instant.parse("2026-12-18T19:30:00Z").getEpochSecond();
        book.state.positions.get("SPY").submitted=at-10;
        when(broker.read(t,t.entry())).thenReturn(detail("MASTER","WORKING","1.00"));
        engine.reconcile(at-1,false,true,true,()->null);
        verify(broker,never()).cancelLeg(any());
        engine.reconcile(at,false,true,true,()->null);
        verify(broker).cancelLeg(t.entry());
        verify(broker,never()).cancelLeg(t.stop());
        verify(broker,never()).cancelLeg(t.target());
    }

    @Test void pendingEntryExpiresOnceEvenAfterRestart() throws Exception {
        when(broker.read(t,t.entry())).thenReturn(detail("MASTER","WORKING","1"));
        long base=java.time.Instant.parse("2026-12-18T16:00:00Z").getEpochSecond();
        book.state.positions.get("SPY").submitted=base;
        engine.reconcile(base+59,false,true,false,()->null);
        verify(broker,never()).cancelLeg(any());
        engine.reconcile(base+60,false,true,false,()->null);
        restart();
        engine.reconcile(base+80,false,true,false,()->null);
        verify(broker).cancelLeg(t.entry());
    }

    @Test void cancelsOnlySurvivingSiblingAndBooksActualFillOnce() throws Exception {
        orders("FILLED","WORKING");
        engine.reconcile(200,false,true,true,()->null);
        verify(broker).cancelLeg(t.stop());
        orders("FILLED","CANCELLED");
        when(broker.held(t)).thenReturn(0);
        engine.reconcile(210,false,true,true,()->null);
        restart();
        engine.reconcile(220,false,true,true,()->null);
        assertNull(book.state.positions.get("SPY"));
        assertEquals(50,book.state.realized().intValueExact());
        verify(broker,never()).closeLong(any(),any());
    }

    @Test void thirtyMinuteExitSurvivesRestart() throws Exception {
        engine.reconcile(1899,false,true,false,()->null);
        verify(broker,never()).cancelLeg(any());
        restart();
        engine.reconcile(1900,false,true,false,()->null);
        verify(broker).cancelLeg(t.target());
        orders("CANCELLED","WORKING");
        engine.reconcile(1910,false,true,false,()->null);
        verify(broker).cancelLeg(t.stop());
        orders("CANCELLED","CANCELLED");
        engine.reconcile(1920,false,true,false,()->null);
        restart();
        var id=book.state.positions.get("SPY").closeId;
        when(broker.readClose(t,id)).thenReturn(detail("NORMAL","FILLED","1.10"));
        when(broker.held(t)).thenReturn(0);
        engine.reconcile(1930,false,true,false,()->null);
        assertEquals("30-minute limit",book.state.trades.get(0).reason());
    }

    @Test void flattenWaitsForBothCancelsAndNeverRepeatsCloseOnTimeout() throws Exception {
        engine.reconcile(300,true,true,false,()->null);
        verify(broker).cancelLeg(t.target());
        verify(broker,never()).cancelLeg(t.stop());
        orders("CANCELLED","WORKING");
        engine.reconcile(310,false,true,false,()->null);
        verify(broker).cancelLeg(t.stop());
        verify(broker,never()).closeLong(any(),any());
        orders("CANCELLED","CANCELLED");
        doThrow(new IllegalStateException("timeout")).when(broker).closeLong(eq(t),any());
        assertThrows(IllegalStateException.class,()->engine.reconcile(320,true,true,false,()->null));
        restart();
        String closeId=book.state.positions.get("SPY").closeId;
        assertNotNull(closeId);
        when(broker.readClose(t,closeId)).thenReturn(detail("NORMAL","FILLED","0.87"));
        when(broker.held(t)).thenReturn(0);
        engine.reconcile(330,true,true,false,()->null);
        assertEquals(-13,book.state.realized().intValueExact());
        verify(broker).closeLong(t,closeId);
    }

    @Test void stopFilledWhileCancellingDoesNotSendAnotherSell() throws Exception {
        engine.reconcile(300,true,true,false,()->null);
        orders("CANCELLED","FILLED");
        when(broker.held(t)).thenReturn(0);
        engine.reconcile(310,true,true,false,()->null);
        verify(broker,never()).closeLong(any(),any());
        assertEquals(-24,book.state.realized().intValueExact());
    }

    @Test void stopUpdateOncePerMinuteAndUnknownOutcomeBlocksResubmission() throws Exception {
        var next=new BigDecimal("0.85");
        when(broker.tighten(t,next,"STOP_PROFIT-id")).thenThrow(new IllegalStateException("timeout"));
        assertThrows(IllegalStateException.class,()->engine.reconcile(200,false,true,true,()->next));
        restart();
        assertThrows(IllegalStateException.class,()->engine.reconcile(300,false,true,true,()->next));
        verify(broker).tighten(t,next,"STOP_PROFIT-id");
        when(broker.read(t,t.stop())).thenReturn(detail("STOP_LOSS","WORKING","0.85"));
        engine.reconcile(301,false,true,true,()->next);
        assertNull(book.state.positions.get("SPY").pendingStop);
        engine.reconcile(302,false,true,true,()->fail("same minute"));
    }

    @Test void noMarketExitOnUnconfirmedHolding() {
        orders("CANCELLED","CANCELLED");
        when(broker.held(t)).thenReturn(0);
        assertThrows(IllegalStateException.class,()->engine.reconcile(300,true,true,false,()->null));
        verify(broker,never()).closeLong(any(),any());
    }

    @Test void blocksDuplicateAndStaleTicket() throws Exception {
        assertThrows(FileAlreadyExistsException.class,()->book.state.reserve(t,"other",110));
        book.close();
        assertThrows(IllegalStateException.class,()->new OptionLedger(dir,day.plusDays(1),mapper));
    }

    private void finish(OptionLedger.State s,BigDecimal pnl) {
        var p=s.positions.get("SPY");
        p.fill=BigDecimal.ONE;
        s.finish(p,p.fill.add(pnl.movePointLeft(2)),300,"test");
    }

    @Test void noTradeCountCapBelowDrawdownLimit() throws Exception {
        for(int i=0;i<12;i++) {
            if(i>0) book.state.reserve(t,"signal"+i,100+i);
            finish(book.state,BigDecimal.valueOf(-5));
        }
        book.save();
        restart();
        assertEquals(-60,book.state.realized().intValueExact());
        book.state.reserve(t,"thirteenth",500);
    }

    @Test void markedLossStillRecordedWithoutBlockingOtherEtfs() throws Exception {
        var p=book.state.positions.get("SPY");
        p.fill=BigDecimal.ONE;
        p.mark=new BigDecimal("0.40");
        book.state.markEquity();
        assertEquals(60,book.state.drawdown.intValueExact());
        var plan=t.plan();
        book.state.reserve(Ticket.newTicket(new OptionPlan("QQQ"+plan.symbol().substring(3),
                plan.limit(),plan.target(),plan.stop())),"other",200);
        assertEquals(2,book.state.positions.size());
    }

    @Test void missingProtectionCannotInitiateLiquidationWhenDisabled() {
        orders("WORKING","REJECTED");
        assertThrows(IllegalStateException.class,()->engine.reconcile(300,false,false,false,()->null));
        verify(broker,never()).cancelLeg(any());
        verify(broker,never()).closeLong(any(),any());
    }

    @Test void combinedDrawdownInitiatesEveryExitAndCancelsPendingEntry() throws Exception {
        var s=book.state;
        s.mode="LIVE";
        finish(s,BigDecimal.valueOf(-40));
        var tickets=new java.util.ArrayList<Ticket>();
        for(String root:java.util.List.of("QQQ","IWM","SPY")) {
            var plan=t.plan();
            var next=Ticket.newTicket(new OptionPlan(root+plan.symbol().substring(3),
                    plan.limit(),plan.target(),plan.stop()));
            tickets.add(next);
            s.reserve(next,root,400);
            var pending=root.equals("SPY");
            when(broker.read(next,next.entry())).thenReturn(detail("MASTER",pending?"WORKING":"FILLED","1.00"));
            if(pending) continue;
            var p=s.positions.get(root);
            p.fill=BigDecimal.ONE;
            p.mark=new BigDecimal("0.70");
            when(broker.held(next)).thenReturn(1);
            when(broker.read(next,next.target())).thenReturn(detail("STOP_PROFIT","WORKING","1.50"));
            when(broker.read(next,next.stop())).thenReturn(detail("STOP_LOSS","WORKING","0.76"));
        }
        var service=new TestPaperEngine(java.time.Clock.fixed(java.time.Instant.ofEpochSecond(410),java.time.ZoneOffset.UTC),dir);
        service.enforceDrawdown(book,broker,true);
        assertTrue(s.drawdownHalt);
        assertEquals(-100,s.marked().intValueExact());
        verify(broker).cancelLeg(tickets.get(0).target());
        verify(broker).cancelLeg(tickets.get(1).target());
        verify(broker).cancelLeg(tickets.get(2).entry());
        verify(broker,never()).closeLong(any(),any());
        assertTrue(s.positions.values().stream().allMatch(p->p.flatten));
        assertTrue(OptionReport.html(s).contains("Daily drawdown halt"));
        restart();
        assertTrue(book.state.drawdownHalt);
        assertTrue(book.state.positions.values().stream().allMatch(p->p.flatten));
    }

    @Test void highWaterMarkSurvivesRestartRecoveryAndNextSessionReset() throws Exception {
        var p=book.state.positions.get("SPY");
        p.fill=BigDecimal.ONE;
        p.mark=new BigDecimal("1.80");
        book.state.markEquity();
        book.save();
        restart();
        p=book.state.positions.get("SPY");
        p.mark=new BigDecimal("0.8001");
        book.state.markEquity();
        assertFalse(book.state.drawdownHalt);
        p.mark=new BigDecimal("0.80");
        book.state.markEquity();
        assertTrue(book.state.drawdownHalt);
        book.state.finish(p,BigDecimal.ONE,500,"daily drawdown");
        book.save();
        restart();
        assertEquals(1,book.state.messages.stream().filter(x->x.contains("DRAWDOWN HALT")).count());
        assertThrows(IllegalStateException.class,()->book.state.reserve(t,"later",501));
        book.close();
        book=new OptionLedger(dir,day.plusDays(3),mapper);
        assertFalse(book.state.drawdownHalt);
        assertEquals(0,book.state.drawdown.signum());
        book.state.reserve(t,"new day",600);
    }

    @Test void realizedOnlyAtLimitAndCustomLimit() throws Exception {
        var s=book.state;
        s.configure(OptionEngine.Rules.parse("14:30","15:45","15:50","250","60"),java.time.LocalTime.of(16,0));
        finish(s,BigDecimal.valueOf(-60));
        assertTrue(s.drawdownHalt);
        assertThrows(IllegalArgumentException.class,()->OptionEngine.Rules.parse("14:30","15:45","15:50","250","0"));
    }
}
