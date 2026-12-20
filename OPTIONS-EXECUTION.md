# Single-leg option execution and supervision

This opt-in Spring module reuses WebullV3Client, OptionContract, OptionContractService,
MarketDataService, OptionBarDataManager, the EMA and Supertrend calculators, MarketHoursGuard
and RiskManager. The normal application registers no execution routes. No stock orders,
alerts or other scanners call this module. The broker monitor and all broker writes are off by default.

## Shared automated strategy

Paper, sandbox and live use OptionEngine for bar filtering, signals, candidate ranking,
entry plans, portfolio checks and exit decisions. OptionLifecycle tracks each bracket.
OptionReport formats entry and exit messages and supports explicit offline exports
with gross results, sampled drawdown and open positions. Different data, polling times,
broker permissions and fills can produce different outcomes. Manual endpoints remain
operator-directed. Broker authorization and exposure checks always apply to broker routes.

Spring starts one options worker for the configured mode. PaperMonitor owns the
Java simulator and polls every two seconds during the session. Full scans use completed
minute bars. The paper adapter cannot place broker orders. The broker worker still
uses the existing ten-second poll and completed highs for progressive protection.
Both modes use OptionMarketData, backed by MarketDataService, OptionBarDataManager,
OptionContractService and WebullV3Client. Paper snapshots use the existing optionSnapshot
method. Java owns Webull authentication, order management, Telegram and reports.
The local paper LaunchAgent, Python transport and separate paper JAR are retired.

The only runtime Python in the options worker is the four-setup classifier in
`src/main/resources/options/evaluate.py`. Install Python 3 on the Java service PATH
or set OPTIONS_EVALUATOR_PYTHON to its absolute path. No pip packages are required.
SetupEvaluator runs the packaged script in isolated mode with a cleared environment,
bounded input, a two-second deadline and a validated label. The classifier receives
market features only. Java calculates all indicators and enforces direction, liquidity,
pricing and risk rules. A classifier failure blocks new automated signals for the
scan. Reconciliation, protective exits and reports do not call Python.
The read-only agent and MCP server are independent of options execution.

Keep separate paper and broker journals. OPTIONS_PAPER_JOURNAL defaults to
`~/Library/Application Support/OptionsPaper6-20261218` and continues the previous ledger.
Keep channel.sha256 in the paper directory. Paper delivery requires the configured
options chat ID to match the pinned SHA-256 digest and the Telegram response to confirm
success. A failed delivery remains queued. Do not run a legacy runner alongside Spring.

The original six-session study ends December 28, 2026. Report exports require an explicit request.
It checks the submission minute once closed, assumes a fill at the limit if a traded
low reaches it, and grants no target credit on the entry candle. Stops take priority
when both exits are touched. Stop gaps use the worse opening price. A simulated time
exit uses the last completed traded close at cutoff, otherwise the next available print.
No simulated spread, intraminute sequencing, commissions or queue position. A print
earlier in the submission minute can overstate fills. Missing data may leave an order
unresolved. Reconcile open positions before starting the next day.

Credentials stay outside reports. For enabled broker automation set
`app.option-execution.telegram-chat-id` explicitly to opt into the existing Telegram
sender. Blank leaves events in the journal. The app sender acknowledges an attempt,
while paper checks the Telegram API result. The mode label is always visible. Automated workers save the ledger and send trade alerts only. Use session.json as the durable ledger.
Gaps count unavailable data checks, including missing strikes. Drawdown uses sampled
account equity.

## Preview

Use a separate local development instance with the Webull provider. Keep the token in
a local secret store. Supply a unique random bearer token of at least 32 characters.
A preview reads market data from the configured host and performs no broker writes.
For example, the following environment additions select preview only.

    APP_OPTIONEXECUTION_ENABLED=true
    APP_OPTIONEXECUTION_ROUTING=PREVIEW
    APP_OPTIONEXECUTION_TOKEN=<local-random-secret>

The Spring property prefix is `app.option-execution`. Use loopback only. Do not expose
these routes via a proxy. Send the secret in the Authorization bearer header. All paths
below are relative to `/api/options/execution`. Use JSON for entry bodies. Replace the
example OCC symbol with a listed contract expiring on the current New York date.

    POST /preview
    {"symbol":"SPY261218C00719000","limit":1.00}

