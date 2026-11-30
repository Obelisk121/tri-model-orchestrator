---
name: tri-model-adversarial-council
description: >-
  Run a blind 3-model AI Engineering Council (Parallel Proposals -> Adversarial
  Cross-Critique -> Chair Adjudication) or an Iterative Dual-Review Refinement Loop
  with a Contradiction Guard across Claude, ChatGPT, and Gemini. Use when adjudicating
  hard architectural trade-offs, subtle concurrency/algorithm bugs, or disputed designs.
license: Apache-2.0
compatibility: >-
  Works in Claude Code, Cursor, GitHub Copilot, Codex CLI, Google Antigravity, and
  any SKILL.md host. Uses python3 stdlib runner with claude/codex/agy CLIs or API
  keys, or parallel blind subagents.
metadata:
  author: Oto Abaiadze
  version: "1.6.3"
  category: multi-agent-consensus
---

# Tri-Model Adversarial Council & Iterative Dual-Review Loop

Eliminate groupthink, authority bias, and rubber-stamp code reviews by running **Claude**, **ChatGPT**, and **Gemini** in either a **3-Round Blind Engineering Council** or an **Iterative Write-Review-Fix Loop** enforced by an engine-level **Contradiction Guard**.

## Choose Between the Two Workflows

| Workflow (`--mode`) | Architecture | When to Choose |
| :--- | :--- | :--- |
| **`council`** | **Round 1:** All 3 models propose solutions independently in parallel.<br>**Round 2:** Blind cross-critique (`Proposal A`, `Proposal B`, `Proposal C`) where each model attacks flaws in peers *and* concedes proven flaws in its own Round-1 design.<br>**Round 3:** Chair adjudicates contested topics on technical proof (never naive majority vote). | Hard architecture decisions, algorithm selection, distributed-system trade-offs, or ambiguous root causes. |
| **`loop`** | **Coder** writes implementation -> **2 Reviewers** inspect in parallel under orthogonal lenses (*Correctness/Types* + *Security/Architecture*) -> **Contradiction Guard** forces refinement if `VERDICT: REVISE` or if `[CRITICAL]`/`[MAJOR]`/`[DISPUTED]` appears despite `APPROVE`. | Implementing tricky bug fixes, parsers, state machines, or stateful components until zero unresolved defects remain. |

## Execution Procedure

### 1. Verify Available Model Endpoints

```bash
python3 ./scripts/tri_orchestrate.py --check-providers
```

- When **2+ providers** are detected, run `scripts/tri_orchestrate.py` directly (Step 2).
- When running inside a single-provider environment without external CLIs/keys, spawn 3 isolated subagents following [references/council-adjudication-protocol.md](./references/council-adjudication-protocol.md) and pass only anonymized `Proposal A/B/C` texts into Round 2 and Round 3.

### 2A. Run Parallel Council & Blind Cross-Critique

```bash
python3 ./scripts/tri_orchestrate.py \
  --mode council \
  --preset adversarial \
  --chair claude \
  -f path/to/module.py \
  -p "Design and implement <problem statement and constraints>" \
  -o .tri-model-council-report.md
```

### 2B. Or Run Iterative Dual-Review Loop (with Contradiction Guard)

```bash
python3 ./scripts/tri_orchestrate.py \
  --mode loop \
  --preset hardened \
  --coder claude \
  --max-rounds 2 \
  -f path/to/module.py \
  -p "Fix <bug/task> and prove edge-case safety" \
  -o .tri-model-loop-report.md
```

### 3. Validate Adjudication & Apply

1. Check the **Topic-by-Topic Adjudication** (Council) or **Round Verdict** (Loop) in the generated report:
   - Ensure the winning design did not blend two mutually incompatible state models.
   - Confirm every adversarial test vector constructed in Round 2 is handled in the final implementation.
2. Apply verified edits cleanly to the workspace and execute the project's test runner to confirm all unit and regression checks pass.
