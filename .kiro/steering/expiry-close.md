# Same-day option expiry close runner

Added November 3, 2026. Existing manual close-all is tracker/equity based; the new
account-level scheduler uses OptionClosingBroker and the existing Webull signed
HTTP transport/unified placeOrder envelope, with explicit OPTION legs and
SELL_TO_CLOSE / BUY_TO_CLOSE intents. It never invokes tracker-based close-all.

## Shared configuration

`application.yml` disables the alert-engine master switch, automated strategy trading,
desktop/strategy notifications and LLM reviews, and enables the independent expiry
closer. No additional profile or configuration file is needed. The prior laptop
profile and its local environment activation were removed at the user's request.
These settings also apply to any other server deploying this shared configuration.
Restart is required; no running application was restarted here.

`app.expiry-close.enabled: false` disables closing. Avoid enabling the closer on
multiple machines for the same brokerage account; there is no distributed lock.

Expiry-window liquidation remains weekdays 15:45 inclusive to16:00 exclusive.
With pnl-enabled=true, polling runs09:30–16:00 ET to check same-day options for
returns strictly above +100% or at/below -20%. America/New_York is DST aware;
poll5seconds after the previous cycle completes. Start/end/poll-ms/journal
are configurable under app.expiry-close. Independent of engine.trading-enabled.
Current engine LIVE/PAPER controls the existing broker endpoint; LIVE means real
orders. No real orders or broker calls were used for implementation validation.

## Retry and execution behavior

- Fetch actual account positions every poll; equities and non-today expiries excluded.
- Close long/short option quantities with DAY market close-only orders; short legs
  processed first. Single positions use total holding quantity; multi-leg holdings
  use individual signed leg quantities and close legs independently (not atomically).
- Cancel conflicting non-market option orders, journal their IDs and await terminal
  order detail before using a fresh holdings snapshot. Existing market orders are
  awaited, not duplicated. Cancel restrictions/rejections log and retry.
- Explicit HTTP4xx rejection (except duplicate/409 ambiguity) retries next poll.
  Server/transport errors retain the submitted ID and query detail every poll.
- Pending/partial orders are awaited; confirmed failure/cancel permits a new attempt
  on a later fresh holdings snapshot. FILLED is awaited until position absence.
  A successful acceptance is never called a fill or flat account.
- Atomic write-ahead journal `.run/expiry-close.properties` persists unresolved IDs
  before submission. Local file lock prevents simultaneous runners using that file.
  Journal failures block submissions. Do not delete this file while orders are unresolved.
- Continue polling after flat so new expiring positions can also be closed.

## Practical limits

Market fills cannot be guaranteed. Unavailable/unknown order details are reconciled
indefinitely within the window, with no blind repeat submission. Unresolved IDs
require broker investigation if status never becomes available. Stops/limits from
other clients may not be cancellable. There is no distributed lock across machines;
close-only broker validation is an additional protection, not a distributed lock.

No new orders after16:00. Holidays/early closes are not exchange-calendar aware;
this fixed requested window does not handle13:00 close days. Broker connectivity,
permissions, halts and liquidity can prevent liquidation. App must be running/awake.
Malformed/incomplete position/order payloads fail closed and retry; unavailable data
never proves an account flat. Leg-level independent closes can temporarily change
spread margin/risk. No live fill or broker response parity was established.

API references (official Webull documentation verified during implementation):
- https://developer.webull.com/apis/docs/trade-api/options/
- https://developer.webull.com/apis/docs/reference/account-position/
- https://developer.webull.com/apis/docs/reference/order-detail/
- https://developer.webull.com/apis/docs/reference/order-open/

Tests cover schedule boundaries, disabled behavior, same-day selection, rejection
retry, pending/partial/filled status, stale holdings, restart/journal recovery,
failed lookups, existing-order cancellation, option order payloads and shared-configuration
Spring wiring. Full Gradle compileJava/test must pass after edits.