The response contains symbol, limit, target and stop. Supply the desired **limit**
premium per share, not a quote for 100 shares. The preview is a calculation only.
It does not validate buying power or guarantee that a contract is tradable.

## Explicit requests

| Method and path | Action |
| --- | --- |
| POST /brackets | Same body as preview. Recompute the plan, check risk and reserve the ticket before sending a single group. HTTP 202 is submission only. |
| GET /brackets/{symbol} | Read today's saved ticket and request all three broker orders. Missing legs or ambiguous group identity fail closed. |
| POST /brackets/{symbol}/tighten | Recompute option Supertrend (7,2) and request a higher stop only. Requires separate enablement. |
| POST /brackets/{symbol}/cancel-entry | Request cancellation of an unfilled working master only. Confirm the result at the broker. |
| GET /session | Read routing, monitor status, gross realized P&L, positions keyed by ETF with active symbol, stop, target, pending stop, flatten flag and closing order ID. |
| POST /halt | Persist a stop flag at the journal root. This can cause an enabled liquidation worker to close all managed positions. |

Manual requests use the submitted contract and limit. Manual preview does not check every paper-strategy entry rule, such as EMA9/20, spread or reversal.
Use a configured underlying and a listed ATM or permitted OTM strike. CALL requires the underlying close above its EMA600 and PUT
requires below. The latest regular-session M1 close must be current. EMA600 includes premarket and after-hours history. The option must have a
rising green Supertrend (7,3). The bracket uses one contract, a $0.20–$2.00 DAY limit buy,
a DAY sell limit 50% above the requested limit rounded up to cents, and a DAY stop-market
sell 5% under Supertrend (7,2) rounded down to cents. A better fill changes the effective
percentage. A stop trigger cannot guarantee a fill price.

## Controls and defaults

The broker routes remain disabled by default. The following is a reference
for the disabled defaults. An omitted routing value denies all broker mutations.

    app.option-execution.enabled=false
    app.option-execution.routing=PREVIEW
    app.option-execution.live-confirmed=false
    app.option-execution.stop-replace-enabled=false
    app.option-execution.automation.enabled=false
    app.option-execution.automation.entries-enabled=false
    app.option-execution.automation.trailing-enabled=false
    app.option-execution.automation.liquidation-enabled=false
    app.option-execution.automation.live-enabled=false
    app.option-execution.automation.sandbox-verified=false

Disabling broker execution selects the Java paper worker and removes broker routes. Enabling only automation
does nothing. With both enabled, a dedicated serial worker polls every ten seconds
after the previous cycle. Entry automation also requires trailing, stop replacement
and liquidation. Leaving entries off still permits supervision of a manual bracket.
The existing stock alerts and paper simulator have no connection to the worker.

Writes require a configured explicit broker account, the matching host and a valid session close.
The shared calendar covers published US holidays and early closes through 2028. Keep the standard close at 16:00 to let early closes apply automatically. A configured 13:00 close restricts every broker session.
The operator must verify the calendar. Use a private persistent absolute journal path
and one instance per account. Do not use a shared directory for sandbox and production.
Sandbox routing requires PAPER engine mode and api.sandbox.webull.com. Live requires
LIVE engine mode, api.webull.com, separate live confirmation, automation, liquidation,
live-enabled and operator sandbox sign-off. Live entries additionally require trailing
and replacement with the equity engine trading switch OFF. Sign-off is a manual
attestation only. Never turn on the equity engine to test options.

## Options session routing

The startup script reads the private .env file. OPTIONS_LIVE_TRIAL defaults to false.
When off, broker routes and the broker worker are disabled. The equity trading switch stays off.
The read-only simulation policy endpoint reports the current mode. Switch modes only when flat. Do not enable while sandbox sign-off is pending.
OPTIONS_SANDBOX_VERIFIED is an independent operator attestation after actual broker testing.
Use the intended explicit Webull account, its actual exchange close,
a private stable absolute journal directory, a strong local control token and the intended chat ID.
After those prerequisites, OPTIONS_LIVE_TRIAL is the single activation switch for the configured
LIVE route. Restart via scripts/app/start.sh after stopping the previous instance when flat.
Enabling starts automatic entries without further confirmation. The worker scans independently
of Telegram. Verify the authenticated local session and broker orders. Do not run a second instance.

