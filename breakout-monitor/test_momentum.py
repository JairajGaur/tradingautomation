import unittest
from momentum_alert import *
from stages import allowed,record

class Tests(unittest.TestCase):
    def test_both_directions(self):
        for side in [1,-1]:
            c=900*100
            prices=[100-side*i/10 for i in range(80)]+[100+side*10]*20
            h={i*900:dict(close=str(p)) for i,p in enumerate(prices)}
            h[c]=dict(close=str(100-side*90))
            self.assertEqual(alignment(h,c),side)
            d={c:dict(plusDi=20+side,minusDi=20-side)}
            t={c+i*60:dict(direction='UP' if side==1 else 'DOWN',supertrend=100+i*side) for i in range(5)}
            state={}
            for partial in [True,False]:
                item=(c,side,D('100'),D('100')+side,1.5,partial)
                m=c+(240 if partial else 300)
                def events(items):return list(detect(items,m,h,d,t))
                e=events([item])[0]
                self.assertEqual(e[0],'early' if partial else 'confirmed')
                self.assertTrue(allowed(state,e))
                record(state,e)
                self.assertFalse(allowed(state,e))
                self.assertFalse(events([(*item[:4],1.49,partial)]))
                d[c]['plusDi']=d[c]['minusDi']
                self.assertFalse(events([item]))
                d[c]['plusDi']=20+side
    def test_no_cross(self):
        self.assertEqual(alignment({900*i:dict(close=100+i) for i in range(90)},900*90),0)
