package com.trading.option.execution;

import com.trading.model.Candle;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class StockStDirectionTest {
    private static final Instant OPEN=Instant.parse("2026-12-21T14:30:00Z");

    private static List<Candle> trend(int direction,int minutes) {
        var bars=new ArrayList<Candle>();
        for(int i=-1200;i<minutes;i++) {
            var open=BigDecimal.valueOf(10000L+direction*i,2);
            var close=open.add(BigDecimal.valueOf(direction,2));
            bars.add(new Candle("SPY",OPEN.plusSeconds(i*60L),open,
                    open.max(close).add(new BigDecimal("0.01")),
                    open.min(close).subtract(new BigDecimal("0.01")),close,100));
        }
        return bars;
    }

    @Test void completedStockStSelectsCallOnUpAndPutOnDown() {
        for(int minutes:List.of(5,15)) {
            var up=trend(1,120);
            var down=trend(-1,120);
            assertEquals(1,StockContext.stDirection(up,minutes));
            assertEquals(-1,StockContext.stDirection(down,minutes));
            assertNotEquals(1,StockContext.stDirection(down,minutes));
            assertNotEquals(-1,StockContext.stDirection(up,minutes));
        }
    }

    @Test void missingCompletedBucketsStayUnavailableAndTheGateDefaultsOff() {
        var shortSession=trend(1,10).stream().filter(c->!c.timestamp().isBefore(OPEN)).toList();
        assertEquals(0,StockContext.stDirection(shortSession,5));
        var inherited=new OptionLimits(k->null);
        assertFalse(inherited.call.stockStDirection);
        assertFalse(inherited.put.stockStDirection);
        assertEquals(5,inherited.call.stockStMinutes);
        var enabled=new OptionLimits(Map.of("call-stock-st-direction","true","put-stock-st-direction","true",
                "put-stock-st-minutes","15")::get);
        assertTrue(enabled.call.stockStDirection);
        assertTrue(enabled.put.stockStDirection);
        assertEquals(5,enabled.call.stockStMinutes);
        assertEquals(15,enabled.put.stockStMinutes);
        var option=new OptionLimits(Map.of("call-mode","option","call-stock-st-direction","true")::get);
        assertFalse(option.call.stockStDirection);
        assertThrows(IllegalArgumentException.class,()->new OptionLimits(Map.of("stock-st-minutes","7")::get));
    }

    @Test void orbPlaysUseIndependentStockStMinutes() {
        var inherited=new OptionLimits(Map.of("call-stock-st-minutes","1","put-stock-st-minutes","3")::get);
        assertEquals(5,inherited.call.orbStMinutes);
        assertEquals(5,inherited.call.orbFadeStMinutes);
        assertEquals(5,inherited.put.orbStMinutes);
        assertEquals(5,inherited.put.orbFadeStMinutes);
        var configured=new OptionLimits(Map.ofEntries(
                Map.entry("call-stock-st-direction","true"),Map.entry("put-stock-st-direction","true"),
                Map.entry("call-stock-st-minutes","1"),Map.entry("put-stock-st-minutes","3"),
                Map.entry("call-orb-gate","true"),Map.entry("put-orb-gate","true"),
                Map.entry("call-orb-fade","true"),Map.entry("put-orb-fade","true"),
                Map.entry("call-orb-st-minutes","15"),Map.entry("put-orb-st-minutes","30"),
                Map.entry("call-orb-fade-st-minutes","5"),Map.entry("put-orb-fade-st-minutes","15"))::get);
        assertEquals(1,configured.call.stockStMinutes);
        assertEquals(15,configured.call.orbStMinutes);
        assertEquals(5,configured.call.orbFadeStMinutes);
        assertEquals(3,configured.put.stockStMinutes);
        assertEquals(30,configured.put.orbStMinutes);
        assertEquals(15,configured.put.orbFadeStMinutes);
        var fade=new StockContext.Opening(1,java.math.BigDecimal.valueOf(99),"SPY-fade-1","reversal");
        var breakout=new StockContext.Opening(1,java.math.BigDecimal.valueOf(101),"SPY-1","retest");
        assertEquals(5,OptionEngine.stockStMinutesFor(configured.call,1,StockContext.INSIDE,fade));
        assertEquals(15,OptionEngine.stockStMinutesFor(configured.call,1,breakout,StockContext.INSIDE));
        assertEquals(1,OptionEngine.stockStMinutesFor(configured.call,1,StockContext.INSIDE,StockContext.INSIDE));
        assertThrows(IllegalArgumentException.class,()->new OptionLimits(Map.of("orb-st-minutes","7")::get));
        assertThrows(IllegalArgumentException.class,()->new OptionLimits(Map.of("orb-fade-st-minutes","7")::get));
    }
}
