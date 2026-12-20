import datetime as dt, hashlib, http.client, sys
from decimal import Decimal as D
from pathlib import Path
root=Path(__file__).resolve().parent
sys.path.insert(0,str(root.parent/'readonly-agent'))
import agent
ET=agent.ET

def fetch(path,frame,field):
    data=agent.request(http.client.HTTPConnection('127.0.0.1',8080,timeout=12),'GET',path)
    if data['ticker']!='IWM' or data['timespan']!=frame:
        raise ValueError('wrong instrument')
    return {int(dt.datetime.fromisoformat(b['timestamp']).timestamp()):b for b in data[field]}

def evaluate(st,f,end):
    start=end-300
    b=f[start]
    if not D(f[start-300]['close'])<=D('264.53')<D(b['close']):
        return None
    total=sum(int(f[start-i*300]['volume']) for i in range(1,7))
    if total<=0 or 4*int(b['volume'])<total:
        return None
    # Retain an early rising pair only while direction remains bullish.
    for finish in range(end-60,start-1,-60):
        if st[finish]['direction']!='UP': return None
        last=[st[finish-i*60] for i in (2,1,0)]
        if all(x['direction']=='UP' for x in last):
            a,m,z=[D(x['supertrend']) for x in last]
            if a<m<z: break
    else:
        return None
    stamp=dt.datetime.fromtimestamp(end,ET)
    opening=int(stamp.replace(hour=9,minute=30).timestamp())
    for t in range(finish-120,opening-1,-60):
        if st[t]['direction']!='UP':
            return None
        if st[t].get('flip') is True or (t-60 in st and st[t-60]['direction']=='DOWN'):
            return (f"IWM • Bullish breakout {stamp:%Y-%m-%d %H:%M} ET\n"
                    f"5m close ${b['close']} above $264.53 • volume {6*int(b['volume'])/total:.2f}× prior six bars\n"
                    f"1m Supertrend turned UP and rose {a:.4f} → {m:.4f} → {z:.4f}. No trade placed.")
    return None

def run():
    now=dt.datetime.now(ET)
    sent=root/'sent'
    if sent.exists() or now.weekday()>=5 or not 575<=now.hour*60+now.minute<965:
        return
    if hashlib.sha256(agent.credentials()[1].encode()).hexdigest()!=(root/'channel.sha256').read_text().strip():
        raise ValueError('destination changed')
    end=(int(now.timestamp())-10)//300*300
    if end<int(now.replace(hour=9,minute=35,second=0).timestamp()): return
    f=fetch('/api/history/IWM?timespan=M5&count=20','M5','bars')
    b=f[end-300]
    test='--check' in sys.argv
    msg=None
    if test or D(f[end-600]['close'])<=D('264.53')<D(b['close']):
        st=fetch('/api/supertrend/IWM?timespan=M1&count=600&bars=420','M1','series')
        print('M1',st[end-60]['direction'],len(st),flush=True)
        msg=evaluate(st,f,end)
    print(now.isoformat(),b['close'],bool(msg),flush=True)
    if msg and not test:
        agent.telegram(msg)
        sent.write_text(now.isoformat())

if __name__=='__main__':
    try: run()
    except Exception as exc:
        print(dt.datetime.now(ET),type(exc).__name__,flush=True)
        sys.exit(1)
