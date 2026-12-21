"""Durable ET session queue for the login agent. No broker or DB work during trading hours."""
import fcntl
import os
import socket
import subprocess
from datetime import date, datetime, time, timedelta
from pathlib import Path
from zoneinfo import ZoneInfo

ET = ZoneInfo("America/New_York")
HOME = Path.home() / "DocumentDB" / "history"
JAVA = "/opt/homebrew/opt/openjdk@17/bin/java"
UNIVERSE = Path("src/main/resources/universe.txt")


def allowed(now):
    return now.weekday() >= 5 or now.time() >= time(20, 10) or now.time() < time(3)


def enqueue(home, universe, now):
    pending = home / "pending"
    pending.mkdir(exist_ok=True)
    cursor = home / "queued-through"
    through = date.fromisoformat(cursor.read_text().strip())
    cutoff = now.date() - timedelta(days=now.time() < time(20, 20))
    while through < cutoff:
        through += timedelta(days=1)
        path = pending / (through.isoformat() + ".txt")
        if through.weekday() < 5 and not path.exists():
            data = universe.read_bytes()
            if not data.strip():
                raise ValueError("Empty universe")
            tmp = path.with_suffix(".tmp")
            tmp.write_bytes(data)
            tmp.replace(path)
            print("Queued", through, flush=True)
        # Only advance after the session snapshot is durable across process exits.
        tmp = cursor.with_suffix(".tmp")
        tmp.write_text(through.isoformat() + "\n")
        tmp.replace(cursor)
    return sorted(pending.glob("????-??-??.txt"))


def available():
    try:
        with socket.create_connection(("127.0.0.1", 10260), timeout=1):
            return True
    except OSError:
        return False


def run(path):
    runtime = HOME / "sync-runtime"
    if not runtime.is_dir():
        runtime = HOME / "runtime"
    return subprocess.run([JAVA, "-Xmx256m", "-XX:ActiveProcessorCount=1",
                           "-cp", f"{runtime}:{runtime}/*", "com.trading.archive.RecoveryJob",
                           str(path)]).returncode


def check(home, universe, clock, ready, worker):
    pending = enqueue(home, universe, clock())
    if not pending or not allowed(clock()) or not ready():
        return
    for path in pending:
        if not allowed(clock()):
            break
        status = worker(path)
        if status == 0:
            path.replace(home / "completed" / path.name)
            print("Resolved", path.stem, flush=True)
        else:
            print("Deferred", path.stem, "status", status, flush=True)
            if status != 2:  # shared outage or window closed
                break


def main():
    os.umask(0o077)
    (HOME / "completed").mkdir(exist_ok=True)
    with (HOME / "recovery.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return
        check(HOME, UNIVERSE, lambda: datetime.now(ET), available, run)


if __name__ == "__main__":
    main()
