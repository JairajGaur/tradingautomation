import datetime as dt, http.client, json, sys, hashlib
from pathlib import Path
from zoneinfo import ZoneInfo
from decimal import Decimal as D
root=Path(__file__).resolve().parent
sys.path.insert(0,str(root.parent/'readonly-agent'))
import agent
ET=ZoneInfo('America/New_York')

def fetch(path,frame,field):
    r=agent.request(http.client.HTTPConnection('127.0.0.1',8080,timeout=12),'GET',path)
    if r['ticker']!='SPCX' or r['timespan']!=frame:
        raise ValueError('Mismatch')
    return {int(dt.datetime.fromisoformat(x['timestamp']).timestamp()):x for x in r[field]}

def evaluate(f,q,t):
    end=t//300*300
    cross=t//900*900
    prev,cur=q[cross-1800],q[cross-900]
    def spread(b):
        return D(b['plusDi'])-D(b['minusDi'])
    if not spread(prev)<=0<spread(cur):
        return None
    for e in range(end,cross-601,-300):
        stamp=dt.datetime.fromtimestamp(e,ET)
        if stamp.hour*60+stamp.minute<575:
            continue
        b=f[e-300]
        total=sum(int(f[e-i*300]['volume']) for i in range(2,8))
        if total<=0:
            continue
        ratio=6*int(b['volume'])/total
        if D(b['close'])>D('151.10') and ratio>=1.5:
            return (f"SPCX | Confirmed bullish crossover • {stamp:%Y-%m-%d} ET\n"
                    f"5m close {stamp:%H:%M}: ${b['close']} • volume {ratio:.2f}x prior 6 bars\n"
                    f"15m close {dt.datetime.fromtimestamp(cross,ET):%H:%M}: "
                    f"+DI {float(cur['plusDi']):.2f} crossed above -DI {float(cur['minusDi']):.2f}. "
                    "Research only. No trade placed.")

def main():
    now=dt.datetime.now(ET)
    done=root/'sent'
    if done.exists():
        return
    check='--check' in sys.argv
    if now.weekday()>=5 or not 585<=now.hour*60+now.minute<965:
        return
    _,chat=agent.credentials()
    if hashlib.sha256(chat.encode()).hexdigest()!=(root/'channel.sha256').read_text().strip():
        raise ValueError('Channel changed')
    t=min(int(now.timestamp())-10,int(now.replace(hour=16,minute=0,second=0).timestamp()))
    f=fetch('/api/history/SPCX?timespan=M5&count=30','M5','bars')
    q=fetch('/api/adx/SPCX?timespan=M15&bars=6','M15','series')
    msg=evaluate(f,q,t)
    print(now.isoformat(),f[t//300*300-300]['close'],bool(msg),flush=True)
    if msg and not check:
        agent.telegram(msg)
        done.write_text(now.isoformat())

if __name__=='__main__':
    try:
        main()
    except Exception as exc:
        print(dt.datetime.now(ET),type(exc).__name__,flush=True)
        sys.exit(1)
