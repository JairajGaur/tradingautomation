# Project Context & Token Guardrails

## 1. Conditional Context Loading (Read Only What Applies)
Do NOT bulk-read the Obsidian vault on startup. Load context strictly by task type:
- **All coding tasks:** Read `.kiro/steering/project-overview.md` first (supersedes stale root `STEERING.md`). Read other `.kiro/steering/*` files only if relevant to the touched module.
- **Prior decisions / history needed:** Read `/Users/jairaj/TradingVault/Home.md` and `/Users/jairaj/TradingVault/Daily Log/_index.md` (max 1–2 latest relevant notes).
- **Report generation / analysis tasks ONLY:** Read `/Users/jairaj/TradingVault/Reports/KNOWLEDGE-GRAPH.md` and `/Users/jairaj/TradingVault/Report Knowledge Graph.md`, following only the single `*-GUIDE.md` needed for the active report.

State briefly which files were read. If `/Users/jairaj/TradingVault` is inaccessible, note it in one line and proceed with repo context. Verify notes against live code before trusting them.

## 2. Token-Saving Execution Rules
- **Targeted file reads:** Use `rg` / `grep` or line-range reads instead of dumping whole files.
- **Truncate noisy output:** Pipe verbose build, test, or log outputs through `tail -n 50` or `grep -iE "error|exception|fail"` so stack traces do not flood context.
- **Run targeted tests:** Execute single test classes (e.g., `./gradlew test --tests "ClassName"`) rather than full test suites unless requested.

## 3. Vault & Report Storage Policy
- **Keep repo clean:** All report artifacts, captured data, HTML previews, archives, guides, and report-only Python/CSS scripts belong strictly in `/Users/jairaj/TradingVault/Reports/` (run `Reports/scripts/` from repo root when relative input paths are required; keep the ignored `reports` symlink intact). Never commit or force-add ignored report paths.
- **Application code stays in repo:** APIs, indicators, tests, and runtime alert/LLM integrations stay in this repository.
- **Security:** Never write credentials, tokens, `.env` values, or raw broker responses into vault notes.

## 4. Post-Change Knowledge Sync
After meaningful code, config, or report changes:
- Update only the directly affected Obsidian note or `Reports/*-GUIDE.md` (and `KNOWLEDGE-GRAPH.md` only if report dependencies changed). Reuse existing notes; never rewrite historical dated HTML reports.
- If vault write permissions are blocked, leave a brief note in the repo and flag that Obsidian sync is pending.
