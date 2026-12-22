package com.trading.option.execution;

import com.trading.model.Candle;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StockContextTest {
    private static final Instant OPEN=Instant.parse("2026-12-18T14:30:00Z");
    private Candle bar(int minute,int open,int high,int low,int close) {
        return new Candle("SPY",OPEN.plusSeconds(minute*60L),BigDecimal.valueOf(open),
                BigDecimal.valueOf(high),BigDecimal.valueOf(low),BigDecimal.valueOf(close),100);
    }
    private OptionLimits limits(String frames) {
        return new OptionLimits(Map.of("st-frames",frames,"setups","orb")::get);
    }
    @Test void closedRangeOnlyAndMirroredRetests() {
        var cfg=limits("1,5");
        for(int side:List.of(1,-1)) {
            var bars=new ArrayList<Candle>();
            for(int i=0;i<5;i++) {
                bars.add(bar(i,100,101,99,100));
                assertEquals(0,StockContext.opening(bars,cfg).side());
            }
            bars.add(bar(5,100,102,98,100+side));
            assertEquals(0,StockContext.opening(bars,cfg).side());
            bars.add(bar(6,100,102,98,100+2*side));
            assertNull(StockContext.opening(bars,cfg).key());
            bars.add(side>0?bar(7,102,103,101,103):bar(7,98,99,97,97));
            var retest=StockContext.opening(bars,cfg);
            assertEquals(side,retest.side());
            assertEquals("retest",retest.pattern());
            assertEquals(retest.key(),retest.keyFor(side));
            assertNull(retest.keyFor(-side));
            assertNull(StockContext.INSIDE.keyFor(side));
            bars.set(7,side>0?bar(7,102,103,102,103):bar(7,98,98,97,97));
            var continuation=StockContext.opening(bars,cfg);
            assertEquals("continuation",continuation.pattern());
            assertEquals(retest.leg(),continuation.leg());
            bars.remove(2);
            assertEquals(0,StockContext.opening(bars,cfg).side());
        }
    }
    @Test void confirmedOrbRemainsValidForLaterOptionSignalsAndResetsOnReentry() {
        var cfg=limits("1,5");
        for(int side:List.of(1,-1)) {
            var bars=new ArrayList<Candle>();
            for(int i=0;i<5;i++) bars.add(bar(i,100,101,99,100));
            bars.add(bar(5,100,102,98,100+2*side));
            assertNull(StockContext.opening(bars,cfg).keyFor(side));
            bars.add(side>0?bar(6,102,103,101,103):bar(6,98,99,97,97));
            var confirmed=StockContext.opening(bars,cfg);
            assertNotNull(confirmed.keyFor(side));
            bars.add(bar(7,100+3*side,103,97,100+3*side));
            assertEquals(confirmed,StockContext.opening(bars,cfg));
            bars.add(bar(8,100,101,99,100));
            assertNull(StockContext.opening(bars,cfg).keyFor(side));
            bars.add(bar(9,100,102,98,100+2*side));
            assertNull(StockContext.opening(bars,cfg).keyFor(side));
            bars.add(side>0?bar(10,102,103,101,103):bar(10,98,99,97,97));
            assertNotEquals(confirmed.leg(),StockContext.opening(bars,cfg).leg());
        }
    }

    @Test void confirmationWaitsForWholeConfiguredBucket() {
        var cfg=new OptionLimits(Map.of("range-minutes","10","confirmation-minutes","5")::get);
        var bars=new ArrayList<Candle>();
        for(int i=0;i<10;i++) bars.add(bar(i,99,100,98,99));
        for(int i=10;i<20;i++) {
            bars.add(bar(i,100+i,101+i,100+i,101+i));
            if(i<19) assertNull(StockContext.opening(bars,cfg).key());
        }
        assertEquals("continuation",StockContext.opening(bars,cfg).pattern());
    }
    @Test void m15ResistanceRequiresItsOwnCloseAndThenM1BeyondTheBrokenLine() {
        var quarters=new ArrayList<Candle>();
        for(int i=-8;i<0;i++) quarters.add(bar(i*15,100,101,99,100));
        quarters.add(bar(0,100,110,99,109));
        var bars=new ArrayList<Candle>();
        for(int i=0;i<14;i++) bars.add(bar(i,100,101,99,100));
        bars.set(13,bar(13,100,110,100,109));
        var cfg=limits("1,15");
        var ratio=BigDecimal.ONE;
        assertFalse(new StockContext(bars,quarters,cfg).permits(1,true,null,ratio));
        bars.add(bar(14,109,110,108,109));
        assertFalse(new StockContext(bars,quarters,cfg).permits(1,true,null,ratio));
        bars.add(bar(15,109,125,109,125));
        bars.add(bar(16,125,126,124,125));
        var confirmed=new StockContext(bars,quarters,cfg);
        assertTrue(confirmed.permits(1,true,null,ratio));
        var state=new OptionLedger.State();
        var ticket=OptionBroker.Ticket.newTicket(OptionExecutionTest.plan());
        String symbol=ticket.plan().symbol();
        var signal=new OptionSignals.Signal(symbol,symbol+"-continuation-"+OPEN,ratio,100,OPEN.plusSeconds(960),OPEN);
        assertSame(signal,OptionEngine.reentry(state,signal,confirmed,1));
        state.trades.add(new OptionLedger.Trade(ticket,signal.key(),OPEN.getEpochSecond(),
                OPEN.plusSeconds(600).getEpochSecond(),ratio,ratio,"target",BigDecimal.ZERO));
        var next=OptionEngine.reentry(state,signal,confirmed,1);
        assertNotEquals(signal.key(),next.key());
        assertEquals(next,OptionEngine.reentry(state,signal,confirmed,1));
        assertFalse(confirmed.permits(1,true,BigDecimal.valueOf(124),ratio));
        quarters.remove(8);
        assertThrows(IllegalArgumentException.class,()->new StockContext(bars,quarters,cfg));
    }
    @Test void adverseWickIsConfirmedOnceAndRoomUsesStockRisk() {
        var quarters=new ArrayList<Candle>();
        for(int i=-8;i<0;i++) quarters.add(bar(i*15,100,101,99,100));
        quarters.add(bar(0,104,107,99,103));
        var bars=new ArrayList<Candle>();
        for(int i=0;i<14;i++) bars.add(bar(i,100,101,99,100));
        bars.add(bar(14,100,109,100,108));
        var cfg=limits("1,15");
        var test=new StockContext(bars,quarters,cfg);
        assertTrue(test.rejected(-1,OPEN.getEpochSecond()));
        assertFalse(test.rejected(-1,OPEN.plusSeconds(900).getEpochSecond()));
        assertFalse(test.permits(1,false,null,BigDecimal.TEN));
    }
}
