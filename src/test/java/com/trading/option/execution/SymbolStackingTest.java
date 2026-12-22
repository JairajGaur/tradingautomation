package com.trading.option.execution;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.broker.BrokerResponse;
import com.trading.option.OptionContract;
import com.trading.webull.WebullV3Client;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
/** Per-symbol stacking: limits, ledger rules, journal reload and the live Webull exposure checks. */
class SymbolStackingTest {
    @TempDir Path dir;
    private static final LocalDate DAY=LocalDate.of(2026,12,18);
    private static final String C719="SPY261218C00719000", C720="SPY261218C00720000", C721="SPY261218C00721000";
    private static final String P718="SPY261218P00718000";
    private final ObjectMapper json=new ObjectMapper();
    private static OptionEngine.Rules rules(String perSymbol,String positions) {
        var values=new HashMap<String,String>();
        values.put("symbols","SPY");
        values.put("max-positions",positions);
        if(perSymbol!=null) values.put("max-positions-per-symbol",perSymbol);
        return OptionEngine.Rules.from(values::get);
    }
    private static OptionBroker.Ticket ticket(String symbol) {
        return OptionBroker.Ticket.newTicket(new OptionPlan(symbol,new BigDecimal("1.00"),new BigDecimal("1.50"),new BigDecimal("0.80")));
    }
    private static String key(String symbol,String setup) { return symbol+"-"+setup+"-2026-12-18T15:00:00Z"; }
    private OptionLedger ledger(String perSymbol,String positions,String mode) throws Exception {
        var book=new OptionLedger(dir,DAY,json,new BigDecimal("10000"));
        book.state.mode=mode;
        book.state.configure(rules(perSymbol,positions),LocalTime.of(16,0));
        return book;
    }
    private static void filled(OptionLedger.Position p) { p.fill=p.active.plan().limit(); p.targetId="target"; inProfit(p); }
    private static void inProfit(OptionLedger.Position p) { p.markTime=1; p.mark=p.fill.add(new BigDecimal("0.10")); }