OPTIONS_LIVE_TRIAL=false selects the Java paper worker. True reserves execution for the configured broker route and suppresses simulation even if broker gates block orders. The switch persists across sessions and restarts. No daily authorization is required. No automatic fallback on broker errors.
By default the daily trade count is unlimited. Live and sandbox permit three simultaneous positions. Keep the journal stable. Starting capital is $1,000 and results carry over. The broker daily goal resets every session.
Configure OPTIONS_ROLL_TIME=14:30, OPTIONS_ENTRY_END=15:45, OPTIONS_EXIT_TIME=15:50 and OPTIONS_DAILY_PROFIT_GOAL=250 at startup.

## Interactive options journal

After deploying the updated application once, open http://127.0.0.1:8080/options/journal on the same machine. Use the configured server port if different. The browser prompts for username journal and the existing local control password APP_OPTIONEXECUTION_TOKEN. Use a private browser profile and decline password storage on shared computers. Close the browser session after use. Never paste that token into links, reports or messages.

Refresh loads the most recently saved LIVE session for the configured account. The page labels earlier sessions, shows last save time in Eastern time, open and pending positions, realized balance, gross P&L, win rate, sampled drawdown and individual fills. It reads local session.json with caching disabled. It does not query Webull, roll the journal forward, issue orders or send Telegram messages. Previously exported HTML files remain snapshots. When the active route is paper or sandbox, its report has a separate link.

Expand Play symbols & guardrails. Confirm the displayed mode before saving. The editor always affects the active worker, even while viewing another report. A save validates the complete set and writes only differences from startup configuration to strategy-overrides.json in that mode's journal directory. Refresh after a conflict and review current values. Restore startup values clears overrides for this worker. The next scheduled cycle or manual operation uses the new settings. No additional application restart is needed.

### Live trading switch

On the local journal, OFF blocks new manual and scheduled live options entries after the current execution cycle finishes. The next regular broker cycle requests cancellation of working entry orders. An order can still fill before cancellation. Existing and late-filled positions retain normal stop, target, trailing and timed exit management. OFF does not flatten positions, launch paper trading or control stock orders.

The account journal stores OFF in LIVE_ENTRIES_PAUSED. It survives restarts and restoring strategy defaults. Without that marker the existing startup gates apply. To resume, switch ON and type ENABLE LIVE. ON allows entries only under the existing broker configuration, enabled setups and risk checks. The switch is read-only outside LIVE routing. Refresh to check the saved state after a connection failure. Switching reloads the page and discards unsaved edits.

### Paper trading switch

Paper trading uses a separate PAPER_ENTRIES_PAUSED marker in the simulator journal. OFF prevents new entries and pending simulated fills while preserving open position management. The paper switch can be set in advance while LIVE is running. Only the worker selected at startup runs. Neither switch changes the other, selects a broker or starts an inactive worker. Clearing all setups still blocks entries regardless of switch state.

Existing orders retain submitted targets and existing stops cannot loosen. Changes to exit timing, drawdown and progressive protection can affect open positions on the next cycle. Already triggered broker halts remain latched. Account selection, routing, authorization and broker controls are excluded. Offline standalone replays continue to use their own environment. Keep the overrides file with the journal when moving it.

## Options settings at startup

Edit .env before starting the app. Spring maps these values under app.option-execution in application.yml. Standalone Java paper replays read exported OPTIONS_ variables. Restart only when flat after checking routing. GET /api/options/simulation/policy shows the selected mode, symbols, setups and principal session limits. The active journal may override these defaults. The examples below and later policy descriptions use defaults.

Each name in this table takes the OPTIONS_ prefix.

