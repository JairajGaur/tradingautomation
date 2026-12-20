# Option Setups Playbook

The three setups covered by the ADX filter are **Fresh Breakout**, **Reversal**, and **Continuation**.
All three are long single-leg options (CALL for bullish, PUT for bearish), one contract per trade.

The setup label is classified by `src/main/java/com/trading/option/execution/SetupEvaluator.java` and carried in the
signal key (e.g. `SPY-fresh-<flip-time>`, `SPY-reversal-<flip-time>`). `OptionReport` maps the
key to the human-readable label shown in Telegram and journal entries.

---

## Shared Entry Requirements (all setups)

These gates apply before any setup-specific logic runs.

| Gate | Rule |
|---|---|
| **Option Supertrend direction** | Last two completed M1 option bars must both be `UP`; the ST line must be rising (latest > previous). |
| **ST flip** | A `UP` flip must exist in the M1 option bars history. The close must be **strictly above** the flip bar's high. |
| **EMA9 / EMA20 crossover** | Option EMA9 must have crossed above EMA20 and remain above it. EMA20 must be rising (latest > previous). Close of last two bars must both be above EMA20. |
| **Volume — 15m window** | Sum of last 15 M1 option bar volumes ≥ `min-volume-15m` (default 100). |
| **Volume — last bar** | Last completed M1 bar volume ≥ `min-volume-1m` (default 10). |
| **Active bars** | At least `min-active-bars` (default 12) of the last 15 M1 bars have non-zero volume. |
| **Relative volume** | Last bar volume × 15 > total 15m volume × `min-relative-volume` (default 1×). |
| **Premium range** | Option limit price must be between `min-premium` ($0.20) and `max-premium` ($2.00). |
| **Stop exists** | A valid Supertrend stop line (from a separate (7,2) ST calculation) must be computable. Entry limit must be above the stop. |
| **Contract** | Same-day expiry (or next-day if ticker is in `next-day-eligible`). Strike within `max-otm` (default 2) strikes of ATM. |

---

## Automatic entry filters in 1.0.2

After classification, Fresh Breakout, Reversal and Continuation require stock ADX(14)
of at least 20 on the last completed M5 bar. The engine groups the stock's M1 history
into complete five-minute bars. A missing latest bucket or unavailable ADX blocks
the signal. Set `OPTIONS_MIN_STOCK_ADX=0` to disable this gate.

After a losing option stop or stock stop, Fresh and Continuation need an option 7/3
flip starting strictly after the recorded exit, even at another strike on the same
underlying and side. Set `OPTIONS_REQUIRE_NEW_FLIP_AFTER_LOSS=false` to disable
this extra check. Reversal retains the contract-specific re-entry rules. Both settings
can be overridden in the journal. Neither gate changes exits, manual orders or Wick.

## 1. Fresh Breakout

**What it means:** The ST flip happened very recently and the EMA crossover is tight around it —
the option is breaking out of a new trend leg almost immediately after the flip.

### Classification criteria (`SetupEvaluator.java`)
- The flip occurred more than zero and at most 180 seconds before the signal.
- The crossover and flip are at most 180 seconds apart. Reversal takes priority if both match.

### Entry
- **Limit price:** First cent above EMA20 (if `ema20-entry` is on), capped at the signal close.
  Otherwise the signal close.
- **Stock stop** (when `fresh-stock-stop = true`): The low of the flip bar on the underlying
  becomes a secondary exit trigger. If the underlying trades below that level (CALL) or above
  it (PUT), the position exits with reason `stock stop`.

### Stop & Target
- **Initial stop:** Supertrend line from (7,2) calculation, reduced by `stop-buffer-pct` (default 5%).
  Formula: `ST_line × (1 − 0.05)`, rounded down to cents.
- **Target:** Entry limit × (1 + `target-pct`), default **+50%** of premium.
- **Trailing stop:** Ratchets up each minute as the ST line rises.

### Deduplication rule
A second Fresh signal on the same underlying is blocked if a Reversal on the same flip timestamp
was already sent — the engine treats them as the same leg.

---

## 2. Reversal

**What it means:** The ST flip exists but happened earlier; the EMA crossover confirms a direction
change that was building over a longer period (up to 15 minutes before the signal).

### Classification criteria (`SetupEvaluator.java`)
- The flip occurred more than zero and at most 900 seconds before the signal.
- The crossover and flip are at most 300 seconds apart.
- The close two bars before the signal was at or below its EMA20.

