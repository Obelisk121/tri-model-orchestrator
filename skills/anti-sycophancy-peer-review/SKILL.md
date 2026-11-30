---
name: anti-sycophancy-peer-review
description: >-
  Conduct rigorous, zero-flattery code, PR, and architecture reviews using
  topic-by-topic verification matrices ([VERIFIED], [DISPUTED], [MISSING],
  [UNPROVEN]), Devil's Advocate failure traces, and an automated Contradiction
  Guard validator. Use when reviewing pull requests, diffs, plans, or AI-generated
  code without rubber-stamping.
license: Apache-2.0
compatibility: >-
  Zero external API keys required; works immediately in Claude Code, Cursor,
  GitHub Copilot, Codex CLI, Google Antigravity, and CI pipelines with python3.
metadata:
  author: Oto Abaiadze
  version: "1.5.0"
  category: code-review-verification
---

# Anti-Sycophancy Peer Review & Contradiction Guard

Replace polite, superficial AI code reviews ("Looks good overall!", "Clean implementation!") with forensic, claim-by-claim engineering verification backed by a deterministic Contradiction Guard script.

## When to Use This Skill

- Reviewing a pull request, `git diff`, staged changes, architectural RFC, or code authored by another AI agent.
- Auditing plans or implementations when the user asks to "be strict", "challenge my assumptions", "find real bugs", or "don't sugarcoat".
- Validating a review report before approving a merge or refinement loop.

## Mandatory Review Protocol

### 1. Gather Exact Ground-Truth Context

Read the full modified files (not isolated 3-line diff hunks) plus callers, type definitions, and existing tests so every claim is anchored in actual symbols and line numbers. Never speculate about unseen files without marking the claim `[UNPROVEN]`.

### 2. Enforce the Four Anti-Sycophancy Rules

1. **Zero Rubber-Stamp Filler:** Ban opening praise or vague encouragement. Start immediately with verifiable technical substance.
2. **Hypothesis Mindset:** Treat every function, type signature, SQL query, lock scope, and error handler in the diff as an **unverified hypothesis** that must be proven against actual callers and boundary inputs.
3. **Devil's Advocate Failure Traces:** Construct **at least 2 concrete adversarial inputs or execution sequences** (e.g., `None`/empty payload, UTF-8/surrogate edge, partial network timeout, concurrent double-submit, off-by-one boundary) and trace execution line-by-line through the diff.
4. **False-Positive Discipline:** Do not invent nitpicks to look thorough. Distinguish **Verified Defects** from `[UNPROVEN]` runtime hypotheses, and if reviewing a prior critique, mark invalid complaints `[REJECTED]` with proof.

### 3. Emit the Structured Review Report

Format the review using the exact structure defined in [references/verification-matrix-rubric.md](./references/verification-matrix-rubric.md):

1. **Topic-by-Topic Verification Matrix** (`| Topic / Component | Status | Technical Evidence & Line Refs |`) using `[VERIFIED]`, `[DISPUTED]`, `[MISSING]`, or `[UNPROVEN]`.
2. **Devil's Advocate Stress Traces** (step-by-step trace of >= 2 adversarial scenarios).
3. **Severity-Ranked Findings** (`[CRITICAL]`, `[MAJOR]`, `[MINOR]`, `[SUGGESTION]`) with exact `file:line`, failure trigger, and minimal fix snippet.
4. **Final Verdict Line** on its own last line: `VERDICT: APPROVE` or `VERDICT: REVISE`.

### 4. Run the Contradiction Guard Validator

Save or pipe your drafted review through `./scripts/check_review_verdict.py` to guarantee structural compliance and verify there is no rubber-stamp contradiction (`VERDICT: APPROVE` alongside unresolved `[CRITICAL]`, `[MAJOR]`, or `[DISPUTED]` tags):

```bash
python3 ./scripts/check_review_verdict.py review-report.md
```

- Exit code `0`: Review report is internally consistent (`APPROVE` with zero blocking defects, or `REVISE` with documented blocking defects).
- Exit code `2`: Contradiction Guard tripped or required matrix/traces missing — fix the verdict or complete missing verification rows before presenting the review.
