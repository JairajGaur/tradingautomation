package com.trading.service;

import com.trading.broker.OptionClosingBroker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.*;
import java.math.BigDecimal;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.time.*;
import java.util.*;

/** Account-level same-day expiry liquidation, independent of strategy/alert switches. */
@Service
public class ExpiryCloseScheduler {
    private static final Logger log = LoggerFactory.getLogger(ExpiryCloseScheduler.class);
    private static final ZoneId ET = ZoneId.of("America/New_York");
    private final ObjectProvider<OptionClosingBroker> brokers;
    private final boolean enabled;
    private final LocalTime start;
    private final LocalTime end;
    private final Path journal;
    private final Clock clock;
    private final boolean pnlEnabled;
    private final BigDecimal takeProfitPct;
    private final BigDecimal stopLossPct;
    private final boolean breakevenEnabled;
    private final BigDecimal breakevenTriggerPct;

    @org.springframework.beans.factory.annotation.Autowired
    public ExpiryCloseScheduler(ObjectProvider<OptionClosingBroker> brokers,
            @Value("${app.expiry-close.enabled:false}") boolean enabled,
            @Value("${app.expiry-close.start:15:45}") String start,
            @Value("${app.expiry-close.end:16:00}") String end,
            @Value("${app.expiry-close.journal:.run/expiry-close.properties}") String journal,
            @Value("${app.expiry-close.pnl-enabled:true}") boolean pnlEnabled,
            @Value("${app.expiry-close.take-profit-pct:100}") BigDecimal takeProfitPct,
            @Value("${app.expiry-close.stop-loss-pct:-20}") BigDecimal stopLossPct,
            @Value("${app.expiry-close.breakeven-enabled:false}") boolean breakevenEnabled,
            @Value("${app.expiry-close.breakeven-trigger-pct:20}") BigDecimal breakevenTriggerPct) {
        this(brokers, enabled, start, end, Path.of(journal), Clock.systemUTC(), pnlEnabled, takeProfitPct, stopLossPct,
                breakevenEnabled, breakevenTriggerPct);
    }
    ExpiryCloseScheduler(ObjectProvider<OptionClosingBroker> brokers, boolean enabled, String start, String end, Path journal, Clock clock) {
        this(brokers, enabled, start, end, journal, clock, false, new BigDecimal("100"), new BigDecimal("-20"));
    }
    ExpiryCloseScheduler(ObjectProvider<OptionClosingBroker> brokers, boolean enabled, String start, String end,
                         Path journal, Clock clock, boolean pnlEnabled, BigDecimal takeProfitPct, BigDecimal stopLossPct) {
        this(brokers, enabled, start, end, journal, clock, pnlEnabled, takeProfitPct, stopLossPct, false, new BigDecimal("20"));
    }
    ExpiryCloseScheduler(ObjectProvider<OptionClosingBroker> brokers, boolean enabled, String start, String end,
                         Path journal, Clock clock, boolean pnlEnabled, BigDecimal takeProfitPct, BigDecimal stopLossPct,
                         boolean breakevenEnabled, BigDecimal breakevenTriggerPct) {
        this.breakevenEnabled = breakevenEnabled; this.breakevenTriggerPct = breakevenTriggerPct;
        if (breakevenTriggerPct.signum() <= 0) throw new IllegalArgumentException("Breakeven trigger must be positive");
        this.pnlEnabled = pnlEnabled; this.takeProfitPct = takeProfitPct; this.stopLossPct = stopLossPct;
        if (takeProfitPct.signum() <= 0 || stopLossPct.signum() >= 0) throw new IllegalArgumentException("Profit must be positive and loss negative");
        this.brokers = brokers; this.enabled = enabled; this.start = LocalTime.parse(start);
        this.end = LocalTime.parse(end); this.journal = journal.toAbsolutePath(); this.clock = clock;
        if (!this.start.isBefore(this.end) || this.start.isBefore(LocalTime.of(9,30)) || this.end.isAfter(LocalTime.of(16,0)))
            throw new IllegalArgumentException("Expiry close window must be within 09:30–16:00 ET");
    }

