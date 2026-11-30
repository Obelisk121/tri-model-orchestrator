#!/usr/bin/env python3
"""Audit unit & regression test files for AI testing anti-patterns.

Flags:
- Test functions/methods with zero real assertions (`NO_ASSERTION`)
- Tautological assertions (`assert True`, `assertEqual(True, True)`, `expect(true).toBe(true)`)
- Mock-echo tautologies where mocks are configured and only `.assert_called*` is checked without state/output assertions (`MOCK_ONLY_CHECK`)
- Swallowed exceptions inside tests (`except Exception: pass`)
- Flaky hardcoded sleeps (`time.sleep(...)`, `Thread.sleep(...)`)
"""

from __future__ import annotations

import argparse
import ast
import json
from pathlib import Path
import re
import sys
from typing import Dict, List, Optional, Sequence

TEST_FILE_RE = re.compile(r"(^test_.*|_test\.py$|.*Test\.java$|.*Test\.kt$|.*\.(?:test|spec)\.[jt]sx?$)")
JS_JAVA_TEST_BLOCK_RE = re.compile(r"(?:\b(?:it|test)\s*\(\s*[\"']([^\"']+)[\"']|@Test[\s\S]{0,160}?\bvoid\s+(\w+)\s*\()")
JS_JAVA_ASSERT_RE = re.compile(r"\b(expect\s*\(|assert\w*\s*\(|should\.|verify\s*\()")
TRIVIAL_ASSERT_RE = re.compile(
    r"(\bassert\s+True\b|assertTrue\s*\(\s*true\s*\)|expect\s*\(\s*true\s*\)\.toBe\s*\(\s*true\s*\)|assertEquals\s*\(\s*1\s*,\s*1\s*\))"
)
SLEEP_RE = re.compile(r"\b(time\.sleep|Thread\.sleep|asyncio\.sleep)\s*\(\s*([0-9.]+)")


def audit_python_ast(path: Path, rel: str, source: str) -> List[Dict[str, object]]:
    findings: List[Dict[str, object]] = []
    try:
        tree = ast.parse(source, filename=rel)
    except SyntaxError as exc:
        return [{"file": rel, "line": exc.lineno or 1, "code": "SYNTAX_ERROR", "message": f"Syntax error: {exc.msg}"}]

    for node in ast.walk(tree):
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)) and node.name.startswith("test"):
            has_value_assert = False
            has_mock_assert = False
            for sub in ast.walk(node):
                if isinstance(sub, ast.Assert):
                    if isinstance(sub.test, ast.Constant) and sub.test.value is True:
                        findings.append(
                            {
                                "file": rel,
                                "line": sub.lineno,
                                "code": "TRIVIAL_ASSERT",
                                "message": f"`{node.name}` contains tautological `assert True`.",
                            }
                        )
                    else:
                        has_value_assert = True
                elif isinstance(sub, ast.Call):
                    func_name = ""
                    if isinstance(sub.func, ast.Attribute):
                        func_name = sub.func.attr
                    elif isinstance(sub.func, ast.Name):
                        func_name = sub.func.id

                    if func_name.startswith("assert") and "called" not in func_name:
                        has_value_assert = True
                    elif func_name in ("raises", "warns", "fail"):
                        has_value_assert = True
                    elif "assert_called" in func_name or func_name == "assert_any_call":
                        has_mock_assert = True
                elif isinstance(sub, ast.ExceptHandler):
                    if len(sub.body) == 1 and isinstance(sub.body[0], ast.Pass):
                        findings.append(
                            {
                                "file": rel,
                                "line": sub.lineno,
                                "code": "SWALLOWED_EXCEPTION",
                                "message": f"`{node.name}` swallows exceptions with `except ...: pass`; use `pytest.raises(...)`.",
                            }
                        )

            if not has_value_assert and not has_mock_assert:
                findings.append(
                    {
                        "file": rel,
                        "line": node.lineno,
                        "code": "NO_ASSERTION",
                        "message": f"`{node.name}` has no observable value or exception assertion.",
                    }
                )
            elif has_mock_assert and not has_value_assert:
                findings.append(
                    {
                        "file": rel,
                        "line": node.lineno,
                        "code": "MOCK_ONLY_CHECK",
                        "message": f"`{node.name}` only checks mock `.assert_called*` without asserting return value or state.",
                    }
                )
    return findings