## Intraday profit/loss closes

`pnl-enabled: true`, `take-profit-pct: 100`, `stop-loss-pct: -20` live in the same
shared application.yml. The existing enabled switch controls the entire closer.
Turning pnl-enabled off restores expiry-window-only polling.

For longs: (broker last_price - cost_price) / cost_price ×100. For shorts, invert
the price difference. These are unrealized premium returns, excluding fees; no
fill-price promise or separate fresh quote is made. Prices come from each fresh
account-position response. Exactly +100% does not trigger; exactly -20% does.

Missing/nonpositive cost or missing/negative last price skips only the percentage
check; expiry-window liquidation remains. Spread group-level costs are never
assigned to individual legs; percentage exits require actual leg-level prices
for multi-leg positions. Duplicate aggregated lots without a reliable combined
cost also skip percentage checks. The expiry close still handles those quantities.

A durable |trigger journal entry latches a threshold crossing before cancellation
or submission, so rejection, partial fills, restart or subsequent price recovery
do not abandon an already-triggered close. Existing pending-order reconciliation
and write-ahead submission IDs are reused; no second scheduler or alert engine.
Trigger state clears only after broker-observed position absence and resolution
of pending orders. Old journal entries without trigger markers remain compatible.

Regular hours use the existing weekday09:30–16:00ET clock window, not an exchange
holiday/early-close calendar. No live broker orders were sent during verification.

## +20% breakeven stop amendment

Shared config now enables `breakeven-enabled: true` and
`breakeven-trigger-pct: 20`. Same-day expiry options only, regular weekday hours,
using the existing five-second scheduler. Works even when pnl-enabled=false.
Profit at exactly+20% qualifies; entry premium is gross breakeven, excluding fees.
Current YAML stop-loss-pct was user-edited to-10 and was preserved; that supersedes
earlier notes describing the configured-20 setting.

At the crossing, persist an independent |breakeven entry-cost latch. Retry after
errors/restarts even if profit falls below20%; changed average cost clears the
old latch so a new crossing is needed. Missing/invalid cost/prices skip this rule.

Only matching single-leg closing SL orders are amended: SELL for longs / BUY for
shorts, no opening intent. TP orders are untouched. A stop already at/better than
entry is never loosened. The adapter refreshes order detail and rechecks status,
contract, side and stop before replacement. Bracket responses select the requested
client order ID, rather than assuming one child order.

Webull `/trading/orders/replace` receives only account_id and modify_orders with
existing client_order_id + stop_price. No cancel/recreate, new order, quantity,
limit-price, type or linkage change. Source verified:
https://developer.webull.com/apis/docs/reference/common-order-replace/ .

No existing amendable SL means log and keep retrying; do not manufacture an
unlinked stop beside a TP. API modification restrictions can prevent amendment.
Invalid tick precision or a retracement through entry can cause broker rejection;
no fill or fee-inclusive breakeven guarantee. For STOP_LOSS_LIMIT, its original
limit remains unchanged. Close triggers (+profit/-loss/expiry window) take priority
and retain normal cancellation/reconciliation. No live broker amendments tested.

## Percentage-loss fallback remains active after breakeven

User explicitly confirmed that configured stop-loss-pct must continue to be checked
after breakeven is armed. Existing evaluation already checks fresh position P&L
before attempting any breakeven amendment on every poll; no execution change was
needed. pnl-enabled=true and expiry-close.enabled=true retain that behavior.
Current configured fallback is-10%, inclusive; same-day expiry scope remains.

Added regression tests for successful amendment followed by loss, failed amendment,
missing SL, and partial/unfilled stop-limit. Percentage fallback cancels/reconciles
existing SL/TP before market closing fresh remaining quantity. A pending/unknown
order or failed cancellation still blocks a competing submission. Does not create
a separate market-close-at-zero-percent rule. Journal retry protection unchanged.
