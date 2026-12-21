package com.trading.archive;

import com.mongodb.MongoTimeoutException;
import com.trading.model.Candle;
import com.trading.option.OptionContract;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static com.trading.archive.StockHistory.ET;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RecoveryJobTest {
    private static final LocalDate DAY=LocalDate.of(2026,12,16);
    private static final ZonedDateTime NOW=DAY.plusDays(2).atTime(21,0).atZone(ET);
    private final StockHistory source=mock(StockHistory.class);
    private final HistoryArchive db=mock(HistoryArchive.class);
    private final List<String> roots=List.of("SPY");
    private final List<String> benchmarks=List.of("SPY","QQQ");

    private static Candle bar(String ticker, LocalDate date) {
        var price=BigDecimal.valueOf(715);
        return new Candle(ticker,date.atTime(9,30).atZone(ET).toInstant(),price,price,price,price,10);
    }

    @Test void holidaysNeedPositiveEvidenceAndAnOutageCannotMarkComplete() throws Exception {
        assertEquals(RecoveryJob.Session.UNKNOWN,RecoveryJob.session(DAY,List.of()));
        assertEquals(RecoveryJob.Session.UNKNOWN,RecoveryJob.session(DAY,List.of(bar("SPY",DAY.minusDays(1)))));
        var surrounding=List.of(bar("SPY",DAY.minusDays(1)),bar("SPY",DAY.plusDays(1)));
        when(source.fetch(benchmarks,"D",200)).thenReturn(Map.of("SPY",surrounding,"QQQ",surrounding));
        assertTrue(new RecoveryJob(db,source,DAY,NOW).run(roots));
        verify(db).checkpoint(DAY,"closed");
        verify(source).fetch(benchmarks,"D",200);
        verifyNoMoreInteractions(source);
    }

    @Test void noBrokerOnDbFailureAndNoDaytimeWork() throws Exception {
        assertFalse(new RecoveryJob(db,source,DAY,NOW.withHour(11)).run(roots));
        when(db.checkpoints(DAY)).thenThrow(new MongoTimeoutException("offline"));
        assertThrows(MongoTimeoutException.class,()->new RecoveryJob(db,source,DAY,NOW));
        verifyNoInteractions(source);
    }

    @Test void interruptedBatchRetriesOnlyMissingWorkAndUsesHistoricalOpenAndExpiry() throws Exception {
        var done=new HashSet<String>();
        when(db.checkpoints(DAY)).thenAnswer(call -> Set.copyOf(done));
        doAnswer(call -> done.add(call.getArgument(1))).when(db).checkpoint(eq(DAY),anyString());
        var stock=List.of(bar("SPY",DAY));
        var newer=List.of(bar("SPY",DAY.plusDays(2)));
        when(source.fetch(benchmarks,"D",200)).thenReturn(Map.of("SPY",stock,"QQQ",stock));
        when(source.fetch(roots,"M1",1200)).thenReturn(Map.of("SPY",newer));
        when(source.session(roots,"M1",DAY,false)).thenReturn(Map.of("SPY",stock));
        for (String f : ArchiveJob.FRAMES) if (!f.equals("M1"))
            when(source.fetch(roots,f,1200)).thenReturn(Map.of("SPY",stock));
        when(db.read("SPY","M1",DAY,DAY)).thenReturn(stock);
        var chain=new ArrayList<String>();
        for (var side : OptionContract.Type.values()) for (int k=712;k<=718;k++)
            chain.add(OptionContract.of("SPY",DAY,side,BigDecimal.valueOf(k),null).occSymbol());
        when(source.nearestChain("SPY",DAY)).thenReturn(chain);
        var selected=OptionHistory.select("SPY",BigDecimal.valueOf(715),chain);
        Map<String,List<Candle>> bars=new HashMap<>();
        selected.forEach(occ -> bars.put(occ,List.of(bar(occ,DAY))));
        when(source.options(eq(selected),anyString())).thenReturn(bars);
        doThrow(new MongoTimeoutException("interrupted")).doNothing()
                .when(db).save(eq(selected.get(0)),eq("M5"),anyList());
        assertThrows(MongoTimeoutException.class,()->new RecoveryJob(db,source,DAY,NOW).run(roots));
        assertFalse(done.contains("complete"));
        verify(db).saveSelection("SPY",DAY,BigDecimal.valueOf(715),selected);
        verify(db).save("SPY","M1",List.of(stock.get(0),newer.get(0)));
        when(db.selection("SPY",DAY)).thenReturn(selected);
        assertTrue(new RecoveryJob(db,source,DAY,NOW).run(roots));
        assertTrue(done.contains("complete"));
        verify(source,times(1)).session(roots,"M1",DAY,false);
        verify(source,times(1)).nearestChain("SPY",DAY);
        verify(source,times(1)).options(selected,"M1");
        verify(source,times(2)).options(selected,"M5");
        clearInvocations(source);
        assertTrue(new RecoveryJob(db,source,DAY,NOW).run(roots));
        verifyNoInteractions(source);
    }
}
