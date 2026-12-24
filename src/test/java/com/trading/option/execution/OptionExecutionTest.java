package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.broker.BrokerResponse;
import com.trading.broker.model.AccountBalance;
import com.trading.config.AppProperties;
import com.trading.model.Candle;
import com.trading.option.*;
import com.trading.service.*;
import com.trading.webull.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.stream.IntStream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OptionExecutionTest {
    private final ObjectMapper json = new ObjectMapper();
    private static final LocalDate DAY = LocalDate.of(2026,12,18);
    private static final String CALL = "SPY261218C00719000";
    private static final BigDecimal ONE = BigDecimal.ONE;
    private final WebullV3Client client = mock(WebullV3Client.class);
    private final WebullApiProperties api = mock(WebullApiProperties.class,RETURNS_DEEP_STUBS);
    private final AppProperties app = mock(AppProperties.class,RETURNS_DEEP_STUBS);
    private final RiskManager risk = mock(RiskManager.class);
    private final MarketHoursGuard hours = mock(MarketHoursGuard.class);
    private final OptionContractService contracts = mock(OptionContractService.class);
    private final MarketDataService market = mock(MarketDataService.class);
    private final OptionBarDataManager bars = mock(OptionBarDataManager.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-18T18:00:10Z"),ZoneOffset.UTC);
    @TempDir Path dir;

    private OptionExecution.Settings settings(OptionExecution.Routing mode) {
        return new OptionExecution.Settings(mode,"x".repeat(40),LocalTime.of(16,0),false,false,dir);
    }

    private OptionExecution service(OptionExecution.Routing mode) {
        return new OptionExecution(settings(mode),api,app,client,contracts,market,bars,hours,risk,json,clock);
    }

    static OptionPlan plan() {
        return OptionPlan.create(OptionPlan.contract(CALL,DAY),ONE,new BigDecimal("0.80"),
                BigDecimal.valueOf(718),BigDecimal.valueOf(717),false,List.of(CALL));
    }

    @Test void livePauseBlocksEntriesWithoutLiquidating() throws Exception {
        sandbox();
        when(app.isLiveMode()).thenReturn(true);
        when(api.resolvedApiHost()).thenReturn("api.webull.com");
        var mode=OptionExecution.Routing.LIVE;
        var folder=OptionExecution.journalDirectory(dir,mode,"test");
        Files.createDirectories(folder);
        Files.createFile(OptionExecution.pauseFile(folder));
        var settings=new OptionExecution.Settings(mode,"x".repeat(40),LocalTime.of(16,0),true,true,dir);
        var service=new OptionExecution(settings,api,app,client,contracts,market,bars,hours,risk,json,clock);
        service.configure(new OptionAutomation(true,true,true,true,true,true));
        assertThrows(IllegalStateException.class,()->service.submit(CALL,ONE));
        service.poll();
        assertTrue(service.summary().halted());
        assertFalse(service.stopped());
        verify(client,never()).post(any(),any(),any());
        verifyNoInteractions(bars);
        var state=new OptionLedger.State();
        state.entriesPaused=true;
        assertTrue(state.cancelPending(DAY,clock.instant()));
        assertFalse(state.drawdownHalt);
    }

    @Test void bracketHasDistinctSingleLegIdsAndNoEquityFallback() {
        var ticket = WebullOptionOrders.Ticket.newTicket(plan());
        var orders = WebullOptionOrders.bracket(ticket);
        assertEquals(3,orders.stream().map(o -> o.get("client_order_id")).distinct().count());
        assertEquals(List.of("MASTER","STOP_PROFIT","STOP_LOSS"),orders.stream().map(o->o.get("combo_type")).toList());
        assertEquals("BUY_TO_OPEN",orders.get(0).get("position_intent"));
        assertEquals("SELL_TO_CLOSE",orders.get(1).get("position_intent"));
        assertEquals("SELL_TO_CLOSE",orders.get(2).get("position_intent"));
        assertEquals("1.50",orders.get(1).get("limit_price"));
        assertEquals("0.76",orders.get(2).get("stop_price"));
        for (var o : orders) {
            assertEquals("OPTION",o.get("instrument_type"));
            assertEquals("SINGLE",o.get("option_strategy"));
            assertEquals("1",o.get("quantity"));
            assertEquals("CALL",json.valueToTree(o).at("/legs/0/option_type").asText());
        }
        for (var o : WebullOptionOrders.bracket(WebullOptionOrders.Ticket.newTicket(plan(),3))) {
            assertEquals("3",o.get("quantity"));
            assertEquals("3",json.valueToTree(o).at("/legs/0/quantity").asText());
        }
    }

    @Test void validatesPutDirectionDistanceExpiryAndPrice() {
        var put = OptionPlan.contract("QQQ261218P00664000",DAY);
        BigDecimal spot = BigDecimal.valueOf(666);
        assertEquals("1.52",OptionPlan.create(put,new BigDecimal("1.01"),new BigDecimal("0.7"),
                spot,spot.add(ONE),false,List.of("QQQ261218P00664000","QQQ261218P00665000","QQQ261218P00666000","QQQ261218P00667000")).target().toPlainString());
        assertThrows(IllegalArgumentException.class,()->OptionPlan.contract("QQQ261217P00664000",DAY));
        assertThrows(IllegalArgumentException.class,()->OptionPlan.contract("AMD261218P00664000",DAY));
        assertThrows(IllegalArgumentException.class,()->OptionPlan.create(put,ONE,ONE,spot,spot,false,List.of("QQQ261218P00664000","QQQ261218P00665000","QQQ261218P00666000","QQQ261218P00667000")));
        assertThrows(IllegalArgumentException.class,()->OptionPlan.create(put,ONE,ONE,spot.add(ONE),spot.add(BigDecimal.TEN),false,List.of("QQQ261218P00664000","QQQ261218P00665000","QQQ261218P00666000","QQQ261218P00667000")));
        assertThrows(IllegalArgumentException.class,()->OptionPlan.create(put,BigDecimal.TEN,ONE,spot,spot.add(ONE),false,List.of("QQQ261218P00664000","QQQ261218P00665000","QQQ261218P00666000","QQQ261218P00667000")));
    }

    @Test void rejectsUnauthenticatedAndRemoteCalls() throws Exception {
        var c = new OptionExecutionController(settings(OptionExecution.Routing.PREVIEW),api,app,client,contracts,market,bars,hours,risk,json);
        var request = new MockHttpServletRequest();
        assertThrows(ResponseStatusException.class,()->c.authorize(request));
        request.addHeader("Authorization","Bearer "+"x".repeat(40));
        c.authorize(request);
        request.setRemoteAddr("192.0.2.10");
        assertThrows(ResponseStatusException.class,()->c.authorize(request));
        verifyNoInteractions(client);
    }

    @Test void previewModeAndWrongHostsCannotRoute() {
        when(api.resolvedApiHost()).thenReturn("api.webull.com");
        for (var mode : OptionExecution.Routing.values())
            assertThrows(IllegalStateException.class,()->service(mode).submit(CALL,ONE));
        verifyNoInteractions(client);
    }

    private void sandbox() {
        when(market.fetchHistoricalBars(anyString(),eq(600),eq("M15"),eq("PRE,RTH,ATH")))
                .thenAnswer(inv->TestPaperEngine.quarters(inv.getArgument(0,String.class),clock,1));
        when(api.resolvedApiHost()).thenReturn("api.sandbox.webull.com");
        when(api.api().accountId()).thenReturn("test");
        when(client.resolveAccountId()).thenReturn("test");
        when(hours.isRegularHours(any())).thenReturn(true);
        when(contracts.listedSymbols(anyString(),eq(DAY))).thenAnswer(inv->List.of(inv.getArgument(0,String.class)+CALL.substring(3)));
        when(contracts.resolveExpiry("SPY",DAY)).thenReturn(DAY);
        var empty = new BrokerResponse(200,true,json.createArrayNode(),"");
        when(client.positions("test",100,null)).thenReturn(empty);
        when(client.openOrders("test",100,null)).thenReturn(empty);
        when(client.fetchBalance("test")).thenReturn(new AccountBalance(BigDecimal.TEN,BigDecimal.valueOf(1000),true));
        when(risk.canAfford(any(),eq(100),any())).thenReturn(true);
        when(market.fetchHistoricalBars("SPY",1200,"M1","PRE,RTH,ATH")).thenReturn(series("SPY",600,71800));
        when(bars.getBars(CALL,"M1",1200)).thenReturn(series(CALL,75,95));
    }

    private List<Candle> series(String name,int n,int cents) {
        return IntStream.range(n==600?-60:0,n).mapToObj(i -> {
            BigDecimal price = BigDecimal.valueOf(n==600?OptionPortfolioTest.stockPrice(i-n,cents,1):cents-n+1+i,2);
            return new Candle(name,clock.instant().minusSeconds(10L+60L*(n-i+(n-i>270?1050:0))),price,price,price,price,50);
        }).toList();
    }

    @Test void noLiveConfirmationEvenWhenEquityEngineIsOn() {
        sandbox();
        when(app.isLiveMode()).thenReturn(true);
        when(api.resolvedApiHost()).thenReturn("api.webull.com");
        when(app.engine().tradingEnabled()).thenReturn(true);
        assertThrows(IllegalStateException.class,()->service(OptionExecution.Routing.LIVE).submit(CALL,ONE));
        verify(client,never()).post(any(),any(),any());
    }

    @Test void haltedOrStaleCannotPost() {
        sandbox();
        var s = service(OptionExecution.Routing.SANDBOX);
        when(risk.isTradingHalted()).thenReturn(true,false);
        assertThrows(IllegalStateException.class,()->s.submit(CALL,ONE));
        when(bars.getBars(CALL,"M1",1200)).thenReturn(List.of());
        assertThrows(IllegalStateException.class,()->s.submit(CALL,ONE));
        verify(client,never()).post(any(),any(),any());
    }

    @Test void rejectsExistingExposureAndInsufficientFunds() {
        sandbox();
        var order = new BrokerResponse(200,true,json.valueToTree(List.of(Map.of("symbol",CALL))),"");
        when(client.openOrders("test",100,null)).thenReturn(order);
        var s = service(OptionExecution.Routing.SANDBOX);
        assertThrows(IllegalStateException.class,()->s.submit(CALL,ONE));
        verify(client).openOrders("test",100,null);
        when(risk.canAfford(any(),eq(100),any())).thenReturn(false);
        assertThrows(IllegalStateException.class,()->s.submit(CALL,ONE));
        verify(client,never()).post(any(),any(),any());
    }

    @Test void liveOpenOrdersDataEnvelopeIsCheckedBeforePlacing() throws Exception {
        sandbox();
        var broker=new WebullOptionOrders(client,"test");
        var c=OptionContract.parse(CALL);
        for (String unsafe : List.of(
                "{\"data\":[{\"symbol\":\"SPY\"}]}",
                "{\"data\":[{\"symbol\":\""+CALL+"\"}]}",
                "{\"data\":[{}]}", "{\"data\":null}", "{\"data\":{}}",
                "{\"data\":[],\"orders\":[]}", "{\"data\":[],\"has_more\":true}",
                "{\"data\":[],\"pagination_key\":\"more\"}",
                "{\"data\":[],\"error_code\":\"DENIED\"}")) {
            when(client.openOrders("test",100,null)).thenReturn(new BrokerResponse(200,true,json.readTree(unsafe),""));
            assertThrows(IllegalStateException.class,()->broker.checkExposure(c));
        }
        when(client.openOrders("test",100,null)).thenReturn(
                new BrokerResponse(200,true,json.readTree("{\"data\":[]}"),""));
        assertDoesNotThrow(()->broker.checkExposure(c));
        verify(client,never()).post(any(),any(),any());
    }

    @Test void acknowledgementIsNotAFill() throws Exception {
        sandbox();
        when(client.post(any(),any(),any())).thenReturn(new BrokerResponse(200,true,json.createObjectNode(),""));
        var s = service(OptionExecution.Routing.SANDBOX);
        var ticket = s.submit(CALL,ONE);
        assertEquals(CALL,ticket.plan().symbol());
        verify(client).post("/trading/orders/place",null,Map.of("account_id","test",
                "client_combo_order_id",ticket.group(),"new_orders",WebullOptionOrders.bracket(ticket)));
        when(client.get(any(),any())).thenReturn(detail(ticket,ticket.plan().stop().toPlainString(),"tp"));
        assertEquals("tp",service(OptionExecution.Routing.SANDBOX).status(CALL).orders().target().id());
        assertThrows(IllegalStateException.class,()->s.tighten(CALL));
    }

    @Test void transportFailureDoesNotAllowResubmissionAfterRestart() {
        sandbox();
        when(client.post(any(),any(),any())).thenReturn(new BrokerResponse(-1,false,null,"timeout"));
        assertThrows(IllegalStateException.class,()->service(OptionExecution.Routing.SANDBOX).submit(CALL,ONE));
        assertThrows(FileAlreadyExistsException.class,()->service(OptionExecution.Routing.SANDBOX).submit(CALL,ONE));
        verify(client,times(1)).post(eq("/trading/orders/place"),isNull(),any());
    }

    private BrokerResponse detail(WebullOptionOrders.Ticket t,String stop,String targetId) {
        List<Map<String,Object>> orders = WebullOptionOrders.bracket(t);
        for (var o : orders) {
            boolean buy = o.get("side").equals("BUY");
            o.put("order_id",o.get("combo_type").equals("STOP_PROFIT") ? targetId : o.get("client_order_id"));
            o.put("status",buy?"FILLED":"WORKING");
            o.put("filled_quantity",buy?"1":"0");
        }
        orders.get(2).put("stop_price",stop);
        var data=json.valueToTree(Map.of("orders",orders,"client_combo_order_id",t.group()));
        ((com.fasterxml.jackson.databind.node.ObjectNode)data.at("/orders/2/legs/0")).put("id","stop-leg");
        return new BrokerResponse(200,true,data,"");
    }

    @Test void changedOrCancelledTargetBlocksStopWrite() {
        var t=WebullOptionOrders.Ticket.newTicket(plan());
        var broker=new WebullOptionOrders(client,"test");
        var next=new BigDecimal("0.85");
        when(client.get(any(),any())).thenReturn(detail(t,"0.76","different"));
        assertThrows(IllegalStateException.class,()->broker.tighten(t,next,"target"));
        var cancelled=detail(t,"0.76","target");
        ((com.fasterxml.jackson.databind.node.ObjectNode)cancelled.body().at("/orders/1")).put("status","CANCELLED");
        when(client.get(any(),any())).thenReturn(cancelled);
        assertThrows(IllegalStateException.class,()->broker.tighten(t,next,"target"));
        verify(client,never()).post(any(),any(),any());
    }

    private BrokerResponse liveDetail(OptionBroker.Ticket t,int i,String group,String strike) {
        var o=WebullOptionOrders.bracket(t).get(i);
        var role=o.remove("combo_type");
        o.put("total_quantity",o.remove("quantity"));
        o.put("filled_quantity",i==0?"1":"0");
        if(i==0) o.put("filled_price","1.00");
        o.put("order_id","broker"+i);
        o.put("status",i==0?"FILLED":"SUBMITTED");
        var node=json.valueToTree(o);
        ((com.fasterxml.jackson.databind.node.ObjectNode)node.at("/legs/0")).put("strike_price",strike);
        return new BrokerResponse(200,true,json.valueToTree(Map.of("combo_type",role,"combo_order_id",group,
                "client_order_id",o.get("client_order_id"),"orders",List.of(node))),"");
    }

    @Test void brokerAssignedGroupAndNestedPositionMustMatchContract() {
        var t=OptionBroker.Ticket.newTicket(plan());
        var broker=new WebullOptionOrders(client,"test");
        when(client.get(any(),any())).thenReturn(liveDetail(t,0,"group","719.00"),
                liveDetail(t,1,"group","719.00"),liveDetail(t,2,"group","719.00"),
                liveDetail(t,1,"other","719.00"),liveDetail(t,2,"group","720.00"));
        var snap=broker.snapshot(t);
        broker.check(t,snap);
        assertTrue(snap.entry().complete());
        assertTrue(snap.target().working() && snap.stop().working());
        assertThrows(IllegalStateException.class,()->broker.read(t,t.target()));
        assertThrows(IllegalStateException.class,()->broker.read(t,t.stop()));
        for (String strike:List.of("719","720")) {
            var leg=Map.of("symbol","SPY","option_type","CALL","option_expire_date",DAY.toString(),
                    "option_exercise_price",strike,"option_contract_multiplier","100","instrument_type","OPTION");
            var holding=Map.of("symbol","SPY","option_strategy","SINGLE","instrument_type","OPTION",
                    "quantity","1","legs",List.of(leg));
            when(client.positions("test",100,null)).thenReturn(new BrokerResponse(200,true,json.valueToTree(List.of(holding)),""));
            if ("719".equals(strike)) assertEquals(1,broker.held(t));
            else assertThrows(IllegalStateException.class,()->broker.held(t));
        }
        verify(client,never()).post(any(),any(),any());
    }

    @Test void missingBrokerLegNeverWrites() {
        var t=OptionBroker.Ticket.newTicket(plan());
        var before=detail(t,"0.76","target");
        ((com.fasterxml.jackson.databind.node.ObjectNode)before.body().at("/orders/2/legs/0")).remove("id");
        when(client.get(any(),any())).thenReturn(before);
        assertThrows(IllegalStateException.class,()->new WebullOptionOrders(client,"test")
                .tighten(t,new BigDecimal("0.85"),"target"));
        verify(client,never()).post(any(),any(),any());
    }

    @Test void delayedStopConfirmationIsReadOnlyAfterOneReplacement() {
        var t=OptionBroker.Ticket.newTicket(plan());
        var before=detail(t,"0.76","target");
        when(client.get(any(),any())).thenReturn(before,before,before,before,before,before,detail(t,"0.85","target"));
        when(client.post(any(),any(),any())).thenReturn(before);
        var result=new WebullOptionOrders(client,"test").tighten(t,new BigDecimal("0.85"),"target");
        assertEquals(new BigDecimal("0.85"),result.stop().price());
        verify(client,times(1)).post(any(),any(),any());
    }

    @Test void manualSubmissionCannotCrossZeroDayCutoff() {
        sandbox();
        var at=Clock.fixed(Instant.parse("2026-12-18T19:30:00Z"),ZoneOffset.UTC);
        var s=new OptionExecution(settings(OptionExecution.Routing.SANDBOX),api,app,client,contracts,market,bars,hours,risk,json,at);
        assertThrows(IllegalArgumentException.class,()->s.submit(CALL,ONE));
        verify(client,never()).post(any(),any(),any());
    }

    @Test void onlyRaisesStopAndConfirmsTarget() {
        var t=WebullOptionOrders.Ticket.newTicket(plan());
        var broker=new WebullOptionOrders(client,"test");
        var before=detail(t,"0.76","target");
        when(client.get(any(),any())).thenReturn(before);
        assertThrows(IllegalArgumentException.class,()->broker.tighten(t,new BigDecimal("0.75"),"target"));
        assertThrows(IllegalStateException.class,()->broker.cancelPending(t));
        verify(client,never()).post(any(),any(),any());
        when(client.get(any(),any())).thenReturn(before,before,before,detail(t,"0.85","target"));
        when(client.post(any(),any(),any())).thenReturn(before);
        assertEquals("target",broker.tighten(t,new BigDecimal("0.85"),"target").target().id());
        verify(client).post("/trading/orders/replace",null,Map.of("account_id","test","modify_orders",
                List.of(Map.of("client_order_id",t.stop(),"quantity","1","stop_price","0.85",
                        "legs",List.of(Map.of("id","stop-leg","quantity","1"))))));
        when(client.get(any(),any())).thenReturn(before,before,before,detail(t,"0.85","different"));
        assertThrows(IllegalStateException.class,()->broker.tighten(t,new BigDecimal("0.85"),"target"));
    }

    @Test void automationIsOffAndKillSurvivesRestart() throws Exception {
        var s=service(OptionExecution.Routing.SANDBOX);
        s.poll();
        verifyNoInteractions(client);
        sandbox();
        s.halt();
        assertTrue(service(OptionExecution.Routing.SANDBOX).summary().halted());
        assertThrows(IllegalStateException.class,()->s.submit(CALL,ONE));
        verify(client,never()).post(any(),any(),any());
    }

    @Test void independentLiveEntryRequiresSeparateGatesAndEquityOff() {
        sandbox();
        when(app.isLiveMode()).thenReturn(true);
        when(app.engine().tradingEnabled()).thenReturn(true);
        when(api.resolvedApiHost()).thenReturn("api.webull.com");
        var settings=new OptionExecution.Settings(OptionExecution.Routing.LIVE,"x".repeat(40),
                LocalTime.of(16,0),true,true,dir);
        var s=new OptionExecution(settings,api,app,client,contracts,market,bars,hours,risk,json,clock);
        s.configure(new OptionAutomation(true,true,true,true,true,true));
        assertThrows(IllegalStateException.class,()->s.submit(CALL,ONE));
        when(app.engine().tradingEnabled()).thenReturn(false);
        s.configure(new OptionAutomation(true,true,true,true,true,false));
        assertThrows(IllegalStateException.class,()->s.submit(CALL,ONE));
        verify(client,never()).post(any(),any(),any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints={13,16})
    void startLiquidationAtCutoff(int close) throws Exception {
        sandbox();
        var settings=new OptionExecution.Settings(OptionExecution.Routing.SANDBOX,"x".repeat(40),
                LocalTime.of(close,0),false,true,dir);
        var ticket=WebullOptionOrders.Ticket.newTicket(plan());
        var folder=dir.resolve(UUID.nameUUIDFromBytes("SANDBOX|test".getBytes()).toString());
        var cutoff=DAY.atTime(close-1,50).atZone(ZoneId.of("America/New_York")).toInstant();
        try(var book=new OptionLedger(folder,DAY,json)) {
            book.state.reserve(ticket,"test",cutoff.minusSeconds(40).getEpochSecond());
            book.save();
        }
        when(client.get(any(),any())).thenReturn(detail(ticket,"0.76","tp"));
        when(client.positions("test",100,null)).thenReturn(new BrokerResponse(200,true,
                json.valueToTree(List.of(Map.of("symbol",CALL,"quantity","1"))),""));
        when(client.post(any(),any(),any())).thenReturn(new BrokerResponse(200,true,json.createObjectNode(),""));
        for(int offset:new int[]{-1,0}) {
            var s=new OptionExecution(settings,api,app,client,contracts,market,bars,hours,risk,json,
                    Clock.fixed(cutoff.plusSeconds(offset),ZoneOffset.UTC));
            s.configure(new OptionAutomation(true,false,false,true,false,false));
            s.poll();
            assertEquals(offset==0,s.summary().flattening());
            if(offset<0) verify(client,never()).post(any(),any(),any());
        }
        verify(client).post("/trading/orders/cancel",null,Map.of("account_id","test","client_order_id",ticket.target()));
    }

    @Test void closingOrderIsSingleSellToClose() {
        var broker=new WebullOptionOrders(client,"test");
        var ticket=WebullOptionOrders.Ticket.newTicket(plan());
        when(client.post(any(),any(),any())).thenReturn(new BrokerResponse(200,true,json.createObjectNode(),""));
        broker.closeLong(ticket,"exit");
        var captor=org.mockito.ArgumentCaptor.forClass(Object.class);
        verify(client).post(eq("/trading/orders/place"),isNull(),captor.capture());
        var orders=json.valueToTree(captor.getValue()).path("new_orders");
        assertEquals(1,orders.size());
        assertEquals("SELL_TO_CLOSE",orders.get(0).path("position_intent").asText());
        assertEquals("SELL",orders.at("/0/legs/0/side").asText());
        assertFalse(orders.get(0).has("limit_price"));
    }

    @Test void emaLimitIsStrictlyAboveAndNeverChases() {
        assertEquals(new BigDecimal("1.01"),OptionSignals.entryLimit(ONE,new BigDecimal("1.25")));
        assertEquals(new BigDecimal("1.01"),OptionSignals.entryLimit(new BigDecimal("1.009"),new BigDecimal("1.10")));
        assertNull(OptionSignals.entryLimit(ONE,new BigDecimal("1.005")));
    }

    @Test void paperPricingRequiresExplicitOptIn() throws Exception {
        assertFalse(new TestPaperEngine(clock,dir).ema20Entry);
        Files.createFile(dir.resolve("EMA20_ENTRY"));
        assertTrue(new TestPaperEngine(clock,dir).ema20Entry);
    }

    @Test void onlyUniqueAccountMatchedExternalFillCanSettle() {
        var t=OptionBroker.Ticket.newTicket(plan());
        var broker=new WebullOptionOrders(client,"test");
        var rows=json.createArrayNode();
        var buy=rows.addObject().put("account_id","test").put("symbol",CALL).put("status","FILLED")
                .put("instrument_type","OPTION").put("quantity",1).put("filled_quantity",1)
                .put("order_id","buy").put("client_order_id",t.entry()).put("side","BUY")
                .put("avg_fill_price","1.00").put("filled_time",1800000000L);
        var sell=buy.deepCopy().put("side","SELL").put("order_id","manual").put("client_order_id","elsewhere")
                .put("avg_fill_price","1.35").put("filled_time",1800000040L);
        rows.add(sell);
        when(client.orderHistory("test",100,null)).thenReturn(new BrokerResponse(200,true,rows,""));
        var entry=new OptionBroker.Detail("buy","FILLED",ONE,ONE,"MASTER",ONE);
        var dead=new OptionBroker.Detail("owned","CANCELLED",ONE,BigDecimal.ZERO,"STOP_LOSS",null);
        var bracket=new OptionBroker.Snapshot(entry,dead,dead);
        java.util.function.Supplier<OptionBroker.ExternalFill> read=()->broker.externalFill(t,entry,bracket,1799999999L,1800000050L);
        assertEquals("manual",read.get().exitOrder());
        sell.put("account_id","other");
        assertThrows(IllegalStateException.class,read::get);
        sell.put("account_id","test").put("client_order_id",t.stop());
        assertThrows(IllegalStateException.class,read::get);
        sell.put("client_order_id","elsewhere").put("quantity",2);
        assertThrows(IllegalStateException.class,read::get);
        sell.put("quantity",1);
        rows.add(sell.deepCopy());
        assertThrows(IllegalStateException.class,read::get);
        verify(client,never()).post(any(),any(),any());
    }

    @Test void sandboxContinuationStockGateBlocksBeforeAnyBrokerOrder() throws Exception {
        sandbox();
        var service=service(OptionExecution.Routing.SANDBOX);
        service.rules=OptionEngine.Rules.from(Map.of("symbols","SPY","call-setups","continuation,reversal,fresh",
                "call-continuation-stock-gate","true","call-continuation-min-stock-adx","0")::get);
        var broker=mock(OptionBroker.class);
        try(var book=new OptionLedger(dir.resolve("continuation-test"),DAY,json)) {
            book.state.mode="SANDBOX";
            var fail=assertThrows(IllegalArgumentException.class,()->service.enter(broker,book,CALL,ONE,
                    CALL+"-continuation-"+service.lastBar().minusSeconds(360),service.lastBar()));
            assertTrue(fail.getMessage().startsWith("Continuation"),fail.getMessage());
            assertTrue(book.state.positions.isEmpty());
        }
        verifyNoInteractions(broker);
        verify(client,never()).post(any(),any(),any());
    }

    @Test void sandboxOrbAndOptionReversalEnforceOpeningRangeAndRetainOneBracket() throws Exception {
        sandbox();
        var stock=new ArrayList<>(series("SPY",600,71800));
        var b=stock.get(659);
        stock.set(659,new Candle("SPY",b.timestamp(),BigDecimal.valueOf(717),b.high(),
                BigDecimal.valueOf(717),BigDecimal.valueOf(717),100));
        when(market.fetchHistoricalBars("SPY",1200,"M1","PRE,RTH,ATH")).thenReturn(stock);
        var cfg=new OptionExecution.Settings(OptionExecution.Routing.SANDBOX,"x".repeat(40),
                LocalTime.of(16,0),false,true,dir);
        var svc=new OptionExecution(cfg,api,app,client,contracts,market,bars,hours,risk,json,clock);
        svc.rules=OptionEngine.Rules.from(Map.of("symbols","SPY","call-setups","reversal","call-orb-gate","true")::get);
        svc.configure(new OptionAutomation(true,true,true,true,false,false));
        assertThrows(IllegalArgumentException.class,()->svc.preview(CALL,ONE));
        stock.set(659,new Candle("SPY",b.timestamp(),BigDecimal.valueOf(717),b.high(),
                BigDecimal.valueOf(717),b.close(),100));
        var candles=IntStream.range(0,75).mapToObj(i -> {
            var v=BigDecimal.valueOf(i==74?100:i==73?90:80,2);
            return new Candle(CALL,clock.instant().minusSeconds(10L+60L*(75-i)),v,v,v,v,i==74?200:10);
        }).toList();
        when(bars.getBars(CALL,"M1",1200)).thenReturn(candles);
        when(client.post(any(),any(),any())).thenReturn(new BrokerResponse(200,true,json.createObjectNode(),""));
        svc.poll();
        assertEquals(CALL,svc.summary().active());
        verify(client,times(1)).post(eq("/trading/orders/place"),isNull(),any());
    }

    @Test void closedBarReversalCreatesOnlyOneMockBracket() throws Exception {
        sandbox();
        var candles=IntStream.range(0,75).mapToObj(i -> {
            var v=BigDecimal.valueOf(i==74?100:i==73?90:80,2);
            return new Candle(CALL,clock.instant().minusSeconds(10L+60L*(75-i)),v,v,v,v,i==74?200:10);
        }).toList();
        assertEquals(0,ONE.compareTo(OptionSignals.evaluate(CALL,candles,null,false).premium()));
        // The EMA price here is below Supertrend, so only the opt-in rule skips this entry.
        assertNull(OptionSignals.evaluate(CALL,candles,null,true));
        assertTrue(OptionSignals.evaluate(CALL,candles,null,false).key().contains("reversal"));
        assertNull(OptionSignals.evaluate(CALL,candles.subList(0,74),null,false));
        when(bars.getBars(anyString(),eq("M1"),eq(1200))).thenReturn(List.of());
        when(bars.getBars(CALL,"M1",1200)).thenReturn(candles);
        when(client.post(any(),any(),any())).thenReturn(new BrokerResponse(200,true,json.createObjectNode(),""));
        var settings=new OptionExecution.Settings(OptionExecution.Routing.SANDBOX,"x".repeat(40),
                LocalTime.of(16,0),false,true,dir);
        var s=new OptionExecution(settings,api,app,client,contracts,market,bars,hours,risk,json,clock);
        s.configure(new OptionAutomation(true,true,true,true,false,false));
        s.poll();
        assertEquals(CALL,s.summary().active());
        verify(client,times(1)).post(eq("/trading/orders/place"),isNull(),any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value=OptionExecution.Routing.class,names={"SANDBOX","LIVE"})
    void sharedLiveAndSandboxCapacityWithMockWebull(OptionExecution.Routing mode) throws Exception {
        sandbox();
        if(mode==OptionExecution.Routing.LIVE) {
            when(app.isLiveMode()).thenReturn(true);
            when(api.resolvedApiHost()).thenReturn("api.webull.com");
            when(app.engine().tradingEnabled()).thenReturn(false);
        }
        when(bars.getBars(anyString(),eq("M1"),eq(1200))).thenReturn(List.of());
        for(String root:OptionPlan.roots(false)) {
            when(contracts.resolveExpiry(root,DAY)).thenReturn(DAY);
            when(market.fetchHistoricalBars(root,1200,"M1","PRE,RTH,ATH")).thenReturn(series(root,600,71800));
            String occ=root+CALL.substring(3);
            var series=IntStream.range(0,75).mapToObj(i->{
                var price=BigDecimal.valueOf(i==74?410:i==73?405:400,3);
                return new Candle(occ,clock.instant().minusSeconds(10L+60L*(75-i)),price,price,price,price,i==74?200:10);
            }).toList();
            when(bars.getBars(occ,"M1",1200)).thenReturn(series);
        }
        when(client.post(any(),any(),any())).thenReturn(new BrokerResponse(200,true,json.createObjectNode(),""));
        var settings=new OptionExecution.Settings(mode,"x".repeat(40),LocalTime.of(16,0),true,true,dir);
        var service=new OptionExecution(settings,api,app,client,contracts,market,bars,hours,risk,json,clock);
        service.configure(new OptionAutomation(true,true,true,true,true,true));
        service.poll();
        int capacity=3;
        assertEquals(capacity,service.summary().positions().size());
        assertEquals(Set.of("SPY","QQQ","IWM","TSLA","NVDA","SPCX"),Set.copyOf(OptionPlan.roots(false)));
        assertEquals(OptionPlan.roots(true),OptionPlan.roots(false));
        for(String root:OptionPlan.roots(false))
            verify(bars,atLeastOnce()).getBars(root+CALL.substring(3),"M1",1200);
        assertTrue(OptionPlan.roots(false).containsAll(service.summary().positions().keySet()));
        verify(client,times(capacity)).post(eq("/trading/orders/place"),isNull(),any());
    }

    @Test void sameLiveConfigurationHandlesMultipleSessionsAndSkipsClosures() throws Exception {
        sandbox();
        when(app.isLiveMode()).thenReturn(true);
        when(api.resolvedApiHost()).thenReturn("api.webull.com");
        when(app.engine().tradingEnabled()).thenReturn(false);
        var settings=new OptionExecution.Settings(OptionExecution.Routing.LIVE,"x".repeat(40),
                LocalTime.of(16,0),true,true,dir);
        for(String date:List.of("2026-12-18","2026-12-19","2026-12-21","2026-12-25","2027-01-01","2027-01-04")) {
            var at=Clock.fixed(Instant.parse(date+"T15:05:00Z"),ZoneOffset.UTC);
            var service=new OptionExecution(settings,api,app,client,contracts,market,bars,hours,risk,json,at);
            service.configure(new OptionAutomation(true,false,true,true,true,true));
            if(Set.of("2026-12-19","2026-12-25","2027-01-01").contains(date))
                assertThrows(IllegalStateException.class,()->service.arm(true));
            else service.arm(true);
            service.poll();
        }
        verify(client,times(3)).resolveAccountId();
        verify(client,never()).post(any(),any(),any());
        assertEquals(LocalTime.of(13,0),OptionEngine.exchangeClose(LocalDate.of(2027,11,26)));
        assertEquals(LocalTime.of(16,0),OptionEngine.exchangeClose(LocalDate.of(2027,11,29)));
    }

    @Test void sampledQuoteDropsFromPeakAndBlocksManualEntry() throws Exception {
        sandbox();
        var service=service(OptionExecution.Routing.SANDBOX);
        var folder=dir.resolve(UUID.nameUUIDFromBytes("SANDBOX|test".getBytes()).toString());
        var now=clock.millis();
        try(var book=new OptionLedger(folder,DAY,json)) {
            var state=book.state;
            state.mode="SANDBOX";
            state.reserve(OptionBroker.Ticket.newTicket(plan()),"initial",now/1000-120);
            var p=state.positions.get("SPY");
            p.fill=ONE;
            p.mark=new BigDecimal("1.40");
            p.markTime=now/1000-70;
            state.markEquity();
            var rows=List.of(
                 Map.of("symbol",CALL,"delay_minutes",0,"price","0.01","last_trade_time",now-5100),
                 Map.of("symbol",CALL,"delay_minutes",0,"price","0.40","last_trade_time",now-100),
                 Map.of("symbol",CALL,"delay_minutes",0,"price","1.20","last_trade_time",now+1));
            when(client.optionSnapshot(List.of(CALL),"US_OPTION")).thenReturn(new BrokerResponse(200,true,json.valueToTree(rows),""));
            service.sampleRiskQuotes(state);
            state.markEquity();
            assertEquals(100,state.drawdown.intValueExact());
            assertTrue(state.drawdownHalt);
            assertEquals(new BigDecimal("1.40"),p.mark);
            book.save();
        }
        assertTrue(service.summary().drawdownHalt());
        assertTrue(service.summary().halted());
        assertThrows(IllegalStateException.class,()->service.submit(CALL,ONE));
        verify(client,never()).post(any(),any(),any());
    }
}
