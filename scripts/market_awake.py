"""Opt-in Mac idle-sleep guard. No application startup, orders or power schedule changes."""
import argparse
from datetime import datetime
import os
from pathlib import Path
import plistlib
import sys
from zoneinfo import ZoneInfo

ET = ZoneInfo("America/New_York")


def remaining(now):
    local = now.astimezone(ET)
    start = local.replace(hour=9, minute=20, second=0, microsecond=0)
    end = local.replace(hour=16, minute=5, second=0, microsecond=0)
    if local.weekday() >= 5 or not start <= local < end:
        return 0
    return int((end - local).total_seconds())


def agent():
    # A delayed tick after sleep must only cover the remaining session.
    return dict(Label="com.tradingautomation.market-awake", RunAtLoad=True,
                StartInterval=60, ProgramArguments=[
                    sys.executable, str(Path(__file__).resolve()), "--hold"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--plist", action="store_true", help="Print a login agent without installing it")
    mode.add_argument("--hold", action="store_true", help="Prevent idle sleep until 16:05 ET on weekdays")
    args = parser.parse_args()
    seconds = remaining(datetime.now(ET))
    if args.plist:
        sys.stdout.buffer.write(plistlib.dumps(agent()))
    elif args.hold and seconds:
        os.execl("/usr/bin/caffeinate", "caffeinate", "-i", "-t", str(seconds))
    elif not args.hold:
        print(f"Preview only. Would prevent idle sleep for {seconds} seconds.")
