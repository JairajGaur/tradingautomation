# trading-agent

Codex starts server.py over stdio. Test with “Use trading-agent to show my watchlist”. Only get_watchlist works offline. Other tools need the separately running Spring Boot service on 127.0.0.1:8080. This server never starts it or changes its trading settings. No Telegram, order, account, position, credential or arbitrary URL tools. The host application can still trade independently. Data returned to Codex becomes part of chat context.

Try “Compare SPY and QQQ on M5 and check the last candle times” or “Replay ORB signals for SPY on 2026-10-13”. scan_market reports ADX screening; get_recommendations filters bullish candidates before AI review. Ask Codex to review analyze_stock data. The separate scanner's AI scores and alerts are not reproduced. Backtests show signals, not returns.

Offline checks from this directory:

    .venv312/bin/python -B -m unittest
    .venv312/bin/python -B verify.py

For a new checkout use python3.12 -m venv .venv312 then .venv312/bin/python -m pip install -r requirements.txt. Register from this directory with:

    codex mcp add trading-agent -- "$PWD/.venv312/bin/python" -B "$PWD/server.py"

Check registration with codex mcp get trading-agent. Remove with codex mcp remove trading-agent. Start a new chat after registration changes.
