package com.trading.archive;

import com.trading.broker.BrokerException;
import com.trading.broker.BrokerResponse;
import com.trading.config.BrokerProperties;
import com.trading.model.Candle;
import com.trading.webull.WebullApiProperties;
import com.trading.webull.WebullV3Client;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;

final class StockHistory {
    static final ZoneId ET = ZoneId.of("America/New_York");

    static Properties settings(Path file) throws IOException {
        var values = new Properties();
        try (var reader = Files.newBufferedReader(file)) {
            values.load(reader);
        }
        return values;
    }

    static List<String> universe(Path file) throws IOException {
        var symbols = Files.readAllLines(file).stream().map(String::trim)
                .filter(s -> !s.isEmpty() && !s.startsWith("#"))
                .map(s -> s.toUpperCase(Locale.ROOT)).distinct().toList();
        if (symbols.isEmpty() || symbols.stream().anyMatch(s -> !s.matches("[A-Z0-9.-]+")))
            throw new IllegalArgumentException("Invalid or empty universe");
        return symbols;
    }

    // No application context, account ID, execution settings or order endpoints.
    private final WebullV3Client client;

    StockHistory() throws IOException {
        var env = settings(Path.of(".env"));
        var source = new MapConfigurationPropertySource(Map.of(
                "webull.api.app-key", env.getProperty("WEBULL_APP_KEY"),
                "webull.api.app-secret", env.getProperty("WEBULL_APP_SECRET"),
                "webull.api.access-token", env.getProperty("WEBULL_ACCESS_TOKEN", ""),
                "webull.api.endpoint", "api.webull.com",
                "webull.endpoints.bars", "/market-data/stocks/bars/list"));
        var config = new Binder(source).bind("webull", BrokerProperties.class).get();
        client = new WebullV3Client(new WebullApiProperties(config, null));
    }

    static boolean allowed(ZonedDateTime now) {
        var et = now.withZoneSameInstant(ET);
        return et.getDayOfWeek().getValue() > 5 || et.getHour() < 3
                || !et.toLocalTime().isBefore(LocalTime.of(20, 10));
    }

    private static void pace() throws InterruptedException {
        Thread.sleep(1100);
        if (!allowed(ZonedDateTime.now(ET))) throw new IllegalStateException("Outside archive window");
    }

    List<String> exactChain(String root, LocalDate expiry) throws InterruptedException {
        pace();
        return client.listedOptions(root,expiry).orElse(List.of());
    }

    List<String> nearestChain(String root, LocalDate session) throws InterruptedException {
        // Each expiry lookup may walk several pages. Leave headroom between roots.
        Thread.sleep(3500);
        pace();
        try {
            return discover(root, session);
        } catch (IllegalStateException unavailable) {
            if (!allowed(ZonedDateTime.now(ET))) throw unavailable;
            Thread.sleep(61000);
            pace();
            return discover(root, session);
        }
    }

    private List<String> discover(String root, LocalDate session) throws InterruptedException {
        // The live resolver intentionally limits its lookback to 31 days. For older
        // archives probe exact historical listings, never substitute today's expiry.
        if (session.isBefore(LocalDate.now(ET).minusDays(31))) {
            for (int i=0; i<=31; i++) {
                LocalDate candidate = session.plusDays(i);
                if (candidate.getDayOfWeek().getValue()>5) continue;
                pace();
                var chain = client.listedOptions(root,candidate).orElse(List.of());
                if (!chain.isEmpty()) return chain;
            }
            return List.of();
        }
        var date = client.fetchOptionExpirations(root, session).stream().min(LocalDate::compareTo);
        if (date.isEmpty()) return List.of();
        pace();
        return client.listedOptions(root, date.get()).orElse(List.of());
    }

    // One completed ET session fits below both providers' 1,200-bar response caps.
    Map<String,List<Candle>> session(List<String> symbols, String frame, LocalDate day, boolean option)
            throws InterruptedException {
        pace();
        long start = day.atTime(4,0).atZone(ET).toInstant().toEpochMilli();
        long end = day.atTime(20,0).atZone(ET).toInstant().toEpochMilli();
        BrokerResponse response;
        if (option) {
            response = client.get("/market-data/options/bars/list", new TreeMap<>(Map.of(
                    "symbols",String.join(",",symbols),"category","US_OPTION","timespan",frame,
                    "count","1200","real_time_required","true",
                    "start_time",Long.toString(start),"end_time",Long.toString(end))));
        } else {
            response = client.post("/market-data/stocks/bars/list",null,new TreeMap<>(Map.of(
                    "symbols",symbols,"category","US_STOCK","timespan",frame,
                    "count",1200,"real_time_required",true,"trading_sessions","RTH,PRE,ATH",
                    "start_time",start,"end_time",end)));
        }
        if (!response.success() || response.body()==null || response.body().hasNonNull("error_code"))
            throw new BrokerException("Dated market history failed",response.statusCode());
        var parsed = client.parseBarsBatch(response.body());
        // Distinguish an explicit zero-trade response from a missing symbol.
        var body = response.body();
        var entries = body.has("result") ? body.get("result") : body.has("data") ? body.get("data") : body;
        for (var entry : entries) {
            var bars = entry.has("result") ? entry.get("result") : entry.get("bars");
            if (bars != null && bars.isArray() && bars.isEmpty())
                parsed.putIfAbsent(entry.path("symbol").asText(),List.of());
        }
        return parsed;
    }

    Map<String, List<Candle>> options(List<String> symbols, String frame) throws InterruptedException {
        pace();
        return client.fetchOptionBarsBatch(symbols, 1200, frame);
    }

    Map<String, List<Candle>> fetch(List<String> symbols, String frame, int count) throws InterruptedException {
        pace();
        return client.fetchBarsBatch(symbols, count, frame, "RTH,PRE,ATH");
    }
}
