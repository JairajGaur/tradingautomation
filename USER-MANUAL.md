# Trading Automation — User Manual

## Starting the App

### Minimum command (fat jar)

```sh
WEBULL_APP_KEY=<key> WEBULL_APP_SECRET=<secret> java -jar build/libs/tradingautomation-1.0.2.jar
```

`WEBULL_APP_KEY` and `WEBULL_APP_SECRET` are the only required credentials — the app fails fast without them. All other env vars are optional and have empty defaults.

### Optional env vars

| Variable | Purpose |
|---|---|
| `TELEGRAM_BOT_TOKEN` | Enables Telegram alert delivery |
| `TELEGRAM_SWIFT_CHAT_ID` | Chat ID for Swift Trend alerts |
| `TELEGRAM_STADX_CHAT_ID` | Chat ID for ST+ADX alerts |
| `TELEGRAM_ORB_UP_CHAT_ID` | Chat ID for ORB Up alerts |
| `TELEGRAM_ORB_DOWN_CHAT_ID` | Chat ID for ORB Down alerts |
| `TELEGRAM_OPTION_VOLST_CHAT_ID` | Chat ID for Option Vol+ST alerts |
| `APP_OPTIONEXECUTION_TOKEN` | Bearer token to protect option journal REST endpoints (leave blank to skip auth) |

## Keep the Mac awake

A sleeping Mac freezes the app. The options engine scans only the latest completed minute and does not
back-fill missed scans, so any entry signal during the sleep is lost. `scripts/app/start.sh` already wraps
the app with `caffeinate`. When starting the jar directly, run:

```sh
caffeinate -i java -jar build/libs/tradingautomation-0.0.1-SNAPSHOT.jar
```

Keep the laptop plugged in and the lid open. `caffeinate -i` does not override lid closure or a manual Sleep.

## Logs

By default Spring Boot logs to **stdout only** — no file is written.

To write logs to a file, pass the path at startup:

```sh
WEBULL_APP_KEY=<key> WEBULL_APP_SECRET=<secret> \
  java -jar build/libs/tradingautomation-1.0.2.jar \
  --logging.file.name=/var/log/tradingautomation/app.log
```

Or set it permanently in `application.yml`:

```yaml
logging:
  file:
    name: /var/log/tradingautomation/app.log
```

When a file name is configured, Spring Boot automatically applies daily rolling with 7-day retention and a 10 MB per-file cap — no extra config needed.
