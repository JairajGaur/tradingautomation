from datetime import datetime, timezone
import unittest
from market_awake import agent, remaining, ET


class MarketAwakeTest(unittest.TestCase):
    def test_weekday_bounds_and_wake_during_session(self):
        for hour, minute, expected in [(9,19,0), (9,20,24300), (10,2,21780), (16,5,0)]:
            at = datetime(2026,12,21,hour,minute,tzinfo=ET)
            self.assertEqual(expected, remaining(at.astimezone(timezone.utc)))

    def test_summer_and_weekend(self):
        self.assertEqual(24300, remaining(datetime(2026,7,6,13,20,tzinfo=timezone.utc)))
        self.assertEqual(0, remaining(datetime(2026,12,20,10,tzinfo=ET)))
        self.assertEqual("--hold", agent()["ProgramArguments"][-1])
