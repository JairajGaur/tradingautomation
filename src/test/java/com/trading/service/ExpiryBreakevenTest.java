package com.trading.service;

import com.trading.broker.OptionClosingBroker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.*;
import java.util.List;
import static org.mockito.Mockito.*;

class ExpiryBreakevenTest {
    @TempDir Path dir;
    OptionClosingBroker broker = mock(OptionClosingBroker.class);
    OptionClosingBroker.Contract contract = new OptionClosingBroker.Contract("QQQ",LocalDate.of(2026,11,3),"CALL",new BigDecimal("600"));
    OptionClosingBroker.Position position(String price) { return new OptionClosingBroker.Position(contract,3,BigDecimal.ONE,new BigDecimal(price)); }
    OptionClosingBroker.Order stop(String price) {
        return new OptionClosingBroker.Order("sl",contract,"SUBMITTED","STOP_LOSS","SELL",new BigDecimal(price),"STOP_LOSS",true,"SELL_TO_CLOSE");
    }
    ExpiryCloseScheduler runner(boolean enabled, boolean pnl, String time) {
        return runner(enabled, pnl, time, new BigDecimal("-20"));
    }
    @SuppressWarnings("unchecked") ExpiryCloseScheduler runner(boolean enabled, boolean pnl, String time, BigDecimal lossPct) {
        ObjectProvider<OptionClosingBroker> provider=mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(broker); when(broker.accountId()).thenReturn("a");
        return new ExpiryCloseScheduler(provider,true,"15:45","16:00",dir.resolve("journal"),
            Clock.fixed(ZonedDateTime.parse(time+"[America/New_York]").toInstant(),ZoneOffset.UTC),pnl,new BigDecimal("100"),lossPct,enabled,new BigDecimal("20"));
    }
    ExpiryCloseScheduler runner() { return runner(true,true,"2026-11-03T11:00:00-05:00"); }
    void setup(String price) {
        when(broker.positions("a")).thenReturn(List.of(position(price)));
        when(broker.openOrders("a")).thenReturn(List.of(stop("0.8"),new OptionClosingBroker.Order("tp",contract,"SUBMITTED","LIMIT")));
    }
    @Test void exact20PercentAmendsOnlySlWithoutCancellingTpOrSelling() {
        setup("1.2"); runner().tick();
        verify(broker).moveStopToBreakeven("a",position("1.2"),stop("0.8"),BigDecimal.ONE);
        verify(broker,never()).cancel(anyString(),anyString()); verify(broker,never()).close(anyString(),any(),anyString());
    }
    @Test void below20AndDisabledDoNotAmend() {
        setup("1.19999"); runner().tick();
        setup("1.5"); runner(false,true,"2026-11-03T11:00:00-05:00").tick();
        verify(broker,never()).moveStopToBreakeven(anyString(),any(),any(),any());
    }
    @Test void neverLoosensExistingTighterStop() {
        setup("1.3"); when(broker.openOrders("a")).thenReturn(List.of(stop("1.1")));
        runner().tick(); verify(broker,never()).moveStopToBreakeven(anyString(),any(),any(),any());
    }
    @Test void failedAmendmentRetriesAfterRestartAndProfitRetracement() {
        setup("1.2"); doThrow(new IllegalStateException("timeout")).doNothing().when(broker).moveStopToBreakeven(anyString(),any(),any(),any());
        runner().tick(); setup("1.1"); runner().tick();
        verify(broker,times(2)).moveStopToBreakeven(anyString(),any(),any(),eq(BigDecimal.ONE));
    }
    @Test void freshBrokerStopAtBreakevenStopsRepeatedAmendments() {
        setup("1.2"); var s=runner(); s.tick();
        when(broker.openOrders("a")).thenReturn(List.of(stop("1"))); s.tick();
        verify(broker,times(1)).moveStopToBreakeven(anyString(),any(),any(),any());
    }
    @Test void noExistingSlDoesNotCreateAnOrderOrCancelTp() {
        setup("1.2"); when(broker.openOrders("a")).thenReturn(List.of(new OptionClosingBroker.Order("tp",contract,"SUBMITTED","LIMIT")));
        runner().tick(); verify(broker,never()).moveStopToBreakeven(anyString(),any(),any(),any());
        verify(broker,never()).close(anyString(),any(),anyString()); verify(broker,never()).cancel(anyString(),anyString());
    }
    @Test void liquidationTakesPriorityOverBreakeven() {
        setup("2.1"); runner().tick(); verify(broker).cancel("a","sl");
        verify(broker,never()).moveStopToBreakeven(anyString(),any(),any(),any());
    }
    @Test void breakevenWorksWithoutPnlExitSwitchAndNeverAfterHours() {
        setup("1.2"); runner(true,false,"2026-11-03T11:00:00-05:00").tick();
        verify(broker).moveStopToBreakeven(anyString(),any(),any(),any()); clearInvocations(broker);
        runner(true,false,"2026-11-03T16:00:00-05:00").tick(); verifyNoInteractions(broker);
    }
    @Test void shortPositionMovesBuyStopDownToEntryAndDoesNotLoosenTighterStop() {
        var shortPosition=new OptionClosingBroker.Position(contract,-2,BigDecimal.ONE,new BigDecimal("0.8"));
        var shortStop=new OptionClosingBroker.Order("ss",contract,"SUBMITTED","STOP_LOSS","BUY",new BigDecimal("1.3"),"NORMAL",true,"BUY_TO_CLOSE");
        when(broker.positions("a")).thenReturn(List.of(shortPosition)); when(broker.openOrders("a")).thenReturn(List.of(shortStop));
        runner().tick(); verify(broker).moveStopToBreakeven("a",shortPosition,shortStop,BigDecimal.ONE);
    }
    @Test void changedCostBasisDoesNotReuseOldEntry() {
        setup("1.2"); runner().tick(); clearInvocations(broker);
        when(broker.positions("a")).thenReturn(List.of(new OptionClosingBroker.Position(contract,4,new BigDecimal("1.1"),new BigDecimal("1.25"))));
        runner().tick(); verify(broker,never()).moveStopToBreakeven(anyString(),any(),any(),any());
    }

