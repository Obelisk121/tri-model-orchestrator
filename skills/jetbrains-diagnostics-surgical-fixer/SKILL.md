---
name: jetbrains-diagnostics-surgical-fixer
description: >-
  Parse JetBrains IDE inspection exports (PyCharm, IntelliJ IDEA, WebStorm, GoLand,
  Android Studio XML/SARIF), compiler outputs (Gradle, javac, kotlinc, tsc), and
  Python tool logs (pytest, mypy, ruff) into grouped root-cause bundles, then apply
  minimal-blast-radius surgical fixes verified with zero regressions. Use when fixing
  IDE warnings, build failures, type errors, or failing tests in JetBrains projects.
license: Apache-2.0
compatibility: >-
  Works across Claude Code, Cursor, GitHub Copilot, JetBrains AI/terminal agents,
  Codex CLI, and Google Antigravity using python3 stdlib only.
metadata:
  author: Oto Abaiadze
  version: "1.6.0"
  category: jetbrains-debugging-and-fixes
---

# JetBrains Diagnostics & Build-Failure Surgical Fixer

Turn noisy JetBrains IDE inspection exports, compiler logs, type-checker errors, and failing test traces into **root-cause-grouped surgical patches** that fix every underlying defect without breaking public APIs or reformatting unrelated lines.

## When to Use This Skill

- Fixing exported **JetBrains Inspect Code** XML/JSON reports (`Code -> Inspect Code -> Export`), Qodana/SARIF files, or copied **Problems** tool-window diagnostics from PyCharm, IntelliJ IDEA, WebStorm, GoLand, RustRover, or Android Studio.
- Resolving failing `gradle`, `mvn`, `javac`, `kotlinc`, `pytest`, `mypy`, `pyright`, `ruff`, `eslint`, or `tsc` builds with minimal diff blast radius.
- Eliminating root causes rather than suppressing warnings (`# noqa`, `@SuppressWarnings`, `@ts-ignore` are forbidden unless explicitly justified and approved by the user).

## Step-by-Step Workflow

### 1. Normalize Diagnostics into Root-Cause Clusters

Run `parse_ide_diagnostics.py` on any JetBrains XML inspection folder/file, SARIF file, or build/test log (or pipe command output via `-`):

```bash
python3 ./scripts/parse_ide_diagnostics.py path/to/inspections-or-build.log -o .diagnostics-bundle.md
```

Or pipe a live build/type-check run directly:

```bash
pytest -q 2>&1 | python3 ./scripts/parse_ide_diagnostics.py - -o .diagnostics-bundle.md
```

### 2. Trace Upstream Root Causes Before Editing

Read `.diagnostics-bundle.md` alongside the full affected source files:

1. **Collapse cascading errors:** A single broken signature, missing import, nullable return type, or stale fixture often triggers 10+ downstream IDE/compiler errors. Fix the root definition first.
2. **Enforce Surgical Blast-Radius Rules** (see [references/minimal-diff-blast-radius-rules.md](./references/minimal-diff-blast-radius-rules.md)):
   - Touch only the lines required to resolve the verified root cause.
   - Preserve existing public method/function names, parameter orders, return types, serialization schemas, and code style.
   - Never silence real defects with blanket `@SuppressWarnings`, `# type: ignore`, `# noqa`, or loosened compiler flags.

### 3. Verify Fix & Diff Hygiene

1. Re-run the exact failing compiler, type-checker, linter, or test command and confirm **0 errors** on all targeted diagnostics.
2. Inspect `git diff` to confirm zero unrelated formatting churn, zero leftover debug prints, and clean backward compatibility.
3. Add or update a targeted regression test covering the exact input or type boundary that triggered the failure.
