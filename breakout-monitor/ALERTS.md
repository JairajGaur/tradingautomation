# Watchlist alerts

The existing local.watchlist.breakout LaunchAgent runs monitor.py. During weekday sessions it polls around eight seconds after each minute. The Mac must be awake and the local data service must be running. Universe changes are picked up each minute. The first 30 minutes establish levels, early checks start at 10:01 ET and the last 16:00 close can be processed until 16:05. There is no holiday calendar. Missing required bars suppress the affected setup.

For each symbol the scanner checks the prior six completed five-minute bars. An early warning uses a price within 0.15% of the previous high or low, or beyond it. For an unfinished five-minute bar at least one minute old, the volume estimate is volume so far multiplied by 300 divided by elapsed seconds. Completed bars use actual volume. Both are relative to the average of the six preceding bars. A provisional DI crossover can disappear.

Reversals require a directional crossover and 1.25× volume. Continuations require the same directional lead for two 15-minute bars, rising ADX of at least 25 and 1.5× volume. Both require three completed one-minute Supertrend readings in the same direction with two consecutive increases for long or decreases for short.

Confirmations require an actual five-minute close strictly beyond the level and completed 15-minute direction. A fresh confirmed reversal can validate a prior breakout inside its 15-minute period if the latest completed five-minute boundary still shows price beyond the level and the same Supertrend direction. Early warnings never suppress confirmations. One per stage, symbol and direction per 15-minute interval. Confirmations can arrive without an early warning. Delivery uses the pinned Telegram destination. A failed delivery is not marked sent. The separate fixed-price monitors have independent state.

Preview without sending with python3 -B monitor.py --check. Run the offline checks with python3 -B -m unittest test_stages. Do not run a second live instance. status.log contains the time, universe size, detailed checks, deliveries and errors. An empty alerts list is normal when no new setup qualifies.
