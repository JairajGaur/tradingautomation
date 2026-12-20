# Context update — October 20, 2026

User superseded the option-contract implementation with a stock-only adaptation after seeing no signals. Updated `tradingview/option-vol-st.pine` in place, retaining filename for existing links. All contract inputs/requests removed. Base stock ST7/2 and EMA20 checks mirrored: bullish UP/rising line and >=EMA; bearish DOWN/falling line and <=EMA. Retained directional stock M1/M30 EMA9/20, M5/M15 ST3/3, M15 HA, RTH pivot clearance, volume/cap toggles and M1 EMA episode latch. Green UP/red DOWN arrows and prior regular daily P/S1/S2/R1/R2. No application config changes.

README documents confirmation timing, mandatory M1 episode state, RTH-only arrows, stock-feed/daily-session differences, and unverified TradingView compilation. Stock adaptation is not parity with bot option alerts.

Obsidian synchronization remains pending because the vault is outside permitted writable roots. Reuse existing October19 option switches/EMA rearming concept notes when synchronizing. This Pine indicator is application code, not report material.

Added reusable right-edge P/S1/S2/R1/R2 labels with tick-formatted prices, matching colors, and visibility tied to Show daily levels. No pivot formulas or signal rules changed. Pine compilation remains unverified.

Visual refinement: replaced stepped chart plots with five current-session horizontal rays from09:30ET extending right. Labels now include Support/Resistance descriptions, price, larger text, configurable12-bar offset and line width. Large green BUY up/red SELL down arrows and optional signal candle coloring. Historical pivot values retained in Data Window; eligibility/formulas unchanged. Pine compile/render remains unverified.

Added visible base stock Supertrend, default length7/factor2, sharing existing base signal inputs and f_st calculator on the same extended-session M1 stock series. Green UP/red DOWN broken-line plots, Show Supertrend visibility toggle; higher-ST confirmation and signal conditions unchanged. Current plot can move intrabar; arrows remain confirmed. Pine compilation/render unverified.

Direction visuals revised per user: large filled triangle arrowheads without BUY/SELL text, at explicit price coordinates low−gap/high+gap. Gap=max(2ticks, ATR14×0.08), configurable under Signal appearance. Signal eligibility and candle colors unchanged. Pine rendering remains unverified.

Screenshot-driven arrow fix: replaced large triangle plotshapes with normal-size solid Unicode ⬆/⬇ plotchar glyphs at the same explicit candle-relative prices. Narrow shaft/head avoids the large triangle footprint. Signal logic unchanged; TradingView glyph rendering remains unverified.

User requested reversion to second arrow style: restored large shape.arrowup/arrowdown, BUY/SELL text, automatic belowbar/abovebar positioning. Removed unused arrow gap input. Retained current pivot visuals, visible ST7/2 and all signal rules. Pine compilation/render remains unverified.

Added user-requested visible EMA600 on extended-session M1 stock closes: orange width2, default-on visibility toggle. Display only; no signal filter or rule changes. Pine compilation/render remains unverified.

Selected-chart-timeframe implementation supersedes prior M1-only constraints: base indicators and episode EMA now run directly on chart OHLCV/session; visible ST7/2 and EMA600 follow selected timeframe. Lower confirmation settings promoted to chart interval, equal-timeframe requests use offset0/lookahead_off, genuinely higher intervals offset1/lookahead_on. Effective intervals displayed in status. Chart ATR14 replaces fixed RTH M5 pivot ATR/staleness check. Intraday RTH bar-open gate retained; daily+ bypasses intraday gate. Prior daily pivots on intraday/daily, prior chart-period pivots above daily avoid lower-timeframe sampling. README rewritten to remove obsolete M1/extended-session assumptions. Existing signal style retained. Pine compile/render remains unverified; Obsidian synchronization pending outside writable roots.

Fixed reported Pine CE10123: all request.security lookahead arguments are now fixed barmerge enum values. Higher-frame offset1 results selected after requests; equal-frame EMA/ST use chart calculations, HA uses explicit offset0/lookahead_off chart request. No conditional enum arguments remain. Pine compilation still requires TradingView verification.

Late-entry revision after TSLA screenshot: added default Early / prior Confirmed mode. Early retains chart EMA episode direction and enabled ST7/2 direction, uses a single close vs EMA20, bypasses ST slope streak and higher EMA/ST/HA gates, requires an EMA cross or enabled ST flip within3chart bars(ages0–2). Pivot/volume/ATR gates and bar-close signaling remain. Confirmed preserves prior rules. Status identifies current blocking gate family. Existing arrow/pivot/ST/EMA600 visuals unchanged. No claim of measured earlier/better TSLA performance; no historical feed/compile available. Freshness can suppress rather than delay old setups, and EMA latch still controls rearming. No production bot config changes. Reuses prior October19 timing-experiment lesson: faster settings are a hypothesis, not proven quality improvement. Obsidian sync pending outside writable roots.

User requested no consecutive same-direction signals. Added last-plotted-direction guard so BUY/SELL strictly alternate; EMA state resets and new sessions alone do not re-enable identical direction. Only actual plotted opposite signal unlocks it. Both signals/alerts share guard, first direction allowed, suppressed candidates do not consume latch. Status explains waiting for opposite signal. State recalculates on chart reload, no external persistence. Pine compilation remains unverified.
