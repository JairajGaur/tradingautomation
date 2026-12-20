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
