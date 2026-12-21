# Stock and option history

Open [the local viewer](http://127.0.0.1:8765/). Choose **Latest** for the newest available data or **Apply** for inclusive dates in New York time. Hover over the chart for a bar's values. Use the slider to browse earlier bars. The percentage compares the first open and last close across the returned rows.

The search box accepts a symbol from `src/main/resources/universe.txt`, a timeframe, optional session and date range. Try these queries.

- `SPY M1 RTH`
- `Show NVDA M15 last 7 days`
- `AAPL 5 minute 2026-12-18 PRE`
- `TSLA daily last 90 days`

The parser uses local rules. Days are calendar days. Supported minute intervals are 1, 2, 3, 5, 15, 30, 60, 120 and 240. Calendar codes are D, W, M and Y. Session labels follow standard ET start times, with RTH from 09:30 to before 16:00. Early closes can affect classification. Overnight trading is excluded.

## Option history and replay

Select **Option** under Asset. Choose the underlying, selection date, Call or Put, and strike. The selection date identifies the contracts chosen for that day. The displayed OCC code identifies the exact expiry, side and strike. Changing the chart date keeps that contract fixed. Choose PRE to view only stored bars starting before 09:30 ET. Availability varies by symbol, contract and session. The viewer labels bars starting at 16:00 ET or later as ATH, including products that trade until 16:15. These labels are for comparing data by time of day.

Each weekday job uses a snapshot of `src/main/resources/universe.txt`. It selects the nearest listed expiration on or after the requested session date. The reference price is the stock's 09:30 ET one-minute open. For each side, the nearest listed strike is ATM (higher on ties). The next three higher call strikes and lower put strikes are OTM. Unavailable strikes are never invented. The historical PRE view uses contracts selected retrospectively at 09:30. Avoid treating that selection as information available before the open.

The database stores daily selections in `trading_history.option_selections` and OHLCV by exact OCC contract in `trading_history.option_bars`. Native Webull bars are requested up to 1,200 per timeframe. M2 and M3 are derived from M1. Once a contract expires, its final longer-period candles are retained. Missing bars are left absent. The first selection is December 18, 2026, and selected contracts can have earlier price history. This is a daily sample, not a full chain or a history of quotes, implied volatility or Greeks.

Option history and replay read DocumentDB only. They never call the trading application, select a substitute expiry or issue orders. If DocumentDB is unavailable, the viewer offers Retry.

## Candle replay

Select **Candle replay**, choose the symbol, minute interval, session date and hours, then choose **Load replay**. For daily, weekly, monthly and yearly candles use a date range. Play advances one candle per second at 1×. Pause, step either way, drag the replay position or restart. The second slider scrolls within revealed bars. The viewer downloads the selection once. The chart, table, indicator labels and summaries only show revealed candles.

Replay reads DocumentDB exclusively. If the database is unavailable, restore the local container and press **Retry**. A loaded replay continues in memory. An empty date stays empty. No live quotes are substituted.

EMA 20 and 50 and Supertrend 7/2 are adjustable. Up to 1,200 earlier matching bars seed the calculations within a bounded lookback. A dash means the indicator needs more bars. Filtering hours changes the warmup and the indicator values.

Choose **All hours** for shaded session comparisons. PRE runs from 04:00 to 09:30, RTH from 09:30 to 16:00 and ATH from 16:00 to 20:00 Eastern. ETH includes PRE and ATH. Its volume excludes RTH, while its price change spans the first visible extended open to the last visible extended close. These standard boundaries do not adjust for early closes.

## Data sources

Stock minute requests first check the updated application's loopback snapshot at port 8080. This reads the existing cache without broker calls or cache mutations. The viewer uses matching completed bars from a current snapshot or falls back to DocumentDB for an empty, stale or unavailable snapshot. Calendar queries use the archive. A partial cache response is not merged with older history. Check the source badge and actual first and last timestamps. Explicit dates never silently shift to another day.

The stock archive lives in `trading_history.stock_bars` on 127.0.0.1:10260. Each document groups one ticker and timeframe by Eastern day, month or year. Fields under bars use t followed by epoch milliseconds. Prices are decimal strings and volume is a long. Repeated timestamps are updated in place. M2 and M3 use the application's M1 resampler. No gaps are filled. Validate coverage before replay or indicator warmup.

## Offline use

Run from the repository root. The reader returns chronological application Candle objects for inclusive dates. It does not contact Webull.

```sh
./gradlew installArchive
scripts/history-archive read SPY M1 2026-12-18 2026-12-18
scripts/history-archive read SPY261218P00717000 M1 2026-12-18 2026-12-18
./gradlew archiveTest --tests '*HistoryArchiveTest'
```

For Java analysis in the archive source set, use the following pattern.

```java
try (var archive = new HistoryArchive()) {
    List<Candle> bars = archive.read("SPY", "M5", fromDate, throughDate);
}
```

Keep the reader outside live trading, alert and execution services. The normal application jar has no archive code or MongoDB driver.

## Scheduled imports on this Mac

The login agent checks at login, on wake after a missed calendar tick, and every five minutes. Weekday sessions enter the local queue at 20:20 New York time. If the Mac was asleep or logged out, the next check queues each missed weekday using the universe available when it wakes. The verified initial import covers December 18, 2026. The first new session due is December 21.

The queue works without Docker. In daytime the agent writes only local queue files. Webull downloads wait for weekends or 20:10–03:00 ET. Keep the Mac logged in and awake during some part of that window. Docker Desktop, the documentdb container, internet and market-data credentials must be available to finish. The agent respects a stopped container. Restoring Docker allows the next eligible check to resume.

Each date has its own stock open and option selection. The worker requests bounded intraday bars when the recent 1,200-bar window does not cover the date. It saves successful batches in `trading_history.eod_progress`. A failed or interrupted batch is retried and repeated timestamps are updated in place. If SPY and QQQ both have daily bars before and after a missing weekday, the worker treats it as a market closure. A possible holiday can stay pending until the next trading session. Incomplete responses stay pending. Minute data outside the conservative 179-day recovery window and unavailable historical contracts cannot be guaranteed. Check the log for unresolved dates.

The `queued-through` file tracks discovery, not successful imports. Pending and completed files contain the symbol lists. Keep those files when updating the software.

```sh
ls ~/DocumentDB/history/pending
ls ~/DocumentDB/history/completed
tail -30 ~/DocumentDB/history/sync.log
launchctl print gui/$(id -u)/com.tradingautomation.history.sync
docker start documentdb
# Run the queue check now with the usual time gate
launchctl kickstart gui/$(id -u)/com.tradingautomation.history.sync
# Manual recent-window refresh only, independent of the queue
scripts/history-archive sync
# Options only, using the most recent archived stock session
scripts/history-archive options
# Request the larger recent stock window for all native intervals
scripts/history-archive seed
```

The viewer uses ~/DocumentDB/history/runtime. The updated scheduler uses a separate ~/DocumentDB/history/sync-runtime and the same certificate at ~/DocumentDB/localhost.pem. To update just the scheduler from the repo, run `./gradlew installArchive` then `python3 -B scripts/install-history.py --update-sync`. This preserves the queue. A changed server certificate requires verifying and updating the pin before restarting the viewer. Keep ~/DocumentDB/.env private. To disable the agents for this login, run the following commands.

```sh
launchctl bootout gui/$(id -u)/com.tradingautomation.history.sync
launchctl bootout gui/$(id -u)/com.tradingautomation.history.viewer
```

For permanent removal also move both com.tradingautomation.history.*.plist files out of ~/Library/LaunchAgents. To redeploy, unload both agents, move the old plists and runtime directory aside, rebuild with ./gradlew installArchive and run python3 scripts/install-history.py. No trading application restart is needed to refresh the archive tools.
