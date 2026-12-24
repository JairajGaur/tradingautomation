# Trading Automation — project overview

Read this first for work in `tradingautomation`. It supersedes the original root `STEERING.md`.
Updated for 1.0.2. Settings below describe the checked-in `src/main/resources/application.yml`.
Check environment overrides and journal settings before inferring what a running instance does.

**Options execution defaults to Supertrend 7/3 for entry and 7/2 for stop-loss (SL).**
The first number is the ATR period and the second is the multiplier. Both paper and
broker execution use these settings independently of the shared alert configuration.

## Which code runs?

Java 17, Spring Boot 3.3.4, Gradle, package `com.trading` under `src/main/java`.
Session times use America/New_York (ET). The application has independent trading and alert paths.

| Path | Checked-in behavior | Start tracing at |
| --- | --- | --- |
| Equity strategies | `app.engine.mode=LIVE`, scheduled trading **off** | `service/TradingOrchestrator` |
| Market alerts | Master on, ORB up/down and option-vol-st on, ST+ADX and Swift off | `alert/AlertEngine` |
| Options simulation | Webull paper worker starts when `app.option-execution.enabled=false` (default) | `option/execution/PaperMonitor` |
| Broker options | Disabled by default, route defaults to `PREVIEW` when enabled | `option/execution/OptionExecutionController` |
| Local journal | Webull UI at `/options/journal`, access requires authentication | `option/execution/OptionJournalController` |

**The equity trading switch only controls the equity loop.** Manual endpoints, options workers,
alerts and broker reads have separate controls. Starting Spring can start workers and contact
Webull. Use focused offline tests for routine verification.

## Configuration and broker access

- `config/AppProperties` binds shared `app.*` settings. For `app.option-execution.*` also
  inspect `OptionSessionPolicy`, `OptionEngine.Rules`, `OptionLimits` and `OptionExecution.Settings`.
- `broker.provider=webull`. `config/BrokerProperties` binds `broker.webull.*`.
  `broker/BrokerClient` abstracts market and broker calls. `webull/WebullV3Client` uses
  signed Webull OpenAPI v3 requests over OkHttp. `WebullApiProperties.resolvedApiHost()`
  honors a configured endpoint override, otherwise PAPER selects sandbox and LIVE production.
  These are engine modes, independent of Spring profiles and the Java options simulator.
- `CredentialsValidator` requires `WEBULL_APP_KEY` and `WEBULL_APP_SECRET`. Keep credentials,
  tokens, journal contents and broker responses out of documentation and commits.

## Market data and indicators

- [Stock and option history](../../HISTORY.md) runs in separate archive JVMs. The local viewer
  on 127.0.0.1:8765 can peek at current minute bars via loopback GET
  `/api/viewer-cache/{ticker}/{frame}` without fetching or populating the cache.
  Stock history can fall back to DocumentDB. Option history and candle replay use only DocumentDB
  with prior warmup for replay EMA and Supertrend.
  The read-only `/playbook` page embeds [the setup rules](../../OPTION-SETUPS-PLAYBOOK.md)
  during `processArchiveResources`. The built `archive/playbook.html` also works offline.
  ETH is a viewer filter for PRE plus ATH. The macOS login agent runs
  `scripts/history_recovery.py` every five minutes and on login, queuing weekdays
  due by 20:20 ET with universe.txt snapshots even if Docker is unavailable.
  `RecoveryJob` only downloads off-hours, checkpoints batches in eod_progress,
  and recovers dated Webull stock bars plus daily option selections per root (nearest
  listed expiry, 09:30 ET stock open, ATM plus three OTM strikes per side). Option bars
  use exact OCC codes in a separate collection. Keep archive dependencies outside
  the trading runtime.

- `MarketDataService` supplies oldest-first `model/Candle` series. `BarDataManager` caches
  and batch-prefetches stock bars by ticker and timeframe. `OptionBarDataManager` handles
  OCC contracts separately. Check `BarQuality` for freshness, gaps and completed bars.
- `TimeframeSupport` defines the 1,650-bar request limit and native minute intervals
  M1/M5/M15/M30/M60/M120/M240. `BarResampler` builds synthetic intervals such as M2/M3
  from M1. Budget roughly 1,650/n buckets per M1 request for an Mn series.
