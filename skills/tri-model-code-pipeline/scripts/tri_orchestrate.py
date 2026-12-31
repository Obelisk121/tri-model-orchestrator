#!/usr/bin/env python3
"""Portable zero-dependency multi-model orchestrator for Claude, ChatGPT, and Gemini.

Executes Pipeline, Iterative Dual-Review Loop, Parallel Council, Deep Audit, and
Side-by-Side Compare workflows across signed-in local CLIs (`claude`, `codex`, `agy`)
or official HTTPS REST APIs (`ANTHROPIC_API_KEY`, `OPENAI_API_KEY`, `GEMINI_API_KEY`).
"""

from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.request
from typing import Callable, Dict, List, Optional, Sequence, Tuple

VERDICT_RE = re.compile(r"(?im)^\s*(?:\*\*)?VERDICT(?:\*\*)?\s*:\s*`?(APPROVE|REVISE)`?\b")
UNRESOLVED_DEFECT_RE = re.compile(r"\[(CRITICAL|MAJOR|DISPUTED)\]")
NEGATED_DEFECT_RE = re.compile(
    r"(?i)\b(?:no|zero|0|without(?:\s+any)?|none\s+of(?:\s+the)?|free\s+of|resolved\s+all|fixed\s+all)"
    r"(?:\s+(?:remaining|unresolved|open|new|further))?"
    r"(?:\s+\[(?:CRITICAL|MAJOR|MINOR|SUGGESTION|DISPUTED)\](?:\s*(?:,|/|or|and)\s*\[(?:CRITICAL|MAJOR|MINOR|SUGGESTION|DISPUTED)\])*)"
)
JSON_VERDICT_BLOCK_RE = re.compile(r"(?is)```(?:json)?\s*(\{[\s\S]*?\"verdict\"[\s\S]*?\})\s*```")
ANY_FENCE_RE = re.compile(r"(?s)```.*?```")
TABLE_DISPUTED_RE = re.compile(r"(?m)\|\s*\[DISPUTED\]\s*\|")
ANSI_RE = re.compile(r"\x1b\[[;?\d]*[ -/]*[@-~]|\x1b\](?:[^\x07\x1b]|\x1b[^\\])*(?:\x07|\x1b\\)")
MAX_SAFE_AGY_CLI_ARG_CHARS = 24_000
FILE_BLOCK_RE = re.compile(
    r"###\s+FILE:\s*([^\r\n`]+?)\s*\r?\n```[a-zA-Z0-9_+-]*\r?\n(.*?)```",
    re.DOTALL,
)

CODE_OUTPUT_PROTOCOL = """When writing or updating code, output complete, ready-to-apply files using this exact Markdown format:
### FILE: relative/path/to/file.ext
```language
# complete file content here
```
Do NOT modify, overwrite, or delete files on disk directly — inspect authorized directories read-only and emit proposed changes in Markdown.
Avoid placeholder comments like '# ... rest of code ...' — always write complete, working code."""

CLAUDE_READONLY_TOOLS = "Read(*),Glob,Grep,Bash(ls *),Bash(find *),Bash(git status *),Bash(git diff *),Bash(git log *)"
CLAUDE_DISALLOWED_TOOLS = (
    "Write,Edit,NotebookEdit,"
    "Read(./.env),Read(./.env.*),Read(**/.env),Read(**/.env.*),"
    "Read(**/*.pem),Read(**/*.key),Read(**/*id_rsa*),Read(**/*id_ed25519*)"
)
CLAUDE_SANDBOX_SETTINGS_JSON = (
    '{"permissions":{"blockReadsOutsideWorkingDirectories":true,'
    '"deny":["Read(./.env)","Read(./.env.*)","Read(**/.env)","Read(**/.env.*)",'
    '"Read(**/*.pem)","Read(**/*.key)","Read(**/*id_rsa*)","Read(**/*id_ed25519*)"]}}'
)
SNAPSHOT_SKIP_DIRS = {
    ".git", ".hg", ".svn", ".idea", ".vscode", ".gradle", "node_modules",
    ".agents", ".claude", ".codex", ".cursor", ".gemini",
    ".venv", "venv", "env", "__pycache__", ".mypy_cache", ".pytest_cache",
    ".ruff_cache", "build", "dist", "out", "target", "coverage", "vendor",
}
SNAPSHOT_BINARY_EXTS = {
    ".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico", ".pdf", ".zip", ".tar",
    ".gz", ".jar", ".whl", ".so", ".dylib", ".dll", ".exe", ".class", ".pyc",
    ".wasm", ".sqlite", ".db",
}


@dataclass(frozen=True)
class SkillPreset:
    name: str
    no_blind_agreement: bool = True
    topic_by_topic_audit: bool = True
    detail_precision: bool = True
    blind_labels: bool = True
    devils_advocate: bool = False
    surgical_minimal_diff: bool = False
    security_threat_guard: bool = False
    regression_test_proof: bool = False


PRESETS: Dict[str, SkillPreset] = {
    "independent": SkillPreset("independent"),
    "adversarial": SkillPreset("adversarial", devils_advocate=True),
    "hardened": SkillPreset(
        "hardened",
        devils_advocate=True,
        surgical_minimal_diff=True,
        security_threat_guard=True,
        regression_test_proof=True,
    ),
    "balanced": SkillPreset(
        "balanced",
        no_blind_agreement=False,
        topic_by_topic_audit=False,
        detail_precision=True,
        blind_labels=False,
    ),
}


@dataclass
class ProviderHandle:
    provider: str  # claude | chatgpt | gemini
    display_name: str
    transport: str  # cli | api
    model: str
    executable: str = ""
    api_key_env: str = ""
    working_dir: str = ""
    authorized_dirs: Tuple[str, ...] = ()


@dataclass
class StageOutput:
    stage_id: str
    stage_name: str
    provider: str
    model: str
    success: bool
    content: str
    latency_ms: int
    verdict: str = ""
    error: str = ""


def strip_ansi(text: str) -> str:
    return ANSI_RE.sub("", text or "")


def candidate_search_dirs() -> List[str]:
    home = Path.home()
    dirs = [
        p for p in os.environ.get("PATH", "").split(os.pathsep) if p.strip()
    ]
    extras = [
        str(home / ".local" / "bin"),
        str(home / ".npm-global" / "bin"),
        "/opt/homebrew/bin",
        "/usr/local/bin",
        "/Applications/Antigravity.app/Contents/Resources/app/bin",
    ]
    for extra in extras:
        if extra not in dirs and os.path.isdir(extra):
            dirs.append(extra)
    return dirs


def find_cli(binary: str) -> Optional[str]:
    path_str = os.pathsep.join(candidate_search_dirs())
    return shutil.which(binary, path=path_str)


class _NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):  # noqa: ANN001
        raise urllib.error.HTTPError(
            req.full_url, code, f"Refusing HTTP redirect ({code}) to protect API credentials", headers, fp
        )


_NO_REDIRECT_OPENER = urllib.request.build_opener(_NoRedirectHandler())


def get_https_json(url: str, headers: Dict[str, str], timeout_s: int = 3) -> Tuple[int, str]:
    if not url.startswith("https://"):
        raise ValueError(f"Refusing non-HTTPS endpoint: {url}")
    req_headers = {"Accept": "application/json"}
    req_headers.update(headers)
    req = urllib.request.Request(url, headers=req_headers, method="GET")
    try:
        with _NO_REDIRECT_OPENER.open(req, timeout=timeout_s) as resp:
            return resp.status, resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as exc:
        err_body = exc.read().decode("utf-8", errors="replace") if exc.fp else str(exc)
        return exc.code, err_body


