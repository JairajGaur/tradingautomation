package com.trading.archive;

import com.trading.model.Candle;
import com.trading.option.OptionContract;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OptionHistoryTest {
    private static final LocalDate DAY = LocalDate.of(2026,12,18);
    private static final String SYMBOL = "SPY261218C00715000";

    @Test void nearestStrikeAndThreeListedStepsOnBothSides() {
        var chain = new ArrayList<String>();
        for (var side : OptionContract.Type.values()) {
            for (int strike : List.of(700,705,710,712,715,716,718,720,725)) {
                chain.add(OptionContract.of("SPY",DAY,side,BigDecimal.valueOf(strike),null).occSymbol());
            }
        }
        Collections.reverse(chain);
        var selected = OptionHistory.select("SPY",new BigDecimal("714.10"),chain);
        assertEquals(List.of(SYMBOL,"SPY261218C00716000","SPY261218C00718000","SPY261218C00720000",
                "SPY261218P00715000","SPY261218P00712000","SPY261218P00710000","SPY261218P00705000"),selected);
        assertTrue(selected.stream().allMatch(HistoryArchive::isOption));
        assertFalse(HistoryArchive.isOption("SPY"));
    }

    @Test void missingStrikesAreNotInvented() {
        assertEquals(List.of(SYMBOL),OptionHistory.select("SPY",BigDecimal.valueOf(715),List.of(SYMBOL)));
        assertTrue(OptionHistory.select("SPY",BigDecimal.ONE,List.of()).isEmpty());
    }

    @Test void nightlySyncUsesSessionOpenAndRequestsAllNativeFrames() throws Exception {
        var day = LocalDate.now(StockHistory.ET).minusDays(1);
        while (day.getDayOfWeek().getValue()>5) day = day.minusDays(1);
        var db = mock(HistoryArchive.class);
        var source = mock(StockHistory.class);
        var open = new BigDecimal("715.25");
        var price = new BigDecimal("2.50");
        var at = day.atTime(9,30).atZone(StockHistory.ET).toInstant();
        var chain = new ArrayList<String>();
        for (var side : OptionContract.Type.values())
            for (int k=712;k<=718;k++) chain.add(OptionContract.of("SPY",day,side,BigDecimal.valueOf(k),null).occSymbol());
        var expected = OptionHistory.select("SPY",open,chain);
        when(db.latest("SPY","M1")).thenReturn(day);
        when(db.read("SPY","M1",day,day)).thenReturn(List.of(
                new Candle("SPY",at,open,BigDecimal.valueOf(720),open,BigDecimal.valueOf(719),10)));
        when(source.nearestChain("SPY",day)).thenReturn(chain);
        Map<String,List<Candle>> batch=new HashMap<>();
        for (var occ : expected) batch.put(occ,List.of(new Candle(occ,at,price,price,price,price,10)));
        when(source.options(eq(expected),anyString())).thenReturn(batch);
        assertEquals(0,OptionHistory.sync(db,source,List.of("SPY")));
        verify(db).saveSelection("SPY",day,open,expected);
        for (var frame : ArchiveJob.FRAMES) verify(source).options(expected,frame);
        for (var occ : expected) {
            verify(db).save(occ,"M1",batch.get(occ));
            verify(db).save(occ,"M2",batch.get(occ));
            verify(db).save(occ,"M3",batch.get(occ));
        }
    }

    @Test void premarketOptionHistoryAndReplayUseOnlyTheExactOccContract() throws Exception {
        var db = mock(HistoryArchive.class);
        var price = new BigDecimal("1.75");
        var bars = List.of(8,10,16).stream().map(hour -> new Candle(SYMBOL,
                DAY.atTime(hour,5).atZone(StockHistory.ET).toInstant(),price,price,price,price,120L)).toList();
        when(db.read(SYMBOL,"M1",DAY,DAY)).thenReturn(bars);
        when(db.read(SYMBOL,"M1",DAY.minusDays(7),DAY)).thenReturn(bars);
        var viewer = new ArchiveViewer(db);
        String suffix = "/"+SYMBOL+"/M1/"+DAY+"/"+DAY+"/PRE";
        for (var path : List.of("/bars"+suffix,"/replay"+suffix+"/20/50/7/2")) {
            var response=(Map<?,?>)viewer.query(path);
            assertEquals("DocumentDB",response.get("source"));
            var rows=(List<?>)response.get("rows");
            assertEquals(1,rows.size());
            var row=(List<?>)rows.get(0);
            assertEquals("08:05",row.get(1));
            assertEquals("PRE",row.get(2));
            assertEquals("1.75",row.get(6));
        }
        verify(db).read(SYMBOL,"M1",DAY,DAY);
        verify(db).read(SYMBOL,"M1",DAY.minusDays(7),DAY);
        verifyNoMoreInteractions(db);
    }
}