    @Test void perSymbolLimitDefaultsToOneAndIsCappedByMaxPositions() {
        assertEquals(1,rules(null,"3").limits().symbolLimit("SPY"));
        assertEquals(3,rules("SPY=3","3").limits().symbolLimit("SPY"));
        assertEquals(3,rules("spy=9","3").limits().symbolLimit("SPY"));      // max-positions takes precedence
        assertEquals(1,rules("SPY=3","3").limits().symbolLimit("QQQ"));
        assertEquals(new BigDecimal("0.10"),rules(null,"3").limits().addMinProfit);
        assertThrows(IllegalArgumentException.class,()->OptionEngine.Rules.from(Map.of("add-min-profit-pct","-1")::get));
        assertEquals(2,rules("SPY=3, QQQ=2","5").limits().call.symbolLimit("QQQ")); // global key, same on both sides
        for(var bad:List.of("SPY","SPY=0","SPY=x","SPY=2,SPY=3","SP Y=2","SPY=2;QQQ=3"))
            assertThrows(IllegalArgumentException.class,()->rules(bad,"3"),bad);
    }
    @Test void liveStackingNeedsAFilledFreshFirstPositionAndADifferentContract() throws Exception {
        try(var book=ledger("SPY=3","3","LIVE")) {
            var s=book.state;
            var base=s.reserve(ticket(C719),key(C719,"fresh"),100);
            assertFalse(s.canAdd(C720,key(C720,"reversal")));          // not filled yet
            filled(base);
            assertTrue(s.canAdd(C720,key(C720,"reversal")));
            assertTrue(s.canAdd(C720,key(C720,"continuation")));
            assertTrue(s.canAdd(C720,key(C720,"fresh")));
            assertTrue(s.canAdd(P718,key(P718,"reversal")));            // opposite side while the first is healthy
            assertFalse(s.canAdd(C719,key(C719,"reversal")));           // same contract
            assertFalse(s.canAdd(P718,key(P718,"wick")));                // only fresh, reversal or continuation
            var second=s.reserve(ticket(C720),key(C720,"reversal"),110);
            assertNotNull(second.parentGroup);
            assertFalse(s.canAdd(P718,key(P718,"reversal")));           // the last position is not filled yet
            filled(second);
            second.mark=second.fill;                                    // flat is not profit
            assertFalse(s.canAdd(P718,key(P718,"reversal")));
            second.mark=second.fill.subtract(new BigDecimal("0.05"));   // losing
            assertFalse(s.canAdd(P718,key(P718,"reversal")));
            second.mark=second.fill.add(new BigDecimal("0.09"));        // +9%, below the 10% default
            assertFalse(s.canAdd(P718,key(P718,"reversal")));
            inProfit(second);
            second.trendBroken=true;                                    // Supertrend break no longer continuing
            assertFalse(s.canAdd(P718,key(P718,"reversal")));
            second.trendBroken=false;
            second.markTime=0;                                          // stale mark
            assertFalse(s.canAdd(P718,key(P718,"reversal")));
            inProfit(second);
            assertTrue(s.canAdd(P718,key(P718,"reversal")));
            s.reserve(ticket(P718),key(P718,"continuation"),120);
            assertEquals(3,s.positions.size());
            assertFalse(s.canAdd(C721,key(C721,"fresh")));              // per-symbol (and total) limit reached
            base.flatten=true;                                          // first position is closing: no new adds
            assertFalse(s.canAdd(C721,key(C721,"fresh")));
            book.save();
        }
        try(var reopened=new OptionLedger(dir,DAY,json,new BigDecimal("10000"))) { // live add-ons reload
            assertEquals(3,reopened.state.positions.size());
            assertEquals(Set.of(C719,C720,P718),reopened.state.openSymbols());
        }
    }
    @Test void onlyAFreshFirstPositionCanStackAndTheDefaultKeepsOnePerSymbolInLive() throws Exception {
        try(var book=ledger("SPY=3","3","LIVE")) {
            var base=book.state.reserve(ticket(C719),key(C719,"reversal"),100);
            filled(base);
            assertFalse(book.state.canAdd(C720,key(C720,"fresh")));
        }
        try(var book=ledger(null,"3","LIVE")) {
            var base=book.state.reserve(ticket(C719),key(C719,"fresh"),100);
            filled(base);
            assertFalse(book.state.canAdd(C720,key(C720,"reversal")));   // legacy add-ons are paper-only
            assertThrows(java.nio.file.FileAlreadyExistsException.class,
                    ()->book.state.reserve(ticket(C720),key(C720,"reversal"),110));
        }
    }
    @Test void trendBreakLatchesOnlyOnCompletedBarsAfterTheFill() {
        var start=Instant.parse("2026-12-18T15:00:00Z");
        var bars=new ArrayList<com.trading.model.Candle>();
        for(int i=0;i<40;i++) { var p=BigDecimal.valueOf(100+i,2); bars.add(new com.trading.model.Candle(C719,start.plusSeconds(60L*i),p,p.add(new BigDecimal("0.01")),p.subtract(new BigDecimal("0.01")),p,100)); }
        var limits=OptionEngine.Rules.from(k->null).limits();
        var last=start.plusSeconds(60L*39);
        assertFalse(OptionEngine.trendBroken(bars,last,start.plusSeconds(60L*30).getEpochSecond(),limits)); // rising: intact
        for(int i=0;i<5;i++) { var p=new BigDecimal("0.80"); bars.add(new com.trading.model.Candle(C719,start.plusSeconds(60L*(40+i)),p,p,p,p,100)); }
        var later=start.plusSeconds(60L*44);
        assertTrue(OptionEngine.trendBroken(bars,later,start.plusSeconds(60L*30).getEpochSecond(),limits));   // collapse after the fill
        assertFalse(OptionEngine.trendBroken(bars,later,later.plusSeconds(60).getEpochSecond(),limits));      // no completed bar after the fill yet
        assertFalse(OptionEngine.trendBroken(bars,last,start.plusSeconds(60L*30).getEpochSecond(),limits),"bars after 'last' are ignored");
    }
    // ---- Live Webull adapter
    private static Map<String,Object> optionRow(String occ,String strikeKey,boolean holding) {
        var c=OptionContract.parse(occ);
        var leg=new LinkedHashMap<String,Object>(Map.of("symbol","SPY","option_type",c.type().name(),"option_expire_date",c.expiry().toString(),
                strikeKey,c.strike().toPlainString(),"option_contract_multiplier","100","instrument_type","OPTION"));
        var row=new LinkedHashMap<String,Object>(Map.of("symbol","SPY","option_strategy","SINGLE","legs",List.of(leg)));
        if(holding) { row.put("instrument_type","OPTION"); row.put("quantity","1"); }
        return row;
    }
    private BrokerResponse holdings(List<?> rows) { return new BrokerResponse(200,true,json.valueToTree(Map.of("holdings",rows)),""); }
    private BrokerResponse orders(List<?> rows) { return new BrokerResponse(200,true,json.valueToTree(Map.of("data",rows)),""); }
    @Test void liveAddonExposureAllowsOnlyTheEnginesOwnContracts() {
        var client=mock(WebullV3Client.class);
        var broker=new WebullOptionOrders(client,"test",()->Set.of(C719));
        var next=OptionContract.parse(C720);
        when(client.positions("test",100,null)).thenReturn(holdings(List.of(optionRow(C719,"option_exercise_price",true))));
        when(client.openOrders("test",100,null)).thenReturn(orders(List.of(optionRow(C719,"strike_price",false),Map.of("symbol",C719))));
        assertDoesNotThrow(()->broker.checkAddonExposure(next,Set.of(C719)));
        assertThrows(IllegalStateException.class,()->broker.checkExposure(next));          // whole-symbol check still blocks
        assertThrows(IllegalStateException.class,()->broker.checkAddonExposure(OptionContract.parse(C719),Set.of(C719)));
        // Unknown contract, shares, the new contract itself, or an unreadable row all block.
        for(var unsafe:List.<List<?>>of(List.of(optionRow(C721,"option_exercise_price",true)),
                List.of(Map.of("symbol","SPY","instrument_type","EQUITY","quantity","10")),
                List.of(optionRow(C720,"option_exercise_price",true)),
                List.of(Map.of("symbol","SPY","instrument_type","OPTION")))) {
            when(client.positions("test",100,null)).thenReturn(holdings(unsafe));
            assertThrows(IllegalStateException.class,()->broker.checkAddonExposure(next,Set.of(C719)),unsafe.toString());
        }
        when(client.positions("test",100,null)).thenReturn(holdings(List.of()));
        for(var unsafe:List.<List<?>>of(List.of(Map.of("symbol",C720)),List.of(Map.of("symbol","SPY")),
                List.of(optionRow(C721,"strike_price",false)))) {
            when(client.openOrders("test",100,null)).thenReturn(orders(unsafe));
            assertThrows(IllegalStateException.class,()->broker.checkAddonExposure(next,Set.of(C719)),unsafe.toString());
        }
        verify(client,never()).post(any(),any(),any());
    }
    @Test void liveHoldingsReconcileEachEngineContractSeparately() {
        var client=mock(WebullV3Client.class);
        var rows=List.of(optionRow(C719,"option_exercise_price",true),optionRow(C720,"option_exercise_price",true));
        when(client.positions("test",100,null)).thenReturn(holdings(rows));
        var stacked=new WebullOptionOrders(client,"test",()->Set.of(C719,C720));
        assertEquals(1,stacked.held(ticket(C719)));
        assertEquals(1,stacked.held(ticket(C720)));
        assertEquals(0,stacked.held(ticket(C721)) ,"a contract the engine holds is skipped, not mistaken for another");
        // An unknown second contract still fails, and one known contract keeps today's strict behavior.
        when(client.positions("test",100,null)).thenReturn(holdings(List.of(optionRow(C719,"option_exercise_price",true),
                optionRow(C721,"option_exercise_price",true))));
        assertThrows(IllegalStateException.class,()->stacked.held(ticket(C719)));
        assertThrows(IllegalStateException.class,()->new WebullOptionOrders(client,"test",()->Set.of(C719)).held(ticket(C719)));
    }
}
