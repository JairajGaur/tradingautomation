import datetime as dt, os, subprocess
from pathlib import Path
from zoneinfo import ZoneInfo
agents=Path.home()/'Library/LaunchAgents'
base=Path(__file__).resolve().parents[1]
def due(now):
    return now>=dt.datetime(2026,12,17,16,5,tzinfo=ZoneInfo('America/New_York'))
def retire():
    for label,folder in [('local.iwm.watch26453','iwm-monitor'),('local.spcx.watch15110','spcx-monitor'),('local.retire.20261217','iwm-monitor')]:
        src=agents/(label+'.plist')
        if src.exists():
            src.rename(base/folder/(label+'.plist.retired'))
        target=f'gui/{os.getuid()}/{label}'
        subprocess.run(['/bin/launchctl','bootout',target],check=False)
        if subprocess.run(['/bin/launchctl','print',target],capture_output=True).returncode==0:
            raise RuntimeError('Job still running')
if __name__=='__main__' and due(dt.datetime.now(ZoneInfo('America/New_York'))):
    retire()