- `indicator/SupertrendCalculator` uses Wilder ATR and sticky bands. The shared
  `SupertrendService` uses **7/2**. Options execution has independent constants below.
  Reuse existing EMA, ADX and Supertrend calculators and preserve BigDecimal price math.
- `GET /api/pivots/{ticker}` uses `StockPivotService` and `DailyPivotCalculator`.
  P, R1/R2 and S1/S2 derive from the preceding complete regular session's high, low
  and close. Check availability and source session before using the levels.

## Options execution and simulation

Start in `option/execution/`. Both paths use `OptionEngine` for strategy and portfolio
policy. The option-vol-st alert has a separate signal pipeline. Changing its filters
does not change execution entries.

- `OptionMarketData` warms the existing M1 option cache in batches for the selected
  strikes. Missing contracts fall back to the same per-symbol reader. The scan log
  separates short histories and missing contract minutes from intervals without scans.
  Session checks count attempted scans. The worker never orders on skipped minutes.
  `scripts/market_awake.py` is an opt-in macOS idle-sleep guard (preview by default).
  It does not wake a sleeping Mac, change power schedules or start any worker.
- `OptionSignals` checks stock direction against
  EMA600, including break confirmation after a side change. Each scan rebuilds minute
  directions from its completed stock window so a restart or a different prior scan
  sequence cannot change confirmation for identical input. The execution cache retries
  incomplete 15-minute M1 option windows in throttled batches of up to 20 selected strikes,
  once per strike per minute. Only complete broker windows replace recent completed bars.
  Unresolved gaps still block entry. Option entries use consecutive
  M1 data. When the directional `volume-filter` is on (default), they also require
  activity and relative volume. Off skips those volume thresholds and still requires
  consecutive completed minutes. Then **7/3 Supertrend** UP on two bars with a rising
  line, a close above the flip high, EMA9 above rising EMA20 and two closes above EMA20.
- `EntryGuardrails` filters automatic Fresh, Reversal and Continuation candidates before
  notifications and orders. It uses the latest completed stock M5 ADX(14) from complete
  five-minute buckets of extended-hours M1 history. `min-stock-adx` defaults to 20
  (0 disables). Missing current data or insufficient warmup blocks these candidates.
  `require-new-flip-after-loss` defaults on. Fresh and Continuation need a new option
  7/3 flip after a losing stop on the same underlying and side, even across strikes.
  Reversal retains the existing contract-specific rules. Wick, manual entries and
  open-position management are unchanged. Both controls are in the journal.
- **Initial and trailing SL** use the **7/2** line from `OptionSignals.stopLine()`,
  which requires positive volume and direction UP. `OptionPlan.protectiveStop` applies
  the configured buffer (default 5% below the line) and rounds down to cents.
  `OptionEngine.nextStop` never lowers the existing stop. See
  `OptionPortfolioTest.breakoutKeepsThreeAndStopsUseTwoWithoutLoosening`.
- `SetupEvaluator` classifies completed bars in Java in priority order **wick, reversal,
  fresh, continuation**. The enabled setup list applies after classification. No Python
  subprocess is required. See `OPTION-SETUPS-PLAYBOOK.md` for examples and inspect
  `OptionEngine.eligibleFlip` for re-entry restrictions after stops.
- Defaults cover SPY, QQQ, IWM, SPCX, TSLA and NVDA. Before rollover, prefer a listed
  same-day expiry. Only configured next-day symbols can use tomorrow as fallback.
  With guardrails, rollover selects the next listed expiry. Regular full-day defaults
  are 09:30 entry start, 14:30 roll, 15:45 entry cutoff and 15:50 exit.
- `PaperMain` uses `PaperOptionBroker` for simulated fills. **Paper guardrails default
  off**. This mode skips the intraday expiry roll and entry distance check, and uses
  the research cutoff one minute before close for both entry cutoff and flattening.
  Compare effective settings before comparing paper results with broker execution.
- `OptionPlan` builds orders. `OptionLifecycle` reconciles fills, protective orders,
  cancellations and exits. `OptionLedger` persists session state and `OptionReport`
  publishes results. Preserve journal state across restarts and reconcile with broker
  state before retrying uncertain orders.
