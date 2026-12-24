# Tri-Model AI Orchestrator

[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)
[![IDE Compatibility](https://img.shields.io/badge/PyCharm%20%2F%20IntelliJ%20Platform-2024.2%2B-green.svg)](#installation)

Orchestrate **Claude**, **ChatGPT**, and **Gemini** together — either as a **dedicated standalone Native Desktop Application** (`Tri-Model AI Studio`, with its own native desktop window and **no web browser required**) or inside **PyCharm** (and compatible JetBrains IDEs) — to write, analyze, review, debate, diff, and apply code under one unified workspace.

> **Privacy & Independence Notice:** Your prompts, explicitly attached workspace files, and optional IDE diagnostics are sent **directly** from your machine to your configured AI provider endpoints (Anthropic, OpenAI, Google, custom proxy URL, or local CLI). This project operates **no intermediary backend servers** and collects **zero telemetry**. See [PRIVACY.md](PRIVACY.md) and [SECURITY.md](SECURITY.md).  
> *Independent open-source software licensed under Apache 2.0. Not affiliated with or endorsed by JetBrains, Anthropic, OpenAI, or Google.*

---

## Standalone Native Desktop Application (`Tri-Model AI Studio`)

Run **Tri-Model AI Studio** as its own dedicated desktop GUI application — **no PyCharm and no web browser needed**. It shares 100% of the core orchestration engine and supports installed local CLIs (`claude`, `codex`, `agy`), direct API keys, native OS folder/file dialogs, live stage timelines, color-coded unified diffs, and atomic file apply/undo:

```bash
# Launch the native desktop application window directly
./scripts/run-app.sh

# Or build a self-contained native OS desktop app bundle (macOS .app / .dmg, Windows .exe, Linux desktop app)
./scripts/package-desktop-app.sh
# On macOS, pass 'dmg' to also build a drag-and-drop installer:
./scripts/package-desktop-app.sh dmg
```

You can also double-click or run the standalone desktop JAR directly on any machine with Java 21+:
```bash
./scripts/build-app.sh
java -jar build/distributions/tri-model-studio-1.6.3.jar
```

### Mounting Remote Directories via SSH
Click **`SSH Mount...`** in the top header (or **File → Mount Remote Directory via SSH...**, `Cmd/Ctrl + Shift + M`) to mount any remote server directory directly inside the desktop app:
- **Interactive Remote Folder Browser:** Enter a hostname, IP, or `~/.ssh/config` alias (supports custom port, private key `-i`, ProxyJump `-J`, and optional session-only RAM password/passphrase) and click **`Browse Remote...`** to navigate remote directories with automatic `[repo]` detection.
- **Dual Cross-Platform Mount Engines:**
  - **Native `sshfs` FUSE Mount:** Mounts `user@host:/path` directly when `sshfs` (FUSE / macFUSE / WinFsp) is installed.
  - **Zero-FUSE OpenSSH Mirror & Write-Through Sync (works out-of-the-box everywhere):** Uses standard `ssh` to mirror secret-safe source files locally (excluding `.env`/keys/`node_modules`/`.git`) so local CLIs (`claude`, `codex`, `agy`) and unified diffs work at native speed, while **`Apply`** and **`Undo`** atomically write changes and restorations directly back to the remote SSH server.

### Approving Output, Isolated Git Worktrees & File Explorer
- **Coder & Worktree Workspace (`✓ Send to Coder & Worktree`, `Cmd/Ctrl + Shift + G`):** Displays a live filterable workspace **File Explorer** (with checkboxes to focus specific target files and `[READ]` / `[READING...]` / `[EDITING...]` / `[CHANGED]` badges), a **Live Execution Stream** (`claude --output-format stream-json --verbose`), and color-coded **Unified Diffs**.
- **Automatic Git Worktree Isolation:** When **`Auto-isolate Coder in new Git Worktree`** is enabled, Coder edits run inside an isolated linked Git worktree branch (`ai/...`) so your main checkout stays 100% clean until you review the diffs and click **`✓ Apply Worktree -> Main`** (with 1-click **`↶ Undo`**).
- **Mid-Pipeline Approval Gate:** Check **`Pause for Approval Before Coder (Pipeline)`** in the left composer to pause after Stage 1 (`Architecture & Plan`) and approve before the Coder modifies any code.

### Persistent Chat History, Live Request Delivery & Self-Healing Supervisor
- **Persistent Disk Session & Run History (`~/.tri-model-orchestrator/chat-sessions.json`):** Every session thread, multi-turn context, unsent draft prompt, in-progress stage checkpoint, final synthesis, per-model output, and extracted diff is saved atomically to disk. Switch or create sessions (`HISTORY` → **`+ New`** / **`Delete`**) and browse or **`↻ Retry`** any prior or interrupted run (`RUNS`).
- **Live Request Delivery & Heartbeat Flight-Deck:** Above the output tabs, every active stage reports real-time delivery verification (`▸ SENDING` → `✓ DELIVERED` → `● ACKED` → `● ACTIVE` → `✓ DONE`), streamed `KB`, and heartbeat freshness (`hb Xs ago`), while partial model output and tool activity stream live inside **`Timeline`** and **`Claude`** / **`ChatGPT`** / **`Gemini`** tabs.
- **Automatic & Manual Self-Healing (`SelfHealingSupervisor`):** Detects silent CLI startup stalls (`55s` zero-byte watchdog), transient errors, and crawl timeouts; automatically retries with a bounded anti-crawl prompt (pre-attaching a compact workspace snapshot inline), fails over to a verified healthy peer model with per-run circuit breaking, and offers a per-stage **`↻ Self-Heal`** button during execution.

---

## PyCharm / JetBrains IDE Installation

**Requirements:** PyCharm `2024.2` or newer (tested on **PyCharm 2026.1.2**, both Community and Professional editions, or any IntelliJ Platform IDE running on JBR 21+).

### Option 1: Install from GitHub Releases (Recommended / Fastest)

1. Download the latest `tri-model-orchestrator-<version>.zip` from the [**GitHub Releases**](https://github.com/Obelisk121/tri-model-orchestrator/releases/latest) page.
2. Open **PyCharm**.
3. Go to **Settings / Preferences** (`Cmd + ,` on macOS, `Ctrl + Alt + S` on Windows/Linux) → **Plugins**.
4. Click the **gear icon (⚙)** at the top right of the Plugins pane and select **Install Plugin from Disk...**.
5. Select the downloaded `tri-model-orchestrator-1.6.3.zip` file and click **OK**.
6. Restart PyCharm when prompted.
7. Open the **Tri-Model AI** tool window on the right sidebar (or right-click inside any editor → **Tri-Model AI**).

### Option 2: Install from JetBrains Marketplace *(once listed)*

1. Open **PyCharm → Settings / Preferences → Plugins → Marketplace**.
2. Search for **Tri-Model AI Orchestrator**.
3. Click **Install** and restart PyCharm.

### Option 3: Build & Install from Source

```bash
git clone https://github.com/Obelisk121/tri-model-orchestrator.git
cd tri-model-orchestrator
```

**Fast local build (macOS with PyCharm installed — zero network required):**
```bash
./scripts/build-plugin.sh
```
This compiles against your installed `/Applications/PyCharm.app` (set `PYCHARM_APP=/path/to/PyCharm.app` if installed elsewhere), runs the full 24-test suite, runs JetBrains Marketplace compliance checks, and generates `build/distributions/tri-model-orchestrator-1.6.3.zip`.

**Standard Gradle build (cross-platform, IntelliJ Platform Gradle Plugin 2.x):**
```bash
gradle buildPlugin verifyPlugin
```
Then install `build/distributions/tri-model-orchestrator-1.6.3.zip` via **Settings → Plugins → ⚙ → Install Plugin from Disk...**.

### Option 4: Private / Enterprise Custom Plugin Repository

Organizations hosting an internal JetBrains plugin repository can serve the release ZIP over HTTPS with an `updatePlugins.xml` descriptor:

```xml
<plugins>
  <plugin id="io.github.obelisk121.trimodel"
          url="https://internal.example.com/plugins/tri-model-orchestrator-1.6.3.zip"
          version="1.6.3">
    <idea-version since-build="242"/>
    <name>Tri-Model AI Orchestrator</name>
  </plugin>
</plugins>
```
Add the `updatePlugins.xml` URL in **PyCharm → Settings → Plugins → ⚙ → Manage Plugin Repositories...**.

---

## Quick Setup (2 Steps)

Click **`Sign In`** in the top bar of the **Tri-Model AI** tool window (or click any model status pill) to open the **one-screen setup dialog** for Claude, ChatGPT, and Gemini:

### Option A: Browser Sign-In (Simplest — No API Key or Client ID Needed)
1. Pick **`Browser Sign-In (No API Key)`** for any model (or click **`Use Browser Sign-In for All Installed CLIs`**).
2. Click **`Sign In in Browser`** — opens your default web browser through the vendor's official CLI (`claude auth login`, `codex login`, or `gemini`) so you can sign in with your existing subscription. Click **`Test`** → **`Save & Done`**.

### Option B: API Key (Paste & Go)
1. Pick **`API Key (Paste & Go)`** and click **`Get Key ↗`** to open the provider's API key page directly in your browser.
2. Paste the key (stored securely in **JetBrains PasswordSafe** / OS Keychain, with `ANTHROPIC_API_KEY`, `OPENAI_API_KEY`, and `GEMINI_API_KEY` env-var fallbacks) → click **`Test`** → **`Save & Done`**.

| Model | Default Model ID (editable) | API Protocol | Environment Fallback |
| :--- | :--- | :--- | :--- |
| **Claude** (Anthropic) | `claude-sonnet-5-5` *(presets: `claude-opus-5-5`, `claude-fable-5-2`, `claude-haiku-5-5`)* | Messages API (`/v1/messages`, `anthropic-version: 2026-10-21`) | `ANTHROPIC_API_KEY` |
| **ChatGPT** (OpenAI) | `gpt-6.2-sol` *(presets: `gpt-6.2-astra`, `gpt-6.1-terra`, `gpt-6-luna`)* | Responses API (`/v1/responses`) or Chat Completions (`/v1/chat/completions`) | `OPENAI_API_KEY` |
| **Gemini** (Google) | `gemini-4-neon` *(presets: `gemini-4-carbon`, `gemini-4-argon`, `gemini-4-hydrogen`, `gemini-3.8-flash`)* | Interactions API (`/v1beta/interactions`) or `generateContent` | `GEMINI_API_KEY` / `GOOGLE_API_KEY` |

### Option C (Advanced): Custom Base URLs & Custom OAuth 2.0 (PKCE)
Open **Settings → Tools → Tri-Model AI Orchestrator** to expand **Advanced** options for custom proxy URLs, OpenAI/Gemini API styles, or **Custom OAuth 2.0 (Own Client ID / Enterprise SSO)** with RFC 8252 `127.0.0.1` loopback PKCE and temporary RAM-only sessions.

---

## Independent Verification & Anti-Sycophancy Agent Skills

By default (**`Independent & Precise`** profile, switchable directly in the Tool Window header or customized in **Settings → Tools → Tri-Model AI Orchestrator → Orchestration & Defaults**), every agent follows strict anti-sycophancy and detail-precision skills so models do not blindly agree with each other:

- **Anti-Sycophancy (No Blind Agreement):** Treats every peer agent's blueprint, code, and critique as an unverified hypothesis; forbids deferential praise without proof and requires rebutting false positives rather than blindly obeying invalid critiques.
- **Topic-by-Topic Peer Analysis:** Requires a structured verification matrix rating every distinct peer topic as `[VERIFIED]`, `[DISPUTED]`, `[MISSING]`, or `[UNPROVEN]` with concrete evidence.
- **High-Precision Detail & Evidence:** Requires exact file paths, symbol names, types, boundary inputs, exception classes, and complexity instead of vague advice.
- **Blind Peer Labels:** Hides model brand names (`Claude`, `ChatGPT`, `Gemini`) inside peer handoff prompts (`Proposal A`, `Prior Agent (Coder)`, `Independent Auditor B`) to eliminate brand/authority bias while preserving full model attribution in the PyCharm Timeline UI.
- **Devil's Advocate Stress-Testing (`Strict Adversarial` profile):** Actively builds concrete breaking inputs and traces failure sequences before accepting any peer solution.
- **Surgical Blast-Radius, Security & Regression Guards (`Production Hardened` profile):** Enforces minimal diff blast radius and backward-compatible signatures, audits untrusted input/secret boundaries, and requires executable nominal/boundary/failure regression tests.
- **Contradiction Guard:** In Iterative Loop mode, if a reviewer writes `VERDICT: APPROVE` while still flagging `[CRITICAL]`, `[MAJOR]`, or `[DISPUTED]` defects, the engine automatically enforces a refinement round.

### Portable AI Agent Skills (`SKILL.md` Catalog)

This branch also packages **6 standalone Agent Skills** under [`skills/`](skills/README.md) (for Claude Code, Cursor, GitHub Copilot, Codex CLI, Google Antigravity `agy`, and **Agensi.io**):
`tri-model-code-pipeline`, `tri-model-adversarial-council`, `anti-sycophancy-peer-review`, `jetbrains-diagnostics-surgical-fixer`, `tri-model-security-redteam-audit`, and `tri-model-tdd-regression-forge`. Run `./scripts/package-agensi-skills.sh` to validate and build upload-ready `.zip` bundles in `build/agensi-skills/`.

---

## Five Multi-Model Orchestration Workflows

Assign **Claude**, **ChatGPT**, or **Gemini** to any role (`Architect`, `Coder`, `Reviewer`, `Chair`) directly in the tool window header:

1. **Role Pipeline (`Architect → Coder → Reviewer → Finalizer`)**
   - Architect inspects the request + attached code and produces an engineering blueprint.
   - Coder implements complete files following the blueprint.
   - Reviewer audits bugs, edge cases, typing, security, and Pythonic idioms.
   - Finalizer integrates review feedback into clean, production-ready code.
2. **Iterative Code & Dual-Review Loop (`Coder ⇄ 2 Reviewers`)**
   - Coder generates the implementation.
   - The other two models review **in parallel** (Correctness/Edge Cases/Tests + Security/Architecture/Performance) and emit `VERDICT: APPROVE` or `VERDICT: REVISE`.
   - If either reviewer flags critical/major defects, the Coder automatically refines the code and re-submits for review (up to `maxReviewRounds`).
3. **Parallel Council & Consensus (`All 3 → Cross-Critique → Chair`)**
   - All three models independently propose solutions in parallel.
   - Round 2 (optional): each model cross-critiques the other two proposals.
   - Round 3: the Chair synthesizes the consensus solution and final code.
4. **Tri-Model Deep Code Audit**
   - Parallel 3-lens code inspection (Logic/Bugs/Types, Security/Reliability/Concurrency, Architecture/Performance/Maintainability) merged into a severity-ranked report with proposed fixes.
5. **Parallel Side-by-Side Compare**
   - Runs all enabled models simultaneously on the exact same prompt with latency/token comparison and dedicated per-model tabs.

---

## PyCharm IDE Integration

- **Workspace Context:** Attach the active editor file, selected lines only, live PyCharm inspection warnings/errors (`IDE Problems`), and arbitrary multi-file project attachments (`+ Add Files`).
- **Native Diff & Atomic Apply:** Inspect extracted files in the **Code Changes** tab, open PyCharm's native **Diff Viewer**, replace the active editor/selection, or selectively apply multi-file edits atomically with full `Cmd/Ctrl+Z` Undo support.
- **Editor Context Menu & Shortcuts** (right-click in any editor → **Tri-Model AI**):
  - **Orchestrate & Write Code (Pipeline)...** (`Ctrl+Alt+Shift+O`)
  - **Deep Analyze with Claude + ChatGPT + Gemini** (`Ctrl+Alt+Shift+A`)
  - **Ask Parallel Council (All 3 Models)...**
  - **Fix Bugs & IDE Problems (Iterative Loop)**

---

## JetBrains Marketplace & Regulatory Compliance

This repository is structured to comply with **JetBrains Marketplace Approval Guidelines**, **Plugin Verifier** rules, **Open-Source Repository** rules, and **GDPR / EEA** transparency requirements:

- **Compliant Plugin ID & Name:** `<id>io.github.obelisk121.trimodel</id>` and `<name>Tri-Model AI Orchestrator</name>` contain no forbidden JetBrains brand/product terms (`jetbrains`, `intellij`, `pycharm`, `plugin`).
- **Verified Vendor & Metadata:** `<vendor email="..." url="...">` links directly to this public repository, with an English overview, explicit AI data-flow disclosure, and complete `<change-notes>`.
- **40×40 Light & Dark SVG Icons:** Original `META-INF/pluginIcon.svg` and `META-INF/pluginIcon_dark.svg` (plus 16×16 light/dark tool window icons).
- **Mandatory Legal & Governance Files:**
  - [LICENSE](LICENSE) — Apache License 2.0
  - [NOTICE](NOTICE) — Third-party trademark & non-affiliation notice
  - [PRIVACY.md](PRIVACY.md) — Privacy Policy & GDPR/EEA Data Handling Notice (supply this URL in the JetBrains Marketplace **Privacy Policy** field)
  - [SECURITY.md](SECURITY.md) — Credential isolation (`PasswordSafe`), safe file/CLI boundaries, and vulnerability reporting
  - [CHANGELOG.md](CHANGELOG.md), [CONTRIBUTING.md](CONTRIBUTING.md), [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)
- **Marketplace Submission Reminder (Publisher Portal):** When submitting on [JetBrains Marketplace](https://plugins.jetbrains.com/):
  1. Accept the JetBrains Marketplace Developer Agreement and declare **Trader / Non-Trader** status (required under EEA consumer protection law).
  2. Link this public GitHub URL in the mandatory **Source Code** field and **Bug Tracker** (`.../issues`) field.
  3. Link `https://github.com/Obelisk121/tri-model-orchestrator/blob/main/PRIVACY.md` in the **Privacy Policy** field.
  4. Link `https://github.com/Obelisk121/tri-model-orchestrator/blob/main/LICENSE` in the **License** field.
