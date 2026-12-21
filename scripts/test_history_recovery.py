import tempfile
import unittest
from datetime import datetime
from pathlib import Path
from unittest.mock import Mock

from history_recovery import check, ET


class RecoveryTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.home = Path(temp.name)
        (self.home / "completed").mkdir()
        self.cursor = self.home / "queued-through"
        self.cursor.write_text("2026-12-18")
        self.universe = self.home / "universe"
        self.universe.write_text("SPY\n")
        self.worker = Mock(return_value=0)
        self.ready = Mock(return_value=True)

    def tick(self, day, hour, minute=0):
        check(self.home,self.universe,lambda: datetime(2026,12,day,hour,minute,tzinfo=ET),
              self.ready,self.worker)

    def test_wake_and_docker_recovery(self):
        self.tick(23,10)
        self.ready.assert_not_called()
        self.worker.assert_not_called()
        self.assertEqual(self.cursor.read_text().strip(),"2026-12-22")
        self.ready.return_value=False
        self.tick(23,20,20)
        self.worker.assert_not_called()
        self.universe.write_text("QQQ\n")
        self.ready.return_value=True
        self.tick(23,20,25)
        self.assertEqual([call.args[0].stem for call in self.worker.call_args_list],
                         ["2026-12-21","2026-12-22","2026-12-23"])
        self.assertEqual((self.home/"completed/2026-12-21.txt").read_text(),"SPY\n")
        self.tick(23,21)
        self.assertEqual(self.worker.call_count,3)

    def test_interrupted_session_survives_restart(self):
        self.worker.side_effect=[1,0]
        self.tick(21,20,19)
        self.worker.assert_not_called()
        self.tick(21,20,20)
        self.tick(22,4)
        self.assertEqual(self.worker.call_count,1)
        self.tick(22,20,10)
        self.assertEqual(self.worker.call_count,2)
        self.assertEqual(self.worker.call_args_list[0],self.worker.call_args_list[1])

    def test_partial_day_does_not_block_newer_work(self):
        self.worker.side_effect=[2,0,0]
        self.tick(22,21)
        self.tick(22,22)
        self.assertEqual([c.args[0].stem for c in self.worker.call_args_list],
                         ["2026-12-21","2026-12-22","2026-12-21"])


if __name__ == "__main__":
    unittest.main()