def discover_live_api_model(provider: str, api_key: str) -> str:
    fallbacks = {
        "claude": "claude-sonnet-5-6",
        "chatgpt": "gpt-6.2-sol",
        "gemini": "gemini-3.5-pro",
    }
    fallback = fallbacks[provider]
    if not api_key or os.environ.get("TRIMODEL_SKIP_LIVE_DISCOVERY", "").strip() == "1":
        return fallback
    try:
        if provider == "claude":
            code, raw = get_https_json(
                "https://api.anthropic.com/v1/models",
                {"x-api-key": api_key, "anthropic-version": "2026-10-21"},
                timeout_s=3,
            )
            if 200 <= code < 300:
                ids = [str(m.get("id") or "") for m in (json.loads(raw).get("data") or []) if isinstance(m, dict)]
                for pref in ("claude-sonnet-5-6", "claude-sonnet-5", "claude-opus-5", "claude-sonnet-4-6", "claude-sonnet"):
                    match = next((m for m in ids if m.startswith(pref)), "")
                    if match:
                        return match
        elif provider == "chatgpt":
            code, raw = get_https_json(
                "https://api.openai.com/v1/models",
                {"Authorization": f"Bearer {api_key}"},
                timeout_s=3,
            )
            if 200 <= code < 300:
                ids = sorted(
                    (str(m.get("id") or "") for m in (json.loads(raw).get("data") or []) if isinstance(m, dict)),
                    reverse=True,
                )
                for pref in ("gpt-6.3", "gpt-6.2-sol", "gpt-6.2", "gpt-6", "gpt-5.4", "gpt-5.3", "o4", "o3"):
                    match = next(
                        (
                            m for m in ids
                            if m.startswith(pref)
                            and not any(x in m for x in ("audio", "realtime", "transcribe", "tts", "image", "embed"))
                        ),
                        "",
                    )
                    if match:
                        return match
        elif provider == "gemini":
            code, raw = get_https_json(
                "https://generativelanguage.googleapis.com/v1beta/models",
                {"x-goog-api-key": api_key},
                timeout_s=3,
            )
            if 200 <= code < 300:
                models = json.loads(raw).get("models") or []
                ids = [
                    str(m.get("name") or "").removeprefix("models/")
                    for m in models
                    if isinstance(m, dict)
                    and "generateContent" in (m.get("supportedGenerationMethods") or [])
                ]
                for pref in ("gemini-3.5-pro", "gemini-3.1-pro", "gemini-3-pro", "gemini-2.5-pro", "gemini-3.5-flash"):
                    match = next(
                        (m for m in ids if m.startswith(pref) and "image" not in m and "tts" not in m),
                        "",
                    )
                    if match:
                        return match
    except Exception:  # noqa: BLE001
        pass
    return fallback


def detect_providers(preferred_models: Dict[str, str]) -> Dict[str, ProviderHandle]:
    found: Dict[str, ProviderHandle] = {}

    # 1. Claude (CLI `claude` or ANTHROPIC_API_KEY)
    claude_model = preferred_models.get("claude", "").strip()
    anthropic_key = os.environ.get("ANTHROPIC_API_KEY", "").strip()
    if anthropic_key:
        found["claude"] = ProviderHandle(
            provider="claude",
            display_name="Anthropic Claude",
            transport="api",
            model=claude_model or os.environ.get("CLAUDE_MODEL", "").strip() or discover_live_api_model("claude", anthropic_key),
            api_key_env="ANTHROPIC_API_KEY",
        )
    else:
        claude_bin = find_cli("claude")
        if claude_bin:
            found["claude"] = ProviderHandle(
                provider="claude",
                display_name="Anthropic Claude",
                transport="cli",
                model=claude_model or "cli:claude",
                executable=claude_bin,
            )

    # 2. ChatGPT / OpenAI (CLI `codex` or OPENAI_API_KEY)
    gpt_model = preferred_models.get("chatgpt", "").strip()
    openai_key = os.environ.get("OPENAI_API_KEY", "").strip()
    if openai_key:
        found["chatgpt"] = ProviderHandle(
            provider="chatgpt",
            display_name="OpenAI ChatGPT",
            transport="api",
            model=gpt_model or os.environ.get("OPENAI_MODEL", "").strip() or discover_live_api_model("chatgpt", openai_key),
            api_key_env="OPENAI_API_KEY",
        )
    else:
        codex_bin = find_cli("codex")
        if codex_bin:
            found["chatgpt"] = ProviderHandle(
                provider="chatgpt",
                display_name="OpenAI ChatGPT",
                transport="cli",
                model=gpt_model or "cli:codex",
                executable=codex_bin,
            )

    # 3. Google Gemini (GEMINI_API_KEY / GOOGLE_API_KEY or Antigravity `agy` CLI)
    gem_model = preferred_models.get("gemini", "").strip()
    gem_env = "GEMINI_API_KEY" if os.environ.get("GEMINI_API_KEY", "").strip() else (
        "GOOGLE_API_KEY" if os.environ.get("GOOGLE_API_KEY", "").strip() else ""
    )
    if gem_env:
        gem_key = os.environ.get(gem_env, "").strip()
        found["gemini"] = ProviderHandle(
            provider="gemini",
            display_name="Google Gemini",
            transport="api",
            model=gem_model or os.environ.get("GEMINI_MODEL", "").strip() or discover_live_api_model("gemini", gem_key),
            api_key_env=gem_env,
        )
    else:
        agy_bin = find_cli("agy")
        if agy_bin:
            found["gemini"] = ProviderHandle(
                provider="gemini",
                display_name="Google Gemini",
                transport="cli",
                model=gem_model or "cli:agy",
                executable=agy_bin,
            )

    return found


def build_skill_directives(preset: SkillPreset, has_peer_input: bool) -> str:
    blocks: List[str] = []
    if has_peer_input and preset.no_blind_agreement:
        blocks.append(
            "[SKILL: INDEPENDENT JUDGMENT & ANTI-SYCOPHANCY]\n"
            "- Do NOT blindly agree with, praise, or defer to any other agent's plan, code, or critique.\n"
            "- Never use rubber-stamp filler ('Great plan', 'Looks solid', 'I agree') without independent proof.\n"
            "- Treat every claim, architectural decision, code block, and critique from a peer agent as an UNVERIFIED HYPOTHESIS.\n"
            "- Conversely, do NOT blindly obey an invalid critique — mark false positives [REJECTED] with concrete technical proof."
        )
    if has_peer_input and preset.topic_by_topic_audit:
        blocks.append(
            "[SKILL: TOPIC-BY-TOPIC PEER ANALYSIS]\n"
            "- Decompose EVERY distinct topic, decision, assumption, and finding raised by prior agent(s) into a Markdown table:\n"
            "  | Topic / Peer Claim | Status | Independent Technical Analysis & Evidence |\n"
            "  | :--- | :--- | :--- |\n"
            "- Rate every row with exactly one tag: [VERIFIED], [DISPUTED], [MISSING], or [UNPROVEN]."
        )
    if preset.detail_precision:
        blocks.append(
            "[SKILL: HIGH-PRECISION DETAIL & EVIDENCE DISCIPLINE]\n"
            "- Eliminate vague advice ('handle errors properly', 'optimize performance').\n"
            "- Name exact files, symbols, parameter/return types, exception classes, boundary inputs "
            "(null/None, empty collections, 0/negative values, encoding, timeouts, races, cleanup), and complexity."
        )
    if preset.devils_advocate:
        blocks.append(
            "[SKILL: DEVIL'S ADVOCATE STRESS-TESTING]\n"
            "- Actively try to falsify and break the design/code before accepting it.\n"
            "- Construct at least 2 concrete adversarial inputs, boundary sequences, or race/failure scenarios and trace execution step-by-step."
        )
    if preset.surgical_minimal_diff:
        blocks.append(
            "[SKILL: SURGICAL BLAST-RADIUS & COMPATIBILITY DISCIPLINE]\n"
            "- Keep changes minimal and targeted; preserve existing public signatures, configuration defaults, and untouched formatting.\n"
            "- Do NOT add unrequested dependencies or speculative abstractions."
        )
    if preset.security_threat_guard:
        blocks.append(
            "[SKILL: SECURITY & SECRET-BOUNDARY HARDENING]\n"
            "- Audit untrusted inputs, path-traversal vectors, injection sinks, deserialization, auth/CSRF checks, and timeouts.\n"
            "- Never hardcode, echo, or log API keys, tokens, or credentials."
        )
    if preset.regression_test_proof:
        blocks.append(
            "[SKILL: EXECUTABLE REGRESSION & BOUNDARY TEST PROOF]\n"
            "- Accompany code changes with deterministic regression tests covering nominal behavior, boundary/null inputs, and failure scenarios."
        )
    return "\n\n".join(blocks)


