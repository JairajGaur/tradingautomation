package com.trading.option.execution;

import com.trading.model.Candle;
import com.trading.service.BarResampler;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ContinuationStockFilterTest {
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

    private static ContinuationStockFilter.Result check(List<Candle> bars,List<Candle> m15,OptionLimits limits,int side) {
        return ContinuationStockFilter.check(bars,m15,limits,side);
    }

    @Test void majorityConfirmsBothDirectionsWithCompletedOpeningAndTrendCandles() {
        var limits=new OptionLimits(Map.of("call-continuation-stock-gate","true",
                "put-continuation-stock-gate","true")::get);
        for(int side:List.of(1,-1)) {
            var bars=trend(side,120);
            var confirmed=check(bars,BarResampler.resample(bars,15),limits.side(side),side);
            assertTrue(confirmed.accepted(),confirmed.reason());
            assertEquals(List.of(3,5,15,30,60),confirmed.agreeing());
            assertFalse(check(bars,BarResampler.resample(bars,15),limits.side(side),-side).accepted());
            var early=trend(side,15);
            var earlyResult=check(early,BarResampler.resample(early,15),limits.side(side),side);
            assertTrue(earlyResult.accepted(),earlyResult.reason());
            assertEquals(List.of(3,5,15),earlyResult.agreeing());
            // Missing higher source history cannot count as a vote.
            assertFalse(check(bars,List.of(),limits.side(side),side).accepted());
        }
    }

    @Test void incompleteOpeningAndHistoricalSessionRetracementBlockEvenIfPriceRecovers() {
        var limits=OptionLimits.DEFAULT;
        for(int side:List.of(1,-1)) {
            var early=trend(side,14);
            assertFalse(check(early,BarResampler.resample(early,15),limits,side).accepted());
            var bars=trend(side,120);
            int index=1200+60;
            var b=bars.get(index);
            var close=BigDecimal.valueOf(10000+side*10,2);
            bars.set(index,new Candle(b.ticker(),b.timestamp(),b.open(),b.high().max(close),b.low().min(close),close,100));
            var retrace=check(bars,BarResampler.resample(bars,15),limits,side);
            assertFalse(retrace.accepted());
            assertTrue(retrace.reason().contains("pullback"));
            bars.remove(1205);
            assertTrue(check(bars,BarResampler.resample(bars,15),limits,side).reason().contains("missing minutes"));
        }
    }

    @Test void anOppositeOpeningCandleCannotBecomeADirectionalContinuation() {
        for(int side:List.of(1,-1)) {
            var bars=trend(side,120);
            var b=bars.get(1202);
            var opposite=BigDecimal.valueOf(10000-side*2,2);
            bars.set(1202,new Candle(b.ticker(),b.timestamp(),b.open(),b.high().max(opposite),
                    b.low().min(opposite),opposite,100));
            var cfg=new OptionLimits(Map.of("continuation-max-pullback-pct","0")::get);
            var result=check(bars,BarResampler.resample(bars,15),cfg,side);
            assertFalse(result.accepted());
            assertEquals("Continuation opening M3 direction",result.reason());
        }
    }

    @Test void continuationAdxOverrideDoesNotDisableOtherSetupsOrTheOtherSide() {
        var limits=new OptionLimits(Map.of("put-continuation-stock-gate","true",
                "put-continuation-min-stock-adx","0")::get);
        var symbol="SPY261221P00729000";
        assertEquals(0,limits.put.adxFor(symbol+"-continuation-test",symbol));
        assertEquals(20,limits.put.adxFor(symbol+"-reversal-test",symbol));
        assertEquals(20,limits.put.adxFor(symbol+"-fresh-test",symbol));
        assertEquals(20,limits.call.adxFor("SPY261221C00729000-continuation-test","SPY261221C00729000"));
        assertTrue(limits.put.continuationStockGate);
        assertFalse(limits.call.continuationStockGate);
        assertFalse(OptionLimits.DEFAULT.put.continuationStockGate);
        assertEquals(-1,OptionLimits.DEFAULT.put.continuationAdx);
        assertThrows(IllegalArgumentException.class,()->new OptionLimits(Map.of("put-continuation-min-agree","2")::get));
        assertThrows(IllegalArgumentException.class,()->new OptionLimits(Map.of("put-continuation-frames","1,3,5")::get));
        assertFalse(new OptionLimits(Map.of("put-mode","option","put-continuation-stock-gate","true")::get).put.continuationStockGate);
    }
}
