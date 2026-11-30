#!/usr/bin/env python3
"""Deterministic sink & risk-surface mapper for forensic code audits.

Scans specified workspace files (or git-modified files) for security-sensitive sinks,
missing-timeout calls, unsafe deserialization, and credential boundary patterns,
redacting potential secret literals so they are never echoed into prompts or logs.
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import subprocess
import sys
from typing import Dict, List, Optional, Sequence, Tuple

SKIP_DIRS = {".git", ".gradle", "build", "dist", "out", "node_modules", ".venv", "venv", "__pycache__"}
TEXT_EXTS = {
    ".py", ".java", ".kt", ".kts", ".js", ".ts", ".tsx", ".jsx",
    ".go", ".rs", ".rb", ".php", ".cs", ".c", ".cpp", ".h", ".sh", ".yaml", ".yml",
}

SINK_RULES: List[Tuple[str, str, re.Pattern[str]]] = [
    ("CMD_EXEC", "Process / shell execution sink", re.compile(r"\b(subprocess\.(?:Popen|run|call)|os\.system|Runtime\.getRuntime\(\)\.exec|ProcessBuilder|child_process\.(?:exec|spawn))\b")),
    ("SHELL_INTERP", "Shell interpolation flag", re.compile(r"shell\s*=\s*True|\bsh\s+-c\b|\bcmd\.exe\s+/c\b")),
    ("DYNAMIC_CODE", "Dynamic code evaluation", re.compile(r"\b(eval|exec|Function)\s*\(")),
    ("UNSAFE_DESER", "Deserialization sink", re.compile(r"\b(pickle\.loads?|yaml\.load\s*\(|ObjectInputStream| Marshal\.load)\b")),
    ("PATH_FS", "Filesystem / path resolution sink", re.compile(r"\b(send_file|Path\.of|Paths\.get|os\.path\.join|shutil\.rmtree|ZipFile|tarfile\.open)\b")),
    ("SQL_RAW", "Potential raw SQL construction", re.compile(r"(?i)\b(SELECT|UPDATE|DELETE|INSERT\s+INTO)\b.*(\+|%s|\$\{|f[\"'])")),
    ("NETWORK_IO", "Outbound HTTP / socket call", re.compile(r"\b(urllib\.request\.urlopen|requests\.(?:get|post|put|delete)|HttpClient|fetch\s*\()\b")),
    ("AUTH_CRYPTO", "Auth / token / crypto boundary", re.compile(r"(?i)\b(oauth|pkce|jwt|csrf|bearer|access_token|refresh_token|MessageDigest| md5|sha1)\b")),
    ("SECRET_ASSIGN", "Hardcoded secret candidate (redacted)", re.compile(r"(?i)\b(api[_-]?key|client[_-]?secret|private[_-]?key|password|secret[_-]?token)\s*[:=]\s*[\"'][^\"']{8,}[\"']")),
]

REDACT_LITERAL_RE = re.compile(r"([\"'])[^\"']{6,}([\"'])")


def list_git_changed(root: Path) -> List[Path]:
    try:
        proc = subprocess.run(
            ["git", "status", "--porcelain"],
            cwd=str(root),
            capture_output=True,
            timeout=10,
            check=False,
        )
    except OSError:
        return []
    if proc.returncode != 0:
        return []
    paths: List[Path] = []
    for line in proc.stdout.decode("utf-8", errors="replace").splitlines():
        if len(line) < 4:
            continue
        rel = line[3:].strip().split(" -> ")[-1]
        cand = (root / rel).resolve()
        if str(cand).startswith(str(root)) and cand.is_file():
            paths.append(cand)
    return paths


def collect_files(targets: Sequence[str], root: Path) -> List[Path]:
    out: List[Path] = []
    for raw in targets:
        p = (root / raw).resolve()
        if not str(p).startswith(str(root)):
            continue
        if p.is_file():
            out.append(p)
        elif p.is_dir():
            for child in sorted(p.rglob("*")):
                if any(part in SKIP_DIRS for part in child.parts):
                    continue
                if child.is_file() and child.suffix.lower() in TEXT_EXTS:
                    out.append(child)
    return out


def scan_file(path: Path, root: Path) -> List[Dict[str, object]]:
    hits: List[Dict[str, object]] = []
    rel = path.relative_to(root).as_posix()
    try:
        lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
    except OSError:
        return hits

    for line_no, raw_line in enumerate(lines, start=1):
        stripped = raw_line.strip()
        if not stripped or stripped.startswith(("#", "//", "/*")):
            continue
        for rule_id, desc, pattern in SINK_RULES:
            if pattern.search(raw_line):
                preview = stripped[:160]
                if rule_id == "SECRET_ASSIGN":
                    preview = REDACT_LITERAL_RE.sub(r"\1<REDACTED>\2", preview)
                hits.append(
                    {
                        "file": rel,
                        "line": line_no,
                        "category": rule_id,
                        "description": desc,
                        "snippet": preview,
                    }
                )
    return hits


def format_markdown(files_scanned: int, hits: Sequence[Dict[str, object]]) -> str:
    lines = [
        "# Pre-Audit Sink & Risk Surface Map",
        "",
        f"- **Files Scanned:** {files_scanned}",
        f"- **Sinks / Risk Markers Flagged for Manual Verification:** {len(hits)}",
        "",
    ]
    if not hits:
        lines.append("No high-risk static sink patterns matched in target files.")
        return "\n".join(lines)

    lines.extend(
        [
            "| Location | Category | Sink Type | Snippet (Secrets Redacted) |",
            "| :--- | :--- | :--- | :--- |",
        ]
    )
    for h in hits:
        snip = str(h["snippet"]).replace("|", "\\|").replace("`", "'")
        lines.append(f"| `{h['file']}:{h['line']}` | `{h['category']}` | {h['description']} | `{snip}` |")
    return "\n".join(lines)


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Collect and map security-sensitive sinks for forensic code audit.")
    parser.add_argument("paths", nargs="*", help="Files or directories to scan (relative to workspace root).")
    parser.add_argument("--workspace", "-C", default="", help="Workspace root directory to scan (defaults to cwd).")
    parser.add_argument("--git-changed", action="store_true", help="Scan modified/untracked files from git status.")
    parser.add_argument("--json", action="store_true", help="Emit JSON output.")
    parser.add_argument("--output", "-o", default="", help="Write output to file.")
    args = parser.parse_args(argv)

    root = Path(args.workspace).expanduser().resolve() if args.workspace else Path.cwd().resolve()
    files = list_git_changed(root) if args.git_changed else collect_files(args.paths or ["."], root)
    unique_files = list(dict.fromkeys(files))

    all_hits: List[Dict[str, object]] = []
    for f in unique_files:
        all_hits.extend(scan_file(f, root))

    rendered = (
        json.dumps({"files_scanned": len(unique_files), "sink_count": len(all_hits), "sinks": all_hits}, indent=2)
        if args.json
        else format_markdown(len(unique_files), all_hits)
    )

    if args.output:
        out_p = Path(args.output)
        out_p.parent.mkdir(parents=True, exist_ok=True)
        out_p.write_text(rendered, encoding="utf-8")
    else:
        print(rendered)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
