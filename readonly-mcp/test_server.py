"""Offline: mock every HTTP connection, including unexpected calls."""
from unittest import TestCase
from unittest.mock import patch
import json
import server as s
import market


class ResearchTests(TestCase):
    def setUp(self):
        p = patch.object(market, "HTTPConnection")
        self.client = p.start()
        self.addCleanup(p.stop)
        self.conn = self.client.return_value
        self.response = self.conn.getresponse.return_value
        self.response.status = 200

    def reply(self, **data):
        self.response.read.return_value = json.dumps(data).encode()

    def test_allowlist(self):
        self.assertEqual(set(market.ROUTES), {"adx","ema","price","history","supertrend",
                                              "scan","orb","swift"})
        for value in ("../trade", "SPY?x", "/api/orders", "A,B", "", "A\nB"):
            with self.assertRaises(ValueError):
                s.get_price(value)
        with self.assertRaises(KeyError):
            market.fetch("orders", "QQQ")
        with self.assertRaises(ValueError):
            s.get_candles("AAPL", count=501)
        self.client.assert_not_called()

    def test_redirect(self):
        self.response.status = 302
        with self.assertRaises(ValueError):
            s.get_price("SPY")
        self.conn.request.assert_called_once()
        self.response.read.assert_not_called()

    def test_filter(self):
        self.reply(ticker="SPY", price=123, secret="discard")
        self.assertEqual(s.get_price("spy"), {"ticker":"SPY","price":123})
        self.client.assert_called_once_with("127.0.0.1", 8080, timeout=18)
        self.assertEqual(self.conn.request.call_args.args, ("GET","/api/price/SPY"))

    def test_indicators(self):
        self.reply(ticker="SPY", timespan="M5", bars=[], emaValues={}, latestAdx="21",
                   latestSupertrend="10")
        result = s.analyze_stock("SPY")
        self.assertEqual(result["adx"]["latestAdx"], "21")
        self.assertEqual(self.conn.request.call_count, 4)
        for c in self.conn.request.call_args_list:
            self.assertEqual(c.args[0], "GET")

    def test_screen(self):
        self.reply(recommendations=[dict(ticker="A",action="BUY",bias="BULLISH"),
                                    dict(ticker="B",action="HOLD")])
        self.assertEqual(len(s.get_recommendations(["A","B"])["rows"]), 1)
        self.reply(ticker="A",action="HOLD")
        self.assertEqual(s.scan_market(["A"])["evaluated"], 1)
        with self.assertRaises(ValueError):
            s.scan_market(["B"])

    def test_replay(self):
        self.reply(ticker="QQQ", date="2025-01-06", signals=[])
        for strategy in ("swift","orb"):
            s.run_backtest("QQQ", strategy, "2025-01-06")
            self.assertEqual(self.conn.request.call_args.args,
                             ("GET", f"/api/{strategy}-scan/backtest/QQQ?date=2025-01-06"))