def post_https_json(url: str, headers: Dict[str, str], payload: dict, timeout_s: int) -> Tuple[int, str]:
    if not url.startswith("https://"):
        raise ValueError(f"Refusing non-HTTPS endpoint: {url}")
    body_bytes = json.dumps(payload).encode("utf-8")
    req_headers = {"Content-Type": "application/json", "Accept": "application/json"}
    req_headers.update(headers)
    req = urllib.request.Request(url, data=body_bytes, headers=req_headers, method="POST")
    try:
        with _NO_REDIRECT_OPENER.open(req, timeout=timeout_s) as resp:
            return resp.status, resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as exc:
        err_body = exc.read().decode("utf-8", errors="replace") if exc.fp else str(exc)
        return exc.code, err_body


def resolve_gemini_max_tokens(model_id: str, requested_max_tokens: int) -> int:
    lower = (model_id or "").strip().lower().removeprefix("models/")
    if "nano-banana" in lower or lower.endswith("-image") or "-image-" in lower:
        return 0
    requested = requested_max_tokens if requested_max_tokens > 0 else 8192
    is_reasoning = lower.startswith(("gemini-4", "gemini-helium", "gemini-3", "gemini-2.5")) or "thinking" in lower
    effective = max(32768, requested) if is_reasoning else requested
    model_cap = 32768 if ("gemini-4-carbon" in lower or "gemini-4-argon" in lower) else 65536
    return min(effective, model_cap)


def extract_http_error_detail(raw: str) -> str:
    if not raw or not raw.strip():
        return ""
    trimmed = raw.strip()
    try:
        parsed = json.loads(trimmed)
        if isinstance(parsed, list) and parsed and isinstance(parsed[0], dict):
            parsed = parsed[0]
        if isinstance(parsed, dict):
            err = parsed.get("error")
            if isinstance(err, dict):
                msg = str(err.get("message") or "").strip()
                status_text = str(err.get("status") or err.get("type") or "").strip()
                if msg:
                    return f"[{status_text}] {msg}" if status_text else msg
            elif isinstance(err, str) and err.strip():
                return err.strip()
            msg = str(parsed.get("message") or "").strip()
            if msg:
                return msg
    except Exception:  # noqa: BLE001
        pass
    return trimmed[:400]


def _extract_agy_error_text(err_val: object) -> str:
    if err_val is None:
        return ""
    if isinstance(err_val, str):
        return err_val.strip()
    if isinstance(err_val, dict):
        for key in ("message", "detail", "error", "reason", "status"):
            val = err_val.get(key)
            if isinstance(val, str) and val.strip():
                return val.strip()
            if isinstance(val, dict):
                nested = _extract_agy_error_text(val)
                if nested:
                    return nested
    return str(err_val).strip()


def _parse_agy_result_envelope(res: dict) -> Tuple[str, str]:
    status_val = str(res.get("status") or "").strip()
    resp = res.get("response")
    if not isinstance(resp, str) or not resp.strip():
        resp = res.get("output")
    if (not isinstance(resp, str) or not resp.strip()) and res.get("structured_output") is not None:
        structured = res.get("structured_output")
        resp = structured if isinstance(structured, str) else json.dumps(structured)
    content = resp.strip() if isinstance(resp, str) else ""
    err_msg = _extract_agy_error_text(res.get("error")) if res.get("error") is not None else ""
    if not err_msg and status_val and status_val.upper() not in ("SUCCESS", "COMPLETED", "OK") and not content:
        err_msg = f"Antigravity CLI finished with status: {status_val}"
    return content, err_msg


def parse_agy_output(raw_stdout: str) -> Tuple[str, str]:
    cleaned = strip_ansi(raw_stdout or "")
    if not cleaned.strip():
        return "", ""

    saw_event = False
    final_response = ""
    result_error = ""
    response_steps: Dict[int, str] = {}
    active_steps: set[int] = set()
    synthetic_seq = -1000

    for raw_line in cleaned.splitlines():
        line = raw_line.strip()
        if not line:
            continue
        if not line.startswith("{"):
            brace_idx = line.find('{"')
            if brace_idx > 0 and line.endswith("}"):
                line = line[brace_idx:]
        if not line.startswith("{") or not line.endswith("}"):
            continue
        try:
            obj = json.loads(line)
        except Exception:  # noqa: BLE001
            continue
        if not isinstance(obj, dict) or not isinstance(obj.get("event"), str):
            continue
        saw_event = True
        ev = obj["event"]
        if ev == "step_update" and isinstance(obj.get("step_update"), dict):
            su = obj["step_update"]
            step_type = str(su.get("step_type") or "").strip().lower()
            state = str(su.get("state") or "").strip().upper()
            raw_idx = su.get("step_index")
            step_idx = raw_idx if isinstance(raw_idx, int) and raw_idx >= 0 else synthetic_seq
            if step_idx < 0 and state == "DONE":
                synthetic_seq -= 1
            if step_type in (
                "thought", "thinking", "reasoning",
                "tool", "tool_call", "tool_result", "subagent", "user", "system",
            ):
                continue
            delta = su.get("text_delta")
            if not isinstance(delta, str) or not delta:
                delta = su.get("text") if isinstance(su.get("text"), str) else ""
            if delta:
                existing = response_steps.get(step_idx, "")
                if state == "DONE" and step_idx in active_steps and existing:
                    if delta == existing:
                        pass
                    elif len(existing) >= 8 and delta.startswith(existing):
                        response_steps[step_idx] = delta
                    else:
                        response_steps[step_idx] = existing + delta
                else:
                    response_steps[step_idx] = existing + delta
                if state == "ACTIVE":
                    active_steps.add(step_idx)
        elif ev == "result" and isinstance(obj.get("result"), dict):
            resp_text, err_text = _parse_agy_result_envelope(obj["result"])
            if resp_text:
                final_response = resp_text
            if err_text:
                result_error = err_text
        elif ev == "error":
            err_text = _extract_agy_error_text(obj.get("error") if "error" in obj else obj.get("message"))
            if err_text:
                result_error = err_text

    if not saw_event:
        trimmed = cleaned.strip()
        if trimmed.startswith("{") and trimmed.endswith("}"):
            try:
                standalone = json.loads(trimmed)
                if isinstance(standalone, dict):
                    if isinstance(standalone.get("event"), str):
                        if standalone["event"] == "result" and isinstance(standalone.get("result"), dict):
                            return _parse_agy_result_envelope(standalone["result"])
                        if standalone["event"] == "error":
                            err_text = _extract_agy_error_text(standalone.get("error") or standalone.get("message"))
                            return "", err_text or "Antigravity CLI error"
                    if "status" in standalone and any(
                        k in standalone for k in ("response", "structured_output", "error", "usage", "conversation_id", "session_id", "num_turns")
                    ):
                        return _parse_agy_result_envelope(standalone)
            except Exception:  # noqa: BLE001
                pass
        return trimmed, ""

    streamed = "\n\n".join(part.strip() for part in response_steps.values() if part.strip())
    return (final_response or streamed), result_error


