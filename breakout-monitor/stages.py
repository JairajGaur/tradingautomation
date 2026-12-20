"""Timestamps are bar start times in epoch seconds. No I/O."""
from decimal import Decimal as D
from datetime import datetime
from zoneinfo import ZoneInfo

ET=ZoneInfo("America/New_York")
NEAR=D("0.0015")
MINIMUM={"reversal":1.25,"continuation":1.5}


def regime(previous, current, side):
    def spread(b):
        return side*(D(b["plusDi"])-D(b["minusDi"]))
    if spread(current)<=0:
        return None
    if spread(previous)<=0:
        return "reversal"
    if D(current["adx"])>=25 and D(current["adx"])>D(previous["adx"]):
        return "continuation"


def moving(st,end,side):
    bars=[st[end-i*60] for i in (3,2,1)]
    if not all(b["direction"]==("UP" if side==1 else "DOWN") for b in bars):
        return False
    a,b,c=[side*D(row["supertrend"]) for row in bars]
    return a<b<c


def candidates(f,minute):
    # Price/volume prefilter. Only these names require 1m and 15m analysis.
    recent=minute//300*300
    quarter=minute//900*900
    for start in range(recent,quarter-901,-300):
        local=datetime.fromtimestamp(start,ET)
        if local.hour<10 or local.hour>=16 or start not in f:
            continue
        partial=start==recent
        if partial and minute==recent:
            continue
        if any(start-300*i not in f for i in range(1,7)): continue
        prior=[f[start-300*i] for i in range(1,7)]
        total=sum(int(b["volume"]) for b in prior)
        if total<=0: continue
        price=D(f[start]["close"])
        ratio=6*int(f[start]["volume"])/total
        # Use actual elapsed seconds for the developing M5 bar.
        if partial:
            observed=f[start].get("observed",minute)
            elapsed=observed-start
            if not 60<=elapsed<300: continue
            ratio*=300/elapsed
        if ratio<MINIMUM["reversal"]: continue
        for side,level in [(1,max(D(b["high"]) for b in prior)),
                           (-1,min(D(b["low"]) for b in prior))]:
            distance=side*(price-level)
            if level<=0 or (distance < -level*NEAR if partial else distance<=0):
                continue
            yield start,side,level,price,ratio,partial


def evaluate(items,q,st,minute):
    quarter=minute//900*900
    latest=minute//300*300
    for start,side,level,price,ratio,partial in items:
        end=start+300
        trend_end=minute if partial else end
        if any(trend_end-i*60 not in st for i in (1,2,3)): continue
        if not moving(st,trend_end,side): continue
        # A closed breakout can wait for the containing M15 candle to confirm.
        if not partial:
            mode=regime(q[quarter-1800],q[quarter-900],side)
            delayed=end<latest
            if (mode and ratio>=MINIMUM[mode] and
                (not delayed or (mode=="reversal" and end<quarter and
                 side*(D(st[latest-60]["close"])-level)>0 and
                 st[latest-60]["direction"]==("UP" if side==1 else "DOWN")))):
                yield "confirmed",side,mode,start,level,price,ratio,False,quarter
        if quarter in q and start>=quarter and (partial or end==latest):
            mode=regime(q[quarter-900],q[quarter],side)
            if mode and ratio>=MINIMUM[mode]:
                yield "early",side,mode,start,level,price,ratio,partial,quarter


def allowed(state,event):
    stage,side,mode,start,*_,quarter=event
    # Preserve legacy sent markers and coalesce same-side alerts per stage and quarter.
    if side==1 and state.get("sent")==quarter: return False
    if state.get(f"confirmed{side}")==quarter: return False
    if state.get(f"closed{side}",0)>=start: return False
    return state.get(f"{stage}{side}")!=quarter


def record(state,event):
    stage,side,mode,start,*_,quarter=event
    state[f"{stage}{side}"]=quarter
    if stage=="confirmed": state[f"closed{side}"]=start
