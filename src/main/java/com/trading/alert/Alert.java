package com.trading.alert;

import java.util.List;

/**
 * A pluggable market alert. Each alert is a self-contained rule that the
 * {@link AlertEngine} runs on a schedule over the ticker universe.
 *
 * <p>Contract:</p>
 * <ul>
 *   <li>{@link #id()} — stable identifier, used for dedupe keys and logs.</li>
 *   <li>{@link #isEnabled()} — startup default when no journal preference applies.</li>
 *   <li>{@link #timeframesNeeded()} — timeframes the engine should batch-prefetch
 *       (via the shared BarDataManager) before calling {@link #evaluate}.</li>
 *   <li>{@link #evaluate(List)} — read bars from the shared BarDataManager ONLY (never
 *       fetch separately) and return the current hits. The engine handles dedupe and
 *       delivery, so an alert simply returns the current state each run.</li>
 * </ul>
 */
public interface Alert {

    /** Stable id (e.g. "st-adx"). */
    String id();

    /** Startup default for this alert. */
    boolean isEnabled();

    /** This alert's own message prefix, prepended to its notifications (may be empty). */
    String messagePrefix();

    /** How often (minutes) this alert should run — its own cadence (min 1). */
    int scanIntervalMinutes();

    /**
     * The Telegram chat/channel id this alert's notifications are delivered to. Each alert
     * owns its channel (channels may be the same or different across alerts, by config) —
     * there is NO shared/common channel. The {@link AlertEngine} routes each hit from this
     * alert to this id. A blank destination skips Telegram but allows desktop banners.
     */
    default String channelId() { return null; }

    /**
     * When true, a fired hit is LATCHED — the engine won't re-alert the same
     * {@code alertId|ticker|state} even if the condition stops and later recurs. Suits
     * once-per-day events (e.g. ORB breakouts). When false (default), the engine clears
     * dedupe when a ticker stops matching, so a fresh recurrence re-alerts (suits
     * continuous state alerts like ST+ADX).
     */
    default boolean latched() { return false; }

    /** Stable delivery identity; option groups use stock + side instead of a single OCC. */
    default String dedupeKey(AlertHit hit) { return hit.ticker(); }

    /** Called after the sender accepts a delivery attempt; evaluation alone must not consume cooldown. */
    default void onDeliveryAttempted(AlertHit hit) {}

    /** Timeframes this alert reads, so the engine can batch-prefetch them once. */
    List<String> timeframesNeeded();

    /**
     * Evaluates the alert across {@code universe} and returns the current hits.
     * Must read bars only from the shared BarDataManager (no separate fetching).
     */
    List<AlertHit> evaluate(List<String> universe);
}
