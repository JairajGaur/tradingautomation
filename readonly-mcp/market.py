"""Closed list of localhost market research reads. No credentials or redirects."""
from http.client import HTTPConnection, HTTPException
from pathlib import Path
from urllib.parse import urlencode
import re
import json

UNIVERSE = Path(__file__).resolve().parents[1] / "src/main/resources/universe.txt"
ROUTES = {
    "price": "price/{}", "adx": "adx/{}", "ema": "ema/{}",
    "supertrend": "supertrend/{}", "history": "history/{}",
    "scan": "adx/recommend", "swift": "swift-scan/backtest/{}",
    "orb": "orb-scan/backtest/{}",
}
FIELDS = {
    "price": "price open high low preClose volume change changeRatio",
    "ema": "emaValues lastClose periods barsUsed",
    "adx": "latestAdx latestDirection latestPlusDi latestMinusDi latestPattern latestClose summary",
    "supertrend": "latestDirection latestClose latestSupertrend length factor",
    "history": "bars",
    "swift": "date timeframe signalCount swiftUpCount swiftDownCount signals warmupNote",
    "orb": "date rangeTimeframe scanTimeframe signalCount orbUpCount orbDownCount signals warmupNote"
}


def symbol(value):
    s = value.strip().upper()
    if not re.fullmatch(r"[A-Z][A-Z0-9]{0,9}(?:[.-][A-Z0-9]{1,4})?", s):
        raise ValueError("Expected a US ticker such as SPY or BRK.B")
    return s


def symbols(values, limit):
    if not 1 <= len(values) <= limit:
        raise ValueError(f"Provide 1 to {limit} symbols")
    return list(dict.fromkeys(map(symbol, values)))


def watchlist():
    data = re.sub(r"#.*", "", UNIVERSE.read_text())
    return symbols(re.split(r"[,\s]+", data.strip()), 250)


def select(row, names):
    return {k: row[k] for k in names.split() if k in row}


def fetch(kind, ticker="", **params):
    route = ROUTES[kind].format(symbol(ticker) if kind != "scan" else "")
    path = "/api/" + route + ("?" + urlencode(params) if params else "")
    conn = HTTPConnection("127.0.0.1", 8080, timeout=18)
    try:
        conn.request("GET", path, headers={"Accept": "application/json"})
        response = conn.getresponse()
        if response.status != 200:
            raise ValueError(f"Market service returned HTTP {response.status}")
        raw = response.read(2000001)
        if len(raw) > 2000000:
            raise ValueError("Response too large")
        body = json.loads(raw)
    except (OSError, HTTPException, json.JSONDecodeError):
        raise ValueError("Market data unavailable. Check the local service on port 8080.") from None
    finally:
        conn.close()
    if not isinstance(body, dict) or "error" in body:
        raise ValueError("Invalid market response")
    if kind == "scan":
        rows = body.get("recommendations", [body])
        if sorted(r.get("ticker") for r in rows) != sorted(params["tickers"].split(",")):
            raise ValueError("Unexpected scan symbols")
        return [select(r, "ticker action bias close reason") for r in rows]
    if body.get("ticker") != symbol(ticker) or body.get("timespan") != params.get("timespan"):
        raise ValueError("Mismatched market data")
    if "date" in params and body.get("date") != params["date"]:
        raise ValueError("Unexpected replay date")
    return select(body, "ticker timestamp timespan " + FIELDS[kind])


def scan(tickers, timeframe):
    names = watchlist() if tickers is None else symbols(tickers, 250)
    rows = []
    for i in range(0, len(names), 25):
        rows.extend(fetch("scan", timespan=timeframe, tickers=",".join(names[i:i+25])))
    return {"timeframe": timeframe, "evaluated": len(rows), "rows": rows}
