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
        // Two in-the-money strikes inside ATM (712, 710 for CALLs; 716, 718 for PUTs), then ATM and three OTM.
        assertEquals(List.of("SPY261218C00710000","SPY261218C00712000",SYMBOL,"SPY261218C00716000","SPY261218C00718000","SPY261218C00720000",
                "SPY261218P00718000","SPY261218P00716000","SPY261218P00715000","SPY261218P00712000","SPY261218P00710000","SPY261218P00705000"),selected);
        assertTrue(selected.stream().allMatch(HistoryArchive::isOption));
        assertFalse(HistoryArchive.isOption("SPY"));
    }

    @Test void replayWidensBothSidesAsAtmMovesAndOnlyAddsMissingMinutes() {
        var at=DAY.atTime(9,30).atZone(StockHistory.ET).toInstant();
        var first=new Candle("SPY",at,BigDecimal.valueOf(715),BigDecimal.valueOf(715),BigDecimal.valueOf(715),BigDecimal.valueOf(715),10);
        var next=new Candle("SPY",at.plusSeconds(60),BigDecimal.valueOf(716),BigDecimal.valueOf(716),BigDecimal.valueOf(716),BigDecimal.valueOf(716),10);
        var chain=new ArrayList<String>();
        for(var side:OptionContract.Type.values()) for(int i=700;i<=730;i++)
            chain.add(OptionContract.of("SPY",DAY,side,BigDecimal.valueOf(i),null).occSymbol());
        var selected=ReplayHistory.ladder("SPY",DAY,chain,List.of(first,next),10);
        assertEquals(28,selected.size());   // 24 ATM/OTM plus two ITM strikes per side
        assertTrue(selected.containsAll(List.of("SPY261218C00726000","SPY261218P00705000",
                "SPY261218C00713000","SPY261218P00718000")));
        assertEquals(List.of(next),ReplayHistory.missing("SPY",DAY,DAY,List.of(first),List.of(first,next,next)));
        assertTrue(ReplayHistory.missing("QQQ",DAY,DAY,List.of(),List.of(first)).isEmpty());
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
