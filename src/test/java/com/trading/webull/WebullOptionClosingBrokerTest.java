package com.trading.webull;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.trading.broker.*;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WebullOptionClosingBrokerTest {
    WebullV3Client client = mock(WebullV3Client.class);
    WebullOptionClosingBroker gateway = new WebullOptionClosingBroker(client);
    BrokerResponse response(int status, String json) throws Exception {
        return new BrokerResponse(status,status==200,new ObjectMapper().readTree(json),json);
    }
    @Test void parsesTotalSinglePositionQuantityAndIgnoresEquities() throws Exception {
        when(client.positions("a",100,null)).thenReturn(response(200,"""
            [{"instrument_type":"EQUITY","symbol":"AAPL"},
             {"instrument_type":"OPTION","quantity":"3","legs":[{"symbol":"QQQ","quantity":"0","option_type":"CALL","option_expire_date":"2026-11-03","option_exercise_price":"600"}]}]
            """));
        var result=gateway.positions("a");
        assertEquals(1,result.size()); assertEquals(3,result.get(0).quantity());
        assertEquals(LocalDate.of(2026,11,3),result.get(0).contract().expiry());
    }
    @Test void invalidSnapshotAndMalformedOptionFailRatherThanReportFlat() throws Exception {
        when(client.positions("a",100,null)).thenReturn(response(200,"{}"),response(200,"[{\"instrument_type\":\"OPTION\"}]"),response(500,"{}"));
        for(int i=0;i<3;i++) assertThrows(IllegalStateException.class,()->gateway.positions("a"));
    }
    @Test @SuppressWarnings("unchecked") void longAndShortUseExplicitCloseIntentAndOptionLegs() throws Exception {
        when(client.placeOrder(eq("a"),anyMap())).thenReturn(response(200,"{}"));
        var c=new OptionClosingBroker.Contract("QQQ",LocalDate.of(2026,11,3),"PUT",new BigDecimal("600"));
        gateway.close("a",new OptionClosingBroker.Position(c,2),"one");
        gateway.close("a",new OptionClosingBroker.Position(c,-3),"two");
        ArgumentCaptor<Map<String,Object>> captor=ArgumentCaptor.forClass(Map.class);
        verify(client,times(2)).placeOrder(eq("a"),captor.capture());
        var longOrder=captor.getAllValues().get(0); var shortOrder=captor.getAllValues().get(1);
        assertEquals("OPTION",longOrder.get("instrument_type")); assertEquals("MARKET",longOrder.get("order_type"));
        assertEquals("SELL_TO_CLOSE",longOrder.get("position_intent")); assertEquals("BUY_TO_CLOSE",shortOrder.get("position_intent"));
        assertEquals("3",shortOrder.get("quantity")); assertNotNull(longOrder.get("legs"));
    }
    @Test void distinguishesDefiniteRejectionFromUnknownSubmission() throws Exception {
        var p=new OptionClosingBroker.Position(new OptionClosingBroker.Contract("QQQ",LocalDate.of(2026,11,3),"CALL",BigDecimal.TEN),1);
        when(client.placeOrder(anyString(),anyMap())).thenReturn(response(429,"{}"),response(500,"{}"),response(417,"{\"message\":\"duplicate ID\"}"));
        assertThrows(OptionClosingBroker.Rejected.class,()->gateway.close("a",p,"id"));
        assertThrows(IllegalStateException.class,()->gateway.close("a",p,"id"));
        assertThrows(IllegalStateException.class,()->gateway.close("a",p,"id"));
    }
    @Test void nestedOrderPagesAreReadAndIncompleteResponsesFail() throws Exception {
        when(client.openOrders("a",100,null)).thenReturn(response(200,"{\"data\":[],\"pagination_key\":\"next\"}"));
        when(client.openOrders("a",100,"next")).thenReturn(response(200,"{\"data\":[]}"));
        assertTrue(gateway.openOrders("a").isEmpty()); verify(client).openOrders("a",100,"next");
        when(client.openOrders("a",100,null)).thenReturn(response(200,"{}"));
        assertThrows(IllegalStateException.class,()->gateway.openOrders("a"));
    }

    @Test void preservesBrokerPremiumPricesButDoesNotAssignSpreadCostToLegs() throws Exception {
        when(client.positions("a",100,null)).thenReturn(response(200,"""
          [{"instrument_type":"OPTION","quantity":"1","cost_price":"1.25","last_price":"2.6",
            "legs":[{"symbol":"QQQ","quantity":"1","option_type":"CALL","option_expire_date":"2026-11-03","option_exercise_price":"600"}]}]
          """));
        var p=gateway.positions("a").get(0);
        assertEquals(new BigDecimal("1.25"),p.costPrice());
        assertEquals(new BigDecimal("2.6"),p.lastPrice());
        when(client.positions("a",100,null)).thenReturn(response(200,"""
          [{"instrument_type":"OPTION","quantity":"1","cost_price":"1.25","last_price":"2.6",
            "legs":[{"symbol":"QQQ","quantity":"1","option_type":"CALL","option_expire_date":"2026-11-03","option_exercise_price":"600"},
                     {"symbol":"QQQ","quantity":"-1","option_type":"CALL","option_expire_date":"2026-11-03","option_exercise_price":"610"}]}]
          """));
        for(var leg:gateway.positions("a")) { assertNull(leg.costPrice()); assertNull(leg.lastPrice()); }
    }

    private OptionClosingBroker.Position bePosition() {
        return new OptionClosingBroker.Position(new OptionClosingBroker.Contract("QQQ",LocalDate.of(2026,11,3),"CALL",new BigDecimal("600")),3,BigDecimal.ONE,new BigDecimal("1.2"));
    }
    private OptionClosingBroker.Order beStop() {
        return new OptionClosingBroker.Order("sl",bePosition().contract(),"SUBMITTED","STOP_LOSS","SELL",new BigDecimal("0.8"),"STOP_LOSS",true,"SELL_TO_CLOSE");
    }
    private BrokerResponse stopDetail(String stop, String status) throws Exception {
        return response(200,"""
            {"orders":[{"client_order_id":"tp","status":"SUBMITTED"},
            {"client_order_id":"sl","instrument_type":"OPTION","option_strategy":"SINGLE","combo_type":"STOP_LOSS",
             "status":"%s","side":"SELL","position_intent":"SELL_TO_CLOSE","order_type":"STOP_LOSS","stop_price":"%s",
             "legs":[{"symbol":"QQQ","option_type":"CALL","option_expire_date":"2026-11-03","strike_price":"600"}]}]}
            """.formatted(status,stop));
    }
    @Test void breakevenPayloadChangesOnlyExistingSlPriceAndSelectsMatchingBracketChild() throws Exception {
        when(client.get(eq("/trading/orders/get"),anyMap())).thenReturn(stopDetail("0.8","SUBMITTED"));
        when(client.post(eq("/trading/orders/replace"),isNull(),any())).thenReturn(response(200,"{}"));
        gateway.moveStopToBreakeven("a",bePosition(),beStop(),BigDecimal.ONE);
        verify(client).post("/trading/orders/replace",null,Map.of("account_id","a","modify_orders",java.util.List.of(Map.of("client_order_id","sl","stop_price","1"))));
        verify(client,never()).placeOrder(anyString(),anyMap());
        assertEquals("SUBMITTED",gateway.orderStatus("a","sl"));
    }
    @Test void freshTighterStopAndFilledStopAreNeverReplaced() throws Exception {
        when(client.get(eq("/trading/orders/get"),anyMap())).thenReturn(stopDetail("1.1","SUBMITTED"),stopDetail("0.8","FILLED"));
        gateway.moveStopToBreakeven("a",bePosition(),beStop(),BigDecimal.ONE);
        assertThrows(IllegalStateException.class,()->gateway.moveStopToBreakeven("a",bePosition(),beStop(),BigDecimal.ONE));
        verify(client,never()).post(anyString(),any(),any());
    }
    @Test void amendmentFailurePropagatesWithoutCancellingOrCreatingOrders() throws Exception {
        when(client.get(eq("/trading/orders/get"),anyMap())).thenReturn(stopDetail("0.8","SUBMITTED"));
        when(client.post(eq("/trading/orders/replace"),isNull(),any())).thenReturn(response(500,"{}"));
        assertThrows(IllegalStateException.class,()->gateway.moveStopToBreakeven("a",bePosition(),beStop(),BigDecimal.ONE));
        verify(client,never()).placeOrder(anyString(),anyMap());
        verify(client,never()).post(eq("/trading/orders/cancel"),any(),any());
    }
    @Test void openOrderParserPreservesStopSidePriceAndBracketMetadata() throws Exception {
        String detail=stopDetail("0.8","SUBMITTED").rawBody();
        var node=new ObjectMapper().readTree(detail);
        ((com.fasterxml.jackson.databind.node.ArrayNode)node.path("orders")).remove(0);
        String page="{\"data\":[{"+"\"combo_type\":\"STOP_LOSS\",\"orders\":"+node.path("orders")+"}]}";
        when(client.openOrders("a",100,null)).thenReturn(response(200,page));
        var order=gateway.openOrders("a").get(0);
        assertEquals("SELL",order.side()); assertEquals(new BigDecimal("0.8"),order.stopPrice());
        assertTrue(order.isClosingStop(bePosition())); assertEquals("STOP_LOSS",order.comboType());
    }
}
