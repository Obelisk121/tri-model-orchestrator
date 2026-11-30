---
name: tri-model-security-redteam-audit
description: >-
  Run a 3-lens forensic code and security audit across Claude, ChatGPT, and Gemini
  (Logic/Invariants, OWASP Injection/Auth/Secrets, and Concurrency/Complexity)
  consolidated by a Chief Audit Adjudicator that eliminates false positives. Use
  for pre-release security reviews, vulnerability hunting, and hardening critical modules.
license: Apache-2.0
compatibility: >-
  Works in Claude Code, Cursor, GitHub Copilot, Codex CLI, Google Antigravity, and
  CI workflows using python3 stdlib scripts (optional claude/codex/agy CLIs or API keys).
metadata:
  author: Oto Abaiadze
  version: "1.5.0"
  category: security-and-code-audit
---

# Tri-Model Forensic Security & Red-Team Code Audit

Perform a high-signal, low-false-positive security and reliability audit by combining deterministic static sink pre-scanning with **three orthogonal blind AI audit lenses** and a **Chief Audit Adjudicator** that verifies every reported vulnerability against actual source lines before surfacing it.

## Why Three Blind Lenses + Adjudication?

Single-pass security prompts mix style nitpicks with real vulnerabilities and frequently hallucinate unverified CWEs. Separating the audit into three specialized lenses plus a fourth sceptical adjudicator ensures deep coverage without alert fatigue:

- **Lens A (Logic, Types & State Invariants):** Auth-state bypasses, integer/index bounds, null/None hazards, broken invariants, partial-failure corruption.
- **Lens B (OWASP, Injection, Auth & Secret Boundaries):** Command/SQL/template injection, path traversal, SSRF, CSRF/OAuth/PKCE flaws, unsafe deserialization, secret/token exposure (redacted).
- **Lens C (Concurrency, Resource Leaks & Complexity DoS):** Race conditions, TOCTOU, deadlocks, missing network/process timeouts, unclosed descriptors, algorithmic complexity (`ReDoS` / `O(n^2)` amplification).

## Execution Procedure

### 1. Pre-Scan & Bundle Target Files Deterministically

Run `collect_audit_targets.py` on explicit paths or `git diff` changes to map high-risk sinks (subprocesses, filesystem writes, raw SQL, HTTP clients, deserializers, auth handlers) while redacting any literal secret values:

```bash
python3 ./scripts/collect_audit_targets.py --git-changed --json > .audit-sinks.json
```

Or scan explicit directories/files:

```bash
python3 ./scripts/collect_audit_targets.py src/ -o .audit-sinks.md
```

### 2. Run the 3-Lens Blind Audit + Chief Adjudicator

Check available model transports (`python3 ./scripts/tri_orchestrate.py --check-providers`):

- **Multi-model mode (when `claude`, `codex`, `agy`, or API keys are configured):**
  ```bash
  python3 ./scripts/tri_orchestrate.py \
    --mode audit \
    --preset hardened \
    --chair claude \
    -f path/to/critical_module.py \
    -p "Conduct a 3-lens forensic security and reliability audit; cross-check against .audit-sinks.md" \
    -o .security-audit-report.md
  ```
- **Native subagent fallback:** Dispatch 3 parallel read-only subagents using the lens checklists in [references/forensic-lenses-checklist.md](./references/forensic-lenses-checklist.md), then adjudicate all findings yourself against the exact source lines.

### 3. Verify & Remediate Confirmed Findings

1. Confirm every finding in the **Auditor Cross-Verification Table** cites an exact `file:line`, concrete attacker/failure input, and blast radius. Drop or mark `[DISPUTED]` any claim contradicted by upstream validation in the call graph.
2. When asked to fix vulnerabilities, apply surgical patches (`SURGICAL_MINIMAL_DIFF`) and add regression tests reproducing the exact blocked payload without exposing real credentials.