- Enabling broker execution replaces the simulator. `/api/options/execution` exposes
  session, preview, bracket, tighten, cancel-entry and halt operations. `OptionMonitor`
  additionally requires automation enabled and runs serially every 10 seconds.
  `PREVIEW` skips automated trading. SANDBOX and LIVE require matching engine mode,
  host, resolved account and an absolute journal path. Review `OptionExecution.arm()`
  and `WebullOptionOrders` before changing routing. LIVE entry requires equity trading
  off, live confirmation, automation, liquidation, trailing and stop replacement.
  `OPTIONS_LIVE_TRIAL` feeds multiple switches. A sandbox verification flag alone
  provides no evidence that a sandbox test ran.

### Journal and runtime controls

The journal requires loopback access and HTTP Basic authentication with user `journal`
and an option execution control token of at least 32 characters. Edits require matching
origin and `X-Journal-Edit: 1`. `JournalSettings` persists `strategy-overrides.json` and
uses `PAPER_ENTRIES_PAUSED` and `LIVE_ENTRIES_PAUSED` markers. Pausing new entries
leaves position management separate. `NotificationControl` persists
`notification-overrides.json`. Check the active journal directory when settings survive
a restart. Paper Telegram delivery also verifies the configured channel against
`channel.sha256` and retains unsent messages in the journal outbox.

### Directional strategy rules

New trading rules must support independent CALL and PUT configuration in the journal,
side-by-side comparison, validated persistence, scan explanations and shared paper/broker
evaluation. Add new settings to JournalSettings.BASE or DirectionRules.DEFAULTS and
the editor. Only explicit portfolio, reconciliation and session settings belong in
DirectionRules.GLOBAL. Account-level `contracts` (default 1, range 1–100) sets the
quantity on every new CALL and PUT ticket. Open tickets keep the quantity stored
at entry. Cash, buying power, P&L and broker reconciliation all use that ticket
quantity. Account-level `size-by-risk` defaults off. When on, `contracts` is the
maximum and a new ticket uses the largest quantity that fits strategy cash,
live buying power, and remaining daily drawdown for the initial stop-loss
dollars. If 2 contracts do not fit, the engine tries 1 and skips the entry when
1 does not fit. Off keeps the fixed `contracts` quantity. Account-level `stop-after-target` defaults off. When on, the first
closed trade that exits at its profit target halts new entries for the session;
open positions stay managed. Off keeps the prior behavior of continuing after a
target exit. Test both sides, disabled states and old journal inheritance.
Existing unprefixed settings remain defaults. Never migrate by writing live overrides.

Stock + Option retains legacy checks. Custom allows independently switching EMA600,
its break confirmation and M15 trend. Option Only keeps named option setups. Plain
Option skips named setups. Both option modes still need a current spot for strike
selection and valid option signals and stops. Only PUT supports the wick exception.
A disabled direction blocks entries and cancels pending entries without closing holdings.
A missing simulated minute leaves the prior protective stop intact.

The optional per-direction **Continuation · stock trend** gate applies only to the
Continuation option classification. It is off for inherited journals. The opening
candle of the shortest configured stock timeframe must point in the trade direction,
and a configurable majority of M3/M5/M15/M30/M60 (three of five by default) must have
directional opening and latest completed RTH candles with two aligned stock
Supertrend bars (default 7/2), a favorably sloping line and current price on the proper
side. Confirmation buckets align from 09:30 ET. Missing or unfinished buckets never
vote. The current stock must stay on the correct side of its session open. The
optional maximum retracement defaults to 30% of the favorable excursion from the
open, checked at each completed M1 close from the earliest possible majority. Zero
disables the pullback check. Evaluate only with completed data at the signal time,
reuse the existing M1 and M15 sources, and cache the result per stock/direction for
the scan. The Continuation-only ADX override defaults to −1 (inherit), 0 bypasses it,
or enter a separate threshold. Fresh, Reversal, Wick and other existing rules keep
their original ADX behavior. Option Only and Plain Option bypass stock filters.

The optional per-direction **stock Supertrend side gate** is off for inherited
journals. When on, completed stock ST(7,2) on the configured timeframe (default 5
minutes, must divide 60, buckets aligned from 09:30 ET) must be UP to play CALL
and DOWN to play PUT. Missing or unfinished buckets block that side. Option Only
and Plain Option bypass this stock filter.

