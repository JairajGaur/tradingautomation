package com.trading.archive;

import com.trading.broker.BrokerException;
import com.trading.model.Candle;
import com.trading.service.BarResampler;

import java.nio.file.Path;
import java.time.*;
import java.util.*;

import static com.trading.archive.StockHistory.ET;

public final class ArchiveJob {
    static final List<String> FRAMES = List.of("M1","M5","M15","M30","M60","M120","M240","D","W","M","Y");

    static boolean closed(String frame, LocalDate day, LocalDate lastSession) {
        LocalDate end = switch (frame) {
            case "W" -> day.with(DayOfWeek.FRIDAY);
            case "M" -> YearMonth.from(day).atEndOfMonth();
            case "Y" -> LocalDate.of(day.getYear(), 12, 31);
            default -> day;
        };
        return !end.isAfter(lastSession);
    }

    static List<Candle> completed(List<Candle> input, String frame, ZonedDateTime now) {
        LocalDate cutoff = now.toLocalDate().minusDays(now.getHour() < 20 ? 1 : 0);
        var sorted = new TreeMap<Instant, Candle>();
        for (var c : input) {
            var t = c.timestamp().atZone(ET);
            if (t.getSecond() == 0 && t.getNano() == 0 && t.getDayOfWeek().getValue() <= 5
                    && closed(frame, t.toLocalDate(), cutoff)) sorted.put(c.timestamp(), c);
        }
        return List.copyOf(sorted.values());
    }

    static List<Candle> synthetic(List<Candle> sorted, int minutes) {
        // The first M1 may start part way through a bucket at the provider's row limit.
        return BarResampler.resample(sorted, minutes).stream()
                .filter(c -> !c.timestamp().isBefore(sorted.get(0).timestamp())).toList();
    }

    public static void main(String[] args) throws Exception {
        try (var db = new HistoryArchive()) {
            if (args.length == 5 && args[0].equals("read")) {
                var rows = db.read(args[1], args[2], LocalDate.parse(args[3]), LocalDate.parse(args[4]));
                System.out.println("bars=" + rows.size());
                rows.stream().limit(2).forEach(System.out::println);
                return;
            }
            if (args.length != 1 || !Set.of("seed","sync","options").contains(args[0]))
                throw new IllegalArgumentException("seed | sync | options | read SYMBOL FRAME FROM THROUGH");
            if (!StockHistory.allowed(ZonedDateTime.now(ET))) throw new IllegalStateException("Outside archive window");
            if (args[0].equals("options")) {
                if (OptionHistory.sync(db, new StockHistory()) > 0) System.exit(2);
                return;
            }
            var symbols = StockHistory.universe(Path.of("src/main/resources/universe.txt"));
            var source = new StockHistory();
            int missing = 0;
            for (var frame : FRAMES) {
                int total = 0;
                for (int i = 0; i < symbols.size(); i += 10) {
                    var chunk = symbols.subList(i, Math.min(i + 10, symbols.size()));
                    int count = args[0].equals("seed") || frame.equals("M1") ? 1200 : 500;
                    Map<String, List<Candle>> batch;
                    try {
                        batch = source.fetch(chunk, frame, count);
                    } catch (BrokerException e) {
                        System.err.println(frame + " HTTP " + e.statusCode() + " " + chunk);
                        if (e.statusCode() != 400 && e.statusCode() != 417) System.exit(1);
                        missing += chunk.size();
                        continue;
                    }
                    for (var symbol : chunk) {
                        var rows = completed(batch.getOrDefault(symbol, List.of()), frame, ZonedDateTime.now(ET));
                        if (rows.isEmpty()) {
                            System.err.println("No completed bars " + symbol + " " + frame);
                            missing++;
                            continue;
                        }
                        db.save(symbol, frame, rows);
                        if (frame.equals("M1")) {
                            for (int minutes : List.of(2, 3))
                                db.save(symbol, "M" + minutes, synthetic(rows, minutes));
                        }
                        total += rows.size();
                    }
                }
                System.out.println(Instant.now() + " " + frame + " processed=" + total);
            }
            System.out.println("Missing stock series=" + missing);
            if (args[0].equals("sync")) missing += OptionHistory.sync(db, source);
            if (missing > 0) System.exit(2);
        }
    }
}
