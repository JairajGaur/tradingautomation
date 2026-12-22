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

    private static List<Candle> reversalSession(int side,int turn,int minutes,boolean interrupted) {
        var bars=trend(-side,0);
        var price=bars.get(bars.size()-1).close();
        for(int i=0;i<minutes;i++) {
            int change=i<turn?-30:interrupted && i>=90 && i<110?-150:50;
            var close=price.add(BigDecimal.valueOf((long)side*change,2));
            bars.add(new Candle("SPY",OPEN.plusSeconds(i*60L),price,
                    price.max(close).add(new BigDecimal("0.01")),price.min(close).subtract(new BigDecimal("0.01")),close,100));
            price=close;
        }
        return bars;
    }

    @Test void sustainedSupertrendCanEstablishAfterRedOpeningButMustEstablishBeforeDeadline() {
        var cfg=new OptionLimits(Map.of("continuation-method","sustained-st","continuation-st-slope","false")::get);
        for(int side:List.of(1,-1)) {
            var early=reversalSession(side,3,120,false);
            assertFalse(check(early,BarResampler.resample(early,15),OptionLimits.DEFAULT,side).accepted());
            var result=check(early,BarResampler.resample(early,15),cfg,side);
            assertTrue(result.accepted(),result.toString());
            assertTrue(result.agreeing().contains(3)||result.agreeing().contains(5));
            var late=reversalSession(side,20,120,false);
            var lateResult=check(late,BarResampler.resample(late,15),cfg,side);
            assertFalse(lateResult.accepted());
            assertTrue(lateResult.reason().contains("opening deadline"),lateResult.toString());
        }
    }

    @Test void sustainedAnchorCannotRequalifyAfterOppositeFlipAndNeedsAnAlignedMajority() {
        var cfg=new OptionLimits(Map.of("continuation-method","sustained-st","continuation-st-slope","false")::get);
        for(int side:List.of(1,-1)) {
            var bars=reversalSession(side,3,240,true);
            var before=bars.subList(0,1200+90);
            assertTrue(check(before,BarResampler.resample(before,15),cfg,side).accepted());
            var result=check(bars,BarResampler.resample(bars,15),cfg,side);
            assertFalse(result.accepted());
            assertFalse(result.agreeing().contains(3));
            assertFalse(result.agreeing().contains(5));
            assertFalse(check(before,List.of(),cfg,side).accepted());
        }
    }

    @Test void swingStructureUsesOnlyConfirmedIncreasingOrDecreasingPivots() {
        int[] prices={100,102,105,103,101,104,108,106,104,106,107};
        for(int side:List.of(1,-1)) {
            var bars=new ArrayList<Candle>();
            for(int i=0;i<prices.length;i++) {
                var price=BigDecimal.valueOf(side>0?prices[i]:200-prices[i]);
                bars.add(new Candle("SPY",OPEN.plusSeconds(i*300L),price,price.add(BigDecimal.ONE),price.subtract(BigDecimal.ONE),price,100));
            }
            assertFalse(ContinuationStockFilter.swingStructure(bars.subList(0,9),2,30,side));
            assertTrue(ContinuationStockFilter.swingStructure(bars,2,30,side));
            assertFalse(ContinuationStockFilter.swingStructure(bars,2,30,-side));
        }
    }

    @Test void stockM1ConfirmationNeedsEarlierCrossAlignedPriceAndConfirmedSwings() {
        int[] swings={100,102,105,103,101,104,108,106,104,106,107,109,111,113,115,117,119,121};
        var limits=OptionLimits.DEFAULT;
        for(int side:List.of(1,-1)) {
            var bars=new ArrayList<Candle>();
            for(int i=0;i<25+swings.length;i++) {
                int base=i<25?130-i:swings[i-25];
                var price=BigDecimal.valueOf(side>0?base:250-base);
                bars.add(new Candle("SPY",OPEN.plusSeconds(i*60L),price,price.add(BigDecimal.ONE),price.subtract(BigDecimal.ONE),price,100));
            }
            assertNotNull(StockContext.m1Crossover(bars,limits,side));
            assertNull(StockContext.m1Crossover(bars,limits,-side));
            bars.remove(bars.size()-4);
            assertNull(StockContext.m1Crossover(bars,limits,side));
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
