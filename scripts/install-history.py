"""Install the offline tools, or update only the recovery agent on an existing Mac."""
import argparse
import os
import plistlib
import shutil
import subprocess
from datetime import date, datetime, timedelta
from pathlib import Path
from history_recovery import ET, JAVA

parser = argparse.ArgumentParser()
parser.add_argument("--update-sync", action="store_true")
parser.add_argument("--through", type=date.fromisoformat, help="Last verified EOD on first installation")
args = parser.parse_args()
os.umask(0o077)
root = Path(__file__).resolve().parents[1]
home = Path.home()
target = home / "DocumentDB" / "history"
agents = home / "Library" / "LaunchAgents"
domain = f"gui/{os.getuid()}"
build = root / "build" / "archive"
if not (build / "com/trading/archive/RecoveryJob.class").is_file():
    raise SystemExit("Build with ./gradlew installArchive first")
agents.mkdir(exist_ok=True)
target.mkdir(exist_ok=True)
release = target / "runtime"
if args.update_sync:
    if not release.is_dir():
        raise SystemExit("No existing viewer runtime")
elif release.exists():
    raise SystemExit("Existing runtime. Use --update-sync for the scheduled job only.")
else:
    shutil.copytree(build, release)

cursor = target / "queued-through"
if not cursor.exists():
    baseline = args.through or (datetime.now(ET).date() - timedelta(days=1))
    cursor.write_text(baseline.isoformat() + "\n")

for name in (["sync"] if args.update_sync else ["viewer","sync"]):
    label = "com.tradingautomation.history." + name
    path = agents / (label + ".plist")
    job = dict(Label=label, WorkingDirectory=str(root), Nice=15, RunAtLoad=True,
               ProcessType="Background", StandardOutPath=str(target / (name + ".log")),
               StandardErrorPath=str(target / (name + ".log")))
    if name == "sync":
        # Calendar timers coalesce missed ticks on wake. Java only starts for due off-hours work.
        job["StartCalendarInterval"] = [dict(Minute=m) for m in range(0,60,5)]
        job["ProgramArguments"] = ["/usr/bin/python3", "-B", str(target / "history_recovery.py")]
        if args.update_sync:
            info = subprocess.run(["launchctl","print",domain+"/"+label],capture_output=True,text=True)
            if "state = running" in info.stdout:
                raise SystemExit("An archive job is active. Retry after it finishes.")
            if info.returncode == 0:
                subprocess.run(["launchctl","bootout",domain+"/"+label],check=True)
            # Leave the installed viewer and its runtime untouched.
            shutil.copytree(build, target / "sync-runtime",dirs_exist_ok=True)
        shutil.copy2(root / "scripts/history_recovery.py", target / "history_recovery.py")
    else:
        job["ProgramArguments"] = [JAVA, "-Xmx256m", "-XX:ActiveProcessorCount=1", "-cp",
                                   f"{release}:{release}/*", "com.trading.archive.ArchiveViewer"]
        job["KeepAlive"] = {"SuccessfulExit": False}
    if path.exists() and not args.update_sync:
        raise SystemExit(f"Agent already exists: {label}")
    tmp = path.with_suffix(".tmp")
    tmp.write_bytes(plistlib.dumps(job))
    tmp.replace(path)
    subprocess.run(["launchctl", "bootstrap", domain, str(path)], check=True)
