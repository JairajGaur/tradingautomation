from signals import *
e=9000
q={e-1800:dict(plusDi='2',minusDi='3',adx='26'),e-900:dict(plusDi='5',minusDi='3',adx='27')}
assert regime(q,e)=='reversal'
q[e-1800]['plusDi']='4'
assert regime(q,e)=='continuation'
q[e-900]['adx']='25'
assert not regime(q,e)
t={e-i*60:dict(direction='UP',supertrend=str(10-i)) for i in (1,2,3)}
assert rising(t,e)
t[e-60]['supertrend']='8'
assert not rising(t,e)
f={e-i*300:dict(close='101',high='100',volume=100) for i in range(1,8)}
f[e-300]['volume']=150
assert setup(f,e)[2]==1.5
f[e-300]['close']='100'
assert not setup(f,e)
print('signal checks passed')