| Settings | Effect |
|---|---|
| SYMBOLS, NEXT_DAY_ELIGIBLE | Ordered comma-separated roots of 1–6 letters. The second list is a subset allowed tomorrow's expiry before rollover when today has no listing. Set it empty for none. After rollover every guarded symbol uses its next listed expiry. Removing a symbol leaves existing exits supervised. |
| SETUPS | Select Fresh Breakout, Reversal, Continuation and Whack-a-Mole using the four checkboxes. Saving an empty selection blocks all new automated and manual strategy entries, including paper research. The next reconciliation requests cancellation of pending entries. Fills can race cancellation. Existing positions keep their protective exits. Select a setup and save to resume subject to other risk controls. Omit fresh to exclude Fresh Breakout. Filters automatic signals before allocation. |
| MAX_OTM | 0 for ATM alone, 2 for ATM plus two available OTM strikes. Range 0–20. |
| ENTRY_START, ROLL_TIME, ENTRY_END, EXIT_TIME | ET 09:30, 14:30, 15:45 exclusive, 15:50. Guarded afternoon times shift with early closes. Entry start is fixed ET. |
| PAPER_GUARDRAILS, RESEARCH_EXIT_MINUTES | False selects research for simulation only, closing one minute before exchange close by default. True applies portfolio, cash, premium, time, rollover and distance rules to simulation. Broker routes always enforce guardrails. |
| INITIAL_BALANCE, MAX_POSITIONS | $1,000 on creation of a new journal only. Default three simultaneous reservations including pending entries. |
| DAILY_PROFIT_GOAL, DAILY_MAX_DRAWDOWN | Positive dollar amounts. Default $250 realized profit blocks entries. $100 sampled peak drawdown also triggers supervised liquidation. |
| DAILY_TRADE_LIMIT, DAILY_LOSS_LIMIT, MAX_CONSECUTIVE_LOSSES | Each defaults to 0 (disabled). Count open and pending tickets toward trade capacity. Completed trade count, net realized loss in dollars or consecutive negative results can halt new entries for the session. Existing protective exits continue. |
| MIN_PREMIUM, MAX_PREMIUM | Inclusive per-share limits $0.20 to $2.00. Use decimal dollars with a leading digit. |
| MAX_HOLD_MINUTES, ENTRY_TIMEOUT_SECONDS | 30 minutes from submission and 60 seconds for unfilled entries. Timeout range 1–60 seconds, checked on polls. Minute-bar replays cannot resolve subminute fills. |
| MAX_QUOTE_AGE_MS | Accept recent risk snapshots up to 5000 ms old. |
| MIN_ACTIVE_BARS, MIN_VOLUME_15M, MIN_VOLUME_1M, MIN_RELATIVE_VOLUME | Require 12 active bars, 100 contracts across 15 bars, 10 on the latest bar and strictly above 1 times the average including that bar. |
| AUTO_DISTANCE, MAX_ENTRY_GAP_PCT, SKIP_GAP_PCT | Manual orders check (limit minus buffered stop) divided by limit. Above 20% wait for a pullback, above 25% skip. Set AUTO_DISTANCE=true for guarded automatic entries too. |
| TARGET_PCT, STOP_BUFFER_PCT, FRESH_STOCK_STOP | 50% above requested premium, 5% below option stop Supertrend, and additional underlying stop on new Fresh entries by default. Existing bracket prices are retained. |
| PROTECTION_STEPS | Increasing integer gain/lock percentages from fill, default 20/0,30/10,40/20. OFF disables progressive tightening. Stops never loosen. |

One contract per ticket and a single unresolved ticket per underlying remain execution invariants. Exchange hours, data validation, account risk, HALT, broker verification and order ownership checks remain mandatory. Configuration never grants live authorization. Use a separate simulation journal for comparisons to avoid carrying earlier session state.

## Automated policy (defaults)

- Use all available completed M1 option bars including extended hours for option indicators. Underlying EMA600 and rejection patterns use completed one-minute premarket, regular and after-hours bars (PRE,RTH,ATH), excluding overnight. All modes scan SPY, QQQ, IWM, SPCX, TSLA and NVDA.
- Prefer 0DTE. Stocks may use the next calendar day if no same-day expiry is listed. Never guess a strike or replace missing bars.
  Skip only the affected contract if a Supertrend entry or protective line is unavailable. Count missing stop lines in the session journal.
