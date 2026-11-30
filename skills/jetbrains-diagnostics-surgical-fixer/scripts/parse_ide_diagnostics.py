#!/usr/bin/env python3
"""Parse JetBrains Inspection XML, SARIF, and compiler/linter/test logs into file-grouped bundles.

Supports:
- JetBrains IDE exported inspections XML (`<problems><problem>...</problem></problems>`)
- SARIF 2.1.0 JSON reports (JetBrains Qodana, GitHub Code Scanning, ESLint, etc.)
- Plaintext compiler/typechecker/test output (`javac`, `kotlinc`, `gradle`, `mypy`, `ruff`, `pytest`, `tsc`)
"""

from __future__ import annotations

import argparse
from collections import defaultdict
import json
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET
from typing import Dict, List, Optional, Sequence

JETBRAINS_PROJECT_PREFIX = re.compile(r"^file://\$PROJECT_DIR\$/")
COLON_DIAG_RE = re.compile(
    r"^(?P<file>[A-Za-z0-9_./\\-]+?\.[A-Za-z0-9_]+):(?P<line>\d+)(?::(?P<col>\d+))?:\s*(?P<sev>error|warning|note|[A-Z]+\d+)?\s*:?\s*(?P<msg>.+)$",
    re.IGNORECASE,
)
PY_TRACE_RE = re.compile(r'File "(?P<file>[^"]+)", line (?P<line>\d+), in (?P<func>\S+)')


def clean_path(raw: str) -> str:
    cleaned = JETBRAINS_PROJECT_PREFIX.sub("", (raw or "").strip())
    cleaned = cleaned.removeprefix("file://")
    return cleaned.lstrip("./") or raw


def parse_jetbrains_xml_file(xml_path: Path) -> List[Dict[str, object]]:
    items: List[Dict[str, object]] = []
    try:
        tree = ET.parse(xml_path)
    except ET.ParseError:
        return items
    root = tree.getroot()
    for prob in root.findall(".//problem"):
        file_raw = prob.findtext("file") or ""
        line_raw = prob.findtext("line") or "1"
        prob_class = prob.find("problem_class")
        severity = (prob_class.attrib.get("severity") if prob_class is not None else None) or "WARNING"
        rule = (prob_class.text.strip() if prob_class is not None and prob_class.text else xml_path.stem)
        desc = (prob.findtext("description") or "").strip()
        items.append(
            {
                "file": clean_path(file_raw),
                "line": int(line_raw) if line_raw.isdigit() else 1,
                "severity": severity.upper(),
                "rule": rule,
                "message": desc or rule,
            }
        )
    return items


def parse_sarif_json(data: dict) -> List[Dict[str, object]]:
    items: List[Dict[str, object]] = []
    for run in data.get("runs", []):
        for res in run.get("results", []):
            rule_id = res.get("ruleId", "SARIF")
            level = str(res.get("level", "warning")).upper()
            msg = res.get("message", {}).get("text", "").strip()
            locs = res.get("locations", [])
            file_uri = "unknown"
            line_no = 1
            if locs:
                phys = locs[0].get("physicalLocation", {})
                file_uri = clean_path(phys.get("artifactLocation", {}).get("uri", "unknown"))
                line_no = int(phys.get("region", {}).get("startLine", 1))
            items.append(
                {
                    "file": file_uri,
                    "line": line_no,
                    "severity": "ERROR" if level == "ERROR" else ("WARNING" if level == "WARNING" else "INFO"),
                    "rule": rule_id,
                    "message": msg,
                }
            )
    return items


def parse_plaintext_log(text: str) -> List[Dict[str, object]]:
    items: List[Dict[str, object]] = []
    lines = (text or "").splitlines()
    for idx, raw in enumerate(lines):
        stripped = raw.strip()
        if not stripped:
            continue
        m_colon = COLON_DIAG_RE.match(stripped)
        if m_colon:
            sev_raw = (m_colon.group("sev") or "ERROR").upper()
            sev = "WARNING" if "WARN" in sev_raw else ("INFO" if sev_raw == "NOTE" else "ERROR")
            items.append(
                {
                    "file": clean_path(m_colon.group("file")),
                    "line": int(m_colon.group("line")),
                    "severity": sev,
                    "rule": sev_raw,
                    "message": m_colon.group("msg").strip(),
                }
            )
            continue

        m_tb = PY_TRACE_RE.search(stripped)
        if m_tb:
            next_line = lines[idx + 1].strip() if idx + 1 < len(lines) else ""
            items.append(
                {
                    "file": clean_path(m_tb.group("file")),
                    "line": int(m_tb.group("line")),
                    "severity": "ERROR",
                    "rule": f"traceback:{m_tb.group('func')}",
                    "message": next_line or f"Exception trace in {m_tb.group('func')}",
                }
            )
    return items