    ExpiryCloseScheduler tenPercentFallback() {
        return runner(true,true,"2026-11-03T11:00:00-05:00",new BigDecimal("-10"));
    }
    @Test void configuredLossRemainsActiveAfterSuccessfulBreakevenAndRefreshesRemainingHolding() {
        setup("1.2"); tenPercentFallback().tick();
        verify(broker).moveStopToBreakeven("a",position("1.2"),stop("0.8"),BigDecimal.ONE);
        setup("0.9"); when(broker.openOrders("a")).thenReturn(List.of(stop("1"),new OptionClosingBroker.Order("tp",contract,"SUBMITTED","LIMIT")));
        tenPercentFallback().tick();
        verify(broker).cancel("a","sl"); verify(broker).cancel("a","tp");
        verify(broker,never()).close(anyString(),any(),anyString());
        when(broker.orderStatus("a","sl")).thenReturn("CANCELLED");
        when(broker.orderStatus("a","tp")).thenReturn("CANCELLED");
        when(broker.openOrders("a")).thenReturn(List.of());
        tenPercentFallback().tick();
        var remainder=new OptionClosingBroker.Position(contract,1,BigDecimal.ONE,new BigDecimal("0.89"));
        when(broker.positions("a")).thenReturn(List.of(remainder));
        tenPercentFallback().tick();
        verify(broker).close(eq("a"),eq(remainder),anyString());
    }
    @Test void amendmentFailureCannotBlockConfiguredLossFallback() {
        setup("1.2"); doThrow(new IllegalStateException("amend failed")).when(broker).moveStopToBreakeven(anyString(),any(),any(),any());
        tenPercentFallback().tick(); setup("0.89"); tenPercentFallback().tick();
        verify(broker,times(1)).moveStopToBreakeven(anyString(),any(),any(),any());
        verify(broker).cancel("a","sl"); verify(broker).cancel("a","tp");
        when(broker.orderStatus(anyString(),anyString())).thenReturn("CANCELLED");
        when(broker.openOrders("a")).thenReturn(List.of());
        tenPercentFallback().tick(); tenPercentFallback().tick();
        verify(broker).close(eq("a"),eq(position("0.89")),anyString());
    }
    @Test void missingSlStillFallsBackToMarketAtExactlyConfiguredLoss() {
        setup("1.2"); when(broker.openOrders("a")).thenReturn(List.of());
        tenPercentFallback().tick();
        when(broker.positions("a")).thenReturn(List.of(position("0.9")));
        tenPercentFallback().tick();
        verify(broker).close(eq("a"),eq(position("0.9")),anyString());
        when(broker.orderStatus(anyString(),anyString())).thenReturn("SUBMITTED");
        tenPercentFallback().tick();
        verify(broker,times(1)).close(anyString(),any(),anyString());
    }
    @Test void unfilledStopLimitIsCancelledBeforeFallbackAndPartialFillUsesRemainingQuantity() {
        setup("0.89");
        var stopLimit=new OptionClosingBroker.Order("sl",contract,"PARTIAL_FILLED","STOP_LOSS_LIMIT","SELL",BigDecimal.ONE,"NORMAL",true,"SELL_TO_CLOSE");
        when(broker.openOrders("a")).thenReturn(List.of(stopLimit));
        tenPercentFallback().tick(); verify(broker).cancel("a","sl");
        when(broker.orderStatus("a","sl")).thenReturn("PARTIAL_FILLED");
        tenPercentFallback().tick(); verify(broker,never()).close(anyString(),any(),anyString());
        when(broker.orderStatus("a","sl")).thenReturn("CANCELLED");
        when(broker.openOrders("a")).thenReturn(List.of());
        tenPercentFallback().tick();
        var remainder=new OptionClosingBroker.Position(contract,2,BigDecimal.ONE,new BigDecimal("0.88"));
        when(broker.positions("a")).thenReturn(List.of(remainder)); tenPercentFallback().tick();
        verify(broker).close(eq("a"),eq(remainder),anyString());
    }
}
