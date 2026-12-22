package com.trading.option.execution;

import com.trading.model.Candle;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static java.math.BigDecimal.*;
import static org.junit.jupiter.api.Assertions.*;

class SetupEvaluatorTest {
    private static final int LAST = 20;
    private final List<Candle> bars = new ArrayList<>();
    private final BigDecimal[] ema = new BigDecimal[LAST + 1];

    SetupEvaluatorTest() {
        for (int i = 0; i <= LAST; i++) {
            bars.add(new Candle("OPT", Instant.ofEpochSecond(60L * i), TWO, TWO, TWO, TWO, 1));
            ema[i] = ONE;
        }
    }

    private static final BigDecimal TWO = valueOf(2);

    private String classify(int flipAge, int crossAge) {
        return SetupEvaluator.classify(false, bars, ema, LAST - flipAge, LAST - crossAge);
    }

    @Test void wickAndReversalTakePriorityOverFresh() {
        assertEquals("fresh", classify(3, 6));
        assertEquals("fresh", classify(3, 0));
        assertEquals("none", classify(3, 7));
        assertEquals("none", classify(4, 4));
        ema[LAST - 2] = new BigDecimal("2.00");
        assertEquals("reversal", classify(3, 6));
        assertEquals("wick", SetupEvaluator.classify(true, bars, ema, LAST - 3, LAST - 6));
        assertEquals("none", classify(0, 0));
        assertEquals("reversal", classify(15, 10));
        assertEquals("none", classify(15, 9));
        assertEquals("none", classify(16, 16));
    }

    @Test void continuationRequiresPullbackAfterBothEventsAndStrictBreakout() {
        ema[LAST - 5] = TWO;
        assertEquals("none", classify(5, 5));
        var time = bars.get(LAST).timestamp();
        bars.set(LAST, new Candle("OPT", time, TWO, TEN, TWO, TEN, 1));
        assertEquals("continuation", classify(5, 5));
        assertEquals("none", classify(5, 4));
        assertEquals("none", classify(4, 5));
        ema[LAST - 5] = ONE;
        ema[LAST - 6] = TWO;
        assertEquals("none", classify(6, 6));
        ema[LAST - 2] = TWO;
        assertEquals("continuation", classify(16, 2));
        int i = LAST - 2;
        bars.set(i, new Candle("OPT", bars.get(i).timestamp(), TWO, TEN, TWO, TWO, 1));
        assertEquals("none", classify(16, 2));
    }

    @Test void intradayWickReversalUsesRecentFlipAndActualPullback() {
        int pullback=LAST-3;
        bars.set(pullback,new Candle("OPT",bars.get(pullback).timestamp(),TWO,TWO,ONE,TWO,1));
        bars.set(LAST,new Candle("OPT",bars.get(LAST).timestamp(),TWO,TEN,TWO,TEN,1));
        assertEquals("continuation",classify(6,6));
        var match=SetupEvaluator.match(false,bars,ema,LAST-6,LAST-6,true);
        assertEquals("reversal",match.setup());
        assertEquals(pullback,match.reversalPullbackIndex());
        assertEquals("continuation",SetupEvaluator.match(false,bars,ema,LAST-16,LAST-16,true).setup());
        assertEquals("continuation",SetupEvaluator.match(false,bars,ema,LAST-10,LAST-16,true).setup());
        bars.set(pullback,new Candle("OPT",bars.get(pullback).timestamp(),TWO,TWO,TWO,TWO,1));
        assertEquals("none",SetupEvaluator.match(false,bars,ema,LAST-6,LAST-6,true).setup());
    }

    @Test void crossoverLimitsAndStockConfirmedBreakoutAreIndependent() {
        var five=new SetupEvaluator.Timing(5,5,false,false,false);
        assertEquals("none",classify(3,8));
        assertEquals("fresh",SetupEvaluator.match(false,bars,ema,LAST-3,LAST-8,false,five).setup());
        ema[LAST-2]=TWO;
        assertEquals("none",SetupEvaluator.match(false,bars,ema,LAST-7,LAST-14,false,five).setup());
        var seven=new SetupEvaluator.Timing(5,7,false,false,false);
        assertEquals("reversal",SetupEvaluator.match(false,bars,ema,LAST-7,LAST-14,false,seven).setup());
        ema[LAST-2]=ONE;
        bars.set(LAST,new Candle("OPT",bars.get(LAST).timestamp(),TWO,TEN,TWO,TEN,1));
        var stockTimingOnly=new SetupEvaluator.Timing(5,5,true,true,false);
        // The Fresh window bounds age too: 5 minutes is still Fresh with a 5-minute window, 6 is not.
        assertEquals("fresh",SetupEvaluator.match(false,bars,ema,LAST-5,LAST-20,false,stockTimingOnly).setup());
        assertEquals("none",SetupEvaluator.match(false,bars,ema,LAST-6,LAST-20,false,stockTimingOnly).setup());
        var stockBreakout=new SetupEvaluator.Timing(5,5,true,true,true);
        var match=SetupEvaluator.match(false,bars,ema,LAST-6,LAST-20,false,stockBreakout);
        assertEquals("reversal",match.setup());
        assertEquals(-1,match.reversalPullbackIndex());
        assertEquals("none",SetupEvaluator.match(false,bars,ema,LAST-16,LAST-20,false,stockBreakout).setup());
    }

    @Test void freshAgeFollowsTheFreshWindowAndDefaultsToThreeMinutes() {
        var three=new SetupEvaluator.Timing(3,5,false,false,false);
        var five=new SetupEvaluator.Timing(5,5,false,false,false);
        assertEquals("fresh",SetupEvaluator.match(false,bars,ema,LAST-3,LAST-3,false,three).setup());
        assertEquals("none",SetupEvaluator.match(false,bars,ema,LAST-4,LAST-4,false,three).setup());
        assertEquals("fresh",SetupEvaluator.match(false,bars,ema,LAST-4,LAST-4,false,five).setup());
        assertEquals("fresh",SetupEvaluator.match(false,bars,ema,LAST-5,LAST-5,false,five).setup());
        assertEquals("none",SetupEvaluator.match(false,bars,ema,LAST-6,LAST-6,false,five).setup());
    }
    @Test void rejectionIncludesExactWickRatioAndRequiresBreakBelowLow() {
        // Open 8, close 7, high 10 and low 6 give exactly 2x body and half the range.
        assertTrue(rejection(5, 10));
        assertFalse(rejection(6, 10));
        assertFalse(rejection(5, 11));
    }

    private boolean rejection(int latest, int interveningHigh) {
        return SetupEvaluator.rejection(valueOf(8), TEN, valueOf(6), valueOf(7),
                valueOf(9), valueOf(5), valueOf(latest), valueOf(interveningHigh));
    }
}