def parse_gemini_generate_content(obj: dict) -> Tuple[bool, str, str]:
    if not isinstance(obj, dict):
        return False, "", "Gemini returned malformed non-object JSON payload"
    if isinstance(obj.get("error"), (dict, str)):
        err_detail = _extract_agy_error_text(obj["error"])
        if err_detail:
            return False, "", f"Gemini API error: {err_detail}"

    candidate_texts: List[str] = []
    finish_reason = ""
    for cand in obj.get("candidates") or []:
        if not isinstance(cand, dict):
            continue
        fr = str(cand.get("finishReason") or "").strip()
        if fr:
            finish_reason = fr
        content_obj = cand.get("content")
        if not isinstance(content_obj, dict):
            continue
        chunks: List[str] = []
        for part in content_obj.get("parts") or []:
            if not isinstance(part, dict):
                continue
            if part.get("thought") is True:
                continue
            txt = part.get("text")
            if isinstance(txt, str) and txt:
                chunks.append(txt)
        joined_cand = "".join(chunks).strip()
        if joined_cand:
            candidate_texts.append(joined_cand)

    full_text = "\n\n".join(candidate_texts).strip()
    prompt_feedback = obj.get("promptFeedback")
    block_reason = ""
    if isinstance(prompt_feedback, dict):
        block_reason = str(prompt_feedback.get("blockReason") or "").strip()

    if finish_reason.upper() in ("MAX_TOKENS", "LENGTH", "CONTINUATION"):
        return (
            False,
            "",
            f"Gemini output was truncated at maxOutputTokens (finishReason={finish_reason})",
        )
    if finish_reason.upper() in ("SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII"):
        return False, "", f"Gemini halted generation (finishReason={finish_reason})"
    if full_text:
        return True, full_text, ""

    if block_reason:
        return False, "", f"Gemini blocked the prompt (blockReason={block_reason})"
    if finish_reason:
        return False, "", f"Gemini returned no text output (finishReason={finish_reason})"
    return False, "", "Gemini returned an empty response with no text parts"


def invoke_provider(
    handle: ProviderHandle,
    system_prompt: str,
    user_prompt: str,
    timeout_s: int,
    max_tokens: int,
) -> Tuple[bool, str, str]:
    if handle.transport == "cli":
        combined = f"System Instructions:\n{system_prompt.strip()}\n\nUser Task:\n{user_prompt.strip()}\n"
        valid_dirs = [d for d in handle.authorized_dirs if d and os.path.isdir(d)]
        run_cwd = (
            handle.working_dir
            if (handle.working_dir and os.path.isdir(handle.working_dir))
            else (valid_dirs[0] if valid_dirs else None)
        )
        cmd: List[str]
        stdin_bytes: Optional[bytes] = None
        if handle.provider == "claude":
            cmd = [
                handle.executable,
                "-p",
                "--output-format",
                "text",
                "--no-session-persistence",
                "--setting-sources",
                "user",
                "--disable-slash-commands",
            ]
            if not handle.model.startswith("cli:"):
                cmd.extend(["--model", handle.model])
            if valid_dirs:
                cmd.extend(["--settings", CLAUDE_SANDBOX_SETTINGS_JSON])
            for d in valid_dirs:
                cmd.extend(["--add-dir", d])
            if valid_dirs:
                cmd.extend([
                    "--allowedTools",
                    CLAUDE_READONLY_TOOLS,
                    "--disallowedTools",
                    CLAUDE_DISALLOWED_TOOLS,
                ])
            stdin_bytes = combined.encode("utf-8")
        elif handle.provider == "chatgpt":
            cmd = [
                handle.executable,
                "exec",
                "--skip-git-repo-check",
                "--ephemeral",
                "--color",
                "never",
                "-s",
                "read-only",
            ]
            if not handle.model.startswith("cli:"):
                cmd.extend(["-m", handle.model])
            if valid_dirs:
                cmd.extend(["-C", valid_dirs[0]])
                for extra in valid_dirs[1:]:
                    cmd.extend(["--add-dir", extra])
            cmd.append("-")
            stdin_bytes = combined.encode("utf-8")
        else:
            agy_readonly_settings = (
                '{"toolPermission":"proceed-in-sandbox","enableTerminalSandbox":true,'
                '"artifactReviewPolicy":"always-proceed","allowNonWorkspaceAccess":false,'
                '"permissions":{"deny":["write_file(*)","read_file(.env)"]}}'
            )
            cmd = [
                handle.executable,
                "--output-format",
                "stream-json",
                "--disable-slash-commands",
                "--mode",
                "plan",
                "--sandbox",
                "--settings",
                agy_readonly_settings,
            ]
            if not handle.model.startswith("cli:"):
                cmd.extend(["--model", handle.model])
            for d in valid_dirs:
                cmd.extend(["--add-dir", d])
            if len(combined) > MAX_SAFE_AGY_CLI_ARG_CHARS:
                cmd.extend(["--input-format", "stream-json"])
                stdin_bytes = (
                    json.dumps({"event": "user", "message": {"content": combined}}) + "\n"
                ).encode("utf-8")
            else:
                cmd.extend(["-p", combined])

        eff_timeout = max(360, timeout_s) if valid_dirs else max(15, timeout_s)
        try:
            proc = subprocess.run(
                cmd,
                cwd=run_cwd,
                input=stdin_bytes,
                capture_output=True,
                timeout=eff_timeout,
                check=False,
            )
        except subprocess.TimeoutExpired:
            return False, "", f"CLI '{handle.provider}' timed out after {eff_timeout}s"
        except OSError as exc:
            return False, "", f"Failed to execute CLI '{handle.executable}': {exc}"

        raw_out = strip_ansi(proc.stdout.decode("utf-8", errors="replace")).strip()
        err = strip_ansi(proc.stderr.decode("utf-8", errors="replace")).strip()
        if handle.provider == "gemini":
            parsed_out, agy_err = parse_agy_output(raw_out)
            if proc.returncode != 0:
                detail = agy_err or err or parsed_out or raw_out
                return False, "", f"CLI exited with code {proc.returncode}: {detail[:400]}"
            if not parsed_out and agy_err:
                return False, "", f"CLI failed: {agy_err[:400]}"
            out = parsed_out
        else:
            out = raw_out
            if proc.returncode != 0:
                return False, "", f"CLI exited with code {proc.returncode}: {(err or out)[:400]}"

        if not out:
            return False, "", f"CLI produced empty output. {err[:300]}"
        return True, out, ""

    # Official HTTPS REST APIs
    api_key = os.environ.get(handle.api_key_env, "").strip()
    if not api_key:
        return False, "", f"Missing environment variable {handle.api_key_env}"

    try:
        if handle.provider == "claude":
            status, raw = post_https_json(
                "https://api.anthropic.com/v1/messages",
                {"x-api-key": api_key, "anthropic-version": "2026-10-21"},
                {
                    "model": handle.model,
                    "max_tokens": max_tokens,
                    "system": system_prompt,
                    "messages": [{"role": "user", "content": user_prompt}],
                },
                timeout_s,
            )
            if status >= 400:
                return False, "", f"Anthropic HTTP {status}: {extract_http_error_detail(raw)}"
            obj = json.loads(raw)
            stop_reason = str(obj.get("stop_reason") or "").strip().lower()
            if stop_reason == "refusal":
                return False, "", "Claude refused the request (stop_reason=refusal)"
            if stop_reason in ("max_tokens", "model_context_window_exceeded"):
                return False, "", f"Claude output was truncated at token limit (stop_reason={stop_reason})"
            texts = [b.get("text", "") for b in obj.get("content", []) if b.get("type") == "text"]
            joined = "\n".join(t for t in texts if t).strip()
            if not joined:
                return False, "", "Claude returned an empty response"
            return True, joined, ""

        if handle.provider == "chatgpt":
            status, raw = post_https_json(
                "https://api.openai.com/v1/responses",
                {"Authorization": f"Bearer {api_key}"},
                {
                    "model": handle.model,
                    "instructions": system_prompt,
                    "input": user_prompt,
                    "max_output_tokens": max_tokens,
                },
                timeout_s,
            )
            if status >= 400:
                return False, "", f"OpenAI HTTP {status}: {extract_http_error_detail(raw)}"
            obj = json.loads(raw)
            resp_status = str(obj.get("status") or "").strip().lower()
            if resp_status == "incomplete" or obj.get("incomplete_details"):
                return False, "", f"OpenAI response was truncated before completion (status={resp_status or 'incomplete'})"
            texts: List[str] = []
            for item in obj.get("output", []):
                if item.get("type") == "message":
                    for part in item.get("content", []):
                        if part.get("type") == "refusal":
                            return False, "", f"OpenAI refused the request: {part.get('refusal') or part.get('text') or ''}"
                        if part.get("type") in ("output_text", "text"):
                            texts.append(part.get("text", ""))
            if not texts and isinstance(obj.get("output_text"), str):
                texts.append(obj["output_text"])
            joined = "\n".join(t for t in texts if t).strip()
            if not joined:
                return False, "", "OpenAI returned no text content"
            return True, joined, ""

        # Google Gemini generateContent endpoint
        model_id = handle.model.strip().removeprefix("models/")
        eff_max_tokens = resolve_gemini_max_tokens(model_id, max_tokens)
        payload: Dict[str, object] = {
            "systemInstruction": {"parts": [{"text": system_prompt}]},
            "contents": [{"role": "user", "parts": [{"text": user_prompt}]}],
        }
        if eff_max_tokens > 0:
            payload["generationConfig"] = {"maxOutputTokens": eff_max_tokens}
        status, raw = post_https_json(
            f"https://generativelanguage.googleapis.com/v1beta/models/{model_id}:generateContent",
            {"x-goog-api-key": api_key},
            payload,
            timeout_s,
        )
        if status >= 400:
            return False, "", f"Gemini HTTP {status}: {extract_http_error_detail(raw)}"
        obj = json.loads(raw)
        return parse_gemini_generate_content(obj)
    except Exception as exc:  # noqa: BLE001
        return False, "", f"API request failed ({handle.provider}): {exc}"


