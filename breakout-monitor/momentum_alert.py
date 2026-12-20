"""Read-only regular-session momentum overlay. All timestamps are bar starts."""
from decimal import Decimal as D
from datetime import datetime
from stages import ET, moving

def alignment(history,boundary,signal=None):
    if boundary-900 not in history: return 0
    ema={}
    last=0
    crossed=None
    for index,start in enumerate(sorted(i for i in history if i+900<=boundary)):
        close=D(history[start]['close'])
        for n in (20,50):
            prev=ema.get(n,close)
            ema[n]=prev+(close-prev)*2/(n+1)
        sign=(ema[20]>ema[50])-(ema[20]<ema[50])
        if index>=50 and sign*last<0: crossed=start+900
        if sign: last=sign
    return sign if crossed and (signal is None or crossed<signal) else 0

def feed(get,s,path,frame,key,count,extra=''):
    data=get(f'/api/{path}/{s}?timespan={frame}&count={count}&sessions=RTH{extra}')
    if data['ticker']!=s or data['timespan']!=frame: raise ValueError('market mismatch')
    return {int(datetime.fromisoformat(x['timestamp']).timestamp()):x for x in data[key]}

def eligible(items,minute):
    for item in items:
        start,side,level,price,ratio,partial=item
        if ratio>=1.5 and (partial or start+300==minute//300*300):
            yield item

def detect(items,minute,history,di,st):
    for start,side,level,price,ratio,partial in eligible(items,minute):
        end=minute if partial else start+300
        quarter=end//900*900
        if alignment(history,quarter,end)!=side or start not in di: continue
        b=di[start]
        if side*(D(b['plusDi'])-D(b['minusDi']))<=0: continue
        if not moving(st,end,side): continue
        yield ('early' if partial else 'confirmed',side,'momentum',start,level,price,ratio,partial,quarter)

def scan(get,s,items,minute):
    if not list(eligible(items,minute)): return []
    return list(detect(items,minute,
        feed(get,s,'history','M15','bars',600),
        feed(get,s,'adx','M5','series',600,'&bars=6'),
        feed(get,s,'supertrend','M1','series',600,'&bars=12')))

def context(get,s,minute):
    start=int(datetime.fromtimestamp(minute,ET).replace(hour=9,minute=30,second=0).timestamp())
    end=minute//300*300
    labels=[]
    for name in dict.fromkeys([s,'SPY','QQQ']):
        try:
            data=feed(get,name,'history','M5','bars',90)
            b=data[end-300]
            if name==s:
                bars=[data[i] for i in range(start,end,300)]
                pv=sum(sum(D(x[k]) for k in ('high','low','close'))*x['volume'] for x in bars)
                labels.append(f"VWAP ${pv/(3*sum(x['volume'] for x in bars)):.2f}")
            if name in ('SPY','QQQ'):
                change=D(b['close'])-D(data[start]['open'])
                labels.append(name+(' up' if change>0 else ' down' if change<0 else ' flat'))
        except Exception:
            continue
    return ' | '.join(labels)