def load_diagnostics(target: str) -> List[Dict[str, object]]:
    if target == "-":
        raw = sys.stdin.read()
        stripped = raw.lstrip()
        if stripped.startswith("{"):
            try:
                return parse_sarif_json(json.loads(raw))
            except json.JSONDecodeError:
                pass
        return parse_plaintext_log(raw)

    p = Path(target)
    if p.is_dir():
        out: List[Dict[str, object]] = []
        for xml_f in sorted(p.glob("*.xml")):
            if xml_f.name == ".descriptions.xml":
                continue
            out.extend(parse_jetbrains_xml_file(xml_f))
        return out

    if not p.is_file():
        raise FileNotFoundError(f"Diagnostic source not found: {target}")

    if p.suffix.lower() == ".xml":
        return parse_jetbrains_xml_file(p)

    text = p.read_text(encoding="utf-8", errors="replace")
    if p.suffix.lower() in (".sarif", ".json") or text.lstrip().startswith("{"):
        try:
            obj = json.loads(text)
            if "runs" in obj:
                return parse_sarif_json(obj)
        except json.JSONDecodeError:
            pass
    return parse_plaintext_log(text)


def render_markdown(items: Sequence[Dict[str, object]]) -> str:
    grouped: Dict[str, List[Dict[str, object]]] = defaultdict(list)
    for item in items:
        grouped[str(item["file"])].append(item)

    lines = [
        "# Normalized IDE & Build Diagnostics Bundle",
        "",
        f"- **Total Diagnostics Parsed:** {len(items)}",
        f"- **Affected Files:** {len(grouped)}",
        "",
    ]
    if not items:
        lines.append("Zero structured diagnostics detected in input.")
        return "\n".join(lines)

    sev_rank = {"ERROR": 0, "CRITICAL": 0, "WARNING": 1, "WEAK WARNING": 2, "INFO": 3}
    for file_path in sorted(grouped.keys()):
        file_items = sorted(
            grouped[file_path],
            key=lambda d: (sev_rank.get(str(d["severity"]).upper(), 2), int(d["line"])),
        )
        lines.append(f"## `{file_path}` ({len(file_items)} issue(s))")
        lines.append("")
        lines.append("| Line | Severity | Rule / Source | Diagnostic Message |")
        lines.append("| :--- | :--- | :--- | :--- |")
        seen = set()
        for it in file_items:
            dedup_key = (it["line"], it["severity"], it["message"])
            if dedup_key in seen:
                continue
            seen.add(dedup_key)
            msg = str(it["message"]).replace("|", "\\|").replace("\n", " ")
            lines.append(f"| `{it['line']}` | **{it['severity']}** | `{it['rule']}` | {msg} |")
        lines.append("")
    return "\n".join(lines)


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Normalize JetBrains IDE XML/SARIF/build logs into file clusters.")
    parser.add_argument("source", help="Path to JetBrains XML file/dir, SARIF file, build log, or '-' for stdin.")
    parser.add_argument("--json", action="store_true", help="Output structured JSON.")
    parser.add_argument("--output", "-o", default="", help="Write normalized report to file.")
    args = parser.parse_args(argv)

    try:
        items = load_diagnostics(args.source)
    except OSError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2

    out_text = json.dumps({"total": len(items), "diagnostics": items}, indent=2) if args.json else render_markdown(items)
    if args.output:
        out_p = Path(args.output)
        out_p.parent.mkdir(parents=True, exist_ok=True)
        out_p.write_text(out_text, encoding="utf-8")
    else:
        print(out_text)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