- Paper and offline replays measure strategy behavior independently of portfolio constraints. Record profit and sampled drawdown without enforcing either daily halt. Keep 0DTE after 14:30. Accept positive cent-denominated premiums irrespective of cash or the broker premium band. Simulated buying power can be exceeded. Allow one ticket per underlying across all six symbols, with one contract per ticket. There is no 30-minute time exit. Stop entries and initiate closing at 15:59 ET (12:59 on half days). Keep manual HALT, per-trade protective exits, signal deduplication and data checks. Exclude Fresh Breakout in comparisons before signal ranking and allocation. Exported trade rows show exit premium and exit minus entry per share.
- Live and sandbox keep the configured limits. From 14:30 ET use the nearest listed expiry strictly after today. Open entries from 09:30 until 15:45 exclusive. Request cancellation of pending same-day orders at rollover and all pending entries at cutoff. Fills can race cancellation. On recognized half days move afternoon boundaries three hours earlier. Stop new entries after $250 realized profit. Existing positions retain normal exits.
- Fresh Breakout, Reversal and Continuation can follow an established trend
  when all observed stock minutes since 04:00 ET remain on the same EMA600
  side as the prior session's last observation. A new crossing requires confirmation. Starting at 04:00 ET, form quarter hours from
  completed stock minutes. A green quarter must cross from at/below the M1
  EMA600 to above it for CALL. A red quarter must cross from at/above to below
  for PUT. Freeze that quarter's full high and low. One of the next six aligned
  five-minute candles must close strictly above the high or below the low,
  respectively. A wick or equal price is insufficient. A completed minute at or
  across EMA600, a data gap or a new session resets the setup. Otherwise a
  confirmed direction lasts for the session. Expiry after 30 minutes applies
  only to unconfirmed breaks. This never substitutes for option confirmation,
  stock EMA9/20 alignment or risk checks. Whack-a-Mole has its own rules.
- For automated Fresh Breakout, Reversal and Continuation require both the underlying
  and the option premium to confirm. CALL requires the last underlying M1 close above
  EMA600 and underlying M15 EMA9 above EMA20. PUT requires the last underlying M1
  close below EMA600 and underlying M15 EMA9 below EMA20. Compare alignment on the
  last completed quarter hour. A new crossover on every entry is unnecessary.
  Request 600 native PRE,RTH,ATH M15 bars, require at least 20 completed bars and
  reject missing latest bars, malformed history or equal EMAs. At 09:30 ET use
  the 09:15 bar. The 09:30 bar becomes eligible at 09:45. Signals include both stock
  EMAs and the confirmation close time. Manual submissions and previews keep their
  original validation. Whack-a-Mole PUTs retain their 5M rejection above the M1
  EMA600 plus M1 PUT momentum checks, independent of M15. Exits never require M15.
- Use the app's EMA600 on the underlying only. Select
  Nearest listed strike (higher on ties) and up to two available strikes outward, calls above and puts below.
  Webull standard contracts are selected separately by root, expiry and side. Listings refresh every ten minutes.
  Skip missing listings without guessing prices. Missing candles do not expand the strike range. Require
  two green Supertrend (7,3) bars with a rising line, a break of the flip high,
  EMA9 above rising EMA20 and two closes above it. Require 12 active minutes out of
  15 consecutive bars, 100 total contracts, and at least 10 now above the previous
  14-minute mean. Missing bars suppress entries.
- Fresh Supertrend breakout applies to both CALL and PUT premiums. Within the
  first three completed minutes after a green flip require a rising Supertrend,
  a close above the flip high, EMA9 crossing above EMA20 within three minutes
  either side of the flip, and the usual EMA, volume and underlying direction checks.
  No fresh reclaim or pullback is needed. Existing reversal and wick setups take
  priority on overlap. After a broker stop, the same contract requires a green flip
  starting after the recorded stop confirmation. No retrospective entries.