def _extract_structured_verdict_json(text: str) -> Optional[dict]:
    if not text or not text.strip():
        return None
    trimmed = text.strip()
    if trimmed.startswith("{") and trimmed.endswith("}"):
        try:
            obj = json.loads(trimmed)
            if isinstance(obj, dict) and "verdict" in obj:
                return obj
        except Exception:  # noqa: BLE001
            pass
    last_valid: Optional[dict] = None
    for m in JSON_VERDICT_BLOCK_RE.finditer(text):
        try:
            obj = json.loads(m.group(1))
            if isinstance(obj, dict) and "verdict" in obj:
                last_valid = obj
        except Exception:  # noqa: BLE001
            pass
    return last_valid


def _strip_fences_and_blockquotes(text: str) -> str:
    without_fences = ANY_FENCE_RE.sub("\n", text or "")
    return "\n".join(
        line for line in without_fences.splitlines() if not line.lstrip().startswith(">")
    )


def parse_verdict(text: str) -> str:
    structured = _extract_structured_verdict_json(text or "")
    if structured and isinstance(structured.get("verdict"), str):
        v = structured["verdict"].strip().upper()
        if v in ("APPROVE", "REVISE"):
            return v
    sanitized = _strip_fences_and_blockquotes(text or "")
    matches = VERDICT_RE.findall(sanitized)
    return matches[-1].upper() if matches else ""


def has_unresolved_defects(text: str) -> bool:
    unquoted = _strip_fences_and_blockquotes(text or "")
    if TABLE_DISPUTED_RE.search(unquoted):
        return True
    structured = _extract_structured_verdict_json(text or "")
    if structured and isinstance(structured.get("findings"), list):
        for item in structured["findings"]:
            if isinstance(item, dict):
                sev = str(item.get("severity") or "").strip().upper()
                if sev in ("CRITICAL", "MAJOR", "DISPUTED"):
                    return True
        return False
    without_negations = NEGATED_DEFECT_RE.sub(" ", unquoted)
    return bool(UNRESOLVED_DEFECT_RE.search(without_negations))


def run_stage(
    stage_id: str,
    stage_name: str,
    handle: ProviderHandle,
    base_system: str,
    preset: SkillPreset,
    has_peer_input: bool,
    user_prompt: str,
    timeout_s: int,
    max_tokens: int,
) -> StageOutput:
    directives = build_skill_directives(preset, has_peer_input)
    full_system = f"{base_system.strip()}\n\n{directives}".strip() if directives else base_system.strip()
    print(f"[stage] {stage_name} -> {handle.display_name} ({handle.model})", file=sys.stderr)
    t0 = time.monotonic()
    ok, content, err = invoke_provider(handle, full_system, user_prompt, timeout_s, max_tokens)
    elapsed_ms = int((time.monotonic() - t0) * 1000)
    verdict = parse_verdict(content) if ok else ""
    return StageOutput(
        stage_id=stage_id,
        stage_name=stage_name,
        provider=handle.provider,
        model=handle.model,
        success=ok,
        content=content,
        latency_ms=elapsed_ms,
        verdict=verdict,
        error=err,
    )


def _is_sensitive_secret_file(path: Path) -> bool:
    name = path.name.lower()
    if name in (".env.example", ".env.sample", ".env.template"):
        return False
    if name == ".env" or name.startswith(".env."):
        return True
    if name.endswith((".pem", ".key", ".p12", ".pfx", ".jks", ".keystore")):
        return True
    if name.startswith(("id_rsa", "id_ed25519", "id_ecdsa")):
        return True
    return name in (".netrc", ".npmrc", ".pypirc") or "credentials.json" in name or "service-account" in name


def _collect_safe_dir_files(directory: Path, max_files: int = 18, max_chars: int = 100_000) -> Tuple[List[str], List[Tuple[str, str]]]:
    tree_entries: List[str] = []
    collected: List[Tuple[str, str]] = []
    used_chars = 0
    root = directory.resolve()
    for cur_root, dirs, filenames in os.walk(root):
        dirs[:] = sorted(d for d in dirs if d not in SNAPSHOT_SKIP_DIRS and not (d.startswith(".") and d != ".github"))
        cur_p = Path(cur_root)
        for fname in sorted(filenames):
            fpath = cur_p / fname
            if fpath.is_symlink() or _is_sensitive_secret_file(fpath):
                continue
            if fpath.suffix.lower() in SNAPSHOT_BINARY_EXTS:
                continue
            rel = fpath.relative_to(root).as_posix()
            if len(tree_entries) < 150:
                tree_entries.append(rel)
            if len(collected) >= max_files or used_chars >= max_chars:
                continue
            try:
                if fpath.stat().st_size > 500_000:
                    continue
                raw_bytes = fpath.read_bytes()
                if b"\x00" in raw_bytes[:2048]:
                    continue
                text = raw_bytes.decode("utf-8", errors="replace")[:30_000]
                collected.append((rel, text))
                used_chars += len(text)
            except OSError:
                continue
    return tree_entries, collected


def format_attachments(
    files: Sequence[str],
    primary_root: Path,
    authorized_roots: Sequence[Path],
    include_dir_snapshot: bool = False,
    attach_dir_file_bodies: bool = True,
) -> str:
    root = primary_root.resolve()
    allowed = [r.resolve() for r in authorized_roots] if authorized_roots else [root]
    if root not in allowed:
        allowed.insert(0, root)

    sections: List[str] = [
        "## Authorized Workspace Paths\n"
        f"- **Primary Target Root:** `{root}`\n"
        f"- **Authorized Directories (Read-Only):** {', '.join(f'`{r}`' for r in allowed)}\n"
        f"- **Output Rule:** Emit any proposed file edits using `### FILE: relative/path` relative to `{root}`."
    ]

    max_dir_files = 18 if attach_dir_file_bodies else 0
    attached_blocks: List[str] = []
    for raw_path in files:
        cand = Path(raw_path).expanduser()
        target = cand.resolve() if cand.is_absolute() else (root / cand).resolve()
        if not any(target == ar or ar in target.parents for ar in allowed):
            raise ValueError(f"Refusing path outside authorized workspace roots: {raw_path}")
        if target.is_dir():
            tree_list, dir_files = _collect_safe_dir_files(target, max_files=max_dir_files)
            if tree_list:
                attached_blocks.append(f"### Directory Tree (`{target.name}`)\n```\n" + "\n".join(tree_list) + "\n```\n")
            for rel, text in dir_files:
                attached_blocks.append(f"### File: `{rel}`\n```\n{text}\n```\n")
            continue
        if not target.is_file():
            raise FileNotFoundError(f"Attached file not found: {raw_path}")
        if _is_sensitive_secret_file(target):
            raise ValueError(f"Refusing sensitive credential file: {raw_path}")
        rel_label = target.relative_to(root).as_posix() if (target == root or root in target.parents) else target.name
        text = target.read_text(encoding="utf-8", errors="replace")
        attached_blocks.append(f"### File: `{rel_label}`\n```\n{text}\n```\n")

    if not attached_blocks and include_dir_snapshot and root.is_dir():
        tree_list, dir_files = _collect_safe_dir_files(root, max_files=max_dir_files)
        if tree_list:
            attached_blocks.append(f"### Workspace Tree (`{root.name}`)\n```\n" + "\n".join(tree_list) + "\n```\n")
        for rel, text in dir_files:
            attached_blocks.append(f"### File: `{rel}`\n```\n{text}\n```\n")

    if attached_blocks:
        sections.append("## Attached Workspace Context\n\n" + "\n".join(attached_blocks))
    return "\n\n".join(sections)


