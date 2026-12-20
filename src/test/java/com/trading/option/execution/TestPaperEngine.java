package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Clock;
import static org.mockito.Mockito.mock;

/** Offline fixture. Individual tests override the market methods they exercise. */
class TestPaperEngine extends PaperMain {
    static java.util.List<com.trading.model.Candle> quarters(String root,Clock clock,int direction) {
        long boundary=Math.floorDiv(clock.instant().getEpochSecond(),900)*900;
        return java.util.stream.IntStream.range(0,30).mapToObj(i->{
            var price=java.math.BigDecimal.valueOf(10000L+i*direction,2);
            return new com.trading.model.Candle(root,java.time.Instant.ofEpochSecond(boundary-(30-i)*900L),
                    price,price,price,price,100);
        }).toList();
    }
    @Override java.util.List<com.trading.model.Candle> quarterHours(String root) {
        return quarters(root,clock,1);
    }
    TestPaperEngine(Clock clock,Path directory) {
        super(clock,directory,mock(OptionMarketData.class),new ObjectMapper(),message->false);
    }
}
