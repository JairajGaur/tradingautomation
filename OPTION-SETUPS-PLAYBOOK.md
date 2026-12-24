# Option setups playbook

Use this guide to explain automatic long CALL and PUT decisions in the shared options engine. All times are Eastern. Candle timestamps mark the start of the bar. The 09:46 M1 candle first becomes eligible after 09:47.

[Options journal](http://127.0.0.1:8080/options/journal?report=active) · [Effective policy](http://127.0.0.1:8080/api/options/simulation/policy) · [History and candle replay](http://127.0.0.1:8765/)

## Current journal and available plays

The checked policy uses **Fresh, Reversal, Continuation and Wick**. Automatic stop-distance limits, the stock ORB gate, the opening-range fade play and underlying Supertrend entry and exit checks are off. Saved journal overrides can change these values. Check **Play symbols & guardrails** and the active mode before interpreting any run.

| Play | Setup key | Trigger | Direction | Stock M5 ADX |
|---|---|---|---|---|
| 1 · Fresh Breakout | `fresh` | Recent option ST flip close in time to EMA crossover | CALL or PUT | Required |
| 2 · Reversal | `reversal` | Flip, crossover and recovery through EMA20, or optional stock ST rejection | CALL or PUT | Required |
| 3 · Continuation | `continuation` | Older flip followed by EMA20 pullback and breakout | CALL or PUT | Required |
| 4 · Whack-a-Mole | `wick` | M5 stock upper wick followed by M1 breakdown | PUT only | Exempt |
| Stock gate · Opening range breakout | `call-orb-gate` / `put-orb-gate` | Confirmed stock retest or continuation outside the opening range, in addition to an enabled option setup | CALL or PUT | Inherits setup rule |
| Stock play · Opening range fade | `call-orb-fade` / `put-orb-fade` | Inside the opening range only: CALL reversal from the range low, or PUT rejection from the range high, plus an enabled option setup | CALL or PUT | Inherits setup rule |

The ADX threshold defaults to 20. Setting it to zero disables the filter. ORB alerts and Option Vol ST alerts have independent rules. An alert or a chart indicator alone does not establish order eligibility.

## How to trace a missed entry

1. Check session eligibility, available history and the selected expiry. The engine evaluates completed bars once per minute. A missing latest bar can rule out a symbol before its strategy is evaluated. If the stock or a strike has not yet published the just-closed minute, the engine rescans the same bar up to `late-bar-retries` times (default 3, until 45 seconds into the minute) and acts only on signals the earlier pass did not see. A scan missed entirely, such as a sleeping Mac, is not back-filled.
2. Check the stock side and, if enabled, the opening range. Fade applies only while the stock close is inside the range. Breakout ORB applies only after a close outside the range. A stock rejection here can prevent the scanner from requesting option bars.
3. Check the exact contract, recent volume, option ST and EMA rules. For both directions the purchased **option premium** must show bullish momentum.
4. Check the setup classification, enabled plays, ADX and re-entry rules. A label alone does not guarantee an executable plan.
5. Check the stop, optional stock levels, price, affordability, exposure, slot availability and session halts. The engine can report a signal before the final order checks. A submitted limit can also expire unfilled.

### Stock direction

- Require at least 600 ordered M1 stock bars through the last completed minute. The stock series includes extended hours. Above M1 EMA600 favors a CALL, below favors a PUT. Equality supplies no normal direction.
- An established side can qualify without a fresh breakout if observed history stays on that side continuously back to before 04:00. A missing observation or a side change prevents this shortcut.
- After a side change, the engine looks for a complete directional 15-minute candle that moved from the opposite side or equality before the interval to the intended EMA600 side at its close. A later M5 close must exceed its high for CALLs or fall below its low for PUTs, within 30 minutes. The reference must remain valid. A wick across the boundary is insufficient.
- The last completed M15 stock EMA9 must be above EMA20 for CALLs or below it for PUTs. At least 20 M15 bars and the latest completed quarter are required.
- For the ADX filter the engine builds complete M5 buckets from stock M1 data and uses ADX(14). A missing current bucket or unavailable ADX blocks the applicable plays. There is no separate rising-ADX requirement here.
- Play 4 has a specific bearish exception described below. A green option ST at the market open never bypasses these stock checks.

### Contract and shared option gates

The current roots are SPY, QQQ, IWM, SPCX, TSLA and NVDA. Each position is a long ticket whose contract quantity comes from the account-level journal `contracts` setting (default 1). When `size-by-risk` is on, `contracts` is the maximum and the ticket uses 1 or that maximum according to stop-loss dollars, strategy cash and buying power. The engine selects the nearest listed strike on the requested side, choosing the higher strike on a tie. From ATM it walks higher strikes for CALLs and lower strikes for PUTs.

| Check | Guarded journal rule |
|---|---|
| Expiry | Prefer a listed same-day expiry before rollover. SPCX, TSLA and NVDA may use the next calendar day when today's expiry is unavailable. At rollover use the next listed expiry. |
| Price and depth | ATM plus up to 2 OTM strikes per side (`max-otm`). Optional `itm-strikes` (0–2, per side, default 0) also scans that many in-the-money strikes inside ATM, for example the 727 call with SPY at 727.62. The history archive always stores 2 ITM strikes per side, so any setting replays. Premium from $0.20 through $2.00 inclusive. Offline replay exceptions appear below. |
| History | At least 61 completed option M1 bars. The latest 15 must be consecutive. Missing minutes stay missing. |
| Liquidity | At least 12 active bars and 100 contracts over the latest 15 minutes. Latest volume must be at least 10 and strictly greater than the 15-bar average times the relative-volume multiplier, currently 1. |
| Entry ST(7,3) | Latest two bars UP, latest line strictly higher than the prior line. Current close strictly above the latest flip candle high. |
| EMA | EMA9 has crossed above EMA20 and remains above it. EMA20 is rising. Both latest closes exceed their own EMA20. |
| Price limit | Usually the signal close. With EMA20 pricing enabled use the first whole cent strictly above EMA20. Skip if that would exceed the close. The limit must clear the entry ST line. |
| Stop reference | A positive-volume UP option ST(7,2) line must be available below the entry limit. Buffered stop must be positive. |

The flip search can reach pre-market history. There is no unconditional reset of option ST at 09:30. The current evaluator has no general oversized-candle or opening-price-gap exclusion.

## Classification and priority

Age is elapsed time from the option ST flip to the signal bar. Separation is the absolute time between the flip and the latest upward option EMA9/20 crossover. The crossover may precede or follow the flip.

The ordinary classifier checks **Wick → Reversal → Fresh → Continuation**. An enabled stock ORB gate or fade play requires the matching stock confirmation before option classification: fade while the close is inside the range, breakout ORB after a close outside it. An enabled stock ST rejection can assign Reversal. The engine checks the resulting label against enabled setups. Disabling a higher-priority label does not automatically select the next ordinary label.

### 1. Fresh Breakout

- Flip age is greater than zero and at most the Fresh window. Separation is at most the same window. The window is `fresh-cross-separation-minutes` (default 3), so consolidation after the flip can take longer before the breakout.
- Reversal wins when its conditions also hold. A flip candle cannot be its own breakout.
- With `fresh-stock-stop` enabled, freeze the underlying M1 candle at the option flip timestamp. A subsequent completed positive-volume stock close strictly below its low exits a CALL. A close strictly above its high exits a PUT. The triggering bar must end after submission. A touch alone does not count.

### 2. Reversal

- Flip age is greater than zero and at most 15 minutes. Separation is at most 5 minutes.
- The option close two bars before the signal was at or below its EMA20. The shared rules require the following two closes above their respective EMA20.
- With stock ST entry checks enabled, a newly confirmed favorable rejection can independently assign this label after shared option checks. The stock direction, liquidity, ADX and risk gates still apply.

### 3. Continuation

- Flip age is at least 5 minutes. Current option close strictly exceeds the previous candle high.
- Inspect only bars 2 through 5 back, at or after both flip and crossover. At least one must have a low at or below its EMA20 and a high strictly below the current close.
- An older green ST without this pullback and breakout is insufficient.
- The optional **Continuation · stock trend** journal group requires a directional opening and majority higher-timeframe agreement on the underlying, in addition to these option checks. Defaults are completed M3, M5, M15, M30 and M60 candles aligned from 09:30 ET, at least three of five with opening and latest candle direction, two aligned stock ST(7,2) bars and a rising CALL or falling PUT ST line. The shortest opening candle must point in the trade direction.
- The stock must remain on the correct side of the session open. Maximum completed-close pullback from the favorable session excursion defaults to 30%, assessed from the earliest possible majority. Set zero to bypass the pullback limit. The Continuation-only ADX value can inherit the shared threshold (−1), be off (0), or use a separate threshold. The gate defaults off and is configurable independently for CALL and PUT.
- The **Sustained Supertrend** method is an alternative to opening candle confirmation. Either M3 or M5 stock ST must establish the CALL/PUT direction within 15 minutes after 09:30 ET and stay aligned. A completed opposite flip permanently disqualifies that frame for the session. At least three of the five configured frames must agree, including the selected M3/M5 anchor. Higher timeframes establish as their bars complete. The session-open retracement rule does not apply in this mode. The Journal permits separate anchor, establishment deadline, timeframe majority and slope choices per direction.
- Enable directional swing structure to require the last two confirmed swing highs and lows to advance for CALL or decline for PUT on every voting timeframe. Default pivot width is two completed candles on either side, within the latest 30 completed bars.

### Optional entry and position controls

- Fresh and Reversal can require a green option confirmation above the ST flip high with upper wick no larger than its body. If the first candle after the flip does not qualify, a later qualifying setup needs strong confirmation.
- Fresh and Reversal can set the initial stop one tick below the ST flip candle low. The percentage initial-risk cap takes precedence when that level is too far from entry. The existing trailing Supertrend and progressive protection continue after entry.
- The paper add-on setting allows one independently managed Reversal and one independently managed Continuation while a same-direction Fresh ticket remains open. Broker add-ons remain disabled pending multi-ticket reconciliation.
- The optional **Allow new Reversal after option stop** setting permits a new same-contract Reversal on the existing ST flip after a stop, provided its confirmed EMA20 pullback candle starts after the prior exit. Its other Reversal entry requirements still apply, and the new setup uses a separate signal identifier.
- **Allow intraday Reversal on an EMA wick retest** accepts an option ST flip at or after the configured time (09:45 ET by default). The crossover is within five minutes of the flip, the flip is five to fifteen minutes old, a recent low touches EMA20 and a strong green bar closes above the retest and preceding candle highs. This pattern uses Reversal's independent option entry and protection rules, including the configured stock ADX requirement.
- The Fresh and Reversal option EMA crossover separation settings are independently configurable for CALL and PUT. The maximum flip ages remain three and fifteen minutes, respectively. With the optional stock M1 EMA9/20 and swing confirmation, an aligned stock crossover at or before the option ST flip and directional confirmed M1 swing sequence can substitute for the option crossover timing. A separate stock-confirmed Reversal switch permits a strong option breakout within the Reversal age window and above the preceding candle high without an option EMA20 retest. Existing option data, ST, EMA, volume and stop rules still apply.

### 4. Whack-a-Mole

This PUT setup looks for a rejection on the **stock**. Resistance is the highest high of the preceding 50 M1 bars. The completed M5 candle must pierce resistance, close below it but above EMA600, and have a red or flat body. Its upper wick must be at least twice the body and at least half the candle range.

Within the next three M1 bars a close must break below the M5 low. No intervening high may exceed the rejection high. The evaluator requires continuous history for this window. This path can buy a PUT above stock EMA600 and bypasses normal breakout, M15 direction and ADX checks. The option gates, enabled range and ST filters, and portfolio checks still apply.

### Stock play · Opening range breakout (optional)

Select **Allow breakout trades outside the range?** separately for CALL and PUT under Breakout outside the range in the journal. Each enabled entry setup must also pass this stock gate. With ORB off, enabled option setups can qualify independently of the opening range. Option Only and Plain Option bypass stock gates.

1. Build ORH and ORL from the breakout opening range, 09:30–09:34 M1 candles by default. Missing or zero-volume session minutes invalidate the range check. Require a strict close above ORH for CALLs or below ORL for PUTs.
2. Confirmation defaults to M1. The breakout range is configurable from 1–60 minutes and confirmation from 1–30 minutes. Confirmation must divide the breakout range. Option checks remain M1.
3. The first outside close establishes a leg. A later directional candle may retest the boundary and close back outside. Alternatively, the very next directional candle can close beyond the first breakout candle's high or low. With 5/1 settings the earliest outside close is 09:36 and earliest ORB confirmation is 09:37.
4. The confirmed stock leg can support any later qualifying enabled option setup while the stock remains outside. Returning to the range resets the gate. The option setup's existing flip, entry and risk checks still apply. An ORB confirmation alone cannot produce a trade.
5. When the stock Supertrend side gate is on, a confirmed breakout uses **Breakout Supertrend candle** (`call-orb-st-minutes` / `put-orb-st-minutes`). Default 5. Choose 1, 2, 3, 4, 5, 6, 10, 12, 15, 20, 30, or 60. This is separate from the regular stock Supertrend candle.

Legacy Play 5 selections and the previous opening range restriction inherit the new ORB gate. Saving an explicit directional gate value takes precedence.

### Stock play · Opening range fade (optional)

Select **Allow fade trades inside the range?** separately for CALL and PUT under Fade inside the range. Fade uses **How long is the fade opening range?** (`call-orb-fade-range-minutes` / `put-orb-fade-range-minutes`). Breakout uses **How long is the breakout opening range?** (`call-range-minutes` / `put-range-minutes`). Both ranges are 1–60 minutes from 09:30 and can differ, for example breakout 15 and fade 5. Until a fade range is saved, it keeps the current breakout range. Both plays share the confirmation candle. Confirmation must divide each range. Default fade is off. Option Only and Plain Option bypass stock gates. Fade alone cannot produce a trade.

1. Build fade ORH and ORL from the fade opening range. Missing or zero-volume session minutes invalidate the check.
2. This play works only while the completed stock close is still inside the fade range, from fade ORL through fade ORH inclusive. A close outside the fade range ends the fade. The breakout play uses its own range, so a close can sit outside the fade range and still inside the breakout range. In that gap neither play applies.
3. CALL confirmation: a completed confirmation bar tests ORL, closes back above ORL, stays inside the range, and is green. PUT confirmation: a completed confirmation bar tests ORH, closes back below ORH, stays inside the range, and is red.
4. The confirmed fade can support any later qualifying enabled option setup while the stock remains inside the range. Leaving the range resets the fade. Existing option, ST and ADX checks still apply.
5. When the stock Supertrend side gate is on, a confirmed fade uses **Fade Supertrend candle** (`call-orb-fade-st-minutes` / `put-orb-fade-st-minutes`). A confirmed breakout uses **Breakout Supertrend candle** (`call-orb-st-minutes` / `put-orb-st-minutes`). Other plays keep **Regular stock Supertrend candle**. Each of these defaults to 5. Choose 1, 2, 3, 4, 5, 6, 10, 12, 15, 20, 30, or 60. CALL and PUT are set separately.

When both the breakout gate and the fade play are on, fade applies only inside the fade range, and breakout ORB applies only outside the breakout range.

## Optional stock Supertrend controls

Stock ST(7,3) uses completed source candles. Default frames are M1, M5, M15, M30 and M60. Include M1 and choose divisors of 60. Missing required history blocks level-dependent entries.

- **Entry room.** M1 ST must support the intended direction. Each opposing level must be ahead of price with room of at least 1.5 times the distance from stock price to M1 ST. This ratio uses stock prices. Contract risk uses the separate option stop.
- **Confirmation.** Freeze the pre-flip band. A close on its own timeframe must clear it. Continuation and ORB-gated entries also need M1 ST beyond relevant broken bands. ORB-gated entries additionally check the range boundary. A price breakout can therefore wait while M1 ST lags.
- **Rejection.** A non-flipping source candle tests the previous band and closes away in the favorable direction. Require a wick at least as large as the body or a qualifying repeat test of the same band within five prior bars and a break of the prior reaction extreme.
- **Exits.** The independent ST exit switch can close a profitable position on a newly confirmed adverse rejection. If room or continuation confirmation fails, it can raise the protective floor to entry. Existing tighter protection remains. Missing stock levels leave ordinary bracket management in place.

## Order management and exits

| Control | Current guarded behavior |
|---|---|
| Entry window | 09:30 start, 14:30 expiry roll, 15:45 entry cutoff, 15:50 liquidation. Roll, cutoff and liquidation move earlier on shortened sessions. |
| Portfolio | Up to 3 simultaneous positions, including pending orders. One unresolved ticket per underlying. Each new ticket uses the account-level `contracts` quantity (default 1). With `size-by-risk` on, that quantity is the maximum: take 2 only when the premium fits buying power and strategy cash and the stop-loss dollars fit the remaining daily drawdown; otherwise take 1, or skip if 1 does not fit. Candidates rank by recent aggregate option volume, then symbol. Check strategy cash and broker buying power before broker entry. |
| Pending order | Entry timeout defaults to 60 seconds. A cancellation request is supervised until the outcome is known. |
| Initial stop | Option ST(7,2) × 0.95, rounded down to cents. The default buffer is 5%. |
| Target | Entry limit × 1.50, rounded up to cents. |
| Trailing protection | Account-level `protection-steps` shared by CALL and PUT (gain/floor pairs, floors may be negative, e.g. `10/-10,20/0,30/10,40/20`). |
| Trailing protection (default) | Raise the stop when the buffered ST line or progressive lock is tighter. At +20%, +30% and +40% premium gains the default locks are entry, +10% and +20% respectively. Never lower the stop. |
| Maximum hold | `max-hold-minutes` defaults to 30. The guarded lifecycle counts from submission, including time awaiting a fill. |
| Daily profit | $250 realized gross profit halts new entries and requests pending-entry cancellation. Filled positions retain normal management. |
| Stop after target | Account-level `stop-after-target` defaults off. When on, the first closed trade that exits at its profit target halts new entries for the session. Open positions stay managed. Turning the switch off restores trading after a target exit. |
| Daily drawdown | A $100 decline from peak sampled strategy equity, including unrealized P&L, latches the session halt. With liquidation enabled, cancel pending entries and supervise exits for all tracked positions. Realized loss can exceed the trigger. |
| Additional limits | Daily trade count, realized loss and consecutive-loss limits default to 0, which disables those additional halts. |

**Apply gap limits to auto entries is off.** When enabled in guarded mode, compute (entry limit − initial stop) / entry limit. Above 25% skips the signal. Above 20% through 25% waits. Reconsider only on a qualifying green M1 option candle at a lower premium with acceptable distance. No resting pullback order is created. Guarded manual plans retain distance checks. Disabling this filter keeps the protective stop active.

### Re-entry and reconciliation

- Repeated completed signal keys are blocked. A Reversal alert suppresses Fresh on the same option contract and flip. A same-contract option stop requires a later flip. After a Fresh stock stop, only an independent Reversal bar after the exit can reuse that flip.
- The enabled cross-strike rule requires a new option flip after a losing stop or stock stop for Fresh, Continuation and Plain Option on the same underlying and side. Reversal and Wick retain contract-specific checks.
- With ST entry checks enabled, a distinct confirmed break or rejection after a completed trade can re-arm Continuation or Reversal. Stop restrictions still apply.
- For supervised liquidation, cancel the target first, then the stop, verify the holding and submit a single close. A previously filled exit takes precedence. Optional external-close reconciliation requires verified flat holdings and matching single-contract execution evidence. Ambiguous cases need review.

## Offline paper replay

The archive runner reads startup configuration and the active journal's saved strategy overrides once per run. It uses a new temporary paper ledger. It does not copy positions, prior P&L, credentials, live order permissions or notification delivery. Edits made during replay apply on the next run.

| Replay exception | Behavior |
|---|---|
| Starting balance | $500 |
| Premium limits | All affordable positive whole-cent prices are eligible. A guarded run still needs sufficient cash. |
| Strike depth | ATM plus up to 10 listed OTM strikes per side, limited by archived coverage. |

A broker journal uses guarded behavior. When the source is PAPER, its guardrails switch determines guarded versus research behavior. Research mode can bypass affordability and session limits. Verify the printed policy before comparing results.

An explicit expiry restricts replay to that exact contract date for the entire session. No alternative expiry is substituted. Without an explicit expiry the normal journal rollover rules apply. The following example uses **December 18 market data and December 21 contracts only**.

```sh
ARCHIVE_PAPER_DAY=2026-12-18 ARCHIVE_PAPER_EXPIRY=2026-12-21 \
  ./gradlew archiveTest --tests '*ArchivePaperTest'
```

**Worked example.** At 09:46 ET the December 21 SPY $719 CALL closed at $3.43 above the 09:44 flip high of $3.21. The EMA crossover was at 09:43. The option qualified as Fresh in isolation. SPY lacked the required confirmed EMA600 direction, so the stock gate blocked the trade. The $2.72 initial stop implied 20.7% distance. With automatic gap checks off, that distance did not block the entry.

Read results as simulated gross fills. Missing bars are never interpolated. Chart replay is a separate read-only tool and does not place orders.

## Source references

- [Setup classification](src/main/java/com/trading/option/execution/SetupEvaluator.java) and [stock and contract signals](src/main/java/com/trading/option/execution/OptionSignals.java)
- [Shared engine](src/main/java/com/trading/option/execution/OptionEngine.java), [stock levels and ORB](src/main/java/com/trading/option/execution/StockContext.java) and [entry guardrails](src/main/java/com/trading/option/execution/EntryGuardrails.java)
- [Stops and pricing](src/main/java/com/trading/option/execution/OptionPlan.java), [order lifecycle](src/main/java/com/trading/option/execution/OptionLifecycle.java) and [session ledger](src/main/java/com/trading/option/execution/OptionLedger.java)
- [Journal settings](src/main/java/com/trading/option/execution/JournalSettings.java), [configuration](src/main/resources/application.yml) and [replay settings](src/archiveTest/java/com/trading/option/execution/ReplaySettings.java)
