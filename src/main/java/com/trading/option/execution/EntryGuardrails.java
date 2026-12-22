package com.trading.option.execution;

import com.trading.indicator.AdxCalculator;
import com.trading.model.Candle;
import com.trading.option.OptionContract;
import com.trading.service.BarResampler;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Automatic entries only. Inputs are ordered M1 bars with start timestamps. */
final class EntryGuardrails {
    private EntryGuardrails() {}

    static BigDecimal stockAdx(List<Candle> stock, Instant lastMinute) {
        long end = Math.floorDiv(lastMinute.getEpochSecond() + 60, 300) * 300;
        var complete = new ArrayList<Candle>();
        for (int i = 4; i < stock.size(); i++) {
            long start = stock.get(i - 4).timestamp().getEpochSecond();
            if (start + 300 > end) break;
            if (start % 300 != 0) continue;
            boolean continuous = true;
            for (int j = 0; j < 5; j++) {
                if (!stock.get(i - 4 + j).timestamp().equals(Instant.ofEpochSecond(start + j * 60L))) {
                    continuous = false;
                    break;
                }
            }
            if (continuous) complete.addAll(stock.subList(i - 4, i + 1));
        }
        if (complete.isEmpty() || complete.get(complete.size()-1).timestamp().getEpochSecond() != end-60)
            return null;
        var points = AdxCalculator.calculate(BarResampler.resample(complete, 5), 14);
        return points.get(points.size()-1).adx();
    }

    static boolean canReenter(List<OptionLedger.Trade> trades, OptionSignals.Signal signal) {
        // Independent reversal and wick setups still pass the existing contract-specific checks.
        if (!signal.key().startsWith(signal.symbol()+"-fresh-")
                && !signal.key().startsWith(signal.symbol()+"-plain-")
                && !signal.key().startsWith(signal.symbol()+"-continuation-")) return true;
        var next = OptionContract.parse(signal.symbol());
        for (var trade : trades) {
            if (trade.pnl().signum() >= 0 || signal.flip().getEpochSecond() > trade.closed()) continue;
            if (!"stop".equals(trade.reason()) && !"stock stop".equals(trade.reason())) continue;
            var previous = OptionContract.parse(trade.ticket().plan().symbol());
            if (previous.type() == next.type() && previous.underlying().equals(next.underlying())) return false;
        }
        return true;
    }
}