Select **Sustained Supertrend** in the same directional journal group to use the
first established RTH ST direction instead of opening candle direction and the
session-open retracement limit. By default, either M3 or M5 must establish the
trade direction by the close of a completed bar no later than 09:45 ET. The
establishment window and anchor selection are configurable per direction. A frame
already aligned on its first regular candle is established at that candle's close.
Once a completed frame flips against the direction, it is disqualified for the
rest of the session. At entry a majority must still have two aligned completed
ST bars and the stock must be on the correct side of each voting ST line. Higher
frames can establish when their complete bars become available. Optional slope
uses the existing setting. The opening method remains the default for inherited
journals, and Fresh, Reversal and Wick retain their option checks.
The optional price structure check uses the last two confirmed swing highs and
last two confirmed swing lows on each voting timeframe. CALL requires both to
increase and PUT requires both to decrease. The default pivot confirmation is two
completed bars on each side, with a 30-bar lookback. Fresh and Reversal can instead
require a green option confirmation above the ST flip high with upper wick no
larger than its body. When enabled, their initial stop is one tick below the
option ST flip low, tightened by the configured initial risk cap, with subsequent
protection using the existing Supertrend and account-level profit-lock steps
(`protection-steps`, shared by CALL and PUT). Independent paper
add-ons may open one Reversal and one Continuation on an active same-side Fresh
position, each with its own ticket and stop. The broker capability remains off
until aggregate same-contract holdings and independent brackets can be reconciled.
The optional directional `reversal-reentry-after-stop` rule permits a newly
qualifying Reversal on the same option ST flip following an option stop. Its
actual confirmed EMA20 pullback candle must begin after the recorded exit. A new
signal key identifies the preceding stop, preventing duplicate entries while
allowing a genuinely new setup. Fresh and Continuation keep their existing
re-entry rules. The option defaults off for inherited journals and the archive
comparison can test it with `ARCHIVE_PAPER_REVERSAL_REENTRY=true`.
The optional directional `reversal-intraday-wick-pullback` rule recognizes a
recent option ST flip starting at or after a configurable Eastern time (09:45
by default), with reversal EMA crossover separation no greater than five minutes
and flip age five to fifteen minutes. A low touching EMA20 after both events
followed by a strong green close above the retest and preceding highs can qualify
as Reversal. The stock Continuation deadline and swing vote do not apply to
Reversal. All other option entry, stock ADX, initial stop and portfolio checks
remain applicable. Use `ARCHIVE_PAPER_INTRADAY_REVERSAL=true` to test the variant.
Fresh and Reversal option EMA crossover separations are independently configurable
per CALL/PUT direction (`fresh-cross-separation-minutes`, default 3, and
`reversal-cross-separation-minutes`, default 5). The flip-age windows stay 1–3
minutes for Fresh and 1–15 for Reversal. An optional stock M1 EMA9/20 crossover
confirmation supports either setup when the observed stock EMA crossover occurs
at or before the option ST flip and stays
aligned, price remains on the correct side of EMA20 and confirmed M1 swing highs
and lows advance for CALL or decline for PUT. The separate stock-confirmed
Reversal breakout toggle also permits a strong option breakout above the
preceding high after the Fresh window, within the Reversal flip-age window,
without an option EMA20 retest. Ticket re-entry after a same-flip stop still
requires a new actual option pullback or a subsequent ST flip. These options are
directional, default off and use the existing option ST/EMA/volume, stop and risk
checks. Archive comparison overrides specify `ARCHIVE_PAPER_FRESH_CROSS_MINUTES`,
`ARCHIVE_PAPER_REVERSAL_CROSS_MINUTES`, `ARCHIVE_PAPER_STOCK_M1_CONFIRMATION` and
`ARCHIVE_PAPER_STOCK_M1_NO_RETEST`.

For archived comparison set ARCHIVE_PAPER_DAY and ARCHIVE_PAPER_COMPARE=true for
ArchivePaperTest. Both temporary ledgers start at $1,000. The second enables Fresh,
Reversal and Continuation for stock-confirmed calls with the stock ORB gate enabled,
and Plain Option for puts.
ARCHIVE_PAPER_GUARDRAILS=false runs both in research mode without affordability,
position limits, rollover or session loss halts. Optional ARCHIVE_PAPER_SELECTIONS
accepts comma-separated audit or roll selection suffixes. The default single replay
retains its existing $500 settings.