    @Scheduled(fixedDelayString = "${app.expiry-close.poll-ms:15000}")
    public synchronized void tick() {
        if (!enabled) return;
        ZonedDateTime now = clock.instant().atZone(ET);
        if (now.getDayOfWeek().getValue() > 5 || now.toLocalTime().isBefore((pnlEnabled || breakevenEnabled) ? LocalTime.of(9,30) : start) || !now.toLocalTime().isBefore(end)) return;
        try {
            Files.createDirectories(journal.getParent());
            // Also prevent duplicate runners using the same local journal.
            try (FileChannel channel = FileChannel.open(Path.of(journal + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var lock = channel.tryLock()) {
                if (lock == null) return;
                run(now.toLocalDate());
            }
        } catch (Exception e) {
            log.error("[ExpiryClose] Cycle failed; will reconcile on next poll: {}", e.toString());
        }
    }

    private void run(LocalDate today) throws IOException {
        OptionClosingBroker broker = brokers.getObject();
        String account = broker.accountId();
        Properties state = new Properties();
        if (Files.exists(journal)) try (InputStream in = Files.newInputStream(journal)) { state.load(in); }
        // Namespace by broker account and contract, never discard unresolved attempts on restart.
        List<OptionClosingBroker.Position> positions = broker.positions(account).stream()
                .filter(p -> p.contract().expiry().equals(today))
                .sorted(Comparator.comparingInt(p -> p.quantity() < 0 ? 0 : 1)).toList();
        Set<String> heldKeys = new HashSet<>();
        for (var p : positions) heldKeys.add(account + ":" + p.contract().key());
        // Observe absence per contract, even when other expiring positions remain open.
        for (String key : new ArrayList<>(state.stringPropertyNames())) {
            if (key.endsWith("|trigger") || key.endsWith("|breakeven")) continue;
            if (!key.startsWith(account + ":") || !key.contains(":" + today + ":")) continue;
            String contractKey = key.contains("|wait|") ? key.substring(0, key.indexOf("|wait|")) : key;
            if (heldKeys.contains(contractKey)) continue;
            String id = key.contains("|wait|") ? key.substring(key.indexOf("|wait|") + 6) : state.getProperty(key).split(",")[0];
            try {
                String status = broker.orderStatus(account, id);
                if (Set.of("FILLED", "CANCELLED", "FAILED", "REJECTED", "EXPIRED").contains(status)) {
                    state.remove(key); save(state);
                }
            } catch (Exception e) {
                log.warn("[ExpiryClose] Absent position has unresolved order {}; retaining journal", id);
            }
        }
        for (String trigger : new ArrayList<>(state.stringPropertyNames())) {
            if (!trigger.startsWith(account + ":")) continue;
            String suffix = trigger.endsWith("|trigger") ? "|trigger" : trigger.endsWith("|breakeven") ? "|breakeven" : null;
            if (suffix == null) continue;
            String key = trigger.substring(0, trigger.length() - suffix.length());
            if (!heldKeys.contains(key) && !state.containsKey(key)
                    && state.stringPropertyNames().stream().noneMatch(k -> k.startsWith(key + "|wait|"))) {
                state.remove(trigger); save(state);
            }
        }
        if (positions.isEmpty()) {
            log.info("[ExpiryClose] Verified no open options expiring {}", today);
            return; // Continue polling: another server/manual user may open a position later.
        }
        List<OptionClosingBroker.Order> open = broker.openOrders(account);
        for (var position : positions) {
            try {
                String key = account + ":" + position.contract().key();
                String triggerKey = key + "|trigger";
                boolean eod = !clock.instant().atZone(ET).toLocalTime().isBefore(start);
                boolean threshold = pnlEnabled && position.hitsReturnThreshold(takeProfitPct, stopLossPct);
                boolean unresolved = state.containsKey(key) || state.stringPropertyNames().stream().anyMatch(k -> k.startsWith(key + "|wait|"));
                if (!eod && !threshold && !state.containsKey(triggerKey) && !unresolved) {
                    moveStopsToBreakeven(broker, account, position, open, state, key);
                    continue;
                }
                if (!state.containsKey(triggerKey)) {
                    state.setProperty(triggerKey, eod ? "EXPIRY_WINDOW" : "PNL_THRESHOLD");
                    save(state); // Once triggered, keep closing even if price recovers during a retry.
                }
                boolean waiting = false;
                for (String waitKey : new ArrayList<>(state.stringPropertyNames())) {
                    if (!waitKey.startsWith(key + "|wait|")) continue;
                    waiting = true;
                    String id = waitKey.substring((key + "|wait|").length());
                    String status = broker.orderStatus(account, id);
                    if (Set.of("FILLED", "CANCELLED", "FAILED", "REJECTED", "EXPIRED").contains(status)) {
                        state.remove(waitKey); save(state);
                    } else if (!"MARKET".equals(state.getProperty(waitKey))) {
                        broker.cancel(account, id);
                    }
                }
                if (waiting) continue; // Obtain fresh holdings after any external-order terminal status.
                String pending = state.getProperty(key);
                if (pending != null) {
                    String[] parts = pending.split(",");
                    String id = parts[0];
                    String status = broker.orderStatus(account, id);
                    if (Set.of("CANCELLED", "FAILED", "REJECTED", "EXPIRED").contains(status)) {
                        // Refresh holdings after observing terminal status, including partial fills.
                        state.remove(key); save(state);
                        continue; // Next poll uses a new snapshot, never the pre-status quantity.
                    }
                    if ("FILLED".equals(status)) {
                        log.warn("[ExpiryClose] Filled order awaiting position absence: {}", position.contract().key());
                        continue;
                    }
                    log.info("[ExpiryClose] Awaiting order {} status={}", id, status);
                    continue;
                }
                var matching = open.stream().filter(o -> o.contract().key().equals(position.contract().key())).toList();
                if (!matching.isEmpty()) {
                    // Cancel conflicting resting orders; wait for disappearance before liquidation.
                    for (var order : matching) {
                        state.setProperty(key + "|wait|" + order.clientId(), order.type());
                        save(state);
                        if (!"MARKET".equals(order.type())) broker.cancel(account, order.clientId());
                    }
                    log.warn("[ExpiryClose] Waiting for existing orders on {}", position.contract().key());
                    continue;
                }
                // Recheck time immediately before any new market submission.
                if (!clock.instant().atZone(ET).toLocalTime().isBefore(end)) return;
                String id = UUID.randomUUID().toString().replace("-", "");
                state.setProperty(key, id + "," + position.quantity());
                save(state); // Write ahead: an ambiguous transport failure must never cause a blind resubmit.
                try {
                    broker.close(account, position, id);
                } catch (OptionClosingBroker.Rejected rejected) {
                    state.remove(key); save(state);
                    throw rejected;
                }
                log.warn("[ExpiryClose] Market close submitted for {} qty={} reason={}; awaiting fill/holdings", position.contract().key(), position.quantity(), state.getProperty(triggerKey));
            } catch (Exception e) {
                log.error("[ExpiryClose] Position close/reconciliation failed for {}; retry next poll: {}", position.contract().key(), e.toString());
            }
        }
    }
    private void moveStopsToBreakeven(OptionClosingBroker broker, String account, OptionClosingBroker.Position position,
                                     List<OptionClosingBroker.Order> open, Properties state, String key) throws IOException {
        if (!breakevenEnabled || position.costPrice() == null || position.costPrice().signum() <= 0
                || position.lastPrice() == null || position.lastPrice().signum() < 0) return;
        String latchKey = key + "|breakeven";
        BigDecimal profit = position.lastPrice().subtract(position.costPrice())
                .multiply(BigDecimal.valueOf(position.quantity() > 0 ? 100 : -100));
        if (!state.containsKey(latchKey)) {
            if (profit.compareTo(position.costPrice().multiply(breakevenTriggerPct)) < 0) return;
            state.setProperty(latchKey, position.costPrice().toPlainString());
            save(state); // Remember crossing even if amendment fails or app restarts.
        }
        BigDecimal target = new BigDecimal(state.getProperty(latchKey));
        // A changed average cost requires a new crossing; never silently reuse an old cost basis.
        if (position.costPrice().compareTo(target) != 0) {
            state.remove(latchKey); save(state);
            return;
        }
        var stops = open.stream().filter(o -> o.isClosingStop(position)).toList();
        if (stops.isEmpty()) {
            log.warn("[ExpiryClose] Breakeven armed but no amendable closing SL for {}; TP left untouched", position.contract().key());
            return;
        }
        for (var order : stops) {
            if (order.protectsAtLeast(position, target)) continue;
            if (!clock.instant().atZone(ET).toLocalTime().isBefore(end)) return;
            broker.moveStopToBreakeven(account, position, order, target);
            log.info("[ExpiryClose] Requested SL amendment to entry={} for {}; awaiting broker confirmation", target, position.contract().key());
        }
    }

    private void save(Properties state) throws IOException {
        Path temp = Files.createTempFile(journal.getParent(), "expiry-close-", ".tmp");
        try {
            try (OutputStream out = Files.newOutputStream(temp)) { state.store(out, "Expiry close pending order IDs; do not delete while orders are unresolved"); }
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE)) { channel.force(true); }
            Files.move(temp, journal, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
    }
}
