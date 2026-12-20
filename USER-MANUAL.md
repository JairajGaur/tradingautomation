# Trading Automation — User Manual

> **Version:** agent-1.0.0  
> **Platform:** Windows 10 / 11  
> **Trading:** Options (live and paper)

---

## Table of Contents

1. [Prerequisites](#1-prerequisites)
2. [What You Need from Webull](#2-what-you-need-from-webull)
3. [Installation](#3-installation)
4. [Starting the App](#4-starting-the-app)
5. [Stopping the App](#5-stopping-the-app)
6. [Opening the Journal](#6-opening-the-journal)
7. [Journal — Live and Paper Toggles](#7-journal--live-and-paper-toggles)
8. [Journal — Notifications & Alerts](#8-journal--notifications--alerts)
9. [Journal — Strategy Settings](#9-journal--strategy-settings)
10. [Paper Trading vs Live Trading](#10-paper-trading-vs-live-trading)
11. [Troubleshooting](#11-troubleshooting)

---

## 1. Prerequisites

Install the following before anything else. Both are free.

### Java 17 or later

1. Open your browser and go to: https://adoptium.net
2. Click **Latest LTS release** — download the **Windows x64 .msi** installer
3. Run the installer, accept all defaults
4. Open **Command Prompt** (`Win + R` → type `cmd` → press Enter) and verify:

```
java -version
```

You should see something like `openjdk version "17.x.x"` or higher. If you see an error, restart your computer and try again.

### Python 3

The app uses Python to classify trade setups. It runs as a background subprocess — you do not interact with it directly.

1. Go to: https://www.python.org/downloads/windows
2. Download the latest **Python 3.x.x** Windows installer
3. Run the installer — **tick "Add Python to PATH"** before clicking Install
4. Verify in Command Prompt:

```
python --version
```

You should see `Python 3.x.x`. If it says `python3` is not found, that is normal on Windows — the app is already configured to use `python` instead of `python3`.

---

## 2. What You Need from Webull

You need a Webull developer account and an application registered at the Webull Developer Portal. This gives you:

| Value | Where to find it |
|---|---|
| `WEBULL_APP_KEY` | Webull Developer Portal → your app → App Key |
| `WEBULL_APP_SECRET` | Webull Developer Portal → your app → App Secret |
| `WEBULL_ACCESS_TOKEN` | Only needed if 2FA is enabled on your account; leave blank otherwise |
| `WEBULL_ACCOUNT_ID` | Leave blank — the app detects it automatically |

Keep these values private. Never share them or put them in a file you send to anyone.

---

## 3. Installation

### Step 1 — Create a folder

Create a folder anywhere on your machine, for example:

```
C:\TradingBot\
```

### Step 2 — Copy the JAR

Place `tradingautomation-0.0.1-SNAPSHOT.jar` into that folder.

### Step 3 — Create the start script

In the same folder, create a new file called `start.bat`. Right-click the folder → New → Text Document, rename it to `start.bat` (make sure Windows is not hiding the `.txt` extension).

Open `start.bat` with Notepad and paste the following, filling in your own values:

```bat
@echo off
setlocal

:: ── Your Webull credentials ──────────────────────────────────────────────────
set WEBULL_APP_KEY=PASTE_YOUR_APP_KEY_HERE
set WEBULL_APP_SECRET=PASTE_YOUR_APP_SECRET_HERE
set WEBULL_ACCESS_TOKEN=
set WEBULL_ACCOUNT_ID=

:: ── Journal auth token (make up any random 32+ character string) ────────────
set APP_OPTIONEXECUTION_TOKEN=CHANGE_THIS_TO_ANY_RANDOM_32_CHAR_STRING

:: ── Journal storage path (folder where trade records are saved) ─────────────
set OPTIONS_TRIAL_JOURNAL=C:\TradingBot\journal

:: ── Trading mode: SANDBOX = paper money, LIVE = real money ──────────────────
set OPTIONS_TRIAL_ROUTE=SANDBOX

:: ── Enable the execution engine ──────────────────────────────────────────────
set OPTIONS_LIVE_TRIAL=true
set OPTIONS_SANDBOX_VERIFIED=true

:: ── Python interpreter (Windows uses "python" not "python3") ─────────────────
set OPTIONS_EVALUATOR_PYTHON=python

:: ── Start the app ────────────────────────────────────────────────────────────
echo Starting Trading Automation...
java -jar tradingautomation-0.0.1-SNAPSHOT.jar ^
  --broker.webull.api.app-key=%WEBULL_APP_KEY% ^
  --broker.webull.api.app-secret=%WEBULL_APP_SECRET% ^
  --broker.webull.api.access-token=%WEBULL_ACCESS_TOKEN% ^
  --broker.webull.api.account-id=%WEBULL_ACCOUNT_ID% ^
  --app.option-execution.enabled=true ^
  --app.option-execution.routing=%OPTIONS_TRIAL_ROUTE% ^
  --app.option-execution.journal=%OPTIONS_TRIAL_JOURNAL% ^
  --app.option-execution.token=%APP_OPTIONEXECUTION_TOKEN% ^
  --app.option-execution.live-confirmed=%OPTIONS_LIVE_TRIAL% ^
  --app.option-execution.stop-replace-enabled=%OPTIONS_LIVE_TRIAL% ^
  --app.option-execution.automation.enabled=%OPTIONS_LIVE_TRIAL% ^
  --app.option-execution.automation.entries-enabled=%OPTIONS_LIVE_TRIAL% ^
  --app.option-execution.automation.trailing-enabled=%OPTIONS_LIVE_TRIAL% ^
  --app.option-execution.automation.liquidation-enabled=%OPTIONS_LIVE_TRIAL% ^
  --app.option-execution.automation.live-enabled=true ^
  --app.option-execution.automation.sandbox-verified=%OPTIONS_SANDBOX_VERIFIED% ^
  --app.engine.mode=LIVE ^
  --OPTIONS_EVALUATOR_PYTHON=%OPTIONS_EVALUATOR_PYTHON%

endlocal
pause
```

Save the file.

### Step 4 — Create the journal folder

Create the folder you set for `OPTIONS_TRIAL_JOURNAL`, for example:

```
C:\TradingBot\journal\
```

---

## 4. Starting the App

Double-click `start.bat`.

A Command Prompt window opens and you will see startup logs scrolling. Wait until you see:

```
Started TradingAutomationApplication in X.XXX seconds
```

The app is now running. **Do not close this window** — closing it stops the app.

To verify it is running, open your browser and go to:

```
http://localhost:8080/api/health
```

You should see a short JSON response. If you see "This site can't be reached", the app has not started yet — scroll up in the Command Prompt window to find the error.

---

## 5. Stopping the App

Click the Command Prompt window that is running the app and press `Ctrl + C`. Type `Y` when asked to terminate the batch job.

Alternatively, close the Command Prompt window directly.

Any open positions are **not automatically closed** when you stop the app. The bracket orders already placed at Webull remain active. The app only manages them when it is running.

---

## 6. Opening the Journal

The journal is a local web page served by the app. It shows your open positions, closed trades, P&L, and settings controls.

1. Make sure the app is running
2. Open your browser and go to:

```
http://localhost:8080/options/journal
```

3. The browser will ask for a username and password:
   - **Username:** `journal`
   - **Password:** the value you set for `APP_OPTIONEXECUTION_TOKEN` in `start.bat`

The journal has two views:

| URL | Shows |
|---|---|
| `http://localhost:8080/options/journal?report=live` | Live account journal |
| `http://localhost:8080/options/journal?report=active` | Current routing (SANDBOX or LIVE) |

---

## 7. Journal — Live and Paper Toggles

At the top of the journal you will see two toggle buttons:

**Live trading · ON / OFF**
- **ON** — the engine will place new entry orders automatically when signals fire
- **OFF** — new entries are paused; existing open positions continue to be managed (stops, targets, trailing)
- Switching to ON requires you to type `ENABLE LIVE` in a confirmation prompt

**Paper trading · ON / OFF**
- Controls entries for the paper/sandbox worker independently of the live toggle

Turning entries OFF does **not** close any open positions. It only blocks new ones.

---

## 8. Journal — Notifications & Alerts

The **Notifications & alerts** panel (below the paper trading toggle) lets you disable Telegram and desktop alerts without restarting the app. Settings are saved to disk and survive a restart.

| Switch | What it controls |
|---|---|
| Telegram | Whether any alert message is sent to Telegram |
| macOS desktop banners | Desktop notifications (no effect on Windows) |
| All alerts master switch | Turns off all alert types at once |
| ORB Up / ORB Down | Opening Range Breakout alerts per direction |
| ST + ADX | Supertrend + ADX confluence alerts |
| Swift Trend | Swift Trend flip alerts |
| Option Vol ST | Options Supertrend volume alerts |

When the master switch is turned off, all individual alert checkboxes are automatically disabled in the UI. Turning it back on re-enables them.

Click **Save notification settings** to apply. Changes take effect immediately without restarting.

---

## 9. Journal — Strategy Settings

The **Play symbols & guardrails** panel lets you adjust the options strategy without restarting the app.

Key settings:

| Setting | What it does |
|---|---|
| Play symbols | Which underlyings to scan (e.g. SPY, QQQ, IWM) |
| Enabled setups | Which signal types to trade: Fresh, Reversal, Continuation, Wick |
| Max positions | How many concurrent open trades |
| Daily profit goal ($) | Stop taking new entries once this P&L is reached |
| Daily drawdown ($) | Triggers supervised liquidation of all positions |
| Min premium / Max premium | Premium price range for entries |
| Profit target (%) | Target exit as % above entry |
| Max hold (min) | Force-close any position held longer than this |
| Entry start | Earliest time to place new entries (ET) |
| Entry end | Latest time to place new entries (ET) |
| Exit time | Start closing all positions at this time (ET) |

Click **Save changes** to apply. Click **Restore startup values** to revert to the original configuration.

---

## 10. Paper Trading vs Live Trading

**Paper trading (SANDBOX)** uses Webull's sandbox environment. No real money is involved. Orders go to `api.sandbox.webull.com`. Use this to verify everything is working before trading real money.

**Live trading (LIVE)** sends real orders to `api.webull.com`. Real money is at risk.

To switch between them, change this line in `start.bat`:

```bat
set OPTIONS_TRIAL_ROUTE=SANDBOX    ← paper money
set OPTIONS_TRIAL_ROUTE=LIVE       ← real money
```

Then stop and restart the app.

> **Important:** Only switch modes when you have no open positions. The journal and position state are separate per routing mode — a position opened in SANDBOX is not visible in the LIVE journal.

---

## 11. Troubleshooting

### "This site can't be reached" in browser
The app has not started or has crashed. Check the Command Prompt window for errors.

### "401 Unauthorized" on the journal page
The password you entered does not match `APP_OPTIONEXECUTION_TOKEN` in `start.bat`. Copy the token value exactly — it is case-sensitive.

### "No saved session yet" in journal
No trades have been placed yet. The journal file is created on the first trade.

### Python error on startup
You see something like `Options evaluator self-check failed`. Python is not installed or not on the PATH. Verify `python --version` works in Command Prompt. If the command is `python3` on your machine, change `start.bat`:
```bat
set OPTIONS_EVALUATOR_PYTHON=python3
```

### App places no entries during market hours
Check in this order:
1. Live trading toggle in the journal is **ON**
2. `OPTIONS_TRIAL_ROUTE` is set correctly (`SANDBOX` or `LIVE`)
3. `OPTIONS_LIVE_TRIAL=true` in `start.bat`
4. Market is open (weekdays 9:30 AM – 4:00 PM ET; check for holidays)
5. The symbols in the journal settings panel have valid option chains available at Webull

### Positions not being managed after restart
The app reads the journal file from `OPTIONS_TRIAL_JOURNAL` on startup and resumes managing any open positions automatically. Make sure the path in `start.bat` matches the folder where the journal was originally created.

### Port 8080 already in use
Another program is using port 8080. Add this to your `start.bat` before the `java` line:
```bat
set SERVER_PORT=8090
```
And add to the `java` command:
```bat
--server.port=%SERVER_PORT%
```
Then access the journal at `http://localhost:8090/options/journal`.

---

*For further questions contact your administrator.*
