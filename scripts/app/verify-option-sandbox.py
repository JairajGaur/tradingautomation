"""Read-only observation of a separately authorized Webull sandbox bracket.
No submission, replacement, cancellation or account changes. Run only while a
sandbox trade is active, before the stop rises. A gap invalidates the check.
"""
import argparse
from http.client import HTTPConnection
import re
import json
import os
import time
from decimal import Decimal


def observe(get, wait, count):
    baseline = None
    for _ in range(count):
        session = get("session")
        if session["routing"] != "SANDBOX" or not session["active"]:
            raise ValueError("An active SANDBOX ticket is required")
        symbol = session["active"]
        if not re.fullmatch(r'(SPY|QQQ|IWM)[0-9]{6}[CP][0-9]{8}', symbol):
            raise ValueError("Invalid option symbol")
        data = get("brackets/" + symbol)
        ticket, legs = data["ticket"], data["orders"]
        entry, tp, sl = legs["entry"], legs["target"], legs["stop"]
        if entry["status"] != "FILLED" or not entry["average"]:
            raise ValueError("Need a confirmed fill")
        if any(x["status"] not in ("WORKING", "NEW", "SUBMITTED") or x["filled"] != 0 for x in (tp, sl)):
            raise ValueError("Both exits must be active")
        if tp["price"] != (Decimal(entry["average"]) * Decimal("1.5")).quantize(Decimal(".01"), rounding="ROUND_CEILING"):
            raise ValueError("Target differs from 150% of actual fill")
        key = (ticket["group"], tp["id"], tp["price"], ticket["stop"])
        if baseline is None:
            baseline, original = key, sl["price"]
        elif key != baseline or sl["price"] < original:
            raise ValueError("Group, target or stop invariant failed")
        elif sl["price"] > original and session.get("unconfirmedStop") is None:
            return "Observed a higher stop with the same working target at sampled times"
        wait(10)
    raise ValueError("No verified increase during observation")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--observe-sandbox", required=True, action="store_true")
    parser.add_argument("--port", type=int, default=8080)
    args = parser.parse_args()
    token = os.environ["APP_OPTIONEXECUTION_TOKEN"]

    def get(path):
        http = HTTPConnection("127.0.0.1", args.port, timeout=15)
        try:
            http.request("GET", "/api/options/execution/" + path,
                         headers={"Authorization": "Bearer " + token})
            response = http.getresponse()
            if response.status != 200:
                raise ValueError("Local API returned HTTP " + str(response.status))
            return json.loads(response.read(500000), parse_float=Decimal)
        finally:
            http.close()

    print(observe(get, time.sleep, 60))
