# Changelog

All notable changes to **Tri-Model AI Orchestrator** are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [2.0.0] - 2026-12-31

### Changed & Added — 100% Pure-Rust Native Desktop Rewrite (`Tri-Model AI Studio`)
- **Pure-Rust Native Desktop Application (`Cargo.toml`, `rust/`):**
  - Rewrote the standalone `Tri-Model AI Studio` desktop GUI, multi-model orchestration engine, self-healing supervisor, REST/CLI/OAuth 2.0 PKCE clients, SSH remote directory mounter, and Git worktree manager in **100% Pure Rust** (`eframe`/`egui` GPU/CPU native window — zero Java/JVM runtime and zero WebView/browser UI).
  - Maintained seamless JSON & Keychain compatibility with `~/.tri-model-orchestrator/studio-config.json`, `chat-sessions.json`, macOS Keychain (`TriModelAIStudio`), `mounts/`, and `worktrees/`.
  - Updated `./scripts/build-app.sh`, `./scripts/run-app.sh`, and `./scripts/package-desktop-app.sh` to build, launch, and bundle pure-Rust native binaries (macOS `.app`/`.dmg` Mach-O bundle and Linux ELF desktop bundle) via `cargo build --release` without requiring Java or `jpackage`.

## [1.6.4] - 2026-12-30

### Added & Fixed
- **Persistent Disk Chat & Run History (`SessionHistoryStore`, `TriModelDesktopFrame`):**
  - Automatically persists multi-session conversation threads, unsent draft prompts, in-progress stage checkpoints, `Final Synthesis`, `Timeline`, per-model outputs (`Claude`, `ChatGPT`, `Gemini`), and extracted `Code Changes` to `~/.tri-model-orchestrator/chat-sessions.json` (`0600` permissions) so chat history is never lost on exit, timeout, or restart.
  - Added a `HISTORY` session switcher (`+ New`, `Delete`, `Cmd/Ctrl + N`) and per-session `RUNS` switcher with 1-click **`↻ Retry`** for interrupted or prior runs.
- **Request Delivery Verification, First-Byte ACK & Startup-Stall Watchdog (`CliModelClient`):**
  - Emits real-time `DELIVERED` (payload flushed) and `ACKNOWLEDGED` (first stdout/stderr byte or CLI session init received) progress milestones, sanitizes non-interactive CLI environments (`CLAUDECODE` unset, `CI=1`, `TERM=dumb`, `NO_COLOR=1`), auto-enables `--include-partial-messages` on `claude -p --output-format stream-json --verbose` when supported, raises post-ACK `ACTIVITY_HEARTBEAT_WINDOW_SECONDS` to `240s`, and aborts silent `0`-byte wedged startups via a `55s` startup-ACK watchdog.
- **Automatic & Manual Self-Healing Request Supervisor (`SelfHealingSupervisor`, `FlightDeckMonitorPanel`):**
  - Automatically retries transient errors, stalls, and crawl timeouts with a bounded anti-crawl prompt (pre-attaching a compact workspace snapshot inline), maintains a per-run circuit breaker, and fails over failed audit/review/chair stages to a verified healthy peer model (`Gemini` / `ChatGPT`).
  - Added the live **`FlightDeckMonitorPanel`** above the output tabs (`▸ SENDING` → `✓ DELIVERED` → `● ACKED` → `● ACTIVE` / `↻ HEALING` / `⇄ FAILOVER` → `✓ DONE`, `KB`, `hb Xs ago`, and per-stage **`↻ Self-Heal`** button) plus real-time partial output streaming inside `Timeline` and per-provider tabs.
- **Self-Healing SSH Remote Mount Sync & Universal Service Retry Resilience (`SshMountService`, `DesktopDialogs`, `HttpTransport`, `OAuthPkceService`, `ModelDiscoveryService`, `CliModelClient`, `GitWorktreeService`):**
  - Replaced the unfiltered `|| tar -cf - .` SSH mirror fallback with a 3-strategy Git-aware compressed `.tar.gz` streaming sync (pruning custom `.venv*`, `venv*`, `.terraform`, `.tox`, `.cache`, `logs`, and secrets), activity-heartbeat stall detection, `-o ControlMaster=no -o ControlPath=none` multiplex-socket self-healing, batched atomic write-through sync, non-blocking mount-state reads, live byte-transfer progress, and instant cooperative `Stop` cancellation in `DesktopDialogs`.
  - Added bounded transient retry, `Retry-After` handling, and HTTP/2 → HTTP/1.1 connection downgrade self-healing to `HttpTransport` (and `OAuthPkceService`), CLI cold-start retry + last-known-good cached recovery to `ModelDiscoveryService` and `CliModelClient.checkCliAuthStatus`, and orphaned worktree `prune` + locked worktree unlock + `.git/index.lock` retry recovery to `GitWorktreeService`.
