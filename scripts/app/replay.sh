#!/usr/bin/env bash
#
# Replay one session through the production options engine with the active journal's saved
# settings, recording every qualified setup and why it was or was not entered.
#
#   scripts/app/replay.sh 2026-12-21
#   scripts/app/replay.sh 2026-12-22 --set 'max-positions-per-symbol=SPY=3;add-min-profit-pct=10'
#   scripts/app/replay.sh 2026-12-22 --data /tmp/replay-data/2026-12-22 --files-only   # same day, before the nightly archive
#   scripts/app/replay.sh 2026-12-21 --data /tmp/extra --out ~/TradingVault/Reports/x.json  # archive plus extra contracts
#
# Builds and runs the committed HEAD in a separate git worktree, so the running app's DevTools
# never sees a recompile and never restarts. Only a temporary paper ledger is written: no orders,
# no journal, broker or archive writes. Uncommitted changes are not included.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WT="${REPLAY_WORKTREE:-${TMPDIR:-/tmp}/tradingautomation-replay}"
WT="${WT%/}"

usage() { sed -n '3,15p' "$0" | sed 's/^# \{0,1\}//'; exit 1; }
[[ $# -ge 1 && "$1" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]] || usage
DAY="$1"; shift
SET=""; DATA=""; SOURCE="archive"; OUT="$ROOT/build/replay/$DAY.json"
while [[ $# -gt 0 ]]; do
  case "$1" in
    --set)        SET="$2"; shift 2 ;;
    --data)       DATA="$(cd "$2" && pwd)"; shift 2 ;;
    --files-only) SOURCE="files"; shift ;;
    --out)        OUT="$2"; shift 2 ;;
    *) usage ;;
  esac
done
[[ "$SOURCE" != "files" || -n "$DATA" ]] || { echo "ERROR: --files-only needs --data DIR"; exit 1; }
[[ -f "$ROOT/.env" ]] || { echo "ERROR: $ROOT/.env not found (journal location and credentials)"; exit 1; }
mkdir -p "$(dirname "$OUT")"
OUT="$(cd "$(dirname "$OUT")" && pwd)/$(basename "$OUT")"

HEAD_SHA="$(git -C "$ROOT" rev-parse HEAD)"
if git -C "$WT" rev-parse --git-dir >/dev/null 2>&1; then
  git -C "$WT" checkout -q --detach "$HEAD_SHA"
else
  git -C "$ROOT" worktree add -q --detach "$WT" "$HEAD_SHA"
fi
ln -sf "$ROOT/.env" "$WT/.env"
trap 'rm -f "$WT/.env"' EXIT

LOG="$WT/build/replay-$DAY.log"
mkdir -p "$WT/build"
echo "Replaying $DAY at $(git -C "$ROOT" rev-parse --short HEAD) (source: $SOURCE${DATA:+ + $DATA}${SET:+, overrides: $SET})..."
if ! (cd "$WT" && REPLAY_DAY="$DAY" REPLAY_OUT="$OUT" REPLAY_SET="$SET" REPLAY_DATA="$DATA" REPLAY_SOURCE="$SOURCE" \
      ./gradlew archiveTest --tests '*JournalReplayTest' -i --console=plain >"$LOG" 2>&1); then
  echo "Replay failed. Last lines of $LOG:"
  grep -vE "Variant Selection" "$LOG" | grep -E "Exception|FAILED|Caused by|at com\.trading" | head -n 15
  exit 1
fi
grep -E '^[[:space:]]+REPLAY ' "$LOG" | sed -E 's/^[[:space:]]+//' || true
echo "JSON: $OUT"
