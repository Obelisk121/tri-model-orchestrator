#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
SKILLS_DIR="$ROOT_DIR/skills"
OUT_DIR="$ROOT_DIR/build/agensi-skills"

SHARED_RUNNER="$SKILLS_DIR/.shared/tri_orchestrate.py"
if [[ -f "$SHARED_RUNNER" ]]; then
  for target_skill in tri-model-code-pipeline tri-model-adversarial-council tri-model-security-redteam-audit; do
    cp "$SHARED_RUNNER" "$SKILLS_DIR/$target_skill/scripts/tri_orchestrate.py"
  done
fi

chmod +x "$SHARED_RUNNER" "$SKILLS_DIR"/*/scripts/*.py 2>/dev/null || true
rm -rf "$OUT_DIR"
mkdir -p "$OUT_DIR"

echo "==> Validating Agent Skills (agentskills.io & Agensi.io spec + security scan)..."
/usr/bin/python3 - "$SKILLS_DIR" "$OUT_DIR" <<'PYEOF'
import os
from pathlib import Path
import py_compile
import re
import subprocess
import sys
import tempfile
import zipfile

skills_dir = Path(sys.argv[1]).resolve()
out_dir = Path(sys.argv[2]).resolve()

NAME_RE = re.compile(r"^[a-z0-9]+(?:-+[a-z0-9]+)*$")
LINK_RE = re.compile(r"\[[^\]]+\]\((\./[^)#]+)\)")
SECRET_LEAK_RE = re.compile(
    r"(sk-ant-[A-Za-z0-9_-]{12,}|sk-[A-Za-z0-9]{20,}|AIza[0-9A-Za-z_-]{20,}|ghp_[A-Za-z0-9]{20,})"
)
UNSAFE_EXEC_RE = re.compile(r"shell\s*=\s*True|os\.system\s*\(")


def parse_frontmatter(md_text: str) -> dict:
    if not md_text.startswith("---\n"):
        raise ValueError("SKILL.md must begin with YAML frontmatter ('---')")
    end = md_text.find("\n---\n", 4)
    if end == -1:
        raise ValueError("SKILL.md YAML frontmatter missing closing '---'")
    raw = md_text[4:end]
    fields: dict[str, str] = {}
    current_key = None
    for line in raw.splitlines():
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        if not line.startswith(" ") and ":" in line:
            key, val = line.split(":", 1)
            current_key = key.strip()
            val = val.strip()
            if val in (">-", "|", ">"):
                fields[current_key] = ""
            else:
                fields[current_key] = val.strip("\"'")
        elif current_key and line.startswith("  "):
            fields[current_key] = (fields[current_key] + " " + line.strip()).strip()
    return fields


skill_folders = sorted(p for p in skills_dir.iterdir() if p.is_dir() and not p.name.startswith("."))
assert skill_folders, f"No skill directories found under {skills_dir}"

manifest = []
for folder in skill_folders:
    skill_md = folder / "SKILL.md"
    assert skill_md.is_file(), f"Missing SKILL.md in {folder.name}"
    text = skill_md.read_text(encoding="utf-8")
    fm = parse_frontmatter(text)

    name = fm.get("name", "")
    desc = fm.get("description", "")
    assert name == folder.name, f"Frontmatter name '{name}' must match folder name '{folder.name}'"
    assert 1 <= len(name) <= 64 and NAME_RE.match(name), f"Invalid skill name '{name}'"
    assert "--" not in name, f"Consecutive hyphens not allowed in '{name}'"
    assert 20 <= len(desc) <= 1024, f"Invalid description length ({len(desc)}) in '{name}'"

    # Verify all relative links inside SKILL.md resolve within the skill package
    for rel_link in LINK_RE.findall(text):
        target = (folder / rel_link).resolve()
        assert str(target).startswith(str(folder)), f"Link escapes skill folder in {name}: {rel_link}"
        assert target.exists(), f"Broken relative link in {name}/SKILL.md: {rel_link}"

    # Byte-compile Python scripts and scan all files for secret leaks or unsafe shell=True
    file_count = 0
    for f in sorted(folder.rglob("*")):
        if f.is_dir() or "__pycache__" in f.parts or f.name.endswith(".pyc"):
            continue
        file_count += 1
        content = f.read_text(encoding="utf-8", errors="replace")
        assert not SECRET_LEAK_RE.search(content), f"Potential secret token detected in {f}"
        if f.suffix == ".py":
            py_compile.compile(str(f), doraise=True)
            # Disallow shell=True in actual code (collect_audit_targets.py only has regex literal)
            for idx, line in enumerate(content.splitlines(), start=1):
                if "re.compile" in line:
                    continue
                assert not UNSAFE_EXEC_RE.search(line), f"Unsafe shell execution in {f}:{idx}"

    # Package clean standalone ZIP for Agensi.io upload (SKILL.md at archive root)
    zip_path = out_dir / f"{name}.zip"
    with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for f in sorted(folder.rglob("*")):
            if f.is_dir() or "__pycache__" in f.parts or f.name.endswith((".pyc", ".DS_Store")):
                continue
            arcname = f.relative_to(folder).as_posix()
            zf.write(f, arcname)
    with zipfile.ZipFile(zip_path, "r") as zf_check:
        assert "SKILL.md" in zf_check.namelist(), f"SKILL.md must be at ZIP root in {zip_path}"

    manifest.append((name, file_count, zip_path.stat().st_size))

# Functional smoke tests on bundled helper scripts
with tempfile.TemporaryDirectory() as tmp:
    tmp_p = Path(tmp)

    # 1. tri_orchestrate.py --check-providers
    r1 = subprocess.run(
        [sys.executable, str(skills_dir / "tri-model-code-pipeline/scripts/tri_orchestrate.py"), "--check-providers"],
        capture_output=True, text=True, check=True
    )
    assert '"detected_count"' in r1.stdout

    # 2. check_review_verdict.py Contradiction Guard (must reject APPROVE + [DISPUTED], accept clean APPROVE)
    bad_rev = tmp_p / "bad.md"
    bad_rev.write_text("| Topic | Status | Note |\n|---|---|---|\n| Auth | [DISPUTED] | Bug |\nVERDICT: APPROVE\n", encoding="utf-8")
    r_bad = subprocess.run(
        [sys.executable, str(skills_dir / "anti-sycophancy-peer-review/scripts/check_review_verdict.py"), str(bad_rev)],
        capture_output=True, text=True
    )
    assert r_bad.returncode == 2, "Contradiction Guard should fail when APPROVE co-occurs with [DISPUTED]"

    good_rev = tmp_p / "good.md"
    good_rev.write_text("| Topic | Status | Note |\n|---|---|---|\n| Auth | [VERIFIED] | Checked |\nVERDICT: APPROVE\n", encoding="utf-8")
    r_good = subprocess.run(
        [sys.executable, str(skills_dir / "anti-sycophancy-peer-review/scripts/check_review_verdict.py"), str(good_rev)],
        capture_output=True, text=True
    )
    assert r_good.returncode == 0, f"Valid review rejected: {r_good.stderr}"

    # 3. parse_ide_diagnostics.py on JetBrains Inspection XML
    jb_xml = tmp_p / "NullPointer.xml"
    jb_xml.write_text(
        "<problems><problem><file>file://$PROJECT_DIR$/src/App.java</file><line>42</line>"
        "<problem_class severity='WARNING'>ConstantConditions</problem_class>"
        "<description>Method invocation may produce NullPointerException</description></problem></problems>",
        encoding="utf-8",
    )
    r_jb = subprocess.run(
        [sys.executable, str(skills_dir / "jetbrains-diagnostics-surgical-fixer/scripts/parse_ide_diagnostics.py"), str(jb_xml)],
        capture_output=True, text=True, check=True
    )
    assert "src/App.java" in r_jb.stdout and "ConstantConditions" in r_jb.stdout

    # 4. collect_audit_targets.py secret redaction check
    sample_py = tmp_p / "svc.py"
    sample_py.write_text('api_key = "super_secret_demo_value_123"\n', encoding="utf-8")
    r_scan = subprocess.run(
        [sys.executable, str(skills_dir / "tri-model-security-redteam-audit/scripts/collect_audit_targets.py"), "svc.py"],
        cwd=str(tmp_p), capture_output=True, text=True, check=True
    )
    assert "<REDACTED>" in r_scan.stdout and "super_secret_demo_value_123" not in r_scan.stdout

    # 5. verify_test_quality.py weak-test detection
    weak_test = tmp_p / "test_weak.py"
    weak_test.write_text("def test_noop():\n    assert True\n", encoding="utf-8")
    r_weak = subprocess.run(
        [sys.executable, str(skills_dir / "tri-model-tdd-regression-forge/scripts/verify_test_quality.py"), str(weak_test)],
        capture_output=True, text=True
    )
    assert r_weak.returncode == 2 and "TRIVIAL_ASSERT" in r_weak.stdout

    strong_test = tmp_p / "test_strong.py"
    strong_test.write_text("def test_math():\n    assert 2 + 3 == 5\n", encoding="utf-8")
    r_strong = subprocess.run(
        [sys.executable, str(skills_dir / "tri-model-tdd-regression-forge/scripts/verify_test_quality.py"), str(strong_test)],
        capture_output=True, text=True, check=True
    )
    assert "[PASS]" in r_strong.stdout

print(f"Validated & packaged {len(manifest)} Agensi-ready skills into {out_dir}:")
for name, count, size in manifest:
    print(f"  - {name}.zip ({count} files, {size:,} bytes)")
PYEOF
