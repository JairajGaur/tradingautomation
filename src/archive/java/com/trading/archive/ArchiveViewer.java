package com.trading.archive;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.*;
import com.trading.model.Candle;

import java.io.IOException;
import java.net.*;
import java.net.http.*;
import com.trading.service.TimeframeSupport;
import java.nio.file.Path;
import java.time.*;
import java.util.*;

import static com.trading.archive.StockHistory.ET;

/** Loopback only. No broker credentials, broker requests, or write routes. */
public final class ArchiveViewer {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> FRAMES = List.of("M1","M2","M3","M5","M15","M30","M60","M120","M240","D","W","M","Y");
    private HistoryArchive db;

    // The HTTP server dispatches serially. Opening the archive is optional until a DB lookup.
    private HistoryArchive archive() throws IOException {
        if (db == null) {
            try {
                db = new HistoryArchive();
            } catch (Exception unavailable) {
                throw new IOException("Local history unavailable", unavailable);
            }
        }
        return db;
    }

    ArchiveViewer(HistoryArchive db) { this.db = db; }

    public static void main(String[] args) throws Exception {
        var viewer = new ArchiveViewer(null);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 8765), 8);
        server.createContext("/", viewer::serve);
        server.start();
    }

    static String session(String frame, LocalTime t) {
        if (!frame.matches("M[0-9]+")) return "ALL";
        if (t.isBefore(LocalTime.of(9,30))) return "PRE";
        return t.getHour() < 16 ? "RTH" : "ATH";
    }

    static boolean includes(String filter, String actual) {
        return filter.equals("ALL") || filter.equals(actual)
                || filter.equals("ETH") && (actual.equals("PRE") || actual.equals("ATH"));
    }

    static int limit(String frame) {
        return switch (frame) {
            case "M1","M2","M3" -> 14;
            case "M5","M15","M30","M60","M120","M240" -> 90;
            default -> 36525;
        };
    }

    static List<Object> row(String frame, Candle c) {
        var t = c.timestamp().atZone(ET);
        return List.of(t.toLocalDate().toString(), t.toLocalTime().toString(), session(frame,t.toLocalTime()),
                c.open().toPlainString(), c.high().toPlainString(), c.low().toPlainString(),
                c.close().toPlainString(), c.volume());
    }

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofMillis(250)).build();
    private static final ObjectMapper CACHE = new ObjectMapper().findAndRegisterModules();

    private static List<Candle> snapshot(String symbol, String frame) {
        if (TimeframeSupport.minutesOf(frame) <= 0) return List.of();
        var uri = URI.create("http://127.0.0.1:8080/api/viewer-cache/" + symbol + "/" + frame);
        var request = HttpRequest.newBuilder(uri).header("X-Viewer", "snapshot")
                .timeout(Duration.ofMillis(650)).build();
        try {
            var response = HTTP.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() == 200)
                return Arrays.asList(CACHE.readValue(response.body(), Candle[].class));
        } catch (IOException ignored) {
            // A stopped app, absent endpoint or timeout is a normal archive-only lookup.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return List.of();
    }

    static List<Candle> matching(List<Candle> cached, String frame, String session,
                                 LocalDate start, LocalDate end, Instant now) {
        int minutes = TimeframeSupport.minutesOf(frame);
        if (minutes <= 0 || cached.isEmpty()) return List.of();
        var newest = cached.get(cached.size()-1).timestamp();
        if (newest.isBefore(now.minusSeconds(minutes * 120L)) || newest.isAfter(now)) return List.of();
        return cached.stream().filter(c -> {
            var time = c.timestamp().atZone(ET);
            return !c.timestamp().plusSeconds(minutes * 60L).isAfter(now)
                    && !time.toLocalDate().isBefore(start) && !time.toLocalDate().isAfter(end)
                    && includes(session,session(frame,time.toLocalTime()));
        }).toList();
    }

    Object query(String path) throws IOException {
        var symbols = StockHistory.universe(Path.of("src/main/resources/universe.txt"));
        if (path.equals("/catalog")) return Map.of("symbols", symbols, "frames", FRAMES);
        String[] parts = path.split("/");
        if (parts.length == 3 && parts[1].equals("contracts") && symbols.contains(parts[2])) {
            return archive().selections(parts[2]);
        }
        if (parts.length < 3) throw new IllegalArgumentException();
        boolean option = HistoryArchive.isOption(parts[2]);
        if (!symbols.contains(parts[2]) && !(option && symbols.contains(
                com.trading.option.OptionContract.parse(parts[2]).underlying()))) throw new IllegalArgumentException();
        if (parts.length == 11 && parts[1].equals("replay")
                && FRAMES.contains(parts[3]) && Set.of("ALL","PRE","RTH","ATH","ETH").contains(parts[6])) {
            return SessionReplay.load(archive(), parts);
        }
        if (parts.length != 7 || !parts[1].equals("bars") || !FRAMES.contains(parts[3])
                || !Set.of("ALL","PRE","RTH","ATH","ETH").contains(parts[6])) throw new IllegalArgumentException();
        String symbol = parts[2], frame = parts[3], session = parts[6];
        boolean latest = parts[5].equals("latest");
        LocalDate end = latest ? LocalDate.now(ET) : LocalDate.parse(parts[5]);
        int days = parts[4].startsWith("last") ? Integer.parseInt(parts[4].substring(4)) : 0;
        LocalDate start = days > 0 ? end.minusDays(days-1L) : LocalDate.parse(parts[4]);
        if (start.isAfter(end) || !start.plusDays(limit(frame)).isAfter(end)) throw new IllegalArgumentException();

        List<Candle> rows = option ? List.of() : matching(snapshot(symbol, frame),frame,session,start,end,Instant.now());
        String source = "Live cache";
        if (rows.isEmpty() || latest && rows.get(rows.size()-1).timestamp().atZone(ET).toLocalDate().isBefore(end)) {
            source = "DocumentDB";
            if (latest) {
                end = archive().latest(symbol, frame);
                if (end == null) return Map.of("source",source,"rows",List.of());
                start = end.minusDays(days-1L);
            }
            rows = archive().read(symbol,frame,start,end).stream().filter(c -> includes(session,session(frame,c.timestamp().atZone(ET).toLocalTime()))).toList();
        }
        return Map.of("from",start.toString(),"to",end.toString(),"source",source,
                "rows", rows.stream().map(c -> row(frame,c)).toList());
    }

    void serve(HttpExchange x) throws IOException {
        try (x) {
            String host = x.getRequestHeaders().getFirst("Host");
            if (!"GET".equals(x.getRequestMethod()) || !Set.of("127.0.0.1:8765","localhost:8765").contains(host)) {
                x.sendResponseHeaders(403,-1);
                return;
            }
            String path = x.getRequestURI().getPath();
            x.getResponseHeaders().set("Cache-Control","no-store");
            x.getResponseHeaders().set("Content-Security-Policy",
                    "default-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; frame-ancestors 'none'");
            byte[] body;
            if (path.equals("/") || path.equals("/playbook")) {
                x.getResponseHeaders().set("Content-Type","text/html; charset=utf-8");
                try (var in = ArchiveViewer.class.getResourceAsStream(path.equals("/")?"/archive.html":"/playbook.html")) {
                    body = in.readAllBytes();
                }
            } else {
                x.getResponseHeaders().set("Content-Type","application/json");
                try {
                    body = JSON.writeValueAsBytes(query(path));
                } catch (IllegalArgumentException | DateTimeException e) {
                    x.sendResponseHeaders(400,-1);
                    return;
                } catch (Exception e) {
                    x.sendResponseHeaders(503,-1);
                    return;
                }
            }
            x.sendResponseHeaders(200,body.length);
            x.getResponseBody().write(body);
        }
    }
}