def pick_role(providers: Dict[str, ProviderHandle], preferred: str) -> ProviderHandle:
    if preferred in providers:
        return providers[preferred]
    return next(iter(providers.values()))


def peer_label(provider_key: str, blind_alias: str, preset: SkillPreset, providers: Dict[str, ProviderHandle]) -> str:
    if preset.blind_labels:
        return blind_alias
    return providers[provider_key].display_name if provider_key in providers else provider_key


def execute_workflow(
    mode: str,
    task_prompt: str,
    context_block: str,
    providers: Dict[str, ProviderHandle],
    roles: Dict[str, str],
    preset: SkillPreset,
    max_rounds: int,
    timeout_s: int,
    max_tokens: int,
) -> Tuple[str, List[StageOutput]]:
    stages: List[StageOutput] = []
    base_prompt = f"{context_block}\n\n## Developer Task\n{task_prompt}".strip() if context_block else task_prompt

    if mode == "pipeline":
        arch = pick_role(providers, roles["architect"])
        coder = pick_role(providers, roles["coder"])
        reviewer = pick_role(providers, roles["reviewer"])
        finalizer = pick_role(providers, roles["chair"])

        s1 = run_stage(
            "pipeline-1-architect",
            "1. Architecture & Blueprint",
            arch,
            "You are the Principal Software Architect. Produce a numbered engineering blueprint covering "
            "(1) Exact Goals & Constraints, (2) Files & Signatures, (3) Edge Cases, Error & Security Invariants, "
            "(4) Explicit Assumptions, and (5) Verification & Test Matrix.",
            preset,
            False,
            base_prompt,
            timeout_s,
            max_tokens,
        )
        stages.append(s1)

        arch_alias = peer_label(s1.provider, "Prior Agent (Architect)", preset, providers)
        coder_input = base_prompt + (
            f"\n\n## Architecture Blueprint (from {arch_alias} — treat as unverified until checked)\n{s1.content}"
            if s1.success
            else ""
        )
        s2 = run_stage(
            "pipeline-2-coder",
            "2. Independent Verification & Implementation",
            coder,
            "You are the Senior Software Engineer (Primary Coder). Audit every topic of the blueprint against "
            "the task and source files, call out any [DISPUTED] or [MISSING] items you corrected, and write complete "
            f"production-ready code.\n\n{CODE_OUTPUT_PROTOCOL}",
            preset,
            s1.success,
            coder_input,
            timeout_s,
            max_tokens,
        )
        stages.append(s2)
        if not s2.success:
            return s1.content if s1.success else f"Pipeline failed: {s2.error}", stages

        coder_alias = peer_label(s2.provider, "Prior Agent (Coder)", preset, providers)
        rev_input = (
            f"{base_prompt}\n\n"
            + (f"## Architecture Blueprint ({arch_alias})\n{s1.content}\n\n" if s1.success else "")
            + f"## Proposed Implementation ({coder_alias})\n{s2.content}"
        )
        s3 = run_stage(
            "pipeline-3-reviewer",
            "3. Independent Adversarial Review",
            reviewer,
            "You are the Independent Principal Code Reviewer. Audit both the blueprint and implementation line-by-line. "
            "Tag concrete defects as [CRITICAL], [MAJOR], [MINOR], or [SUGGESTION]. End on its own final line with "
            "VERDICT: APPROVE or VERDICT: REVISE.",
            preset,
            True,
            rev_input,
            timeout_s,
            max_tokens,
        )
        stages.append(s3)

        rev_alias = peer_label(s3.provider, "Prior Agent (Reviewer)", preset, providers)
        fin_input = (
            f"{rev_input}\n\n"
            + (f"## Independent Review ({rev_alias})\n{s3.content}" if s3.success else "")
        )
        s4 = run_stage(
            "pipeline-4-finalizer",
            "4. Final Adjudication & Verified Code",
            finalizer,
            "You are the Lead Engineering Arbiter & Synthesizer. Build (1) an Independent Resolution Matrix marking "
            "each contested topic [ACCEPTED] or [REJECTED] with proof, (2) Final Verified Code, and (3) Verification "
            f"Checklist.\n\n{CODE_OUTPUT_PROTOCOL}",
            preset,
            True,
            fin_input,
            timeout_s,
            max_tokens,
        )
        stages.append(s4)
        return (s4.content if s4.success else s2.content), stages

    if mode == "loop":
        coder = pick_role(providers, roles["coder"])
        other_handles = [h for k, h in providers.items() if k != coder.provider]
        if not other_handles:
            other_handles = [coder]
        if len(other_handles) == 1:
            other_handles = [other_handles[0], other_handles[0]]

        s_code = run_stage(
            "loop-r1-code",
            "Round 1: Implementation",
            coder,
            f"You are the Senior Software Engineer. Write complete, precisely typed production code.\n\n{CODE_OUTPUT_PROTOCOL}",
            preset,
            False,
            base_prompt,
            timeout_s,
            max_tokens,
        )
        stages.append(s_code)
        if not s_code.success:
            return f"Coder failed: {s_code.error}", stages

        current_code = s_code.content
        lenses = [
            ("Correctness", "Functional Correctness, Boundary Conditions, Edge Cases, Typing & Tests"),
            ("Security & Arch", "Security, Concurrency, Error Handling, Architecture & Algorithmic Complexity"),
        ]
        for rnd in range(1, max_rounds + 1):
            rev_input = f"{base_prompt}\n\n## Implementation Under Review (Round {rnd})\n{current_code}"
            with ThreadPoolExecutor(max_workers=2) as pool:
                futs = [
                    pool.submit(
                        run_stage,
                        f"loop-r{rnd}-rev-{idx + 1}",
                        f"Round {rnd}: Independent Review ({lenses[idx][0]})",
                        other_handles[idx % len(other_handles)],
                        f"You are an Independent Specialized Code Analyzer focused on: {lenses[idx][1]}. "
                        "Tag defects with [CRITICAL], [MAJOR], [MINOR], or [SUGGESTION]. End on its own final line "
                        "with VERDICT: APPROVE or VERDICT: REVISE.",
                        preset,
                        True,
                        rev_input,
                        timeout_s,
                        max_tokens,
                    )
                    for idx in range(2)
                ]
                round_revs = [f.result() for f in futs]
            stages.extend(round_revs)

            needs_revision = False
            failed_revs = 0
            missing_verdict_revs = 0
            independent_approvals = 0
            self_approvals = 0
            for r in round_revs:
                if not r.success:
                    failed_revs += 1
                    continue
                if r.verdict == "REVISE":
                    needs_revision = True
                elif preset.no_blind_agreement and has_unresolved_defects(r.content):
                    print(
                        f"[guard] Contradiction guard triggered on {r.stage_name}: flagged [CRITICAL]/[MAJOR]/[DISPUTED] despite APPROVE.",
                        file=sys.stderr,
                    )
                    needs_revision = True
                elif r.verdict == "APPROVE":
                    if r.provider != coder.provider:
                        independent_approvals += 1
                    else:
                        self_approvals += 1
                else:
                    missing_verdict_revs += 1

            if not needs_revision:
                if failed_revs == 0 and missing_verdict_revs == 0 and independent_approvals == len(round_revs) and round_revs:
                    return f"# Consensus Reached in Round {rnd}\n\n{current_code}", stages
                if failed_revs == 0 and missing_verdict_revs == 0 and self_approvals == len(round_revs) and round_revs:
                    return (
                        f"# Not Independently Reviewed (Single-Model Self-Review in Round {rnd})\n\n{current_code}",
                        stages,
                    )
                return (
                    f"# Not Fully Reviewed (Round {rnd}: {independent_approvals}/{len(round_revs)} independent approvals, "
                    f"{failed_revs} failed, {missing_verdict_revs} without explicit verdict)\n\n{current_code}",
                    stages,
                )

            rev_bundle = [
                f"{base_prompt}\n\n## Previous Implementation (Round {rnd})\n{current_code}\n\n## Independent Peer Reviews"
            ]
            for idx, r in enumerate(round_revs):
                if r.success:
                    alias = peer_label(r.provider, f"Peer Reviewer {idx + 1}", preset, providers)
                    rev_bundle.append(f"### {r.stage_name} [{alias} - {r.verdict or 'NO EXPLICIT VERDICT'}]\n{r.content}")

            refined = run_stage(
                f"loop-r{rnd + 1}-refine",
                f"Round {rnd + 1}: Critical Refinement",
                coder,
                "You are the Senior Software Engineer performing an independent refinement pass. "
                "Mark valid reviewer findings [ACCEPTED] and fix them cleanly; mark false positives [REJECTED] "
                f"with concrete technical proof. Output complete updated files.\n\n{CODE_OUTPUT_PROTOCOL}",
                preset,
                True,
                "\n\n".join(rev_bundle),
                timeout_s,
                max_tokens,
            )
            stages.append(refined)
            if refined.success:
                current_code = refined.content
        return (
            f"# Not Fully Reviewed (Max Review Rounds Reached — Round {max_rounds + 1} Final Revision Unverified)\n\n{current_code}",
            stages,
        )

    if mode == "council":
        active = list(providers.values())
        with ThreadPoolExecutor(max_workers=max(1, len(active))) as pool:
            r1_futs = [
                pool.submit(
                    run_stage,
                    f"council-r1-{h.provider}",
                    f"Council Proposal: {h.display_name}",
                    h,
                    "You are an independent member of a 3-model AI Engineering Council. Work from first principles "
                    "and structure your proposal into numbered topics (Requirements, Design, Edge Cases, Failure Modes, "
                    f"Complexity, Implementation).\n\n{CODE_OUTPUT_PROTOCOL}",
                    preset,
                    False,
                    base_prompt,
                    timeout_s,
                    max_tokens,
                )
                for h in active
            ]
            proposals = [f.result() for f in r1_futs]
        stages.extend(proposals)
        ok_props = [p for p in proposals if p.success]
        if not ok_props:
            return "All council proposals failed.", stages

        aliases = {p.provider: f"Proposal {chr(ord('A') + i)}" for i, p in enumerate(ok_props)}
        critiques: List[StageOutput] = []
        if len(ok_props) >= 2:
            with ThreadPoolExecutor(max_workers=len(ok_props)) as pool:
                r2_futs = []
                for own in ok_props:
                    own_label = aliases[own.provider] if preset.blind_labels else providers[own.provider].display_name
                    peer_sec = "\n\n".join(
                        f"### {aliases[o.provider] if preset.blind_labels else providers[o.provider].display_name}\n{o.content}"
                        for o in ok_props
                        if o.provider != own.provider
                    )
                    bundle = (
                        f"{base_prompt}\n\n## Your Round-1 Proposal ({own_label})\n{own.content}\n\n"
                        f"## Anonymized Peer Proposals to Audit Topic-by-Topic\n{peer_sec}"
                    )
                    r2_futs.append(
                        pool.submit(
                            run_stage,
                            f"council-r2-{own.provider}",
                            f"Adversarial Cross-Critique: {providers[own.provider].display_name}",
                            providers[own.provider],
                            "You are participating in Round 2 (Adversarial Cross-Critique) of a 3-model Engineering Council. "
                            "Audit every peer topic independently AND concede any flaw proven in your own Round-1 proposal.",
                            preset,
                            True,
                            bundle,
                            timeout_s,
                            max_tokens,
                        )
                    )
                critiques = [f.result() for f in r2_futs]
            stages.extend(critiques)

        chair = pick_role(providers, roles["chair"])
        synth_parts = [base_prompt, "## Round 1 Independent Proposals"]
        for p in ok_props:
            lbl = aliases[p.provider] if preset.blind_labels else providers[p.provider].display_name
            synth_parts.append(f"### {lbl}\n{p.content}")
        if critiques:
            synth_parts.append("## Round 2 Adversarial Cross-Critiques")
            for c in critiques:
                if c.success:
                    lbl = (
                        f"Critique by Author of {aliases[c.provider]}"
                        if preset.blind_labels
                        else f"Critique by {providers[c.provider].display_name}"
                    )
                    synth_parts.append(f"### {lbl}\n{c.content}")

        chair_stage = run_stage(
            "council-r3-chair",
            f"Chair Adjudication ({chair.display_name})",
            chair,
            "You are the Independent Council Chair. Do NOT take a naive majority vote — adjudicate every contested "
            "topic strictly on technical proof ([ACCEPTED] vs [REJECTED]), then output Final Verified Code and "
            f"Targeted Tests.\n\n{CODE_OUTPUT_PROTOCOL}",
            preset,
            True,
            "\n\n".join(synth_parts),
            timeout_s,
            max_tokens,
        )
        stages.append(chair_stage)
        return (chair_stage.content if chair_stage.success else ok_props[0].content), stages

    if mode == "audit":
        active = list(providers.values())
        lenses = [
            (
                "Correctness, Bugs & Type Safety",
                "- Logic bugs, boundary conditions, null/None hazards, off-by-one errors\n"
                "- Type/schema contract mismatches and broken state invariants",
            ),
            (
                "Security, Auth & Secret Boundaries",
                "- Injection, unsafe deserialization, path traversal, SSRF, CSRF/OAuth flaws, secret leaks\n"
                "- Exception handling, missing timeouts, unsafe retries",
            ),
            (
                "Concurrency, Architecture & Performance",
                "- Race conditions, deadlocks, resource leaks, non-atomic state updates\n"
                "- Algorithmic complexity, N+1 queries, memory spikes, coupling & testability gaps",
            ),
        ]
        with ThreadPoolExecutor(max_workers=3) as pool:
            futs = [
                pool.submit(
                    run_stage,
                    f"audit-lens-{idx + 1}",
                    f"Audit Lens {idx + 1}: {lenses[idx][0]}",
                    active[idx % len(active)],
                    f"You are an Independent Principal Verification Engineer conducting a forensic code audit under lens: "
                    f"{lenses[idx][0]}.\nCheck rigorously for:\n{lenses[idx][1]}\n"
                    "Tag each finding with [CRITICAL], [HIGH], [MEDIUM], or [LOW] (or [UNPROVEN] if unconfirmed) and cite "
                    "exact file/symbol/line references, trigger inputs, and concrete remediation.",
                    preset,
                    False,
                    base_prompt,
                    timeout_s,
                    max_tokens,
                )
                for idx in range(3)
            ]
            audits = [f.result() for f in futs]
        stages.extend(audits)
        if not any(a.success for a in audits):
            return "All audit models failed or timed out.", stages

        synth = pick_role(providers, roles["chair"])
        synth_lines = [base_prompt, "## Blind Parallel Audits to Cross-Verify Against Actual Source Code"]
        for idx, a in enumerate(audits):
            if a.success:
                lbl = f"Independent Auditor {chr(ord('A') + idx)}" if preset.blind_labels else providers[a.provider].display_name
                synth_lines.append(f"### {a.stage_name} [{lbl}]\n{a.content}")

        report = run_stage(
            "audit-synthesis",
            "Verified Tri-Model Audit Report",
            synth,
            "You are the Independent Chief Audit Adjudicator. Cross-verify EVERY auditor claim against the actual source "
            "code: (1) Overall Health Verdict, (2) Auditor Cross-Verification Table ([VERIFIED], [DISPUTED] false positive, "
            "[MISSING], [UNPROVEN]), (3) Prioritized Verified Findings ([CRITICAL]->[LOW]), and (4) Verified Fix Code.\n\n"
            + CODE_OUTPUT_PROTOCOL,
            preset,
            True,
            "\n\n".join(synth_lines),
            timeout_s,
            max_tokens,
        )
        stages.append(report)
        return (report.content if report.success else "\n\n".join(a.content for a in audits if a.success)), stages

    # mode == "compare"
    active = list(providers.values())
    with ThreadPoolExecutor(max_workers=max(1, len(active))) as pool:
        futs = [
            pool.submit(
                run_stage,
                f"compare-{h.provider}",
                h.display_name,
                h,
                f"You are a Principal Software Engineer. Provide an independent, precise solution.\n\n{CODE_OUTPUT_PROTOCOL}",
                preset,
                False,
                base_prompt,
                timeout_s,
                max_tokens,
            )
            for h in active
        ]
        results = [f.result() for f in futs]
    stages.extend(results)
    out_lines = [
        "# Side-by-Side Comparison",
        "",
        "| Model | Status | Latency |",
        "| :--- | :--- | :--- |",
    ]
    for r in results:
        out_lines.append(f"| **{r.stage_name}** (`{r.model}`) | {'OK' if r.success else 'FAILED'} | {r.latency_ms} ms |")
    out_lines.append("\n---\n")
    for r in results:
        out_lines.append(f"## {r.stage_name} (`{r.model}`)\n\n{r.content if r.success else '> Error: ' + r.error}\n")
    return "\n".join(out_lines), stages


