# USATickersAlert momentum alerts

The watchlist LaunchAgent reads the existing universe. The original reversal evaluation and thresholds remain in stages.py. The monitor discards the old continuation outputs. Reversals and momentum now have separate duplicate ledgers. Both alerts may therefore appear on the same symbol.

Momentum uses regular-session 15-minute EMA20 and EMA50 from 600 bars. A confirmed crossover must precede the signal and remain aligned. Established trends can persist across sessions. LONG requires EMA20 above EMA50, 5-minute +DI above −DI and two consecutive increases in a bullish one-minute Supertrend. SHORT reverses all three conditions. No ADX minimum. SPY and QQQ relative to today's open and estimated session VWAP are context only.

The prior six completed five-minute candles define volume and range. Early warnings require proximity within 0.15% or beyond the boundary, projected volume at least 1.5× and forming 5-minute DI. Confirmations require a close strictly through the boundary with actual 1.5× volume and closed 5-minute DI. Warnings can disappear. Confirmation does not depend on a warning. Both use completed 1-minute Supertrend readings. A missing input prevents a signal. The market service and Mac must be running.

Use python3 -B -m unittest test_stages test_momentum for offline checks. Use python3 -B monitor.py --check during market hours for a preview. The alert monitor never sizes positions or places trades. The $5,000 balance is only for simulations.
