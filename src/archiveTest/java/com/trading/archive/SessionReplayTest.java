package com.trading.archive;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.trading.indicator.EmaCalculator;
import com.trading.indicator.SupertrendCalculator;
import com.trading.model.Candle;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SessionReplayTest {
    private static final LocalDate DAY = LocalDate.of(2026, 12, 18);
    private static final SessionReplay.Settings PARAMETERS =
            new SessionReplay.Settings(3, 8, 7, BigDecimal.valueOf(2));

    private static Candle bar(LocalDate day, int minute) {
        var time = day.atStartOfDay(StockHistory.ET).plusMinutes(minute).toInstant();
        var price = BigDecimal.valueOf(10000 + (minute * 13 % 37), 2);
        return new Candle("SPY", time, price, price.add(BigDecimal.ONE), price.subtract(BigDecimal.ONE),
                price, 10);
    }

    @SuppressWarnings("unchecked")
    private static List<List<Object>> rows(Map<String,Object> result) {
        return (List<List<Object>>) result.get("rows");
    }

    @Test void indicatorValuesMatchEveryPrefixWithPriorBarsAndNoLookahead() {
        var history = new ArrayList<Candle>();
        history.add(bar(DAY.minusDays(1),950));
        history.add(bar(DAY,540)); // excluded by RTH
        IntStream.range(570,610).forEach(m -> history.add(bar(DAY,m)));
        history.add(bar(DAY.plusDays(3),570));
        var result = SessionReplay.calculate(history,"M1","RTH",DAY,DAY,PARAMETERS);
        assertEquals(1,result.get("warmup"));
        assertEquals(40,rows(result).size());
        var prefix = new ArrayList<>(List.of(history.get(0)));
        for (int i=0; i<40; i++) {
            prefix.add(history.get(i+2));
            var row = rows(result).get(i);
            assertEquals(12, row.size(), "Replay ends at Supertrend direction without trade signals");
            var prices = prefix.stream().map(Candle::close).toList();
            assertEquals(prices.size()<3 ? null : EmaCalculator.calculate(prices,3),row.get(8));
            assertEquals(prices.size()<8 ? null : EmaCalculator.calculate(prices,8),row.get(9));
            var st = SupertrendCalculator.latest(prefix,7,BigDecimal.valueOf(2));
            assertEquals(st == null ? null : st.supertrend(),row.get(10));
            assertEquals(st == null ? null : st.direction(),row.get(11));
        }
    }

    @Test void extendedHoursCombinePreAndAfterWithoutRegularBars() {
        var bars = List.of(bar(DAY,569),bar(DAY,570),bar(DAY,959),bar(DAY,960));
        var result = SessionReplay.calculate(bars,"M1","ETH",DAY,DAY,PARAMETERS);
        assertEquals(List.of("PRE","ATH"),rows(result).stream().map(r->r.get(2)).toList());
        assertEquals(2,rows(SessionReplay.calculate(bars,"M1","RTH",DAY,DAY,PARAMETERS)).size());
    }

    @Test void unavailableArchiveCanRecoverOnTheNextRequest() throws Exception {
        var db = mock(HistoryArchive.class);
        when(db.read("SPY","M1",DAY.minusDays(7),DAY))
                .thenThrow(new com.mongodb.MongoTimeoutException("unavailable"))
                .thenReturn(List.of(bar(DAY,570)));
        var viewer = new ArchiveViewer(db);
        String path = "/replay/SPY/M1/"+DAY+"/"+DAY+"/RTH/20/50/7/2";
        var request = mock(HttpExchange.class);
        var headers = new Headers();
        headers.set("Host","127.0.0.1:8765");
        when(request.getRequestMethod()).thenReturn("GET");
        when(request.getRequestHeaders()).thenReturn(headers);
        when(request.getRequestURI()).thenReturn(java.net.URI.create(path));
        when(request.getResponseHeaders()).thenReturn(new Headers());
        viewer.serve(request);
        verify(request).sendResponseHeaders(503,-1);
        verify(request,never()).getResponseBody();
        assertNotNull(viewer.query("/catalog"));
        var response = (Map<?,?>)viewer.query(path);
        assertEquals("DocumentDB",response.get("source"));
        assertEquals(1,((List<?>)response.get("rows")).size());
        verify(db,times(2)).read("SPY","M1",DAY.minusDays(7),DAY);
        verifyNoMoreInteractions(db);
    }

    @Test void missingSessionNeverFallsBackToPriorPrices() {
        assertTrue(rows(SessionReplay.calculate(List.of(bar(DAY.minusDays(1),570)),
                "M1","ALL",DAY,DAY,PARAMETERS)).isEmpty());
        assertThrows(IllegalArgumentException.class,()->new SessionReplay.Settings(0,50,7,BigDecimal.ONE));
    }
}
