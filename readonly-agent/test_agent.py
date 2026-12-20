import unittest
from unittest.mock import patch
import agent as a


class TestWatcher(unittest.TestCase):
    def setUp(self):
        self.row = dict(ticker="SPY", action="BUY", bias="BULLISH", reason="Rising", close="100")
        self.v = dict(action="ENTER", ok=True, conviction=8, riskFlags=["gap"], rationale="Trend")
        self.ai = dict(ticker="SPY", timeframe="M5", llmEnabled=True, verdict=self.v)
        self.bar = dict(timestamp="2026-12-17T15:00:00Z", close="100")
        self.history = dict(ticker="SPY", timespan="M5", bars=[self.bar, {}])
        self.out = []
        self.seen = {}
        for mock in (patch.object(a, "now", return_value=a.datetime(2026,12,17,10,6,tzinfo=a.ET)),
                     patch.object(a, "request", side_effect=self.reply)):
            self.addCleanup(mock.stop)
            mock.start()

    def reply(self, conn, method, path):
        self.assertEqual((conn.host, method), ("127.0.0.1", "GET"))
        return {"/api/adx/recommend": self.row, "/api/history/SPY": self.history,
                "/api/llm/evaluate/SPY": self.ai}[path.split("?")[0]]

    def run_scan(self):
        a.scan(["SPY"], self.out.append, self.seen)

    def test_success_and_cooldown(self):
        self.run_scan()
        self.run_scan()
        self.assertEqual(len(self.out), 1)
        self.assertIn("gap", self.out[0])
        self.assertEqual(a.request.call_count, 4)

    def test_no_ai_fallback(self):
        for change in [dict(ok=False), dict(action="WAIT"), dict(action="SKIP"), dict(conviction=6)]:
            with patch.dict(self.v, change):
                self.run_scan()
        self.assertFalse(self.out)

    def test_batch_hold(self):
        a.request.side_effect = None
        a.request.return_value = dict(recommendations=[dict(self.row, action="HOLD")])
        self.run_scan()
        self.assertEqual(a.request.call_count, 1)

    def test_stale_and_mismatch(self):
        for change in [dict(timestamp="2026-12-16T15:00:00Z"), dict(close="99")]:
            with patch.dict(self.bar, change):
                self.run_scan()
        self.assertFalse(self.out)

    def test_route_limits(self):
        with self.assertRaises(KeyError):
            a.read("trade", "SPY")
        with self.assertRaises(ValueError):
            a.read("ai", "../trade")
        a.request.assert_not_called()

    def test_telegram(self):
        with patch.object(a, "credentials", return_value=("123:fake", "456")):
            a.request.side_effect = None
            a.request.return_value = {"ok": True}
            a.telegram("example")
            conn, method, path, data = a.request.call_args.args
            self.assertEqual((conn.host, method, path), ("api.telegram.org","POST","/bot123:fake/sendMessage"))
            self.assertEqual(a.json.loads(data)["chat_id"], "456")
            a.request.return_value = {"ok": False}
            with self.assertRaises(RuntimeError):
                a.telegram("example")

    def test_session(self):
        self.assertFalse(a.in_session(a.now().replace(hour=16)))
        self.assertFalse(a.in_session(a.now().replace(day=19)))

    def test_openai_independent(self):
        bars = [dict(self.bar, open="98", high="101", low="97", volume=1000,
                     private="excluded") for _ in range(60)] + [{}]
        self.history["bars"] = bars
        verdict = {k: v for k,v in self.v.items() if k != "ok"}
        def route(conn, method, path, *args):
            if conn.host != "api.openai.com":
                return self.reply(conn, method, path)
            return {"status":"completed", "output":[{"type":"message", "content":[
                {"type":"output_text", "text":a.json.dumps(verdict)}]}]}
        a.request.side_effect = route
        a.scan(["SPY"], self.out.append, self.seen, "test-key")
        self.assertIn("OpenAI", self.out[0])
        self.assertEqual(a.request.call_count, 3)
        conn, method, path, payload, headers = a.request.call_args.args
        self.assertEqual((conn.host, method, path), ("api.openai.com","POST","/v1/responses"))
        self.assertEqual(headers["Authorization"], "Bearer test-key")
        self.assertNotIn("private", payload)
        self.assertNotIn("test-key", payload)
        self.assertIs(a.json.loads(payload)["store"], False)
        verdict["action"] = "WAIT"
        self.assertIsNone(a.recommendation(self.row, "test-key"))

    def test_invalid_openai(self):
        import openai_analysis
        bars = [dict(self.bar, open="98", high="101", low="97", volume=1000)] * 10
        for part in [{"type":"refusal"}, {"type":"output_text", "text":"{}"},
                     {"type":"output_text", "text":"bad"}]:
            a.request.side_effect = None
            a.request.return_value = {"status":"completed", "output":[
                {"type":"message", "content":[part]}]}
            with self.assertRaises(ValueError):
                openai_analysis.analyze("SPY", bars, "test-key", a.request)

    def test_missing_key(self):
        with patch("sys.argv", ["agent.py","--provider","openai"]), patch.object(
                a, "settings", return_value=("",)), patch("sys.stderr"):
            with self.assertRaises(SystemExit) as error:
                a.main()
            self.assertEqual(error.exception.code, 2)
            a.request.assert_not_called()
