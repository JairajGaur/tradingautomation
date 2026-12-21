package com.trading.archive;

import com.trading.model.Candle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.math.BigDecimal;
import java.nio.file.*;
import java.time.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class HistoryArchiveTest {
    @Test void offlinePlaybookIncludesCurrentRules() throws Exception {
        try (var stream = getClass().getResourceAsStream("/playbook.html")) {
            assertNotNull(stream);
            var html = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertFalse(html.contains("@@PLAYBOOK@@"));
            var encoded = java.util.regex.Pattern.compile("atob\\('([^']+)'\\)").matcher(html);
            assertTrue(encoded.find());
            assertArrayEquals(Files.readAllBytes(Path.of("OPTION-SETUPS-PLAYBOOK.md")),
                    java.util.Base64.getDecoder().decode(encoded.group(1)));
        }
    }

    private final LocalDate friday = LocalDate.parse("2026-12-18");
    private final Instant open = Instant.parse("2026-12-18T14:30:00Z");

    private Candle bar(int minute) {
        var p = new BigDecimal("120.12345678901234");
        return new Candle("AAPL",open.plusSeconds(minute*60L),p,p,p,p,4000000000L);
    }

    @Test void roundTripAndOrderedDeduplication() {
        var c = bar(0);
        assertEquals(c,HistoryArchive.decode("AAPL",open,HistoryArchive.encode(c)));
        var series = ArchiveJob.completed(List.of(bar(1),bar(0),bar(1),bar(1440)),
                "M1",friday.atTime(20,20).atZone(StockHistory.ET));
        assertEquals(List.of(bar(0),bar(1)),series);
        assertEquals(8000000000L,ArchiveJob.synthetic(series,2).get(0).volume());
        assertTrue(ArchiveJob.synthetic(List.of(bar(1)),2).isEmpty());
    }

    @Test void archiveWindowsAndUnfinishedPeriods() {
        assertFalse(StockHistory.allowed(open.atZone(StockHistory.ET)));
        assertTrue(StockHistory.allowed(friday.atTime(20,20).atZone(StockHistory.ET)));
        assertFalse(ArchiveJob.closed("W",friday.minusDays(1),friday.minusDays(1)));
        assertTrue(ArchiveJob.closed("W",friday,friday));
        assertFalse(ArchiveJob.closed("M",friday,friday));
        assertFalse(ArchiveJob.closed("Y",friday,friday));
    }

    @Test void cacheRequiresMatchingDatesSessionFreshnessAndCompletedBars() {
        var candles = List.of(bar(-1),bar(0),bar(1));
        var now = open.plusSeconds(75);
        assertEquals(List.of(bar(0)),ArchiveViewer.matching(candles,"M1","RTH",friday,friday,now));
        assertTrue(ArchiveViewer.matching(candles,"M1","ATH",friday,friday,now).isEmpty());
        assertTrue(ArchiveViewer.matching(candles,"M1","ALL",friday,friday,open.plusSeconds(600)).isEmpty());
        assertTrue(ArchiveViewer.matching(candles,"M1","ALL",friday.minusDays(1),friday.minusDays(1),now).isEmpty());
    }

    @Test void universeFile(@TempDir Path dir) throws Exception {
        var file=Files.writeString(dir.resolve("universe.txt"),"# ignore\n aapl \nAAPL\n\nMSFT\n");
        assertEquals(List.of("AAPL","MSFT"),StockHistory.universe(file));
    }
}