- Accept a fresh reversal, continuation after an EMA20 pullback or PUT after a
  completed five-minute Whack-a-Mole rejection above the prior ten five-minute
  highs. Require a one-minute underlying close below the rejection low within the
  next three minutes, without exceeding its high. The five-minute rejection must
  close above the underlying M1 EMA600 as of that candle close. This setup alone
  allows a PUT without crossing below EMA600. Require standard M1 PUT premium checks. During entry hours send a SIGNAL
  for each distinct eligible contract/setup even when all three slots are occupied.
  ENTRY and EXIT messages remain fill confirmations. Rank by 15-minute
  volume, then OCC symbol. Automated CALL and PUT orders default to a limit at the
  last completed option signal candle close. EMA20 pricing is optional. For paper,
  create an empty EMA20_ENTRY file in the paper journal directory and remove it to restore the
  default on the next cycle. For sandbox or live set app.option-execution.ema20-entry=true
  at startup to opt in. Both modes retain EMA signal checks. The optional limit is the first whole cent
  strictly above the option EMA20 on the completed one-minute signal candle.
  Skip limits above the signal close or at or below Supertrend. Keep the limit fixed
  until fill or the 60-second cancellation request. A buy limit allows better fills
  below EMA20. Manual orders retain their supplied premium. No live bid/ask spread filter.
- Live and sandbox permit at most three simultaneous tickets across all symbols, one per underlying, one contract per ticket, $1,000 shared starting
  capital and at most $200 premium per position. Reserve cash for all open and pending
  tickets. All modes have unlimited daily trade count. The option strategy has
  its own OPTIONS_DAILY_MAX_DRAWDOWN setting, default $100. This is separate from
  the account-wide percentage guard. Only positions managed by this journal count.
- Session equity equals opening strategy balance plus gross realized P&L and
  unrealized P&L on filled contracts. Start the peak at the opening balance and
  update it on higher samples. For broker execution, a decline of $100 or more from that peak locks
  manual and automated entries, queues a Telegram notice, cancels pending entries
  and starts supervised liquidation for each strategy ticket. The lock survives
  restarts and profit recovery. A new session starts fresh once the prior one is flat.
  Unresolved orders require reconciliation before the next session.
- The broker worker checks last-trade snapshots for filled positions on its cycle.
  Only matching undelayed trades up to five seconds old are eligible. Completed
  minute marks are the fallback. Paper uses existing quote and completed-bar checks.
  The halt is sampled and excludes fees. Data delays, bracket cancellation, broker
  acceptance and slippage can make the eventual loss larger. The separate $250
  realized-profit halt retains ordinary exits. Manual and broker risk gates still apply.
- All automated setups keep the option bracket with a buffered Supertrend
  (7,2) stop and 50% profit target. No 20% pullback or 25% rejection is applied
  to the initial stop distance. Manual previews and manual orders retain the
  original checks. Progressive protection remains active in every mode.
- Fresh Breakout only. Freeze the underlying one-minute candle at the option
  Supertrend (7,3) flip. Missing reference data blocks entry. After entry, a
  completed stock close strictly below that low for CALL or above that high for
  PUT starts the app's separate close process. A wick or equal close is ignored.
  The app checks fills and cancels remaining bracket legs before closing a held
  position. An earlier broker fill takes precedence. Once the stock-triggered
  exit is confirmed, a new fully qualifying Reversal bar starting after that
  confirmation may reuse the flip. Other setups still need a new flip.
- At +20%, +30% and +40% above the confirmed option fill, raise the minimum stop
  to entry, +10% and +20% respectively, rounded up to cents. While a paper holding is confirmed, poll batched Webull last trades about every
  two seconds between scans. Reject delayed, duplicate, future and older-than-five-second
  prints. Notify the pinned Telegram channel on each live increase. Model a stop crossing
  at the observed price, including adverse gaps. Do not use a whole candle low to trigger
  a stop raised partway through that candle. Supertrend uses completed M1 bars only.
  All CALL and PUT setups retain (7,3) for breakout confirmation and flip tracking.
  Initial and trailing stops use the green (7,2) line times 0.95, rounded down to cents.
  Reject entries without a valid green stop line. Never loosen a stop. A flat or lower line
  cannot reduce protection. The progressive floor still applies independently.
  Completed highs after entry remain a fallback. Scanning, Telegram delivery and network
  latency can interrupt sampling. No protection before paper fill confirmation. Keep the higher of the existing stop, Supertrend stop and progressive floor.
  If already crossed at confirmation, initiate supervised liquidation. Gaps and delays
  may cause worse fills. The original profit target stays in place.
