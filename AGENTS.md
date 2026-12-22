# Trading Automation development guidelines

## 1. Conditional Context Loading (Read Only What Applies)
Do NOT bulk-read the Obsidian vault on startup. Load context strictly by task type:
- **All coding tasks:** Read the [project overview](.kiro/steering/project-overview.md) first. Read other `.kiro/steering/*` files only if relevant to the touched module.
- **Prior decisions / history needed:** Read `/Users/jairaj/TradingVault/Home.md` and `/Users/jairaj/TradingVault/Daily Log/_index.md` (max 1–2 latest relevant notes).
- **Report generation / analysis tasks ONLY:** Read `/Users/jairaj/TradingVault/Reports/KNOWLEDGE-GRAPH.md` and `/Users/jairaj/TradingVault/Report Knowledge Graph.md`, following only the single `*-GUIDE.md` needed for the active report.

State briefly which files were read. If `/Users/jairaj/TradingVault` is inaccessible, note it in one line and proceed with repo context. Verify notes against live code before trusting them.

## 2. Token-Saving Execution Rules
- **Targeted file reads:** Use `rg` / `grep` or line-range reads instead of dumping whole files.
- **Truncate noisy output:** Pipe verbose build, test, or log outputs through `tail -n 50` or `grep -iE "error|exception|fail"` so stack traces do not flood context.
- **Run targeted tests:** Execute single test classes (e.g., `./gradlew test --tests "ClassName"`) rather than full test suites unless requested.
- **Regression coverage:** For behavior changes, add or update a focused test and run the affected test classes. For bug fixes, reproduce the failure before verifying the fix when practical. Report what ran and any remaining gaps.
- **Execution tests:** Use simulated fills or mocked broker responses. For shared strategy changes, check both paper and broker paths offline. For entry or stop changes, verify the entry signal, initial stop and trailing behavior separately. For alert changes, check live evaluation and replay against the same completed bars where supported.

## 3. Trading execution safety

- Before starting a worker or testing a broker integration, check the effective configuration, including environment overrides and persisted journal controls. Inspect only the settings needed and keep secrets out of output.
- Check equity trading (`app.engine.mode`, `app.engine.trading-enabled`) separately from options (`app.option-execution.enabled`, `routing` and `automation.*`). Verify the resolved Webull host and intended account before broker operations. Disabling equity trading leaves options workers, manual endpoints and alerts independent.
- With Webull, disabling broker options execution selects the Java paper simulator. Enabling it selects the broker path. Distinguish `PREVIEW`, `SANDBOX` and `LIVE`. If the intended route and effective settings disagree, stop broker operations and continue offline checks.
- Only enable live execution or submit, replace, cancel or close live orders when explicitly authorized for that action. Preserve pause markers, risk controls and journal state. Reconcile uncertain orders against broker and ledger state before retrying.

## 4. Options replay and the running app

- **Never compile in this workspace while the app runs.** The app is started with `bootRun` and Spring DevTools, so any `./gradlew compileJava`, `test` or `archiveTest` here hot-restarts the live context. Build and test in a separate git worktree (`git worktree add --detach /tmp/<name> HEAD`) and merge the result; merging source files alone does not restart it.
- **Replay a session with the current journal settings** using the committed harness, not ad-hoc test files:
  `scripts/app/replay.sh <YYYY-MM-DD> [--set 'key=value;...'] [--data DIR] [--files-only] [--out FILE]`.
  It runs `JournalReplayTest` (archiveTest) on the committed `HEAD` in its own worktree, writes only a temporary paper ledger and prints `trades`, `gross`, `drawdown`, `setups` and `coverageEdgeMinutes`.
- **Data:** the nightly archive by default. For the current day (archived after 20:20 ET), or for strikes the archive lacks, pull bars with `Reports/scripts/options_replay_pull_api.py` and pass `--data` (with `--files-only` for the same day). A non-empty `coverageEdgeMinutes` means scanned strikes had no data, so the result is incomplete.
- **Reports:** render with `Reports/scripts/options_paper_replay_report.py <json> --out <md>` into the vault. Details in `Reports/OPTIONS-PAPER-REPLAY-GUIDE.md`.

## 5. Vault & Report Storage Policy
- **Keep repo clean:** All report artifacts, captured data, HTML previews, archives, guides, and report-only Python/CSS scripts belong strictly in `/Users/jairaj/TradingVault/Reports/`. Never commit or force-add ignored report paths.
- **Report paths:** Preserve the ignored `reports` symlink when present. If missing, use the vault's `Reports/` directory directly. Avoid creating a local `reports/` directory. Run vault scripts from the repo root when they rely on relative input paths.
- **Application code stays in repo:** APIs, indicators, tests, and runtime alert/LLM integrations stay in this repository.
- **Security:** Never write credentials, tokens, `.env` values, or raw broker responses into vault notes.

## 6. Post-Change Knowledge Sync

- When architecture, execution behavior, configuration defaults or development workflows change significantly, update the affected sections of [project-overview.md](.kiro/steering/project-overview.md) in the same change. Verify them against code and configuration. Keep [STEERING.md](STEERING.md) as a pointer.

After meaningful code, config, or report changes:
- Update only the directly affected Obsidian note or `Reports/*-GUIDE.md` (and `KNOWLEDGE-GRAPH.md` only if report dependencies changed). Reuse existing notes; never rewrite historical dated HTML reports.
- If vault write permissions are blocked, leave a brief note in the repo and flag that Obsidian sync is pending.