Set `ARCHIVE_PAPER_TRAILING_COMPARE=true` with the session and optional expiry to
compare a 50% target against trailing-only exits on identical $1,000 research
profiles. Both directions use Custom, Fresh/Reversal/Continuation enabled, the
directional Continuation gate on, Continuation ADX off, and ORB, M1 EMA600 and M15
EMA9/20 off. Other journal rules, including an enabled Wick setup, are inherited.
Both profiles tighten the initial option stop to at least 80% of entry (cent-rounded
up), and use the 20/0, 30/10, 40/20 protection steps and normal Supertrend trailing.
The archive-only plan override uses an unreachable bracket target for the
trailing-only run and verifies that every archived option high is below it. A
premium that cannot represent the 20% stop on a cent tick is rejected. Both
profiles retain normal session exits, with no paper affordability or risk halts.
Set `ARCHIVE_PAPER_SYMBOLS=SPY` (or a comma-separated symbol list) to restrict
an isolated replay without editing the saved journal universe.
Set `ARCHIVE_PAPER_CONTINUATION_METHOD=sustained-st` for the trailing comparison
to use the M3-or-M5 15-minute establishment rule, majority ST agreement and
Continuation ADX off. It permits a flat aligned ST line in the paper comparison.
Set `ARCHIVE_PAPER_CUSTOM_SETUP=true` as well to test the confirmed swing structure,
strong option confirmation, flip-low stop with a 20% cap and independent paper add-ons.

### Opt-in opening range, Supertrend and reconciliation

In the options journal, open **Play symbols & guardrails** and choose a direction. The active route and account remain controlled outside the editor. A saved
change applies to the active engine on the next cycle, including open positions.

- ORB is a stock entry gate under **Breakout outside the range**, configurable for CALL and PUT via
  `call-orb-gate` and `put-orb-gate`. When enabled, require a confirmed underlying
  breakout in addition to the selected option setup, including on previews and manual
  bracket requests. Default 5 minutes from 09:30 ET, M1 confirmation. The first outside
  close opens a leg. A directional retest or immediate follow-through beyond the
  breakout candle's extreme confirms it. The gate stays satisfied while the stock
  remains outside on that leg, and resets on return to the range. Missing or zero-volume
  minutes block the gate. Option entries retain Fresh, Reversal, Continuation or Wick
  classification and existing signal keys. ORB alone cannot produce an option entry.
  Legacy `orb` setup selections and `range-gate=true` inherit the new gate unless an
  explicit directional ORB value is saved. Option Only and Plain Option bypass stock
  gates. Stock and option indicators have separate journal groups. ORB market alert
  settings are independent.
- Opening-range fade is a separate stock play under **Fade inside the range**, configurable for
  CALL and PUT via `call-orb-fade` and `put-orb-fade`. Default off. Breakout range
  length is `call-range-minutes` / `put-range-minutes`. Fade range length is
  `call-orb-fade-range-minutes` / `put-orb-fade-range-minutes`. Both are 1–60 minutes
  from 09:30 and can differ. An unset fade range keeps that side's breakout range.
  Both plays share `confirmation-minutes`, which must divide each range. Fade works
  only while the completed stock close is inside the fade range. CALL needs a reversal
  from fade ORL; PUT needs a rejection from fade ORH. A close outside the fade range
  ends the fade. Breakout ORB uses its own range. Fade alone cannot produce an
  option entry. When the stock ST side gate is on, a confirmed fade uses
  `call-orb-fade-st-minutes` / `put-orb-fade-st-minutes`, and a confirmed breakout
  ORB uses `call-orb-st-minutes` / `put-orb-st-minutes`. Both default to 5 and must
  divide 60. Other plays keep `stock-st-minutes`.
