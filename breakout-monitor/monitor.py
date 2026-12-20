import momentum_alert as momentum
import datetime as dt, sys, json, http.client, hashlib, re, time
from decimal import Decimal as D
from pathlib import Path
root=Path(__file__).resolve().parent
sys.path[:0]=[str(root.parent/d) for d in ('readonly-agent','readonly-mcp')]
import agent, market
ET=agent.ET
def get(path):
    return agent.request(http.client.HTTPConnection('127.0.0.1',8080,timeout=10),'GET',path)

def bars(s,di):
    frame,field,path=('M15','series',f'/api/adx/{s}?timespan=M15&count=600&bars=6') if di else ('M5','bars',f'/api/history/{s}?timespan=M5&count=30')
    r=get(path)
    if r['ticker']!=s or r['timespan']!=frame:
        raise ValueError()
    return {int(dt.datetime.fromisoformat(b['timestamp']).timestamp()):b for b in r[field]}

from stages import candidates,evaluate,allowed,record,MINIMUM
from concurrent.futures import ThreadPoolExecutor

def trend(s):
    r=get(f'/api/supertrend/{s}?timespan=M1&count=600&bars=35')
    if r['ticker']!=s or r['timespan']!='M1': raise ValueError()
    return {int(dt.datetime.fromisoformat(b['timestamp']).timestamp()):b for b in r['series']}

def option(s,spot,day,side):
    kind="C" if side==1 else "P"
    rows=get('/api/options/contracts')['results']
    calls=[]
    for row in rows:
        if row['underlying']!=s: continue
        for name in row['occSymbols']:
            m=re.fullmatch(re.escape(s)+r'(\d{6})([CP])(\d{8})',name)
            if not m or m[2]!=kind: continue
            expiry=dt.datetime.strptime(m[1],'%y%m%d').date()
            strike=D(m[3])/1000
            if day<expiry<=day+dt.timedelta(days=30) and abs(strike-spot)<=spot*D('.02'):
                calls.append((abs(strike-spot),expiry,strike,name))
    if not calls: return None
    _,expiry,strike,name=min(calls)
    return f'{name} (${strike:g} {kind}, {expiry})'

def message(s,event,minute):
    stage,side,mode,start,level,price,ratio,partial,quarter=event
    def clock(t): return dt.datetime.fromtimestamp(t,ET).strftime('%H:%M')
    early=stage=='early'
    label='EARLY WARNING • provisional' if early else 'CONFIRMED BREAKOUT'
    direction,edge,move,kind=('LONG','high','rising','CALL') if side==1 else ('SHORT','low','falling','PUT')
    day=dt.datetime.fromtimestamp(minute,ET).date()
    price_label='Developing 5m' if partial else '5m close '+clock(start+300)
    vol='projected pace' if partial else 'actual'
    di='forming' if early else 'closed '+clock(quarter)
    confirmation=f'15m DI {di}'
    minimum=MINIMUM.get(mode,1.5)
    if mode=='momentum':
        comparison='>' if side==1 else '<'
        confirmation=(f'15m EMA20 {comparison} EMA50 at {clock(quarter)} | '
                      f'5m +DI {comparison} −DI ({"forming" if early else "closed"})')
    text=(f'{label} | {s} {direction} • {mode}\n{day} {clock(minute)} ET\n'
          f'{price_label}: ${price} | prior 30m {edge}: ${level}\n'
          f'Volume {ratio:.2f}× ({vol}, threshold {minimum}×)\n'
          f'1m Supertrend {move} | {confirmation}. ')
    if mode=='momentum':
        text+=momentum.context(get,s,minute)+'\n'
    if early:
        return text+'May reverse before confirmation. No trades.'
    try: idea=option(s,price,day,side)
    except Exception: idea=None
    text+=f'\n{kind} to research: {idea}. Check live spread; full premium at risk.' if idea else f'\nNo verified near-money {kind}.'
    return text+f'\nUnderlying reference only: close ${price}, invalidation ${level}, illustrative 2R ${price+2*(price-level):.2f}. No trades.'


def inspect(s,minute):
    f=bars(s,False)
    if minute//300*300-300 not in f: raise ValueError('stale')
    if minute//300*300 in f:
        f[minute//300*300]['observed']=int(time.time())
    items=list(candidates(f,minute))
    if not items: return [],False
    events=[]
    try:
        events.extend(e for e in evaluate(items,bars(s,True),trend(s),minute) if e[2]=='reversal')
    except Exception as exc:
        print(s,'reversal unavailable',type(exc).__name__,flush=True)
    try:
        events.extend(momentum.scan(get,s,items,minute))
    except Exception as exc:
        print(s,'momentum unavailable',type(exc).__name__,flush=True)
    return sorted(events,key=lambda x:x[0]!='confirmed'),True


def run(check):
    now=dt.datetime.now(ET)
    if now.weekday()>=5 or not 601<=now.hour*60+now.minute<965: return
    if hashlib.sha256(agent.credentials()[1].encode()).hexdigest()!=(root/'channel.sha256').read_text().strip():
        raise ValueError('Channel changed')
    minute=min(int(now.timestamp())//60*60,int(now.replace(hour=16,minute=0,second=0).timestamp()))
    state=root/'state.json'
    cache=json.loads(state.read_text()) if state.exists() else {}
    names=market.watchlist()
    errors=[]; hits=[]; examined=0
    with ThreadPoolExecutor(max_workers=3) as pool:
        jobs={s:pool.submit(inspect,s,minute) for s in names}
        for s,job in jobs.items():
            try:
                events,detailed=job.result()
                examined+=int(detailed)
                r=cache.setdefault(s,{})
                for event in events:
                    ledger=r.setdefault('ema2050',{}) if event[2]=='momentum' else r
                    if not allowed(ledger,event): continue
                    text=message(s,event,minute)
                    if check: print(text)
                    else:
                        if time.time()-minute >= (60 if event[0]=='early' else 300): continue
                        agent.telegram(text)
                    hits.append((s,*event[:3]))
                    record(ledger,event)
                    if not check:
                        tmp=state.with_suffix('.tmp')
                        tmp.write_text(json.dumps(cache))
                        tmp.replace(state)
            except Exception as exc:
                errors.append((s,type(exc).__name__))
    print(now.isoformat(),len(names),'detailed',examined,'alerts',hits,'errors',errors,flush=True)


if __name__=='__main__':
    if '--check' in sys.argv:
        run(True)
    else:
        # launchd restarts the process outside market hours. Align active runs
        # to :08 instead of accumulating request latency between scans.
        while True:
            now=dt.datetime.now(ET)
            if now.weekday()>=5 or not 600<=now.hour*60+now.minute<965: break
            if now.second<8: time.sleep(8-now.second)
            run(False)
            time.sleep((8-time.time())%60)