- **Antigravity (`agy`) Headless Sandbox Permissions, Tool Stream Deduplication & Dark Combo Contrast (`CliModelClient`, `SelfHealingSupervisor`, `PromptTemplates`, `DesktopTheme`):**
  - Passed `--sandbox` and ephemeral `--settings` (`toolPermission: "proceed-in-sandbox"`, `enableTerminalSandbox: true`, `artifactReviewPolicy: "always-proceed"`, `permissions.deny: ["write_file(*)", "read_file(.env)"]`) to read-only `agy` runs so headless inspections execute cleanly inside the OS sandbox without aborting on interactive `"command"` permission prompts or waiting on plan-artifact review, plus added explicit anti-shell-command recovery in `SelfHealingSupervisor`.
  - Extracted relative file paths, search queries, and shell commands from `step_update.tool_info.parameters` and deduplicated `ACTIVE`/`DONE` `step_update` tool events so live progress shows `-> Reading path/to/file.py` once per file instead of repeated bare `-> read_file` lines, and themed `ComboBox.disabledBackground`/`disabledForeground` in `DesktopTheme` so active-run disabled dropdowns stay dark and legible.

## [1.6.3] - 2026-11-30

### Fixed
- **Fixed Google Antigravity (`agy`) `--model` / `--effort` Flag Conflict (`CliModelClient`):**
  - Removed `--effort` injection on `agy` runs because `agy` model slugs already encode their effort suffix (`gemini-4-neon-high`, `gemini-4-neon-medium`, `gemini-4-neon-low`) and `agy` rejects combining `--model` with `--effort` (`invalid model selection: --model gemini-4-neon-high conflicts with --effort=medium`).
  - Added defensive stripping of any `--effort` / `--effort=...` flag whenever `--model` is passed to `agy`.
  - Added flag-conflict unit assertions and a live end-to-end `CliModelClient.generate(...)` integration test against the installed `agy` binary (`gemini-4-neon-high` with `--output-format stream-json` and `--add-dir`) in `TriModelPluginTestSuite`.

## [1.6.2] - 2026-11-30

### Fixed & Optimized
- **Google Gemini (`agy`) `stream-json` Live Heartbeats & Token Usage (`CliModelClient`):**
  - Root-caused `agy` timing out at `360s` during workspace runs (`Round 1/2: Independent Review`, `Deep Audit`): with `--output-format text`, `agy` buffers 100% of stdout/stderr until the final turn finishes (0 bytes emitted across 70+ tool steps), preventing `CliModelClient`'s activity heartbeat from detecting progress.
  - Upgraded `agy` workspace runs to `--output-format stream-json` and `--effort medium`, streaming NDJSON `step_update` events to stdout on every tool and response step (with a `120s` per-step heartbeat window), parsing `result.response` and real `input_tokens` / `output_tokens` from `usage`, and cleanly salvaging partial `text_delta` output without leaking raw JSON lines.
- **Bounded Tool Turns & Target-Repo `.agents/` Exclusion (`WorkspacePathService`, `PromptTemplates`):**
  - Excluded target-repository agent directories (`.agents`, `.claude`, `.codex`, `.cursor`, `.gemini`) from `WorkspacePathService` directory trees so CLI agents reviewing a repository do not ingest target-repo `SKILL.md` playbooks and go on 70-step repo-wide `git grep` crawls.
  - Added explicit tool-turn budgets (`1–3` targeted file-read turns for review/synthesis stages; `3–5` batched turns for directory audits) in `PromptTemplates`.
- **Subprocess Tree Cleanup:**
  - Added `destroyProcessTree` in `CliModelClient` to terminate `process.descendants()` before `process.destroyForcibly()` on timeout or cancellation so child CLI helpers never linger in the background.

## [1.6.1] - 2026-11-30

