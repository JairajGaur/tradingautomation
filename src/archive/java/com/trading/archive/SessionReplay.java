package com.trading.archive;

import com.trading.indicator.EmaCalculator;
import com.trading.indicator.SupertrendCalculator;
import com.trading.model.Candle;
import com.trading.service.TimeframeSupport;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static com.trading.archive.StockHistory.ET;

/** Read-only replay. All prices and all indicator warmup come from the same archive. */
final class SessionReplay {
    record Settings(int fast, int slow, int length, BigDecimal factor) {
        Settings {
            if (fast < 1 || fast > 600 || slow < 1 || slow > 600 || length < 1 || length > 200
                    || factor.signum() <= 0 || factor.compareTo(BigDecimal.valueOf(20)) > 0
                    || factor.scale() < 0 || factor.scale() > 2)
                throw new IllegalArgumentException("Invalid indicator settings");
        }
    }

    static Map<String, Object> load(HistoryArchive db, String[] parts) {
        String ticker = parts[2], frame = parts[3], session = parts[6];
        LocalDate from = LocalDate.parse(parts[4]), through = LocalDate.parse(parts[5]);
        var settings = new Settings(Integer.parseInt(parts[7]), Integer.parseInt(parts[8]),
                Integer.parseInt(parts[9]), new BigDecimal(parts[10]));
        int minutes = TimeframeSupport.minutesOf(frame);
        if (minutes > 0 && !from.equals(through) || minutes <= 0 && !session.equals("ALL")
                || through.isBefore(from) || !from.plusDays(ArchiveViewer.limit(frame)).isAfter(through))
            throw new IllegalArgumentException("Invalid replay range");
        int lookback = minutes > 0 ? Math.min(365, minutes * 7) : 36525;
        var history = db.read(ticker, frame, from.minusDays(lookback), through);
        return calculate(history, frame, session, from, through, settings);
    }

    static Map<String, Object> calculate(List<Candle> history, String frame, String session,
                                         LocalDate from, LocalDate through, Settings settings) {
        var selected = new ArrayList<Candle>();
        int prior = 0;
        for (var c : history) {
            var t = c.timestamp().atZone(ET);
            if (t.toLocalDate().isAfter(through)) break;
            if (!ArchiveViewer.includes(session, ArchiveViewer.session(frame, t.toLocalTime()))) continue;
            if (t.toLocalDate().isBefore(from)) prior++;
            selected.add(c);
        }
        int skip = Math.max(0, prior - 1200);
        var input = selected.subList(skip, selected.size());
        int warmup = prior - skip;
        var rows = new ArrayList<List<Object>>();
        if (input.size() > warmup) {
            var closes = input.stream().map(Candle::close).toList();
            var fast = EmaCalculator.series(closes, settings.fast());
            var slow = EmaCalculator.series(closes, settings.slow());
            var trend = SupertrendCalculator.calculate(input, settings.length(), settings.factor());
            for (int i = warmup; i < input.size(); i++) {
                var row = new ArrayList<>(ArchiveViewer.row(frame, input.get(i)));
                row.add(fast.get(i));
                row.add(slow.get(i));
                row.add(trend.get(i).supertrend());
                row.add(trend.get(i).direction());
                rows.add(row);
            }
        }
        return Map.of("rows", rows, "warmup", warmup, "source", "DocumentDB");
    }
}