def audit_generic_test_file(rel: str, source: str) -> List[Dict[str, object]]:
    findings: List[Dict[str, object]] = []
    lines = source.splitlines()
    for idx, line in enumerate(lines, start=1):
        if TRIVIAL_ASSERT_RE.search(line):
            findings.append(
                {
                    "file": rel,
                    "line": idx,
                    "code": "TRIVIAL_ASSERT",
                    "message": "Tautological constant assertion detected.",
                }
            )
    if JS_JAVA_TEST_BLOCK_RE.search(source) and not JS_JAVA_ASSERT_RE.search(source):
        findings.append(
            {
                "file": rel,
                "line": 1,
                "code": "NO_ASSERTION",
                "message": "Test cases detected without recognizable assertion calls.",
            }
        )
    return findings


def scan_sleep_calls(rel: str, source: str) -> List[Dict[str, object]]:
    out: List[Dict[str, object]] = []
    for idx, line in enumerate(source.splitlines(), start=1):
        m = SLEEP_RE.search(line)
        if m:
            try:
                dur = float(m.group(2))
            except ValueError:
                dur = 1.0
            if dur >= 0.25:
                out.append(
                    {
                        "file": rel,
                        "line": idx,
                        "code": "HARDCODED_SLEEP",
                        "message": f"Hardcoded sleep ({m.group(0)}...) can make tests slow/flaky; prefer deterministic events or fake clocks.",
                    }
                )
    return out


def discover_test_files(paths: Sequence[str], root: Path) -> List[Path]:
    found: List[Path] = []
    for raw in paths:
        cand = Path(raw)
        p = cand.resolve() if cand.is_absolute() else (root / cand).resolve()
        if p.is_file():
            found.append(p)
        elif p.is_dir():
            for child in sorted(p.rglob("*")):
                if child.is_file() and TEST_FILE_RE.search(child.name):
                    found.append(child)
    return list(dict.fromkeys(found))


def display_rel_path(path: Path, root: Path) -> str:
    try:
        return path.relative_to(root).as_posix()
    except ValueError:
        return path.name


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Verify generated unit/regression tests against weak-test anti-patterns.")
    parser.add_argument("paths", nargs="+", help="Test files or directories to audit.")
    parser.add_argument("--json", action="store_true", help="Emit JSON output.")
    args = parser.parse_args(argv)

    root = Path.cwd().resolve()
    files = discover_test_files(args.paths, root)
    if not files:
        print("ERROR: No test files matched.", file=sys.stderr)
        return 2

    findings: List[Dict[str, object]] = []
    for f in files:
        rel = display_rel_path(f, root)
        src = f.read_text(encoding="utf-8", errors="replace")
        if f.suffix == ".py":
            findings.extend(audit_python_ast(f, rel, src))
        else:
            findings.extend(audit_generic_test_file(rel, src))
        findings.extend(scan_sleep_calls(rel, src))

    hard_codes = {"SYNTAX_ERROR", "NO_ASSERTION", "TRIVIAL_ASSERT", "SWALLOWED_EXCEPTION"}
    hard_errors = [x for x in findings if x["code"] in hard_codes]

    if args.json:
        print(
            json.dumps(
                {
                    "passed": len(hard_errors) == 0,
                    "files_checked": len(files),
                    "finding_count": len(findings),
                    "findings": findings,
                },
                indent=2,
            )
        )
    else:
        status = "PASS" if not hard_errors else "FAIL"
        print(f"[{status}] Checked {len(files)} test file(s) — {len(findings)} finding(s) ({len(hard_errors)} blocking).")
        for item in findings:
            lvl = "ERROR" if item["code"] in hard_codes else "WARN"
            print(f"  [{lvl}] {item['file']}:{item['line']} ({item['code']}): {item['message']}")

    return 0 if not hard_errors else 2


if __name__ == "__main__":
    raise SystemExit(main())