### Changed, Fixed & Optimized
- **Lightweight CLI Context & Zero-Read Tree Discovery:**
  - When all active providers use `LOCAL_CLI` (`claude`, `codex`, `agy`), directory/repository runs now pass only the compact **Workspace File Tree** (`~1–2 KB`) instead of duplicating up to `120,000` chars of inline source files in the prompt (reserving full inline directory snapshots strictly for stateless `REST_API` / `OAUTH_BROWSER` providers).
  - Removed per-file `InputStream` binary probing from `Files.walkFileTree` and `countApproxSourceFiles` in `WorkspacePathService`, making directory tree discovery metadata-only with zero file `open()`/`read()` calls.
- **Adaptive CLI Timeouts, Activity Heartbeat & Ephemeral Execution:**
  - Raised default `requestTimeoutSeconds` from `120s` to **`300s` (5 min)** (up to `1800s` in Settings) with automatic schema v6 migration for existing `120s` installs, and added a **`360s` (6 min) floor** for workspace CLI runs.
  - Added an activity heartbeat window (`90s`) in `CliModelClient` that extends the deadline while stdout/stderr output is actively streaming, and salvages partial output if a hard ceiling is reached.
  - Added `--no-session-persistence` and `--disable-slash-commands` to headless `claude -p` runs to skip session transcript disk writes and skill scanning.
  - Added a 30-second TTL cache for `candidateBinDirectories()` and `resolveExecutable(...)` to eliminate repeated synchronous filesystem scans on the Swing EDT.
- **Fail-Fast Audit Synthesis & UI Responsiveness:**
  - `OrchestrationEngine.runDeepAnalysis` now aborts immediately if all 3 Round-1 audit lenses fail (instead of launching a 4th Synthesizer stage on empty input), instructs Round-1 Audit lenses to output concise patch snippets rather than full-file rewrites, and caps per-peer stage handoffs at `32 KB`.
  - Pre-compiled all per-line regexes in `MarkdownHtmlRenderer`, added a live 1-second elapsed-time counter (`(...s elapsed)`) in the Tool Window status bar, and updated Quick preset buttons to replace unmodified built-in preset prompts when switching modes.

## [1.6.0] - 2026-11-30

### Added & Fixed
- **Workspace Path Approval & CLI Directory Authorization (`WorkspacePathService`, `PathApprovalDialog`, `CliModelClient`):**
  - Fixed local CLI execution (`claude`, `codex`, `agy`) running inside `user.home` without target path permissions when auditing or fixing repositories outside `$HOME`.
  - Subprocesses now execute in the primary authorized workspace directory and pass explicit read-only directory authorization flags:
    - **Claude (`claude`):** `--add-dir <dir>` + `--allowedTools "Read,Glob,Grep,Bash(ls *),Bash(find *),Bash(git status *),Bash(git diff *),Bash(git log *)"` + `--disallowedTools "Write,Edit,NotebookEdit"`.
    - **ChatGPT (`codex`):** `-C <primaryDir>` + `--add-dir <extraDir>` alongside `-s read-only`.
    - **Gemini (`agy`):** repeatable `--add-dir <dir>` before `-p`.
  - Added `Project Path` toggle in the Tool Window, upgraded **+ Add Files / Folders** to support directories, added **Project View** right-click context actions (`ProjectViewPopupMenu`) for folders/files, and added pre-flight prompt path detection + interactive `PathApprovalDialog` (blocking system/credential paths like `/etc`, `/usr`, `~/.ssh`, `~/.aws`, and `.env`).
  - Added secret-safe bounded workspace snapshots for REST API models and zero-editor folder audits/bug-fixes, plus target-root-aware Diff Preview and Apply Changes (`CodeApplyService`, `ApplyChangesDialog`).
- **Production Hardened Agent Skills & Portable Agensi.io Skill Suite:**
  - Added 3 new composable orchestrator skills (`SURGICAL_MINIMAL_DIFF`, `SECURITY_THREAT_GUARD`, `REGRESSION_TEST_PROOF`) and the **Production Hardened (All 8 Skills)** preset.
  - Added 6 portable Agent Skills under `skills/` (including `tri_orchestrate.py` with `-C / --workspace` and `--add-dir` support) and `scripts/package-agensi-skills.sh`.

## [1.5.0] - 2026-11-28

