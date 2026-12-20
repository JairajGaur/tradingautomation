# Read-only market watcher

Run from the tradingautomation root with Python 3.10+ and the existing Spring Boot service available on 127.0.0.1:8080. Its market data and configured LLM must be working. The watcher never starts Spring, enables trading or changes the app. Keep automated trading off. Existing manual endpoints remain independent and can submit real orders. No broker credentials are required by the watcher.

    python3 -B readonly-agent/agent.py --symbols SPY,QQQ
    python3 -B readonly-agent/agent.py --loop --send

The first command previews once. The second sends qualifying alerts to TELEGRAM_CHAT_ID using TELEGRAM_BOT_TOKEN from the environment or simple KEY=value entries in the project .env. Check that the destination is your private chat before enabling delivery. No startup notification. Stop with Ctrl+C. The Mac must stay awake. No background installation. Omit --send for console only. Omit --symbols for src/main/resources/universe.txt, loaded at startup.

The loop waits five minutes after each pass. Weekdays 09:40–16:00 New York time, no holiday calendar. Batches of 25 go to GET /api/adx/recommend. Only bullish BUY candidates go to GET /api/llm/evaluate/{ticker}. Require a successful ENTER and at least 7/10 (assumes the repository's 10-point scale). This is a model score, not a probability. GET /api/history/{ticker} must confirm the ADX close on the penultimate M5 bar within 11 minutes. The three reads are separate snapshots and cannot guarantee identical model inputs. Slow analysis or stale data can suppress alerts. No bearish alerts, position sizing, portfolio access or trades.

Telegram receives symbol, timestamp, close, indicator reason, model rationale, score and risk flags. The app uses its own configured model provider. No generic HTTP tool or redirect following. The route restriction applies to this code, not other programs on your laptop. Delivery failures log an error class and are eligible again next pass. Cooldown is one hour per symbol in memory, reset on restart. A timeout after Telegram accepts a message could cause a duplicate.

Offline verification from this folder: python3 -B -m unittest -v. Tests substitute API and Telegram responses. No live integration or investment performance validation.

## Choose one AI provider

Local (default) uses the existing app evaluation endpoint. No OpenAI key required.

    python3 -B readonly-agent/agent.py --provider local --loop --send

OpenAI uses the same local ADX and history endpoints, without the app LLM. Set OPENAI_API_KEY in your shell or as a simple line in the project's private .env. Never commit the key. In macOS zsh you can enter it without echoing it or putting it in shell history:

    read -rs 'OPENAI_API_KEY?OpenAI API key: '
    export OPENAI_API_KEY
    python3 -B readonly-agent/agent.py --provider openai --symbols SPY
    python3 -B readonly-agent/agent.py --provider openai --loop --send

The first Python command previews one pass. Even previews can incur OpenAI API charges. The second repeats with Telegram. Stop one watcher before starting another. Optional shell variable OPENAI_MODEL selects a Responses API model supporting strict JSON schema (default gpt-4.1-mini). OpenAI receives the symbol, bullish ADX classification and up to 60 completed M5 candles (timestamps, prices and volume) after freshness checks. No account information, Telegram credentials or broker configuration are included. Requests set store=false. The analysis inputs differ from the app's own briefing, so scores can differ. Both providers use the same 7/10 alert threshold. The provider appears in alerts. Missing key stops startup; failed, refused or malformed OpenAI evaluations suppress the alert. No automatic provider switching.

API reference: https://developers.openai.com/api/docs/guides/structured-outputs