- With broker liquidation enabled, initiate exit on the first poll 30 minutes from order
  submission, or earlier at the session cutoff.
  Each ticket retains its own timer across restarts. Broker acknowledgements, polling
  delays and missing prices can delay completion.
- Recheck the fill and both siblings before raising the stop. Confirm stop price
  and target broker ID and price afterward. An unknown replacement blocks another
  adjustment pending reconciliation. Unfilled entries expire by cancellation
  request after 60 seconds. Check the broker directly for ambiguous states.
- With broker liquidation enabled, the first poll at or after 15:50 ET (12:50 half day),
  a persistent HALT file, or a risk halt initiates exit. A pending entry is
  cancelled. For a filled order, cancel target first, then stop, waiting for
  broker evidence at each step. Require both terminal with zero fills and an
  exact one-contract long holding before a standalone market SELL_TO_CLOSE.
  If either sibling fills, reconcile the other instead. The cancellation window
  can leave a position unprotected. No execution time or fill is guaranteed.
  A timed-out or rejected close requires broker review, never a blind retry.
- The halt API writes a HALT marker without waiting for the worker. It cannot
  recall an in-flight request. Without an enabled liquidation worker it blocks
  entries but cannot close positions. No remote resume. Resolve broker positions
  and orders first, then remove the marker manually only if authorized.
- Account state is written before order submission. Keep the same directory
  after restart. Unknown order IDs, conflicting positions, stale unresolved
  tickets or a prior same-day manual journal require reconciliation. Do not erase
  recovery data to retry. The worker needs the host awake, connected and running.
  Operator oversight is essential, especially near expiry.

## Sandbox validation still required

Use separate test credentials on an isolated sandbox instance. No broker trial was
performed. For a separately authorized sandbox bracket, check pending, filled and
cancelled states, verify both exits and test the stop adjustment. The optional
read-only observer uses APP_OPTIONEXECUTION_TOKEN and loopback HTTP.

    python3 scripts/app/verify-option-sandbox.py --observe-sandbox

It compares a working target against the actual fill and samples the same bracket
for a raised stop and preserved target ID. It cannot prove continuous protection.
Also test both sibling fills, timeouts, actual positions response format, emergency
close and cutoff recovery. Treat unsupported response formats as blockers.

[Webull options](https://developer.webull.com/apis/docs/trade-api/options/)
and [replacement API](https://developer.webull.com/apis/docs/reference/common-order-replace/).

Context update for the unavailable TradingVault — execution now has independent,
default-off options supervision, a persistent risk journal and a local stop flag.

## Live execution checks, December 18

Both attached sells specify SELL_TO_CLOSE. Stop modification checks the previously
recorded target ID before submission and confirms the same working target ID and
planned price after the replacement. A missing acknowledgement remains unresolved.
Broker checks are samples and cannot establish uninterrupted protection. Timed and
forced exits still use the separate cancel-and-close path. Verify account-specific
market exit support independently. The metadata client reuses complete same-day
expiry pages for the subsequent strike lookup and skips immediate 429 retries.
Offline tests passed. These tests cannot establish live broker behavior.

One manual stop update was verified on December 18. The automated path now supplies the original option leg ID and reads back both orders up to three times after one modification. This path has only been tested offline.

### Journal controls for expiry, losses and stops

Next-day fallback symbols can use tomorrow's listed expiry if today has none. The fallback checks the next calendar day only. Guarded rollover independently selects the next listed expiration for all play symbols. Unguarded paper runs skip that rollover.

The daily realized loss limit uses net closed-trade P&L for the session. Enter a positive dollar amount or zero to disable. A breach latches an entry halt for the session while protective management continues. Unguarded research ignores this limit.

Progressive profit protection uses percentages of the option fill. Each row sets a gain trigger and a minimum stop level above entry. Both columns increase, with each floor below its trigger. Zero means breakeven before costs. Remove all rows and save to disable progressive protection. Existing tighter stops stay in force. Example prices illustrate a $1 fill and do not guarantee execution.