### Changed & Removed
- **Full Refactor from Retired Legacy `gemini` CLI to Google Antigravity CLI (`agy`):**
  - Removed all retired `gemini`-CLI-specific workarounds (`~/.gemini/settings.json` patching, `[Y/n]` stdin consent, `GEMINI_CLI_TRUST_WORKSPACE`, `gemini models -o json`) across `CliModelClient`, `ModelDiscoveryService`, and `EnvironmentAutoDetector`.
  - Standardized Browser Sign-In on the three active official CLIs: **`claude`**, **`codex`**, and Google Antigravity **`agy`**.
  - Fixed IntelliJ `PersistentStateComponent` XML serialization default (`schemaVersion = 0`) and made migration from legacy `gemini` CLI to `agy` unconditional in `TriModelSettings.ensureDefaults`, guaranteeing existing PyCharm installations immediately switch to `agy` without manual reset.

## [1.4.2] - 2026-11-28

### Changed & Fixed
- **Google Gemini Default Browser Sign-In CLI -> Antigravity (`agy`):** Google deprecated individual OAuth on legacy `gemini` CLI (*"This client is no longer supported for Gemini Code Assist for individuals. Please migrate to the Antigravity suite of products"*).
  - Made `agy` (Google Antigravity CLI) the primary default CLI for Google Gemini Browser Sign-In across Linux, Windows, and macOS (with official `antigravity.google/cli/install.{sh,ps1}` install commands and legacy `gemini` CLI retained as a fallback/selectable option).
  - Updated `EnvironmentAutoDetector` and `TriModelSettings` (schema v4) to prioritize `agy` over legacy `gemini` and automatically migrate existing `gemini` CLI configs to `agy` when `agy` is installed.
  - Added live `agy` sign-in verification via `agy models` and scoped `agy` model discovery to `gemini-*` models under the Google Gemini provider tab.

## [1.4.1] - 2026-11-28

### Fixed
- **Google Gemini CLI exit code 55 (`not running in a trusted directory`):** Sets `GEMINI_CLI_TRUST_WORKSPACE=true` (and clears `GEMINI_RESTRICTED_MODE`) on headless `gemini` CLI executions, model listing, and browser login subprocesses — fixing exit code 55 on Gemini CLI 0.71+ while staying backward-compatible with older Gemini CLI versions.
- **Auto-replace unavailable legacy models in Settings:** When live model discovery completes in Settings and a previously saved model (such as a legacy hardcoded default) is not listed as available, Settings automatically selects the first live available model so **Test Connection** works immediately.

## [1.4.0] - 2026-11-28

### Added
- **Live API & CLI Model Discovery (`ModelDiscoveryService`):** Removed all hardcoded static model presets and defaults. Available models are now fetched live from:
  - **REST API / Custom OAuth:** Anthropic `GET /v1/models` (paginated), OpenAI `GET /v1/models` (filtered & sorted newest first, with custom-gateway fallback), and Google Gemini `GET /v1beta/models?pageSize=100` (paginated & filtered to `generateContent` models).
  - **Browser Sign-In (Official CLI):** `gemini models -o json` (with `--list-models` fallback), `agy models`, `codex debug models`, and Anthropic `/v1/models` or `auto` account default for `claude` CLI.
  - Added a live **Model** dropdown and **Refresh** button to every provider card in **Quick Setup** and shared across all three sign-in modes in **Settings**, plus lazy background API model resolution when no model is pre-selected.
- **Cross-Platform Environment Auto-Detection (`EnvironmentAutoDetector`):**
  - Automatically detects installed/signed-in CLIs, `gemini` <-> `agy` fallback, environment API keys, custom base URLs (`ANTHROPIC_BASE_URL`, `OPENAI_BASE_URL`, `GOOGLE_GEMINI_BASE_URL`), `~/.npmrc` custom npm prefixes, and system/IDE proxies (`ProxySelector.getDefault()`).
  - Expanded executable & PATH scanning for **Windows** (preferring `.exe` > `.cmd` > `.bat` over npm POSIX shims, scanning `%APPDATA%\npm`, WinGet, Scoop, Chocolatey, `Programs\claude-code`, `Antigravity\bin`, nvm-windows, fnm, mise), **Linux** (Linuxbrew, Snap, Flatpak, Nix, `$XDG_BIN_HOME`, pnpm, mise, newest-first nvm), and **macOS** (Homebrew, MacPorts, `Library/pnpm`, Antigravity app bundle), with OS-specific CLI install hints.
  - Runs conservative first-launch auto-detection once on fresh installs and adds a 1-click **Auto-Detect All** button in both Quick Setup and Settings.