- Underlying ST(7,3) entry checks use complete M1 and cached M15 source bars.
  Frames default to 1,5,15,30,60 minutes. Include 1 and use divisors of 60.
  Minimum room is 1.5 times the stock distance to M1 ST. Continuation requires
  M1 ST beyond the confirmed broken bands. The optional ORB gate also checks the range boundary.
  Confirmed directional wicks or repeat tests can qualify as reversal events.
  A new break or rejection after a closed trade can re-arm a continuation or reversal.
  Existing stop-related re-entry restrictions remain in force.
- ST exits are independent. Profitable positions can raise protection to entry
  when room is insufficient or ST lags. A confirmed adverse rejection uses
  supervised bracket liquidation. Missing levels leave normal exits in place.
- External closure reconciliation requires verified flat holdings, a matching
  entry and one unique single-contract sell in complete account order history.
  Only tracked exits may be cancelled. Unverified fills and unexpected quantities
  require review. The journal retains the ticket, fill times, order identifiers,
  execution ID if available, duration and gross P&L. No multi-contract support.
- For an isolated replay with a specific expiry, use
  `ARCHIVE_PAPER_DAY=2026-12-18 ARCHIVE_PAPER_EXPIRY=2026-12-21 ./gradlew archiveTest --tests '*ArchivePaperTest'`.
  The day selects candle timestamps. An explicit expiry restricts all trades to
  that exact OCC date from the open. Missing contracts do not trigger a substitution.
  Without an expiry, the engine applies its normal eligibility and rollover rules
  to the nightly selection and available next-session archive.
- Each run resolves application.yml, local .env and environment settings, then
  reads the active account and route's saved strategy overrides through JournalSettings.
  The snapshot is fixed during the run. Replay starts with $500, accepts every
  affordable positive cent price and scans ATM plus up to 10 listed OTM strikes per
  side. A broker journal uses its guarded policy. A PAPER journal follows its
  guardrails switch, including research mode's bypass of affordability and risk checks.
  No broker calls, live order state, routing permissions or notifications are replayed.
  Fills go to a new temporary ledger. See the Gradle test output for source policy,
  expiry coverage, simulated fills, gross results and missing data counts.
- To prepare the later expiry outside market hours, run `./gradlew installArchive`
  followed by `java -cp 'build/archive:build/archive/*' com.trading.archive.ReplayHistory 2026-12-18 2026-12-21 SPY QQQ IWM SPCX TSLA NVDA`.
  This standalone Webull market-data job adds missing M1 bars and stores a separate
  expiry selection covering the union of ATM plus ten OTM at each regular close.
  The nightly three-OTM sample remains unchanged. Only the current bar's nearby
  strikes enter the scan. Missing provider minutes stay absent.

## Alerts and review

`AlertEngine` schedules a single `market-alerts` worker each minute so scans do not
block expiry monitoring. Overlapping ticks are skipped. Each completed evaluation
logs the scanner ID, hit count and elapsed milliseconds before delivery and deduplication.
The worker checks the active journal before prefetch,
evaluation and delivery. Market hours and each alert's cadence still apply.
`NotificationControl` uses startup defaults for a new journal. Legacy files stored
only unchecked switches, so a saved `{}` means all switches on. New saves write all
eight booleans atomically. An invalid file pauses market alerts until saved again.
The master pauses scans without clearing individual choices. ORB Up, ORB Down,
ST + ADX, Swift Trend and Option Vol ST share delivery and deduplication. Swift
retains its scanner cooldown and channel fallback. Telegram and macOS banners are
independent. Execution confirmations and order controls use separate paths.

### Option Supertrend alert and replay

- `option/OptionContractService.resolveExpiry` selects the nearest actual listed expiry
  on or after the reference ET session using broker metadata, exact-date probes and
  pagination. Lookups are cached per stock/session. Missing bars must never cause a
  rollover. `option-tickers.txt` contains underlyings. Execution has its own symbol list.
- `OptionVolumeStAlert` defaults to completed M1 option Supertrend UP with one rising
  step and two closes above EMA20. Stock confirmation requires directional EMA9/20
  on M1 and M30, Supertrend on M5 and M15, and M15 Heikin Ashi. The pivot filter
  requires 0.5 M5 ATR of room. Volume and large-candle gates are off. Swift's flip
  counter and the ST+ADX filter do not run here.