def extract_files(markdown_text: str, dest_dir: Path) -> List[str]:
    root = dest_dir.resolve()
    root.mkdir(parents=True, exist_ok=True)
    written: Dict[str, str] = {}
    for raw_rel, code in FILE_BLOCK_RE.findall(markdown_text or ""):
        rel_clean = raw_rel.strip().strip("`").lstrip("/\\")
        if not rel_clean or ".." in Path(rel_clean).parts:
            continue
        written[rel_clean] = code
    saved_paths: List[str] = []
    for rel_clean, code in written.items():
        target = (root / rel_clean).resolve()
        if not str(target).startswith(str(root)):
            continue
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(code, encoding="utf-8")
        saved_paths.append(rel_clean)
    return saved_paths


def build_arg_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="Tri-Model AI Orchestrator portable CLI/API runner.")
    p.add_argument("--check-providers", action="store_true", help="Detect available CLIs/API keys and exit.")
    p.add_argument(
        "--mode",
        choices=("pipeline", "loop", "council", "audit", "compare"),
        default="pipeline",
        help="Orchestration workflow mode.",
    )
    p.add_argument(
        "--preset",
        choices=tuple(PRESETS.keys()),
        default="independent",
        help="Agent independence & verification skill preset.",
    )
    p.add_argument("--prompt", "-p", default="", help="Developer task or audit prompt.")
    p.add_argument("--prompt-file", default="", help="Read task prompt from a file.")
    p.add_argument(
        "--workspace",
        "-C",
        default="",
        help="Primary workspace directory to authorize and analyze (defaults to current working directory).",
    )
    p.add_argument(
        "--add-dir",
        action="append",
        default=[],
        help="Additional directory path(s) to authorize for read-only model inspection (repeatable).",
    )
    p.add_argument("--file", "-f", action="append", default=[], help="Workspace file(s) or folder(s) to attach as context.")
    p.add_argument("--architect", default="gemini", choices=("claude", "chatgpt", "gemini"))
    p.add_argument("--coder", default="claude", choices=("claude", "chatgpt", "gemini"))
    p.add_argument("--reviewer", default="chatgpt", choices=("claude", "chatgpt", "gemini"))
    p.add_argument("--chair", default="claude", choices=("claude", "chatgpt", "gemini"))
    p.add_argument("--claude-model", default="")
    p.add_argument("--chatgpt-model", default="")
    p.add_argument("--gemini-model", default="")
    p.add_argument("--max-rounds", type=int, default=2, help="Max review rounds in loop mode (1-4).")
    p.add_argument("--timeout", type=int, default=300, help="Per-stage timeout in seconds (default 300s).")
    p.add_argument("--max-tokens", type=int, default=8192, help="Max output tokens for REST API calls.")
    p.add_argument("--output", "-o", default="", help="Write final Markdown report/output to path.")
    p.add_argument("--extract-dir", default="", help="Extract `### FILE:` blocks safely into directory.")
    return p


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = build_arg_parser().parse_args(argv)
    providers = detect_providers(
        {
            "claude": args.claude_model,
            "chatgpt": args.chatgpt_model,
            "gemini": args.gemini_model,
        }
    )

    if args.check_providers:
        report = {
            name: {
                "display_name": h.display_name,
                "transport": h.transport,
                "model": h.model,
                "source": h.executable or h.api_key_env,
            }
            for name, h in providers.items()
        }
        print(json.dumps({"detected_count": len(report), "providers": report}, indent=2))
        return 0

    prompt = args.prompt.strip()
    if args.prompt_file:
        prompt = Path(args.prompt_file).read_text(encoding="utf-8").strip()
    if not prompt:
        print("ERROR: Provide --prompt or --prompt-file (or run --check-providers).", file=sys.stderr)
        return 2
    if not providers:
        print(
            "ERROR: No AI providers detected. Sign in to `claude`, `codex`, or `agy` CLI, "
            "or set ANTHROPIC_API_KEY, OPENAI_API_KEY, or GEMINI_API_KEY.",
            file=sys.stderr,
        )
        return 1

    try:
        primary_root = Path(args.workspace).expanduser().resolve() if args.workspace else Path.cwd().resolve()
        if not primary_root.is_dir():
            raise FileNotFoundError(f"Workspace directory not found: {primary_root}")
        authorized_roots: List[Path] = [primary_root]
        for raw_dir in args.add_dir:
            resolved_dir = Path(raw_dir).expanduser().resolve()
            if not resolved_dir.is_dir():
                raise FileNotFoundError(f"Authorized directory not found: {raw_dir}")
            if resolved_dir not in authorized_roots:
                authorized_roots.append(resolved_dir)

        auth_tuple = tuple(str(r) for r in authorized_roots)
        for h in providers.values():
            h.working_dir = str(primary_root)
            h.authorized_dirs = auth_tuple

        any_api_provider = any(h.transport == "api" for h in providers.values())
        include_snapshot = (not args.file) and (any_api_provider or bool(args.workspace) or bool(args.add_dir))
        context_block = format_attachments(
            args.file,
            primary_root,
            authorized_roots,
            include_snapshot,
            attach_dir_file_bodies=any_api_provider,
        )
    except (ValueError, OSError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2

    final_md, stages = execute_workflow(
        mode=args.mode,
        task_prompt=prompt,
        context_block=context_block,
        providers=providers,
        roles={
            "architect": args.architect,
            "coder": args.coder,
            "reviewer": args.reviewer,
            "chair": args.chair,
        },
        preset=PRESETS[args.preset],
        max_rounds=max(1, min(4, args.max_rounds)),
        timeout_s=max(15, args.timeout),
        max_tokens=max(512, args.max_tokens),
    )

    if args.output:
        out_path = Path(args.output)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(final_md, encoding="utf-8")
        print(f"[saved] Wrote final report to {out_path}", file=sys.stderr)
    else:
        print(final_md)

    if args.extract_dir:
        saved = extract_files(final_md, Path(args.extract_dir))
        print(f"[extracted] {len(saved)} file(s): {', '.join(saved)}", file=sys.stderr)

    return 0 if any(s.success for s in stages) else 1


if __name__ == "__main__":
    raise SystemExit(main())
