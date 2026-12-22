package com.trading.option.execution;

import com.trading.model.Candle;
import com.trading.option.OptionBarDataManager;
import com.trading.option.OptionContractService;
import com.trading.service.MarketDataService;
import com.trading.webull.WebullV3Client;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/** Shared read-only adapter. No account, order or routing methods. */
final class OptionMarketData {
    private final MarketDataService stocks;
    private final OptionBarDataManager options;
    private final OptionContractService contracts;
    private final WebullV3Client client;

    OptionMarketData(MarketDataService stocks,OptionBarDataManager options,
                     OptionContractService contracts,WebullV3Client client) {
        this.stocks=stocks;
        this.options=options;
        this.contracts=contracts;
        this.client=client;
    }
    List<Candle> bars(String symbol) {
        return symbol.matches("[A-Z]{1,6}")
                ? stocks.fetchHistoricalBars(symbol,1200,"M1","PRE,RTH,ATH")
                : options.getBars(symbol,"M1",1200);
    }
    // Warm only the already selected strikes. Missing symbols still use the normal
    // per-contract lookup, and the engine still verifies every completed timestamp.
    void prefetch(List<String> symbols, java.time.Instant last) {
        if (symbols.isEmpty()) return;
        options.getBarsBatch(symbols,"M1",1200);
        options.recoverEntryMinutes(symbols,last);
    }
    // Rescan of the same bar: re-fetch selected strikes whose latest minutes are still missing.
    void prefetchLate(List<String> symbols, java.time.Instant last) {
        if (symbols.isEmpty()) return;
        options.getBarsBatch(symbols,"M1",1200);
        options.recoverLateMinutes(symbols,last);
    }
    List<Candle> stockQuarterHours(String root) {
        return stocks.fetchHistoricalBars(root,600,"M15","PRE,RTH,ATH");
    }
    LocalDate expiry(String root,LocalDate from) { return contracts.resolveExpiry(root,from); }
    List<String> chain(String root,LocalDate date) { return contracts.listedSymbols(root,date); }

    record Quote(String symbol,long millis,BigDecimal price) {}
    List<Quote> quotes(List<String> symbols) {
        if(symbols.isEmpty()) return List.of();
        if(symbols.size()>3) throw new IllegalArgumentException("Unexpected paper position count");
        var response=client.optionSnapshot(symbols,"US_OPTION");
        if(!response.success() || response.body()==null || !response.body().isArray())
            throw new IllegalStateException("Option snapshots unavailable");
        var quotes=new ArrayList<Quote>();
        for(var row:response.body()) {
            var symbol=row.path("symbol").asText();
            if(!symbols.contains(symbol) || !"0".equals(row.path("delay_minutes").asText())) continue;
            try {
                quotes.add(new Quote(symbol,Long.parseLong(row.path("last_trade_time").asText()),
                        new BigDecimal(row.path("price").asText())));
            } catch(NumberFormatException ignored) { /* Never use incomplete quotes. */ }
        }
        return quotes;
    }
}
