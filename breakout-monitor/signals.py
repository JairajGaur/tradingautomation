"""All timestamps are candle starts in epoch seconds. end is a close boundary."""
from decimal import Decimal as D

def regime(q,end):
    c=end//900*900
    p,b=q[c-1800],q[c-900]
    if D(b['plusDi'])<=D(b['minusDi']): return
    if D(p['plusDi'])<=D(p['minusDi']): return 'reversal'
    if D(b['adx'])>=25 and D(b['adx'])>D(p['adx']): return 'continuation'

def setup(f,end):
    b=f[end-300]
    prior=[f[end-300*i] for i in range(2,8)]
    high=max(D(x['high']) for x in prior)
    vol=sum(int(x['volume']) for x in prior)
    close=D(b['close'])
    if close>high and vol>0:
        return high,close,6*int(b['volume'])/vol

def rising(st,end):
    rows=[st[end-i*60] for i in (3,2,1)]
    if not all(x['direction']=='UP' for x in rows): return False
    a,b,c=[D(x['supertrend']) for x in rows]
    return a<b<c
