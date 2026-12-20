package com.trading.option.execution;

import com.trading.model.Candle;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntUnaryOperator;
import org.junit.jupiter.api.Test;
import static java.math.BigDecimal.ONE;
import static org.junit.jupiter.api.Assertions.*;

class EntryGuardrailsTest {
    private static final String FIRST="SPY261218C00719000";
    private static final String NEXT="SPY261218C00720000";

    private List<Candle> bars(IntUnaryOperator movement) {
        var bars=new ArrayList<Candle>();
        for(int i=0;i<300;i++) {
            var price=BigDecimal.valueOf(500+movement.applyAsInt(i/5));
            bars.add(new Candle("SPY",Instant.ofEpochSecond(60L*i),price,price.add(ONE),
                    price.subtract(ONE),price,100));
        }
        return bars;
    }

    @Test void upAndDownTrendsPassWhileAlternatingPricesFail() {
        for (int direction:List.of(1,-1)) {
            var trend=bars(i->direction*i);
            assertTrue(EntryGuardrails.stockAdx(trend,trend.get(299).timestamp()).intValue()>=20);
        }
        var range=bars(i->i%2);
        assertTrue(EntryGuardrails.stockAdx(range,range.get(299).timestamp()).intValue()<20);
    }

    @Test void ignoresPartialAndFutureBarsAndRejectsGapsOrShortHistory() {
        var stock=bars(i->i<59?i:0);
        var last=stock.get(294).timestamp();
        var expected=EntryGuardrails.stockAdx(stock.subList(0,295),last);
        assertNotNull(expected);
        assertEquals(expected,EntryGuardrails.stockAdx(stock,last.plusSeconds(240)));
        assertNull(EntryGuardrails.stockAdx(stock,last.plusSeconds(600)));
        assertNull(EntryGuardrails.stockAdx(stock.subList(280,295),last));
        stock.remove(292);
        assertNull(EntryGuardrails.stockAdx(stock,last));
    }

    private boolean allowed(String symbol,String setup,long flip,int result,String reason) {
        var ticket=OptionBroker.Ticket.newTicket(new OptionPlan(FIRST,ONE,BigDecimal.TEN,ONE));
        var loss=new OptionLedger.Trade(ticket,"previous",10,120,ONE,ONE,reason,BigDecimal.valueOf(result));
        var signal=new OptionSignals.Signal(symbol,symbol+"-"+setup+"-test",ONE,100,
                Instant.ofEpochSecond(300),Instant.ofEpochSecond(flip));
        return EntryGuardrails.canReenter(List.of(loss),signal);
    }

    @Test void losingStopsNeedNewFlipAcrossStrikesButAllowIndependentReversals() {
        for (String setup:List.of("fresh","continuation")) {
            assertFalse(allowed(NEXT,setup,120,-10,"stop"));
            assertFalse(allowed(NEXT,setup,60,-10,"stock stop"));
            assertTrue(allowed(NEXT,setup,180,-10,"stop"));
            assertTrue(allowed(NEXT,setup,60,0,"stop"));
            assertTrue(allowed(NEXT,setup,60,5,"stop"));
            assertTrue(allowed(NEXT.replace("C","P"),setup,60,-10,"stop"));
            assertTrue(allowed(NEXT.replace("SPY","QQQ"),setup,60,-10,"stop"));
        }
        assertTrue(allowed(NEXT,"reversal",60,-10,"stop"));
    }

    @Test void validatesConfiguration() {
        assertThrows(IllegalArgumentException.class,()->new OptionLimits(k->k.equals("min-stock-adx")?"101":null));
        assertThrows(IllegalArgumentException.class,()->new OptionLimits(k->k.equals("require-new-flip-after-loss")?"yes":null));
    }
}
