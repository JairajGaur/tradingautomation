package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/**
 * Runtime on/off switches for Telegram delivery and each alert type.
 * Persisted to notification-overrides.json in the journal directory so
 * settings survive a restart. All fields default to enabled (true) so
 * the app behaves normally when no override file exists.
 */
public final class NotificationControl {

    /** Keys written to / read from the override file. */
    static final List<String> KEYS = List.of(
            "telegram-enabled",
            "desktop-enabled",
            "alerts-enabled",
            "orb-up-enabled",
            "orb-down-enabled",
            "st-adx-enabled",
            "swift-scan-enabled",
            "option-vol-st-enabled"
    );

    record View(String revision, Map<String, Boolean> values) {}
    record Update(String revision, Map<String, Boolean> changes) {}

    private final Path file;
    private final ObjectMapper json = new ObjectMapper();
    private volatile Map<String, Boolean> current;
    private volatile String revision = UUID.randomUUID().toString();

    NotificationControl(Path journalDirectory) throws IOException {
        this.file = journalDirectory.resolve("notification-overrides.json");
        current = load();
    }

    private Map<String, Boolean> load() throws IOException {
        // All default to true (enabled).
        var defaults = new LinkedHashMap<String, Boolean>();
        for (var key : KEYS) defaults.put(key, true);
        if (Files.notExists(file)) return Map.copyOf(defaults);
        try {
            var node = json.readTree(Files.readAllBytes(file));
            if (node == null || !node.isObject()) return Map.copyOf(defaults);
            node.fields().forEachRemaining(e -> {
                if (KEYS.contains(e.getKey()) && e.getValue().isBoolean())
                    defaults.put(e.getKey(), e.getValue().asBoolean());
            });
        } catch (IOException ignored) {
            // Corrupt file — start from defaults, don't block startup.
        }
        return Map.copyOf(defaults);
    }

    synchronized View view() {
        return new View(revision, current);
    }

    // ── Query methods used by AlertEngine and TelegramChannelSender ──────────

    public boolean isTelegramEnabled()     { return current.getOrDefault("telegram-enabled",    true); }
    public boolean isDesktopEnabled()      { return current.getOrDefault("desktop-enabled",     true); }
    public boolean isAlertsEnabled()       { return current.getOrDefault("alerts-enabled",      true); }
    public boolean isOrbUpEnabled()        { return current.getOrDefault("orb-up-enabled",      true); }
    public boolean isOrbDownEnabled()      { return current.getOrDefault("orb-down-enabled",    true); }
    public boolean isStAdxEnabled()        { return current.getOrDefault("st-adx-enabled",      true); }
    public boolean isSwiftScanEnabled()    { return current.getOrDefault("swift-scan-enabled",  true); }
    public boolean isOptionVolStEnabled()  { return current.getOrDefault("option-vol-st-enabled", true); }

    /** Returns true if this alert id is enabled per the runtime overrides. */
    public boolean isAlertEnabled(String alertId) {
        if (alertId == null) return true;
        String id = alertId.toLowerCase(Locale.ROOT);
        if (id.startsWith("orb-up")  || id.startsWith("orb_up"))   return isOrbUpEnabled();
        if (id.startsWith("orb-down")|| id.startsWith("orb_down")) return isOrbDownEnabled();
        if (id.startsWith("st-adx")  || id.startsWith("stadx"))    return isStAdxEnabled();
        if (id.startsWith("swift"))                                 return isSwiftScanEnabled();
        if (id.startsWith("option-vol-st") || id.startsWith("option_vol_st")) return isOptionVolStEnabled();
        return true;
    }

    synchronized void save(Update update) throws IOException {
        if (!revision.equals(update.revision()))
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        var changes = update.changes();
        if (changes == null || !KEYS.containsAll(changes.keySet()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var next = new LinkedHashMap<>(current);
        changes.forEach((k, v) -> {
            if (v == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            next.put(k, v);
        });
        // Only write keys that differ from default (true), keeping the file minimal.
        var overrides = new TreeMap<String, Boolean>();
        next.forEach((k, v) -> { if (!v) overrides.put(k, false); });
        Files.createDirectories(file.getParent());
        OptionReport.write(file, json.writeValueAsString(overrides));
        current = Map.copyOf(next);
        revision = UUID.randomUUID().toString();
    }
}
