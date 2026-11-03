package com.trading.service;

import com.trading.broker.OptionClosingBroker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ExpiryCloseSchedulerTest {
    @TempDir Path dir;
    OptionClosingBroker broker = mock(OptionClosingBroker.class);
    LocalDate date = LocalDate.of(2026,11,3);
    OptionClosingBroker.Contract contract = new OptionClosingBroker.Contract("QQQ",date,"CALL",new BigDecimal("600"));
    OptionClosingBroker.Position position = new OptionClosingBroker.Position(contract,3);
    @SuppressWarnings("unchecked")
    ExpiryCloseScheduler scheduler(String time, boolean enabled) {
        ObjectProvider<OptionClosingBroker> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(broker);
        when(broker.accountId()).thenReturn("account");
        return new ExpiryCloseScheduler(provider, enabled,"15:45","16:00",dir.resolve("state"),
                Clock.fixed(ZonedDateTime.parse(time + "[America/New_York]").toInstant(), ZoneOffset.UTC));
    }
    void positions() {
        when(broker.positions("account")).thenReturn(List.of(position));
        when(broker.openOrders("account")).thenReturn(List.of());
    }
    @Test void disabledAndOutsideWindowNeverCallBroker() {
        scheduler("2026-11-03T15:45:00-05:00",false).tick();
        scheduler("2026-11-03T15:44:59-05:00",true).tick();
        scheduler("2026-11-03T16:00:00-05:00",true).tick();
        scheduler("2026-11-07T15:50:00-05:00",true).tick();
        verifyNoInteractions(broker);
    }
    @Test void onlySameDayPositionsAndAcceptanceDoesNotMeanClosed() {
        positions();
        var future = new OptionClosingBroker.Position(new OptionClosingBroker.Contract("SPY",date.plusDays(1),"PUT",BigDecimal.TEN),1);
        when(broker.positions("account")).thenReturn(List.of(position,future));
        var s=scheduler("2026-11-03T15:45:00-05:00",true);
        s.tick();
        when(broker.orderStatus(eq("account"),anyString())).thenReturn("SUBMITTED");
        s.tick();
        verify(broker,times(1)).close(eq("account"),eq(position),anyString());
    }
    @Test void explicitRejectionRetriesNextPoll() {
        positions();
        doThrow(new OptionClosingBroker.Rejected("rate limit")).doNothing().when(broker).close(anyString(),any(),anyString());
        var s=scheduler("2026-11-03T15:46:00-05:00",true);
        s.tick(); s.tick();
        verify(broker,times(2)).close(eq("account"),eq(position),anyString());
    }
    @Test void timeoutIsReconciledAfterRestartWithoutDuplicateSubmission() {
        positions();
        doThrow(new RuntimeException("lost response")).when(broker).close(anyString(),any(),anyString());
        scheduler("2026-11-03T15:46:00-05:00",true).tick();
        when(broker.orderStatus(anyString(),anyString())).thenReturn("SUBMITTED");
        scheduler("2026-11-03T15:47:00-05:00",true).tick();
        verify(broker,times(1)).close(anyString(),any(),anyString());
    }
    @Test void partialFillThenCancellationUsesFreshRemainingQuantity() {
        positions(); var s=scheduler("2026-11-03T15:46:00-05:00",true); s.tick();
        when(broker.orderStatus(anyString(),anyString())).thenReturn("PARTIAL_FILLED","CANCELLED");
        s.tick(); s.tick();
        var remainder = new OptionClosingBroker.Position(contract,1);
        when(broker.positions("account")).thenReturn(List.of(remainder));
        s.tick();
        verify(broker).close(eq("account"),eq(remainder),anyString());
    }
    @Test void filledWithStaleHoldingsNeverResubmits() {
        positions(); var s=scheduler("2026-11-03T15:46:00-05:00",true); s.tick();
        when(broker.orderStatus(anyString(),anyString())).thenReturn("FILLED");
        s.tick(); s.tick();
        verify(broker,times(1)).close(anyString(),any(),anyString());
    }
    @Test void failingHoldingsAndOrdersDoNotSubmitAndRecover() {
        positions(); var s=scheduler("2026-11-03T15:46:00-05:00",true);
        when(broker.positions("account")).thenThrow(new IllegalStateException()).thenReturn(List.of(position));
        s.tick(); verify(broker,never()).close(anyString(),any(),anyString());
        when(broker.openOrders("account")).thenThrow(new IllegalStateException()).thenReturn(List.of());
        s.tick(); verify(broker,never()).close(anyString(),any(),anyString());
        s.tick(); verify(broker).close(anyString(),any(),anyString());
    }
    @Test void existingLimitIsCancelledBeforeMarketClose() {
        positions(); var s=scheduler("2026-11-03T15:46:00-05:00",true);
        when(broker.openOrders("account")).thenReturn(List.of(new OptionClosingBroker.Order("existing",contract,"SUBMITTED","LIMIT")));
        s.tick(); verify(broker).cancel("account","existing");
        verify(broker,never()).close(anyString(),any(),anyString());
        when(broker.openOrders("account")).thenReturn(List.of());
        when(broker.orderStatus("account","existing")).thenReturn("CANCELLED");
        s.tick(); s.tick();
        verify(broker).close(anyString(),any(),anyString());
    }
    @Test void journalFailurePreventsSubmission() throws Exception {
        positions(); Files.createDirectory(dir.resolve("state"));
        scheduler("2026-11-03T15:46:00-05:00",true).tick();
        verify(broker,never()).close(anyString(),any(),anyString());
    }
    @Test void keepsPollingAfterFlatForNewlyOpenedPositions() {
        positions(); when(broker.positions("account")).thenReturn(List.of(), List.of(position));
        var s=scheduler("2026-11-03T15:46:00-05:00",true); s.tick(); s.tick();
        verify(broker).close(anyString(),any(),anyString());
    }

    @SuppressWarnings("unchecked")
    ExpiryCloseScheduler intraday(String time) {
        ObjectProvider<OptionClosingBroker> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(broker);
        when(broker.accountId()).thenReturn("account");
        return new ExpiryCloseScheduler(provider,true,"15:45","16:00",dir.resolve("state"),
                Clock.fixed(ZonedDateTime.parse(time + "[America/New_York]").toInstant(),ZoneOffset.UTC),
                true,new BigDecimal("100"),new BigDecimal("-20"));
    }
    OptionClosingBroker.Position priced(String price) {
        return new OptionClosingBroker.Position(contract,3,BigDecimal.ONE,new BigDecimal(price));
    }
    @Test void profitStrictlyAbove100AndLossIncludesMinus20() {
        assertFalse(priced("2").hitsReturnThreshold(new BigDecimal("100"),new BigDecimal("-20")));
        assertTrue(priced("2.000001").hitsReturnThreshold(new BigDecimal("100"),new BigDecimal("-20")));
        assertFalse(priced("0.800001").hitsReturnThreshold(new BigDecimal("100"),new BigDecimal("-20")));
        assertTrue(priced("0.8").hitsReturnThreshold(new BigDecimal("100"),new BigDecimal("-20")));
        assertTrue(priced("0").hitsReturnThreshold(new BigDecimal("100"),new BigDecimal("-20")));
    }
    @Test void intradayProfitExitAndJournalSurviveRecoveryAndRestart() {
        positions(); var profit=priced("2.01");
        when(broker.positions("account")).thenReturn(List.of(profit));
        doThrow(new OptionClosingBroker.Rejected("retry")).doNothing().when(broker).close(anyString(),any(),anyString());
        intraday("2026-11-03T10:00:00-05:00").tick();
        var recovered=priced("1.1");
        when(broker.positions("account")).thenReturn(List.of(recovered));
        intraday("2026-11-03T10:01:00-05:00").tick();
        verify(broker).close(eq("account"),eq(recovered),anyString());
    }
    @Test void intradayStopClosesOnlyExpiringToday() {
        positions(); var stop=priced("0.8");
        var tomorrow=new OptionClosingBroker.Position(new OptionClosingBroker.Contract("SPY",date.plusDays(1),"CALL",BigDecimal.TEN),1,BigDecimal.ONE,BigDecimal.ZERO);
        when(broker.positions("account")).thenReturn(List.of(stop,tomorrow));
        intraday("2026-11-03T09:30:00-05:00").tick();
        verify(broker).close(eq("account"),eq(stop),anyString());
        verify(broker,times(1)).close(anyString(),any(),anyString());
    }
    @Test void intradayNoThresholdDoesNotCancelExistingOrders() {
        positions(); when(broker.positions("account")).thenReturn(List.of(priced("1.5"),position));
        intraday("2026-11-03T12:00:00-05:00").tick();
        verify(broker,never()).cancel(anyString(),anyString());
        verify(broker,never()).close(anyString(),any(),anyString());
    }
    @Test void intradayOutsideRegularHoursNeverCallsBroker() {
        intraday("2026-11-03T09:29:59-05:00").tick();
        intraday("2026-11-03T16:00:00-05:00").tick();
        intraday("2026-11-07T10:00:00-05:00").tick();
        verifyNoInteractions(broker);
    }
    @Test void missingCostsSkipThresholdButEndOfDayStillCloses() {
        positions(); intraday("2026-11-03T12:00:00-05:00").tick();
        verify(broker,never()).close(anyString(),any(),anyString());
        intraday("2026-11-03T15:45:00-05:00").tick();
        verify(broker).close(eq("account"),eq(position),anyString());
        assertFalse(new OptionClosingBroker.Position(contract,1,BigDecimal.ZERO,BigDecimal.TEN)
            .hitsReturnThreshold(new BigDecimal("100"),new BigDecimal("-20")));
    }
    @Test void shortLossUsesInversePriceDirection() {
        var shortPosition = new OptionClosingBroker.Position(contract,-1,BigDecimal.ONE,new BigDecimal("1.2"));
        assertTrue(shortPosition.hitsReturnThreshold(new BigDecimal("100"),new BigDecimal("-20")));
        positions(); when(broker.positions("account")).thenReturn(List.of(shortPosition));
        intraday("2026-11-03T11:00:00-05:00").tick();
        verify(broker).close(eq("account"),eq(shortPosition),anyString());
    }
}
