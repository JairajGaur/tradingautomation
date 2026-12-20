"""Pure setup classification. Input is derived market data, output is one label."""
import json
import sys
from decimal import Decimal, getcontext


def rejection(bar):
    wick = bar["high"] - bar["open"]
    body = bar["open"] - bar["close"]
    return (bar["high"] > bar["resistance"] > bar["close"] > bar["ema600"]
            and body >= 0 and wick >= 2 * body
            and 2 * wick >= bar["high"] - bar["low"]
            and bar["latest"] < bar["low"]
            and bar["intervening_high"] <= bar["high"])


def classify(signal):
    if signal.get("kind") == "underlying":
        return "wick" if rejection(signal) else "none"
    if signal["wick"]:
        return "wick"
    age = signal["age"]
    separation = abs(signal["cross_offset"])
    if 0 < age <= 900 and separation <= 300 and signal["close2"] <= signal["ema2"]:
        return "reversal"
    if 0 < age <= 180 and separation <= 180:
        return "fresh"
    if age >= 300 and signal["close"] > signal["previous_high"]:
        for offset, low, high, ema in signal["bars"]:
            if offset <= min(signal["since_flip"], signal["since_cross"]):
                if low <= ema and signal["close"] > high:
                    return "continuation"
    return "none"


if __name__ == "__main__":
    getcontext().prec = 80
    print(classify(json.load(sys.stdin, parse_float=Decimal)))
