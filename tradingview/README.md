# Stock Vol ST for TradingView

Replace all Pine Editor contents with `option-vol-st.pine`, including its first line `//@version=6`. Save and add to a standard time-based stock chart. The filename is retained from the original option adaptation; all data is stock-only.

## Chart timeframe

Base signals, visible Supertrend7/2, EMA600, EMA9/20 episode rearming, volume and ATR calculations use chart OHLCV at the selected timeframe and session. On M5, EMA600 spans600five-minute candles; on daily it spans600daily candles. Changing chart interval/session recalculates history and episodes. Plots can move intrabar; arrows only appear on confirmed bar closes.

Additional confirmation settings default to EMA30min, ST5min/15min (length3/factor3), and HA15min. Each setting below the chart timeframe is promoted to the chart timeframe. Equal-timeframe confirmation uses the current completed chart bar; higher-timeframe confirmation uses the previous completed target bar with an offset and lookahead_on. The status box shows actual effective intervals. To retain genuinely higher confirmations on hourly/daily charts, select larger settings in Inputs.

Examples:

| Chart | Base / EMA600 | EMA confirmation | ST confirmations | HA |
|---|---|---|---|---|
| 1min | 1min | 30min | 5min /15min |15min |
| 5min | 5min | 30min | 5min /15min |15min |
| 15min |15min |30min |15min /15min |15min |
| 1hour |1hour |1hour |1hour /1hour |1hour |
| Daily |Daily |Daily |Daily /Daily |Daily |

TradingView reference: https://www.tradingview.com/pine-script-docs/faq/other-data-and-timeframes/ . This avoids sampling a lower timeframe using request.security as a substitute for chart-bar calculations. Higher intervals need not align exactly with chart boundaries, so their latest available confirmation is evaluated at the chart close.

## Entry timing

**Early is now the default**, added after the user reported late signals. Select Confirmed under Entry timing to restore the previous all-confirmation rules.

| Rule | Early | Confirmed |
|---|---|---|
| Chart EMA9/20 direction | Required | Required |
| Chart ST7/2 direction, if enabled | Required | Required |
| ST line slope streak | Bypassed | Existing configured streak |
| Close vs chart EMA20, if enabled | Current close only | Existing configured number of closes (default2) |
| Trigger freshness | EMA9/20 cross or enabled ST7/2 flip within3chart bars | No fresh trigger required |
| Higher EMA/ST/HA confirmation | Bypassed | Existing enabled intervals must all agree |
| Pivot clearance | Existing switch/threshold | Existing switch/threshold |
| Volume and candle ATR cap | Existing switches/thresholds | Existing switches/thresholds |

Early freshness includes trigger bar(age0) and next2bars for default3. Both the EMA direction and enabled base signal checks must still agree before plotting. An ST flip counts only from the opposite initialized direction, not the initial warmup state. If ST is disabled, only EMA crosses trigger Early. A late pivot/volume recovery after the window expires does not trigger an old setup. Increase the window deliberately if needed. A cross/flip outside RTH can qualify within the window after entry hours begin; no separate session reset is added.

**Signals strictly alternate BUY → SELL → BUY.** After a plotted BUY, another BUY is blocked until a qualifying SELL actually plots (and vice versa). An opposite EMA cross or ST flip alone does not unlock the same direction. This alternation persists across session boundaries within the loaded chart history; script reloads recalculate from the available history. The first qualifying direction is allowed. Opposite signals must meet the same entry/quality gates; suppressed repeated directions do not consume an EMA episode.

The existing one-signal-per-directional-chart-EMA-episode rule also remains: equality/opposition rearms; unavailable EMA preserves consumed state. A new ST flip alone does not rearm an already-consumed EMA episode. Confirmed mode allows its first qualifying signal without a fresh crossover; Early requires a recent trigger. Pine consumes when plotting, independently of alert delivery.

Both modes wait for the chart candle to close. No use of developing higher-timeframe values is added. Earlier eligibility does not establish better performance; more reversals are possible. No broker/TradingView historical comparison or TSLA timing measurement was performed. The screenshot identifies configured slow gates but cannot establish which gate blocked each historical signal. The status panel now explains the current blocking family (chart rules, freshness, higher EMA/ST/HA, pivot room, or consumed episode).

## Other behavior and visuals

- Intraday signals require a bar opening within09:30–16:00New York weekdays. Daily/weekly/monthly bars bypass the intraday-hours check. Intraday bars crossing session end are evaluated at their chart close, not truncated at16:00.
- Optional volume filter: session floor500 and rising volume across10chart bars, default OFF. On daily/higher charts the volume floor refers to the current chart bar; on intraday charts it accumulates chart-day volume. Optional candle range/ATR cap3 defaults OFF.
- Large green BUY up/red SELL down arrows, with optional signal-candle coloring. Visible ST7/2 is green/red; EMA600 is orange and display-only. Visibility toggles are under Signal appearance.

Create or recreate alerts using Bullish signal / Bearish signal, Once Per Bar Close, after changing the script/timeframe.

## Pivots

Intraday and daily charts use previous completed regular-session daily H/L/C for P/S1/S2/R1/R2. Charts above daily use the previous completed chart-period regular-session H/L/C (weekly on weekly, monthly on monthly), explicitly named Prior-bar Pivot. Daily inputs are never sampled through a lower-timeframe request on a weekly/monthly chart.

Five current-period horizontal rays extend right. P is solid yellow; resistance dashed red; support dashed green. Larger labels show name and tick-formatted price. Line width and label offset are configurable; leave chart margin for labels. Only the latest set is drawn; historical values remain in the Data Window.

Pivot clearance uses chart close and **chart ATR14**: require0.5ATR to the nearest directional pivot. BeyondR2/S2 passes with no defined further boundary. Missing pivots/ATR blocks enabled clearance. No pivot bias/retest rule. This replaces the former fixed RTH M5 ATR check so it works at the selected chart interval.

## Validation and limits

No connected Pine compiler/editor is available; TradingView compilation, visual appearance and live/history signal behavior remain unverified. Java build/test checks are separate and do not validate Pine. Broker data/recovery/quality policies, indicator seeding, precision and session aggregation are not reproduced. TradingView accepts previous regular daily bars including early closes, unlike the bot's full-session requirement. This stock adaptation is not parity with option alerts. No production app settings were changed.

Compiler compatibility: all lookahead arguments are literal barmerge enum values; current/chart vs confirmed higher-frame results are selected after requests, avoiding CE10123 from a series-valued conditional lookahead.
