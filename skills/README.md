# Tri-Model Orchestrator — Portable AI Agent Skills Catalog

Portable **`SKILL.md`** packages (compliant with the open [`agentskills.io`](https://agentskills.io) and [**Agensi.io**](https://www.agensi.io) specification) distilled and expanded from **Tri-Model AI Orchestrator**.

Every skill in this directory installs cleanly into **Claude Code**, **Cursor**, **GitHub Copilot**, **OpenAI Codex CLI**, **Google Antigravity (`agy`)**, **Windsurf**, **Cline**, and 20+ compatible AI coding agents — and bundles zero-dependency Python 3 standard-library utilities with zero external pip requirements.

---

## Included Skills (6 Standalone Packages)

| Skill Folder / ID | Focus & Bundled Automation | Recommended Agensi Tier |
| :--- | :--- | :--- |
| [`anti-sycophancy-peer-review`](./anti-sycophancy-peer-review/SKILL.md) | Zero-flattery PR & diff review with `[VERIFIED]`/`[DISPUTED]`/`[MISSING]`/`[UNPROVEN]` matrices, Devil's Advocate failure traces, and `check_review_verdict.py` **Contradiction Guard**. | **Free** *(organic search & affiliate funnel)* |
| [`tri-model-code-pipeline`](./tri-model-code-pipeline/SKILL.md) | 4-stage blind engineering pipeline (`Architect -> Coder -> Independent Reviewer -> Finalizer`) across Claude, ChatGPT, and Gemini via `tri_orchestrate.py` (`claude`/`codex`/`agy` CLIs or API keys). | **Paid Core** |
| [`tri-model-adversarial-council`](./tri-model-adversarial-council/SKILL.md) | 3-round **Parallel Blind Engineering Council** (`Proposal A/B/C -> Cross-Critique -> Chair`) + **Iterative Dual-Review Loop** with automatic Contradiction Guard refinement. | **Paid Core** |
| [`jetbrains-diagnostics-surgical-fixer`](./jetbrains-diagnostics-surgical-fixer/SKILL.md) | Built for **PyCharm / IntelliJ / WebStorm / GoLand / Android Studio** users: `parse_ide_diagnostics.py` normalizes JetBrains Inspection XML, Qodana SARIF, Gradle/javac/kotlinc, pytest, mypy, and ruff logs into minimal-diff root-cause fixes. | **Paid Specialized** |
| [`tri-model-security-redteam-audit`](./tri-model-security-redteam-audit/SKILL.md) | Deterministic `collect_audit_targets.py` sink mapper (with secret redaction) + 3-lens blind OWASP/Concurrency/Logic audit + Chief Audit Adjudicator false-positive filter. | **Paid Pro** |
| [`tri-model-tdd-regression-forge`](./tri-model-tdd-regression-forge/SKILL.md) | Spec-first adversarial boundary test synthesis separated from implementation bias + AST-based `verify_test_quality.py` checker catching `assert True`, empty tests, mock-echo tautologies, and flaky sleeps. | **Paid Specialized** |

---

## Installing Locally Across Agents

### Option 1: Via `npx skills` CLI
```bash
npx skills add Obelisk121/tri-model-orchestrator --skill anti-sycophancy-peer-review
npx skills add Obelisk121/tri-model-orchestrator --skill tri-model-code-pipeline
```

### Option 2: Direct Copy into Your Agent's Skills Directory
- **Claude Code:** `cp -R skills/<skill-name> ~/.claude/skills/` (or `.claude/skills/` in a repo)
- **Cursor / Codex / Copilot:** `cp -R skills/<skill-name> .agents/skills/` (or `.cursor/skills/`, `.github/skills/`)
- **Google Antigravity (`agy`):** Automatically discovered in this repository via [`.agents/skills.json`](../.agents/skills.json), or globally via `cp -R skills/<skill-name> ~/.gemini/config/skills/`

---

## Packaging & Validating for Agensi.io Upload

Run the automated validator, security scanner, and bundler:

```bash
./scripts/package-agensi-skills.sh
```

This script:
1. Validates every `SKILL.md` frontmatter (`name`, `description`, directory match, relative file links).
2. Runs a pre-publish security scan (verifying zero leaked tokens, zero `shell=True`, and clean Python bytecode compilation).
3. Executes functional smoke tests on every bundled Python utility (`tri_orchestrate.py`, `check_review_verdict.py`, `parse_ide_diagnostics.py`, `collect_audit_targets.py`, and `verify_test_quality.py`).
4. Produces 6 standalone upload archives in `build/agensi-skills/*.zip` ready to drop directly into the **Agensi.io Creator Dashboard**.
