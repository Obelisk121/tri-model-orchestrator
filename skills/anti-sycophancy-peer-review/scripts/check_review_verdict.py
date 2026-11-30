#!/usr/bin/env python3
"""Deterministic Contradiction Guard & Anti-Sycophancy Review Validator.

Verifies that a code/architecture review report:
1. Contains a structured Topic-by-Topic Verification Matrix with status tags
   ([VERIFIED], [DISPUTED], [MISSING], [UNPROVEN]).
2. Avoids banned sycophantic rubber-stamp openings.
3. Ends with an explicit `VERDICT: APPROVE` or `VERDICT: REVISE`.
4. Never issues `VERDICT: APPROVE` while flagging `[CRITICAL]`, `[MAJOR]`, or `[DISPUTED]`.
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import sys
from typing import List, Optional, Sequence

VERDICT_RE = re.compile(r"(?im)^\s*VERDICT\s*:\s*(APPROVE|REVISE)\b")
MATRIX_STATUS_RE = re.compile(r"\[(VERIFIED|DISPUTED|MISSING|UNPROVEN)\]")
BLOCKING_TAG_RE = re.compile(r"\[(CRITICAL|MAJOR|DISPUTED)\]")
SYCOPHANCY_RE = re.compile(
    r"(?i)\b(great job|looks great overall|fantastic work|awesome implementation|spot on|100% agree)\b"
)


def validate_review(text: str, require_traces: bool = False) -> dict:
    errors: List[str] = []
    warnings: List[str] = []

    statuses = MATRIX_STATUS_RE.findall(text or "")
    blocking = BLOCKING_TAG_RE.findall(text or "")
    verdicts = VERDICT_RE.findall(text or "")
    verdict = verdicts[-1].upper() if verdicts else ""

    if not statuses:
        errors.append(
            "Missing Topic-by-Topic Verification Matrix status tags "
            "([VERIFIED], [DISPUTED], [MISSING], or [UNPROVEN])."
        )

    if "|" not in (text or ""):
        errors.append("Missing Markdown verification table ('| Topic | Status | Evidence |').")

    first_para = (text or "").strip()[:300]
    syco_match = SYCOPHANCY_RE.search(first_para)
    if syco_match:
        warnings.append(f"Detected rubber-stamp filler phrase near opening: '{syco_match.group(0)}'.")

    if require_traces and "trace" not in (text or "").lower() and "scenario" not in (text or "").lower():
        errors.append("Missing Devil's Advocate step-by-step adversarial scenario/trace section.")

    if not verdict:
        errors.append("Missing final standalone verdict line ('VERDICT: APPROVE' or 'VERDICT: REVISE').")
    elif verdict == "APPROVE" and blocking:
        unique_blocking = sorted(set(blocking))
        errors.append(
            f"Contradiction Guard tripped: Review states VERDICT: APPROVE while flagging "
            f"unresolved {', '.join('[' + b + ']' for b in unique_blocking)} findings."
        )

    return {
        "valid": len(errors) == 0,
        "verdict": verdict or "MISSING",
        "matrix_topic_count": len(statuses),
        "blocking_tag_count": len(blocking),
        "errors": errors,
        "warnings": warnings,
    }


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Validate an anti-sycophancy review report.")
    parser.add_argument("report", nargs="?", default="-", help="Path to review Markdown file, or '-' for stdin.")
    parser.add_argument("--require-traces", action="store_true", help="Require explicit Devil's Advocate traces.")
    parser.add_argument("--json", action="store_true", help="Emit validation result as JSON.")
    args = parser.parse_args(argv)

    if args.report == "-":
        content = sys.stdin.read()
    else:
        path = Path(args.report)
        if not path.is_file():
            print(f"ERROR: Review file not found: {path}", file=sys.stderr)
            return 2
        content = path.read_text(encoding="utf-8", errors="replace")

    result = validate_review(content, require_traces=args.require_traces)
    if args.json:
        print(json.dumps(result, indent=2))
    else:
        status_str = "PASS" if result["valid"] else "FAIL"
        print(
            f"[{status_str}] Verdict={result['verdict']} | "
            f"MatrixTopics={result['matrix_topic_count']} | "
            f"BlockingTags={result['blocking_tag_count']}"
        )
        for w in result["warnings"]:
            print(f"  WARN: {w}")
        for e in result["errors"]:
            print(f"  ERROR: {e}", file=sys.stderr)

    return 0 if result["valid"] else 2


if __name__ == "__main__":
    raise SystemExit(main())