- `OptionSignalGrouping` groups by underlying and side. `OptionContractRanking` selects
  one nearby qualifying contract by candle volume, then distance, strike and OCC symbol.
  `OptionEmaLatch` allows one delivery per continuous lowest-timeframe stock EMA direction.
  CALL requires fast above slow, PUT below. The relationship must break and return to
  rearm the same side. Missing data, contract changes and other filter failures do not reset it.
- `OptionsController` under `/api/options` exposes load, contracts, expiry, history,
  Supertrend, EMA, `vol-st/backtest` and `vol-st/replay`. Replay selects the latest
  available 09:30 opening bar across histories, excluding today before 16:00 ET.
  It uses one session date and opening prices for strike generation, then completed
  data as of each signal for confirmation and ranking. Replay describes alerts, not fills.

### Other alerts and LLM

- ORB up/down use opening-range breaks with optional EMA and Supertrend slope gates.
  ST+ADX combines M5/M15 agreement with primary M5 ADX and an optional M1 EMA600 gate.
  Shared ADX settings are period 14, threshold 25, rising lookback 3.
- `SwiftTrendDetector` checks travel, separation, slope, strong candles, repeated flips
  and oversized bars. Current M2 settings reject at least two flips in five bars.
  `SwiftTrendScanner` adds regular-hours gating, one alert per leg and a 15-minute
  per-symbol/direction cooldown. Use `GET /api/swift-scan/backtest/{ticker}?debug=true`
  for rejection reasons and `GET /api/orb-scan/backtest/{ticker}` for ORB.
- `app.llm` and `app.alert-review` are enabled in YAML. Local Ollama uses qwen3:8b for
  general analysis and qwen3:14b for review. Trace `AlertLlmReviewListener`,
  `AlertReviewContextBuilder`, `PivotAlertNarrator` and `AlertReviewLog`. Structured
  logging remains active with per-review JSON files disabled (`log-json=false`).

## Equity strategies and experiments

- ST_CROSS is selected inside the disabled equity loop. M1 Supertrend UP, EMA20 above
  EMA50, price above the EMA stack and a strong green candle are among its checks.
  A fresh cross is optional and currently off. The EMA600 band is 1.0. The universal
  entry guard is disabled. Follow `StCrossStrategyService`, `OrderService` and
  `EntryGuard` for actual guard behavior and `StCrossExitManager` for exits.
- Keep experiments in `experimental/`. Reuse production classes and override just
  the logic under test. `application-experimental.yml` uses a separate property source
  under `experimental.*`. Compare both returned configurations and candle series via
  `GET /api/experimental/swift/backtest/{ticker}` before promoting changes.

## Development and operations

### Options paper replay (journal settings)
`JournalReplayTest` (`src/archiveTest/.../option/execution`) replays one session through `PaperMain`/`OptionEngine`
with the active journal's saved values (`ReplaySettings` profile `journal`; paper-only add-ons off; optional
`REPLAY_SET` overrides validated against `JournalSettings.KEYS`). It records every setup that reaches
`includeSetup`, its outcome (taken, alerted but not entered, rejected after setup) and the reason, plus trades,
per-minute scan reasons, data coverage and strike-ladder edge minutes. Run it with `scripts/app/replay.sh`, which
builds the committed HEAD in a separate worktree, because Spring DevTools restarts the running `bootRun` app on
any compile in this workspace. Data comes from the nightly archive; same-day or missing strikes come from app-API
pulls (`--data`, `--files-only`). Guide: `TradingVault/Reports/OPTIONS-PAPER-REPLAY-GUIDE.md`.

- Follow `AGENTS.md`. Compile with `./gradlew compileJava` and run focused tests such as
  `./gradlew test --tests '*SetupEvaluatorTest'`. Other useful tests include
  `OptionWiringTest`, `OptionLifecycleTest`, `JavaPaperTest`, `OptionJournalTest`,
  `OptionEmaLatchTest`, `OptionVolumeStReplayTest` and `DailyPivotCalculatorTest`.
- See `USER-MANUAL.md` for startup and logs and `bruno/` for API requests. Gradle
  reads `VERSION` for the application version and JAR filename. Use `./gradlew bootJar`
  to package the application without starting workers.
- Keep report artifacts and report-only tooling in `/Users/jairaj/TradingVault/Reports/`.
  Preserve the ignored `reports` symlink. Verify historical notes against current code.
