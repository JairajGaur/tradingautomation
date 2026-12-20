"""Read-only market watcher. No broker client or arbitrary URL tools."""
import argparse
from datetime import datetime, time as clock
from decimal import Decimal
import http.client as http
import json
import os
from pathlib import Path
import re
import time
from urllib.parse import urlencode
from zoneinfo import ZoneInfo

ROOT = Path(__file__).resolve().parents[1]
ET = ZoneInfo("America/New_York")
SYMBOL = re.compile(r"[A-Z][A-Z0-9.-]{0,14}")
ROUTES = {"adx": "/api/adx/recommend", "history": "/api/history/{}",
          "ai": "/api/llm/evaluate/{}"}


def now():
    return datetime.now(ET)


def in_session(dt):
    return dt.weekday() < 5 and clock(9, 40) <= dt.time() < clock(16)


def request(conn, method, path, data=None, headers=None):
    # http.client never follows redirects or uses environment proxy settings.
    try:
        conn.request(method, path, data, {"Content-Type": "application/json", **(headers or {})})
        response = conn.getresponse()
        if response.status != 200:
            raise RuntimeError(f"HTTP {response.status}")
        return json.loads(response.read(2_000_000))
    finally:
        conn.close()


def read(kind, symbol="", **params):
    if kind != "adx" and not SYMBOL.fullmatch(symbol):
        raise ValueError("Invalid ticker")
    path = ROUTES[kind].format(symbol) + "?" + urlencode(params)
    return request(http.HTTPConnection("127.0.0.1", 8080, timeout=60), "GET", path)


def settings(*keys):
    values = {}
    env = ROOT / ".env"
    if env.exists():
        for line in env.read_text().splitlines():
            key, _, value = line.partition("=")
            if key.strip() in keys:
                values[key.strip()] = value.strip().strip("'\"")
    return tuple(os.getenv(k, values.get(k, "")).strip() for k in keys)


def credentials():
    token, chat = settings("TELEGRAM_BOT_TOKEN", "TELEGRAM_CHAT_ID")
    if not re.fullmatch(r"[0-9]+:[\w-]+", token) or not re.fullmatch(r"-?[0-9]+|@[\w]+", chat):
        raise SystemExit("Check TELEGRAM_BOT_TOKEN and TELEGRAM_CHAT_ID")
    return token, chat


def telegram(message):
    token, chat = credentials()
    data = json.dumps({"chat_id": chat, "text": message, "link_preview_options": {"is_disabled": True}})
    result = request(http.HTTPSConnection("api.telegram.org", timeout=15),
                     "POST", f"/bot{token}/sendMessage", data)
    if result.get("ok") is not True:
        raise RuntimeError("Delivery failed")


def local_verdict(row):
    s = row["ticker"]
    result = read("ai", s, timeframe="M5", count=300)
    v = result["verdict"]
    if (result["ticker"] != s or result["timeframe"] != "M5"
            or result["llmEnabled"] is not True or v["ok"] is not True):
        raise ValueError("AI unavailable")
    return v


def recommendation(row, openai_key=None):
    s = row["ticker"]
    if openai_key is None:
        v = local_verdict(row)
        if v["action"] != "ENTER" or not 7 <= int(v["conviction"]) <= 10:
            return None
    # ADX excludes the last bar. Require the same penultimate close in fresh history.
    history = read("history", s, timespan="M5", count=61 if openai_key is not None else 10)
    bar = history["bars"][-2]
    stamp = datetime.fromisoformat(bar["timestamp"].replace("Z", "+00:00")).astimezone(ET)
    dt = now()
    price = Decimal(row["close"])
    if (history["ticker"] != s or history["timespan"] != "M5"
            or not 0 <= (dt - stamp).total_seconds() <= 660
            or stamp.time() < clock(9, 30) or not in_session(dt)
            or not price.is_finite() or price <= 0 or price != Decimal(bar["close"])):
        raise ValueError("Stale or mismatched bars")
    provider = "App LLM"
    if openai_key is not None:
        import openai_analysis
        provider = "OpenAI"
        v = openai_analysis.analyze(s, history["bars"][:-1], openai_key, request)
        finished = now()
        if (v["action"] != "ENTER" or v["conviction"] < 7 or not in_session(finished)
                or (finished - stamp).total_seconds() > 660):
            return None
    risks = ", ".join(v["riskFlags"]) or "None flagged by model"
    return (f"Market watch • {s} • Bullish setup for review\n"
            f"M5 bar {stamp:%Y-%m-%d %H:%M} ET • close ${price}\n"
            f"ADX: {row['reason'][:240]}\n{provider} score {v['conviction']}/10: {v['rationale'][:350]}\n"
            f"Risks: {risks[:250]}\nAdvisory only • No order placed")


def scan(symbols, deliver, seen, openai_key=None):
    batch = read("adx", timespan="M5", tickers=",".join(symbols))
    rows = batch["recommendations"] if "recommendations" in batch else [batch]
    candidates = [r for r in rows if r["ticker"] in symbols and r["action"] == "BUY"
                  and r["bias"] == "BULLISH"]
    print(now().isoformat(), len(rows), "scanned,", len(candidates), "bullish", flush=True)
    for row in candidates:
        s = row["ticker"]
        if not in_session(now()):
            break
        if time.monotonic() - seen.get(s, -3600) < 3600:
            continue
        try:
            message = recommendation(row, openai_key)
            if message:
                deliver(message)
                seen[s] = time.monotonic()
                print(s, "delivered" if deliver is telegram else "previewed", flush=True)
        except Exception as exc:
            # Never log API responses, secrets or token-bearing URLs.
            print(s, "skipped or delivery failed:", type(exc).__name__, flush=True)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--send", action="store_true", help="Enable Telegram delivery")
    p.add_argument("--loop", action="store_true", help="Repeat every five minutes")
    p.add_argument("--symbols", help="Comma-separated override for universe.txt")
    p.add_argument("--provider", choices=["local", "openai"], default="local",
                   help="Use existing app LLM (default) or OpenAI Responses API")
    args = p.parse_args()
    openai_key = None
    if args.provider == "openai":
        openai_key, = settings("OPENAI_API_KEY")
        if not openai_key:
            p.error("OpenAI requires OPENAI_API_KEY in the environment or project .env")
    print("Analysis provider:", args.provider, flush=True)
    raw = args.symbols or (ROOT / "src/main/resources/universe.txt").read_text()
    symbols = list(dict.fromkeys(re.split(r"[,\s]+", re.sub(r"#.*", "", raw).strip().upper())))
    if not all(SYMBOL.fullmatch(s) for s in symbols):
        p.error("Invalid watchlist. Use --symbols AAPL,MSFT")
    if args.send:
        credentials()
    seen = {}
    while True:
        if in_session(now()):
            for i in range(0, len(symbols), 25):
                try:
                    scan(symbols[i:i+25], telegram if args.send else print, seen, openai_key)
                except Exception as exc:
                    print("Scan failed:", type(exc).__name__, flush=True)
                    if not args.loop:
                        raise SystemExit(1)
        else:
            print("Outside weekday scan window (09:40–16:00 ET)", flush=True)
        if not args.loop:
            break
        time.sleep(300)


if __name__ == "__main__":
    main()
