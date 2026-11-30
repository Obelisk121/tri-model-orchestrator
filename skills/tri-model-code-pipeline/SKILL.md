---
name: tri-model-code-pipeline
description: >-
  Orchestrate Claude, ChatGPT, and Gemini in a 4-stage anti-sycophancy engineering
  pipeline (Architect -> Coder -> Independent Reviewer -> Finalizer) to plan, write,
  critique, and verify production code. Use when implementing non-trivial features,
  multi-file refactors, or complex APIs where single-model blind spots are risky.
license: Apache-2.0
compatibility: >-
  Works in any coding agent (Claude Code, Cursor, GitHub Copilot, Codex CLI, Google
  Antigravity). Uses python3 stdlib runner with local CLIs (claude, codex, agy) or
  API keys, or native blind subagent handoffs.
metadata:
  author: Oto Abaiadze
  version: "1.6.2"
  category: multi-agent-engineering
---

# Tri-Model Code Pipeline (`Architect -> Coder -> Reviewer -> Finalizer`)

Run a disciplined 4-stage multi-model software engineering pipeline that eliminates single-model blind spots and peer rubber-stamping. Every stage treats upstream agent output as an **unverified hypothesis**, anonymizes model brand names (`Prior Agent (Architect)`, `Prior Agent (Coder)`), and audits claims in a structured verification table before emitting final code.

## When to Use This Skill

- Designing and implementing multi-file features, backend services, SDKs, or refactors where architecture mistakes are expensive.
- Writing code that benefits from cross-family model diversity (for example: **Gemini** planning system architecture, **Claude** authoring idiomatic implementation, **ChatGPT** auditing edge cases and security, and **Claude** adjudicating the final diff).
- Preventing sycophantic self-review by separating planning, implementation, adversarial review, and final synthesis into distinct blind stages.

## Step 1: Check Available Model Transports

Check which external CLIs (`claude`, `codex`, `agy`) or API keys (`ANTHROPIC_API_KEY`, `OPENAI_API_KEY`, `GEMINI_API_KEY`) are available on the machine:

```bash
python3 ./scripts/tri_orchestrate.py --check-providers
```

Choose the execution path based on `detected_count`:

1. **2 or 3 providers detected (Recommended — True Cross-Model Pipeline):** Execute `./scripts/tri_orchestrate.py --mode pipeline` in Step 2.
2. **0 or 1 external providers detected (Subagent / Isolated-Pass Fallback):** Execute the exact 4-stage blind handoff contract in [references/role-prompts-and-handoffs.md](./references/role-prompts-and-handoffs.md) using fresh subagents (or sequential isolated passes) without leaking model identity between stages.

## Step 2: Run the 4-Stage Pipeline

Identify the minimal set of workspace files relevant to the user's request, then invoke the pipeline runner:

```bash
python3 ./scripts/tri_orchestrate.py \
  --mode pipeline \
  --preset hardened \
  --architect gemini \
  --coder claude \
  --reviewer chatgpt \
  --chair claude \
  -f path/to/target_file.py \
  -p "Implement <exact user requirement and constraints>" \
  -o .tri-model-pipeline-report.md
```

### Selecting the Right Skill Preset

| Preset | Flags Activated | Best For |
| :--- | :--- | :--- |
| `independent` | Anti-Sycophancy + Topic-by-Topic Matrix + Detail Precision + Blind Peer Labels | Daily feature engineering and refactors |
| `adversarial` | `independent` + Devil's Advocate breaking-input traces | Concurrency, parsers, state machines, tricky algorithms |
| `hardened` | All 8 skills (+ Surgical Blast-Radius + Security Guard + Regression Test Proof) | Production APIs, auth/payment flows, legacy codebases |

## Step 3: Verify the Resolution Matrix & Apply Changes Safely

Before applying any generated `### FILE: relative/path` blocks to the workspace:

1. **Inspect the Stage 4 Independent Resolution Matrix** in `.tri-model-pipeline-report.md`:
   - Confirm every `[CRITICAL]`, `[MAJOR]`, and `[DISPUTED]` issue raised in Stage 3 was either `[ACCEPTED]` (and fixed in the final code) or `[REJECTED]` with concrete code/type proof.
   - If the Finalizer issued code without resolving a `[CRITICAL]` or `[MAJOR]` finding, fix that defect before applying.
2. **Stage or apply the verified edits** using native file-edit tools (preserving surrounding code conventions and minimal diff blast radius), or preview extracted files in a scratch folder first:
   ```bash
   python3 ./scripts/tri_orchestrate.py --check-providers >/dev/null
   ```
3. **Run the project's test suite / compiler / linter** to verify the synthesized code and regression tests pass with zero warnings or regressions, then remove temporary report files if not requested by the user.
