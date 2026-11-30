---
name: tri-model-tdd-regression-forge
description: >-
  Synthesize high-rigor specification, boundary, and adversarial regression tests
  independently from implementation code, audit test files against tautological
  mocking or weak assertions, and verify red-to-green execution. Use when practicing
  TDD, hardening untested legacy modules, or writing bug-reproduction regression suites.
license: Apache-2.0
compatibility: >-
  Works in Claude Code, Cursor, GitHub Copilot, Codex CLI, Google Antigravity, and
  CI workflows using python3 stdlib test-quality verifier.
metadata:
  author: Oto Abaiadze
  version: "1.6.3"
  category: testing-and-tdd
---

# Tri-Model Adversarial TDD & Regression Test Forge

Prevent the classic AI testing trap — **writing tests that merely mirror the bugs in the AI's own implementation** — by separating **Adversarial Spec-to-Test Authoring**, **Anti-Tautology Test Auditing**, and **Minimal Implementation**.

## When to Use This Skill

- Practicing **Red -> Green -> Verify TDD** for new features or bug fixes.
- Building regression test suites for subtle production bugs before touching production code.
- Hardening low-coverage modules where naive AI-generated unit tests tend to over-mock everything and assert nothing real.

## Workflow Stages

### Stage 1: Derive the Adversarial Boundary Matrix (Spec-First, Blind to Implementation Details)

Before writing or editing implementation code, map every public contract in the target task against the 6 boundary dimensions in [references/adversarial-boundary-matrix.md](./references/adversarial-boundary-matrix.md):

1. **Nominal Contract:** Exact return values, state transitions, and side effects.
2. **Zero / Empty / Null:** `None`/`null`, `""`, `[]`, `{}`, `0`, single-element boundary.
3. **Numeric & Size Extremes:** Negative values, off-by-one (`limit - 1`, `limit`, `limit + 1`), large payloads.
4. **Encoding & Format Malformation:** Unicode/emoji/RTL, whitespace-only strings, malformed JSON/headers, path separators (`../`, `\`).
5. **Failure & Timeout Paths:** Upstream I/O errors, partial writes, deterministic exception types and error messages.
6. **Idempotency & Ordering:** Duplicate invocations, out-of-order events, concurrent access invariants.

### Stage 2: Author Concrete Tests & Run the Red Check

- For **bug fixes**: Run the new regression test *before* applying the fix to prove it fails on the exact bug (`Red`).
- Prefer real in-memory fakes, temporary directories (`tmp_path`), and deterministic clock/transport injection over deep `MagicMock` chains that only test mock wiring.

### Stage 3: Audit Test Quality Deterministically

Run `verify_test_quality.py` on all newly created or modified test files (supports Python `pytest`/`unittest`, Java/Kotlin JUnit, and JS/TS Jest/Vitest):

```bash
python3 ./scripts/verify_test_quality.py tests/
```

Resolve every flagged anti-pattern (`EMPTY_TEST`, `TRIVIAL_ASSERT`, `MOCK_ONLY_TEST`, `SWALLOWED_EXCEPTION`, `HARDCODED_SLEEP`) before proceeding.

### Stage 4: Implement & Verify Green Suite

Write or refine the production implementation until all nominal, boundary, and adversarial regression tests pass cleanly via the project's native test runner.