- **Gemini CLI Sign Out & Live Auth Status:** Added `Sign Out` support for Gemini CLI (clearing cached Google OAuth credentials) and asynchronous real auth status checks (`claude auth status --json`, `codex login status`, Gemini `~/.gemini/` state).

### Fixed
- **Duplicate Browser Tabs on OpenAI (`codex login`) & Manual Paste-Code Page on Claude (`claude auth login`):** Stopped calling `BrowserUtil.browse(...)` on fallback URLs printed by CLIs that open the browser natively (and blocked auto-opening Claude's `/oauth/code/callback` manual-code URL), falling back to `BrowserUtil` only if a CLI explicitly reports failing to launch the browser.
- **Google Gemini CLI Browser Sign-In Hang:** Automatically responds to Gemini CLI's non-interactive `Opening authentication page in your browser. Do you want to continue? [Y/n]: ` prompt (without trailing newline), closes stdin cleanly, and clears interfering `GEMINI_API_KEY`/`GOOGLE_API_KEY`/`NO_BROWSER` env vars during OAuth login.
- **Google Gemini via `agy` CLI (`-o` exit code 2):** Added executable-aware argument normalization and automatic settings migration so `agy` runs with `--output-format text --disable-slash-commands [--model <m>] -p "{prompt}"` instead of incompatible `-o text` / `-p ""`.
- **Codex CLI Error Diagnostics & UI Polish:** Stripped Codex's multi-line startup metadata banner when extracting CLI errors, added full-error tooltips, fixed clipped `Browser Sign-In` combo box width, and fixed `Save && Done` mnemonic escaping.

## [1.3.0] - 2026-11-26

### Added
- **Independent Verification & Anti-Sycophancy Agent Skills (`AgentSkill` & `AgentSkillConfig`):**
  - **Anti-Sycophancy (No Blind Agreement):** Forbids rubber-stamping or deferential filler; forces every agent to treat peer plans, code, and critiques as unverified hypotheses and rebut false positives with proof.
  - **Topic-by-Topic Peer Analysis:** Requires a structured Markdown verification table auditing every distinct topic raised by prior agents (`[VERIFIED]`, `[DISPUTED]`, `[MISSING]`, `[UNPROVEN]`), rendered with color-coded badges in the Tool Window.
  - **High-Precision Detail & Evidence:** Bans vague generalizations and enforces exact file paths, symbol names, types, boundary values, exception classes, and complexity analysis.
  - **Blind Peer Labels (De-Biased Handoff):** Anonymizes peer model brand names (`Proposal A`, `Prior Agent (Coder)`, `Independent Auditor B`) inside handoff prompts so agents judge purely on technical merit without brand bias.
  - **Devil's Advocate Stress-Testing (`Strict Adversarial` profile):** Instructs agents to construct concrete breaking inputs and step-by-step adversarial failure traces.
- **Engine-Level Contradiction Guard:** Automatically overrides a rubber-stamp `VERDICT: APPROVE` to `REVISE` in Iterative Loop mode if the reviewer still flagged `[CRITICAL]`, `[MAJOR]`, or `[DISPUTED]` defects.
- **Tool Window & Settings Controls:** Added an **Agent Skills** preset selector (`Independent & Precise`, `Strict Adversarial`, `Balanced`, `Custom`) directly in the Tool Window header and granular per-skill checkboxes in **Settings → Tools → Tri-Model AI Orchestrator → Orchestration & Defaults**.

## [1.2.1] - 2026-11-24

### Fixed
- **ChatGPT (`codex`) CLI outside Git directories:** Updated default args to `exec --skip-git-repo-check --ephemeral --color never -s read-only -` and added automatic migration/runtime injection so existing configurations work immediately after authorization without `Not inside a trusted directory` errors.
- **Google Gemini CLI Browser Sign-In:** Automatically switches Gemini CLI's `~/.gemini/settings.json` `security.auth.selectedType` to `oauth-personal` when the user clicks **Sign In in Browser**, preventing exit code 41 (`When using Gemini API, you must specify the GEMINI_API_KEY environment variable`).
- **Quick Sign-In Dialog Polish:** Widened dialog (`740x440`) and shortened button/dropdown labels so nothing clips in compact or dark themes.

## [1.2.0] - 2026-11-24

### Improved
- **One-Screen Quick Sign-In & Setup (`QuickSetupDialog`):** Click **Sign In** in the Tool Window header (or click any model pill) to connect Claude, ChatGPT, and Gemini on a single clean dialog using either 1-click **Browser Sign-In** (no API key or OAuth Client ID required) or **API Key** (with 1-click `Get Key ↗` links).
- **Decluttered Settings UI:** Switched each provider tab in Settings to a `CardLayout` that shows only the active sign-in method and tucks Base URL, API protocol, Custom OAuth endpoints, and CLI args inside collapsible **Advanced** sections.
- **macOS/Linux CLI Auto-Detection & Exact Login Commands:** `CliModelClient.resolveExecutable(...)` resolves Homebrew (`/opt/homebrew/bin`), `/usr/local/bin`, `~/.local/bin`, `~/.npm-global/bin`, and `nvm` paths directly so PyCharm GUI always finds `claude`, `codex`, and `gemini`, using exact official login/logout commands (`claude auth login`, `codex login`, `gemini`) and auto-opening printed auth URLs in the default browser.

## [1.1.0] - 2026-11-24

### Added
- **Browser OAuth 2.0 (Temporary Session)** connection mode per provider alongside API Key and Local CLI modes:
  - Uses standards-compliant RFC 8252 ephemeral `127.0.0.1` loopback callback and RFC 7636 PKCE (`S256`) with constant-time CSRF `state` verification in the user's default web browser.
  - Defaults to **Temporary RAM-Only Sessions** (short-lived access token kept strictly in memory, cleared automatically on IDE shutdown or **Sign Out**), with optional PasswordSafe persistence and automatic refresh when opted in.
  - Supports `Authorization: Bearer` OAuth authentication on Claude, ChatGPT, and Gemini clients.
  - Added quick **Auth** menu directly in the **Tri-Model AI** tool window header for one-click browser sign-in and sign-out.
- **Browser Login via CLI** helper button in Local CLI mode to trigger official vendor CLI browser logins (`claude login`, `codex login`, `gemini`).
- Added automated unit tests covering RFC 7636 PKCE S256 derivation, HTTPS enforcement, CSRF state rejection, code exchange, temporary RAM-only session storage, token refresh, and Bearer headers.

## [1.0.0] - 2026-11-24

### Added
- Unified PyCharm / IntelliJ Platform tool window (**Tri-Model AI**) orchestrating **Claude**, **ChatGPT**, and **Gemini** together.
- Five configurable multi-model orchestration modes:
  - **Role Pipeline** (`Architect -> Coder -> Reviewer -> Finalizer`) with customizable role assignment.
  - **Iterative Code & Dual-Review Loop** (`Coder <-> 2 Reviewers`) with automatic refinement rounds on `VERDICT: REVISE`.
  - **Parallel Council & Consensus** (`All 3 -> Cross-Critique -> Chair`).
  - **Tri-Model Deep Code Audit** (3 parallel engineering lenses + severity-ranked report).
  - **Parallel Side-by-Side Compare** with latency and token metrics.
- Official REST API clients:
  - Anthropic Messages API (`/v1/messages`, `anthropic-version: 2026-10-21`).
  - OpenAI Responses API (`/v1/responses`) and Chat Completions API (`/v1/chat/completions`).
  - Google Gemini Interactions API (`/v1beta/interactions`, `steps[]` & legacy `outputs[]`) and `generateContent`.
- Optional **Local CLI** execution backend (`claude`, `codex`, `gemini`, or custom executable) without shell interpolation.
- Secure JetBrains `PasswordSafe` API key storage with environment variable fallback (`ANTHROPIC_API_KEY`, `OPENAI_API_KEY`, `GEMINI_API_KEY`) and live **Test Connection** checks.
- Native IDE integration: active editor/selection capture, live IDE diagnostics (`IDE Problems`), multi-file attachment picker, native Diff Viewer preview, atomic Undo-capable single- and multi-file apply, and Editor/Tools context-menu shortcuts.
- JetBrains Marketplace compliance assets: light/dark 40x40 SVG plugin icons, Apache 2.0 `LICENSE`, `NOTICE`, `PRIVACY.md`, `SECURITY.md`, and automated compliance verification checks.
