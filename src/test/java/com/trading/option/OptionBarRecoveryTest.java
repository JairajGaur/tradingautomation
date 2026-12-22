package com.trading.option;

import com.trading.config.AppProperties;
import com.trading.model.Candle;
import com.trading.service.MarketDataService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OptionBarRecoveryTest {
    private final AppProperties props = mock(AppProperties.class, RETURNS_DEEP_STUBS);
    private final MarketDataService market = mock(MarketDataService.class);
    private List<Candle> history(int ageSeconds) {
        return List.of(new Candle("TEST", Instant.now().minusSeconds(ageSeconds),
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, BigDecimal.TEN, 100));
    }

    @Test
    void entryRetryOnlyReplacesGapsWithRealCompletedWindowsOnce() {
        var last = Instant.parse("2026-12-21T17:14:00Z");
        var manager = new OptionBarDataManager(market, props) {
            @Override long currentBoundary(String tf) { return last.getEpochSecond()+60; }
        };
        var names = List.of("A","B","C");
        java.util.function.Function<String,List<Candle>> history = name ->
                java.util.stream.IntStream.rangeClosed(-65,1).mapToObj(i ->
                        new Candle(name,last.plusSeconds(i*60L),BigDecimal.ONE,BigDecimal.ONE,
                                BigDecimal.ONE,BigDecimal.ONE,100)).toList();
        var a = history.apply("A");
        var b = history.apply("B");
        var c = history.apply("C");
        var stale = a.stream().filter(x->!x.timestamp().equals(last)).toList();
        var gap = b.stream().filter(x->!x.timestamp().equals(last.minusSeconds(120))).toList();
        when(market.fetchOptionBarsBatch(names,1200,"M1"))
                .thenReturn(java.util.Map.of("A",stale,"B",gap,"C",c));
        when(market.fetchOptionBarsBatch(List.of("A","B"),16,"M1"))
                .thenReturn(java.util.Map.of("A",a.subList(a.size()-16,a.size()),"B",gap));
        manager.getBarsBatch(names,"M1",1200);
        manager.recoverEntryMinutes(names,last.minusSeconds(60));
        manager.recoverEntryMinutes(names,last);
        manager.recoverEntryMinutes(names,last);
        assertEquals(a, manager.getBars("A","M1",1200));
        assertEquals(gap, manager.getBars("B","M1",1200));
        assertEquals(c, manager.getBars("C","M1",1200));
        verify(market).fetchOptionBarsBatch(names,1200,"M1");
        verify(market).fetchOptionBarsBatch(List.of("A","B"),16,"M1");
        verifyNoMoreInteractions(market);
    }

    @Test
    void lateRecoveryRetriesTheSameMinuteAfterTheRegularBudgetIsSpent() {
        var last = Instant.parse("2026-12-21T17:14:00Z");
        var manager = new OptionBarDataManager(market, props) {
            @Override long currentBoundary(String tf) { return last.getEpochSecond()+60; }
        };
        var full = java.util.stream.IntStream.rangeClosed(-65,1).mapToObj(i ->
                new Candle("A",last.plusSeconds(i*60L),BigDecimal.ONE,BigDecimal.ONE,
                        BigDecimal.ONE,BigDecimal.ONE,100)).toList();
        var missing = full.stream().filter(x->!x.timestamp().equals(last)).toList();
        when(market.fetchOptionBarsBatch(List.of("A"),1200,"M1")).thenReturn(java.util.Map.of("A",missing));
        when(market.fetchOptionBarsBatch(List.of("A"),16,"M1"))
                .thenReturn(java.util.Map.of("A",missing.subList(missing.size()-16,missing.size())))
                .thenReturn(java.util.Map.of("A",full.subList(full.size()-16,full.size())));
        manager.getBarsBatch(List.of("A"),"M1",1200);
        manager.recoverEntryMinutes(List.of("A"),last);   // broker has not published the minute yet
        manager.recoverEntryMinutes(List.of("A"),last);   // regular budget: one attempt per minute
        verify(market, times(1)).fetchOptionBarsBatch(List.of("A"),16,"M1");
        assertEquals(missing, manager.getBars("A","M1",1200));
        manager.recoverLateMinutes(List.of("A"),last);    // rescan of the same bar, minute now published
        assertEquals(full, manager.getBars("A","M1",1200));
        verify(market, times(2)).fetchOptionBarsBatch(List.of("A"),16,"M1");
    }
    @Test
    void lateRecoverySkipsContractsWhoseWindowIsAlreadyComplete() {
        var last = Instant.parse("2026-12-21T17:14:00Z");
        var manager = new OptionBarDataManager(market, props) {
            @Override long currentBoundary(String tf) { return last.getEpochSecond()+60; }
        };
        var full = java.util.stream.IntStream.rangeClosed(-65,1).mapToObj(i ->
                new Candle("A",last.plusSeconds(i*60L),BigDecimal.ONE,BigDecimal.ONE,
                        BigDecimal.ONE,BigDecimal.ONE,100)).toList();
        when(market.fetchOptionBarsBatch(List.of("A"),1200,"M1")).thenReturn(java.util.Map.of("A",full));
        manager.getBarsBatch(List.of("A"),"M1",1200);
        manager.recoverLateMinutes(List.of("A"),last);
        verify(market, times(1)).fetchOptionBarsBatch(List.of("A"),1200,"M1");
        verifyNoMoreInteractions(market);
    }
    @Test
    void recoveryBypassesCurrentCacheAndIsBoundedPerMinute() {
        var manager = new OptionBarDataManager(market, props);
        var old = history(3600);
        var fresh = history(60);
        when(market.fetchOptionBars("TEST", 200, "M1")).thenReturn(old).thenReturn(fresh);
        assertEquals(old, manager.getBars("TEST", "M1", 10));
        assertEquals(fresh, manager.refreshBars("TEST", "M1", 10));
        assertEquals(fresh, manager.refreshBars("TEST", "M1", 10));
        verify(market, times(2)).fetchOptionBars("TEST", 200, "M1");
    }

    @Test
    void failedRecoveryRetainsHistoryForDiagnosticsWithoutRetryLoop() {
        var manager = new OptionBarDataManager(market, props);
        var old = history(3600);
        when(market.fetchOptionBars("TEST", 200, "M1")).thenReturn(old)
                .thenThrow(new IllegalStateException("offline"));
        manager.getBars("TEST", "M1", 10);
        assertEquals(old, manager.refreshBars("TEST", "M1", 10));
        manager.refreshBars("TEST", "M1", 10);
        verify(market, times(2)).fetchOptionBars("TEST", 200, "M1");
    }
}
