package com.trading.option.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.core.env.Environment;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Journal preferences for scheduled market alerts only. Execution notifications are separate. */
public final class NotificationControl {

    private static final Map<String,String> TYPES = Map.of(
            "orb-up","orb-up-enabled", "orb-down","orb-down-enabled", "st-adx","st-adx-enabled",
            "swift-trend","swift-scan-enabled", "option-vol-st","option-vol-st-enabled");

    private static final Map<String,String> DEFAULTS = Map.of(
            "telegram-enabled","app.notifications.enabled",
            "desktop-enabled","app.notifications.desktop-enabled",
            "alerts-enabled","app.alerts.enabled",
            "orb-up-enabled","app.alerts.orb.up.enabled",
            "orb-down-enabled","app.alerts.orb.down.enabled",
            "st-adx-enabled","app.alerts.st-adx.enabled",
            "swift-scan-enabled","app.alerts.swift-scan.enabled",
            "option-vol-st-enabled","app.alerts.option-vol-st.enabled");

    record View(String revision, Map<String, Boolean> values) {}
    record Update(String revision, Map<String, Boolean> changes) {}

    private final Path file;
    private final ObjectMapper json = new ObjectMapper();
    private volatile Map<String, Boolean> current;
    private volatile String revision = UUID.randomUUID().toString();

    NotificationControl(Path journalDirectory, Environment env) throws IOException {
        file = journalDirectory.resolve("notification-overrides.json");
        var values = new LinkedHashMap<String,Boolean>();
        DEFAULTS.forEach((key,property) -> values.put(key,env.getProperty(property,Boolean.class,false)));
        if (Files.exists(file)) {
            // The previous editor persisted only unchecked boxes. A saved {} meant all checked.
            try {
                var node = json.readTree(Files.readAllBytes(file));
                if (node == null || !node.isObject()) throw new IOException("Invalid alert preferences");
                var saved = new LinkedHashMap<String,Boolean>();
                for (var key : DEFAULTS.keySet()) {
                    if (node.has(key) && !node.get(key).isBoolean()) throw new IOException("Invalid alert switch");
                    saved.put(key,node.path(key).asBoolean(true));
                }
                values.putAll(saved);
            } catch (IOException invalid) {
                // A damaged file must not turn on alerts or prevent position supervision.
                values.replaceAll((key, value) -> false);
                System.getLogger(NotificationControl.class.getName()).log(System.Logger.Level.WARNING,
                        "Unreadable journal notification settings. Market alerts paused until saved.");
            }
        }
        current = Map.copyOf(values);
    }

    synchronized View view() { return new View(revision, current); }

    public boolean isTelegramEnabled() { return current.get("telegram-enabled"); }
    public boolean isDesktopEnabled() { return current.get("desktop-enabled"); }
    public boolean isAlertsEnabled() { return current.get("alerts-enabled"); }

    public boolean allows(String id, boolean configured) {
        var snapshot = current;
        var key = TYPES.get(id);
        return snapshot.get("alerts-enabled") && (key == null ? configured : snapshot.get(key));
    }

    synchronized void save(Update update) throws IOException {
        if (!revision.equals(update.revision()))
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        var changes = update.changes();
        if (changes == null || !DEFAULTS.keySet().containsAll(changes.keySet()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var next = new LinkedHashMap<>(current);
        changes.forEach((k, v) -> {
            if (v == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            next.put(k, v);
        });
        // Save both true and false so startup defaults cannot mask an explicit choice.
        Files.createDirectories(file.getParent());
        OptionReport.write(file, json.writeValueAsString(next));
        current = Map.copyOf(next);
        revision = UUID.randomUUID().toString();
    }
}
