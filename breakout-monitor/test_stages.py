import unittest
from stages import *

class Test(unittest.TestCase):
    def setUp(self):
        self.c=int(datetime(2026,12,17,13,30,tzinfo=ET).timestamp())

    def fixture(self,side,mode,volume,price):
        c=self.c
        f={c-i*300:dict(high='100',low='99',volume=100,close='99.5') for i in range(7)}
        f[c].update(close=price,volume=volume)
        def di(d,adx):
            return dict(plusDi=20+d,minusDi=20-d,adx=adx)
        q={c-1800:di(side,27),c-900:di(-side if mode=='reversal' else side,26),c:di(side,27)}
        st={c+i*60:dict(direction='UP' if side==1 else 'DOWN',supertrend=100+side*i,close=price) for i in range(15)}
        return f,q,st

    def events(self,fixture,n):
        f,q,st=fixture
        minute=self.c+n*60
        return list(evaluate(candidates(f,minute),q,st,minute))

    def test_symmetric(self):
        for side,price in [(1,'100.1'),(-1,'98.9')]:
            for mode,limit in [('reversal',125),('continuation',150)]:
                with self.subTest(side=side,mode=mode):
                    d=self.fixture(side,mode,limit,price)
                    early=self.events(d,5)[0]
                    self.assertEqual(early[:3],('early',side,mode))
                    if mode=='continuation':
                        d[1][self.c-1800].update(plusDi=20+side,minusDi=20-side,adx=20)
                    confirmed=self.events(d,15 if mode=='reversal' else 5)[0]
                    self.assertEqual(confirmed[:3],('confirmed',side,mode))
                    state={}
                    record(state,early)
                    self.assertFalse(allowed(state,early))
                    self.assertTrue(allowed(state,confirmed))
                    record(state,confirmed)
                    self.assertFalse(allowed(state,confirmed))
                    d[0][self.c]['volume']=limit-1
                    self.assertFalse(self.events(d,5))

    def test_near(self):
        for side,price in [(1,'99.86'),(-1,'99.14')]:
            d=self.fixture(side,'reversal',100,price)
            event=self.events(d,4)[0]
            self.assertEqual(event[0],'early')
            self.assertTrue(event[6]==1.25 and event[7])
            self.assertFalse(self.events(d,5))
            d[0][self.c]['close']='99.5'
            self.assertFalse(self.events(d,4))

    def test_lost_breakout(self):
        d=self.fixture(1,'reversal',130,'100.1')
        d[2][self.c+840]['close']='99'
        self.assertFalse(self.events(d,15))

    def test_flat_and_falling_adx(self):
        d=self.fixture(1,'continuation',150,'100.1')
        d[1][self.c]['adx']=25
        self.assertFalse(self.events(d,5))
        d[1][self.c]['adx']=30
        d[2][self.c+240]['supertrend']=103
        self.assertFalse(self.events(d,5))

    def test_closed_continuation(self):
        d=self.fixture(-1,'continuation',150,'98.8')
        d[1][self.c-1800]=dict(plusDi=10,minusDi=20,adx=25)
        self.assertIn('confirmed',[r[0] for r in self.events(d,5)])
        d[1][self.c-900]['adx']=23
        self.assertNotIn('confirmed',[r[0] for r in self.events(d,5)])