### Entry
- Same limit-price logic as Fresh (EMA20 + 1 cent, capped at close).
- No stock-stop secondary exit (stock stop only applies to Fresh).

### Stop & Target
Identical to Fresh: Supertrend (7,2) stop with 5% buffer; +50% premium target; trailing stop each minute.

### Note on re-entry after a Fresh exit
If a Fresh trade exits via `stock stop`, the engine allows a Reversal signal on the same flip
timestamp to re-enter — this is the only case where a same-flip Reversal is permitted after a
Fresh on the same symbol.

---

## 3. Continuation

**What it means:** The ST flip is older (≥ 5 minutes ago) and the option has pulled back to
EMA20 and broken above a prior swing high — the trend is resuming after consolidation.

### Classification criteria (`SetupEvaluator.java`)
- `age` (seconds since ST flip) **≥ 300** — flip is at least 5 minutes old.
- Current close is **strictly above** the previous bar's high (`close > previous_high`).
- In the recent bars (up to `since_flip` or `since_cross` bars back), at least one bar has:
  - Its **low ≤ EMA20** (the option touched or dipped below EMA20 — the pullback), AND
  - Current close is **above that bar's high** (breakout above the consolidation range).

### Entry
- Same limit-price logic (EMA20 + 1 cent or signal close).
- No stock-stop secondary exit.

### Stop & Target
Identical to Fresh and Reversal.

---

## 4. Wick (bonus setup)

A fourth setup exists — `wick` — which fires on a **rejection wick pattern on the underlying**
(not the option). It is classified separately by `SetupEvaluator.java` using the underlying's OHLC,
resistance, EMA600, and an intervening-high check. It goes through the same entry/stop/target
logic as the other three. It is included in `setups` by default.

---

## Exit Conditions (all setups)

| Trigger | Reason label |
|---|---|
| Option hits target order | `target` |
| Option hits stop order | `stop` |
| Underlying crosses stock-stop level (Fresh only) | `stock stop` |
| Position held ≥ `hold-minutes` without fill | `<N>-minute limit` |
| Daily drawdown limit reached | `daily drawdown` |
| Manual flatten | `flatten` |

---

## Contract Selection

- **Expiry:** Nearest broker-listed expiry on or after today's ET session date.
  Next-day expiry allowed for tickers in `next-day-eligible` (default: `SPCX, TSLA, NVDA`).
- **Strike:** Nearest ATM, up to `max-otm` (default 2) strikes out of the money.
- **Type:** CALL for bullish signal, PUT for bearish signal.
- **Premium window:** $0.20 – $2.00. Signals outside this range are skipped.

---

## Entry Distance Guards

For automated broker entries, enable `auto-distance` to check the gap between limit and stop. It defaults off.

| Condition | Action |
|---|---|
| Gap > `skip-gap-pct` (default 25%) | Skip the signal entirely |
| Gap > `max-entry-gap-pct` (default 20%) | Wait for a pullback; re-evaluate next minute |
| Previously waiting signal | Require a lower premium and a qualifying green M1 candle |

---

## Configuration Reference

All knobs live under `app.option-execution` in `application.yml`.

| Key | Default | Effect |
|---|---|---|
| `setups` | `fresh,reversal,continuation,wick` | Which setups are active |
| `target-pct` | `50` | Profit target as % of entry premium |
| `stop-buffer-pct` | `5` | Buffer below ST line for initial stop |
| `min-premium` | `0.20` | Minimum option entry price |
| `max-premium` | `2.00` | Maximum option entry price |
| `max-otm` | `2` | Max strikes away from ATM |
| `min-active-bars` | `12` | Min non-zero M1 bars in 15m window |
| `min-volume-15m` | `100` | Min total 15m option volume |
| `min-volume-1m` | `10` | Min last-bar option volume |
| `min-relative-volume` | `1` | Min last-bar relative to 15m average |
| `max-entry-gap-pct` | `20` | Wait threshold (stop distance %) |
| `skip-gap-pct` | `25` | Skip threshold (stop distance %) |
| `fresh-stock-stop` | `true` | Enable underlying stock stop for Fresh |
| `next-day-eligible` | `SPCX,TSLA,NVDA` | Tickers that may use next-day expiry |
| `hold-minutes` | — | Max hold time before time-based exit |
