#!/usr/bin/env python3
"""GoldLeaf ADR-to-Requirement Invariant & Regression-Lock Gate.

Enforces seven fail-closed mechanical locks across GoldLeaf:
  1. 100% ADR <-> REQUIREMENTS.md <-> TRACEABILITY.md completeness & status escalation.
  2. 100% implementing-symbol and test-file existence for ACTIVE / PARTIAL requirements.
  3. Declarative static invariant predicates (`docs/INVARIANT_CONTRACTS.json`: config
     defaults, ABI/bound assertions, structural prohibitions) plus ADR-reconciliation
     coupling whenever a predicate itself is edited or removed.
  4. Immutable upstream Folia base patches & protected ABI/SPI signature change coupling.
  5. Gate 9 test-weakening guard (blocks new `@Disabled`/`@Ignore`/deleted `@Test` on
     traced test files without a governing ADR update in the same diff).
  6. Diff-to-axis coupling with verified fresh JUnit test results (content-hashed Gradle
     receipt or configurable `--junit-dir` XML freshness check).
  7. Canonical `docs/DEFINITIONS.md` accuracy, Markdown link/anchor integrity, live
     code-registry non-drift (`DEF-001`..`DEF-005`), and normative deep-link coverage
     (`DEF-006`).

Stdlib Python 3.12+ only. Zero external dependencies. Fail-closed (`S-004`).
"""

from __future__ import annotations

import argparse
import dataclasses
import fnmatch
import hashlib
import json
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any

REQ_ID_RE = re.compile(r"\b(REQ-GL-[A-Z0-9]+-\d{3})\b")
ADR_ID_RE = re.compile(r"\b(goldleaf-ADR-\d{3})\b", re.IGNORECASE)
BACKTICK_RE = re.compile(r"`([^`\r\n]+)`")
ADR_STATUS_RE = re.compile(r"^\s*(?:[-*]\s+)?\*\*Status:\*\*\s*(.+?)\s*$", re.IGNORECASE | re.MULTILINE)
JAVA_CLASS_DECL_RE = re.compile(
    r"\b(?:public|protected|private|static|final|abstract|sealed|non-sealed|\s)+"
    r"(?:class|interface|record|enum)\s+([A-Z][A-Za-z0-9_]*)\b"
)
JAVA_FIELD_DECL_RE = re.compile(
    r"\b(?:public|protected|private)\s+(?:static\s+)?(?:final\s+)?(?:volatile\s+)?"
    r"(?:String|boolean|int|long|double|float|short|byte)\s+([a-zA-Z_][A-Za-z0-9_]*)\s*=\s*([^;]+);"
)
TEST_WEAKEN_PLUS_RE = re.compile(
    r"^\+(?!\+\+)\s*(?:@(?:Disabled|Ignore)\b|@unittest\.skip\w*\b|.*\b(?:Assumptions|Assume)\.assumeFalse\s*\()"
)
JAVA_TEST_ANNO_RE = re.compile(r"^[+-](?![+-]{2})\s*@(?:Test|ParameterizedTest|RepeatedTest)\b")
PY_TEST_DEF_RE = re.compile(r"^[+-](?![+-]{2})\s*def\s+test_[A-Za-z0-9_]+\s*\(")


@dataclasses.dataclass(frozen=True)
class TraceRow:
    req_id: str
    summary: str
    adrs: tuple[str, ...]
    impl_tokens: tuple[str, ...]
    test_tokens: tuple[str, ...]
    status: str  # ACTIVE | PARTIAL | PLANNED


@dataclasses.dataclass(frozen=True)
class Finding:
    rule_id: str
    severity: str  # ERROR | WARN
    req_id: str
    adr_id: str
    message: str
    location: str = ""


def _canonical_adr_id(raw: str) -> str:
    m = re.search(r"ADR-0*(\d+)", raw, re.IGNORECASE)
    if not m:
        return raw.strip()
    return f"goldleaf-ADR-{int(m.group(1)):03d}"


def strip_c_java_comments(text: str) -> str:
    """Removes // and /* ... */ comments while preserving string literals and newlines."""
    out: list[str] = []
    i = 0
    n = len(text)
    in_str: str | None = None
    while i < n:
        ch = text[i]
        if in_str is not None:
            out.append(ch)
            if ch == "\\" and i + 1 < n:
                out.append(text[i + 1])
                i += 2
                continue
            if ch == in_str:
                in_str = None
            i += 1
            continue
        if ch in ('"', "'"):
            in_str = ch
            out.append(ch)
            i += 1
            continue
        if ch == "/" and i + 1 < n and text[i + 1] == "/":
            i += 2
            while i < n and text[i] != "\n":
                i += 1
            continue
        if ch == "/" and i + 1 < n and text[i + 1] == "*":
            i += 2
            while i + 1 < n and not (text[i] == "*" and text[i + 1] == "/"):
                if text[i] == "\n":
                    out.append("\n")
                i += 1
            i += 2
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def discover_adrs(repo_root: Path) -> dict[str, tuple[Path, str]]:
    """Returns {canonical_adr_id: (path, status_line)} for all goldleaf-ADR-*.md files."""
    adr_dir = repo_root / "docs" / "adr"
    found: dict[str, tuple[Path, str]] = {}
    if not adr_dir.is_dir():
        return found
    for path in sorted(adr_dir.glob("goldleaf-ADR-*.md")):
        m = re.match(r"^(goldleaf-ADR-\d+)", path.name, re.IGNORECASE)
        if not m:
            continue
        adr_id = _canonical_adr_id(m.group(1))
        txt = path.read_text(encoding="utf-8", errors="replace")
        sm = ADR_STATUS_RE.search(txt[:1500])
        status = sm.group(1).strip() if sm else ""
        if not status:
            # Handle `## Status\n\nAccepted...` format (e.g. ADR-038)
            hm = re.search(r"^##\s+Status\s*\r?\n+\s*([^\r\n#]+)", txt[:1500], re.MULTILINE)
            if hm:
                status = hm.group(1).strip()
        found[adr_id] = (path, status)
    return found


def parse_requirements_md(req_path: Path) -> tuple[dict[str, str], set[str]]:
    """Parses REQUIREMENTS.md (table rows or bold bullets) -> ({req_id: line_text}, referenced_adr_ids)."""
    if not req_path.is_file():
        return {}, set()
    text = req_path.read_text(encoding="utf-8", errors="replace")
    reqs: dict[str, str] = {}
    adrs: set[str] = {_canonical_adr_id(a) for a in ADR_ID_RE.findall(text)}
    for line in text.splitlines():
        s = line.strip()
        if s.startswith("|") and "REQ-GL-" in s:
            cols = [c.strip() for c in s.strip("|").split("|")]
            if cols:
                m = REQ_ID_RE.search(cols[0])
                if m:
                    reqs[m.group(1)] = s
                    continue
        if "**REQ-GL-" in s:
            m = REQ_ID_RE.search(s)
            if m:
                reqs[m.group(1)] = s
    return reqs, adrs


def parse_traceability_md(trace_path: Path) -> tuple[list[TraceRow], list[Finding]]:
    """Parses docs/TRACEABILITY.md 6-column table into TraceRow records."""
    rows: list[TraceRow] = []
    findings: list[Finding] = []
    if not trace_path.is_file():
        findings.append(
            Finding(
                "GL-INV-001",
                "ERROR",
                "-",
                "-",
                f"Missing traceability matrix: {trace_path}",
                str(trace_path),
            )
        )
        return rows, findings

    seen_ids: set[str] = set()
    for lineno, raw in enumerate(trace_path.read_text(encoding="utf-8", errors="replace").splitlines(), 1):
        s = raw.strip()
        if not s.startswith("|") or "REQ-GL-" not in s:
            continue
        cols = [c.strip() for c in s.strip("|").split("|")]
        if len(cols) < 6:
            findings.append(
                Finding(
                    "GL-INV-002",
                    "ERROR",
                    cols[0] if cols else "-",
                    "-",
                    f"Malformed TRACEABILITY.md row (expected 6 columns, got {len(cols)})",
                    f"docs/TRACEABILITY.md:{lineno}",
                )
            )
            continue
        rm = REQ_ID_RE.search(cols[0])
        if not rm:
            continue
        req_id = rm.group(1)
        if req_id in seen_ids:
            findings.append(
                Finding(
                    "GL-INV-002",
                    "ERROR",
                    req_id,
                    "-",
                    f"Duplicate requirement row `{req_id}` in docs/TRACEABILITY.md",
                    f"docs/TRACEABILITY.md:{lineno}",
                )
            )
            continue
        seen_ids.add(req_id)

        summary = cols[1]
        adrs = tuple(dict.fromkeys(_canonical_adr_id(a) for a in ADR_ID_RE.findall(cols[2])))
        impl_tokens = tuple(dict.fromkeys(t.strip() for t in BACKTICK_RE.findall(cols[3]) if t.strip()))
        test_tokens = tuple(dict.fromkeys(t.strip() for t in BACKTICK_RE.findall(cols[4]) if t.strip()))
        status_tok = cols[5].strip("` ").upper()
        if status_tok not in ("ACTIVE", "PARTIAL", "PLANNED"):
            findings.append(
                Finding(
                    "GL-INV-002",
                    "ERROR",
                    req_id,
                    adrs[0] if adrs else "-",
                    f"Invalid status `{status_tok}` (must be ACTIVE, PARTIAL, or PLANNED)",
                    f"docs/TRACEABILITY.md:{lineno}",
                )
            )
            status_tok = "ACTIVE"
        rows.append(TraceRow(req_id, summary, adrs, impl_tokens, test_tokens, status_tok))
    return rows, findings


def build_symbol_index(repo_root: Path) -> tuple[dict[str, list[Path]], dict[str, list[Path]]]:
    """Indexes Java main classes and test classes by simple stem name."""
    main_idx: dict[str, list[Path]] = {}
    test_idx: dict[str, list[Path]] = {}
    for sub in ("folia-api/src/main/java", "folia-server/src/main/java", "storage-daemon/src/main/java"):
        base = repo_root / sub
        if base.is_dir():
            for jf in base.rglob("*.java"):
                main_idx.setdefault(jf.stem, []).append(jf)
    for sub in ("folia-api/src/test/java", "folia-server/src/test/java", "storage-daemon/src/test/java"):
        base = repo_root / sub
        if base.is_dir():
            for jf in base.rglob("*.java"):
                test_idx.setdefault(jf.stem, []).append(jf)
    return main_idx, test_idx


def _resolve_token_paths(
    token: str,
    repo_root: Path,
    symbol_idx: dict[str, list[Path]],
    fallback_idx: dict[str, list[Path]] | None = None,
) -> list[Path]:
    clean = token.split("#")[0].split("(")[0].strip()
    if not clean:
        return []
    direct = repo_root / clean
    if direct.is_file():
        return [direct]
    if "/" not in clean and "." not in clean:
        if clean in symbol_idx:
            return symbol_idx[clean]
        if fallback_idx and clean in fallback_idx:
            return fallback_idx[clean]
    return []


def _match_path_glob(rel_path: str, glob_pat: str) -> bool:
    """Matches POSIX relative paths against globs where `**/` matches zero or more directories."""
    norm_p = rel_path.replace("\\", "/").lstrip("/")
    norm_g = glob_pat.replace("\\", "/").lstrip("/")
    if fnmatch.fnmatch(norm_p, norm_g):
        return True
    if "**/" in norm_g:
        # Also allow `**/` to match zero directory segments (e.g. `spi/**/*.java` -> `spi/Foo.java`)
        collapsed = norm_g.replace("**/", "")
        if fnmatch.fnmatch(norm_p, collapsed):
            return True
    return False


def _extract_nested_java_field(java_text: str, nested_class: str, field_name: str) -> str | None:
    """Extracts the default initializer expression of `field_name` inside `nested_class`."""
    stripped = strip_c_java_comments(java_text)
    class_pat = re.compile(rf"\bclass\s+{re.escape(nested_class)}\b[^{{]*\{{")
    for m in class_pat.finditer(stripped):
        start = m.end()
        depth = 1
        i = start
        n = len(stripped)
        body_chars: list[str] = []
        # Collect only top-level lines inside nested_class (depth == 1) so sub-classes don't collide
        while i < n and depth > 0:
            ch = stripped[i]
            if ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    break
            elif depth == 1:
                body_chars.append(ch)
            i += 1
        body = "".join(body_chars)
        for fm in JAVA_FIELD_DECL_RE.finditer(body):
            if fm.group(1) == field_name:
                return fm.group(2).strip()
    return None


def _expand_repo_globs(repo_root: Path, globs: list[str]) -> list[Path]:
    matched: list[Path] = []
    seen: set[Path] = set()
    for pat in globs:
        for p in sorted(repo_root.glob(pat)):
            if p.is_file() and p not in seen:
                seen.add(p)
                matched.append(p)
    return matched


def _run_git(repo_root: Path, *args: str) -> tuple[int, str]:
    try:
        proc = subprocess.run(
            ["git", *args],
            cwd=repo_root,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            check=False,
        )
        return proc.returncode, proc.stdout
    except OSError:
        return 127, ""


def collect_git_diff_info(
    repo_root: Path,
    diff_base: str | None,
) -> tuple[set[str], dict[str, str], str]:
    """Returns (touched_rel_paths, per_file_unified_diff, head_sha)."""
    if not diff_base or diff_base.lower() == "none":
        return set(), {}, ""
    rc_head, head_out = _run_git(repo_root, "rev-parse", "HEAD")
    head_sha = head_out.strip() if rc_head == 0 else ""

    rc_names, names_out = _run_git(repo_root, "diff", "--name-only", diff_base)
    rc_untracked, untracked_out = _run_git(repo_root, "ls-files", "--others", "--exclude-standard")
    touched: set[str] = set()
    if rc_names == 0:
        for ln in names_out.splitlines():
            p = ln.strip().replace("\\", "/")
            if p:
                touched.add(p)
    if rc_untracked == 0:
        for ln in untracked_out.splitlines():
            p = ln.strip().replace("\\", "/")
            if p:
                touched.add(p)

    per_file_diff: dict[str, str] = {}
    rc_diff, diff_out = _run_git(repo_root, "diff", "--unified=0", diff_base)
    if rc_diff == 0 and diff_out:
        cur_file: str | None = None
        buf: list[str] = []
        for ln in diff_out.splitlines():
            if ln.startswith("diff --git "):
                if cur_file is not None:
                    per_file_diff[cur_file] = "\n".join(buf)
                parts = ln.split()
                cur_file = parts[3][2:] if len(parts) >= 4 and parts[3].startswith("b/") else None
                buf = [ln]
            elif cur_file is not None:
                buf.append(ln)
        if cur_file is not None:
            per_file_diff[cur_file] = "\n".join(buf)
    return touched, per_file_diff, head_sha


def compute_worktree_digest(repo_root: Path, diff_base: str = "HEAD") -> dict[str, Any]:
    """Computes deterministic content SHA-256 of HEAD + current diffs over code/docs."""
    _, head_out = _run_git(repo_root, "rev-parse", "HEAD")
    head_sha = head_out.strip()
    _, diff_out = _run_git(
        repo_root,
        "diff",
        diff_base,
        "--",
        "folia-api/src",
        "folia-server/src",
        "folia-server/native",
        "folia-server/minecraft-patches",
        "folia-server/paper-patches",
        "scripts",
        "docs/REQUIREMENTS.md",
        "docs/TRACEABILITY.md",
        "docs/DEFINITIONS.md",
        "docs/INVARIANT_CONTRACTS.json",
        "docs/adr",
    )
    h = hashlib.sha256()
    h.update(head_sha.encode("utf-8"))
    h.update(b"\n--DIFF--\n")
    h.update(diff_out.encode("utf-8"))
    # Include untracked source/test/doc files deterministically
    _, untracked = _run_git(
        repo_root,
        "ls-files",
        "--others",
        "--exclude-standard",
        "--",
        "folia-api/src",
        "folia-server/src",
        "folia-server/native",
        "scripts",
        "docs",
    )
    for rel in sorted(p.strip() for p in untracked.splitlines() if p.strip()):
        if "__pycache__/" in rel or rel.endswith((".pyc", ".pyo")):
            continue
        fp = repo_root / rel
        if fp.is_file():
            h.update(b"\n--NEW:" + rel.encode("utf-8") + b"--\n")
            h.update(fp.read_bytes())
    return {"head_sha": head_sha, "worktree_digest": h.hexdigest()}


def parse_junit_xml_dir(junit_dir: Path) -> dict[str, dict[str, Any]]:
    """Parses TEST-*.xml files in junit_dir -> {simple_class_name: stats}."""
    results: dict[str, dict[str, Any]] = {}
    if not junit_dir.is_dir():
        return results
    for xml_path in sorted(junit_dir.glob("TEST-*.xml")):
        try:
            tree = ET.parse(xml_path)
            root = tree.getroot()
        except (ET.ParseError, OSError):
            continue
        suites = [root] if root.tag == "testsuite" else list(root.findall("testsuite"))
        mtime = xml_path.stat().st_mtime
        for suite in suites:
            fqcn = str(suite.attrib.get("name") or "").strip()
            if not fqcn:
                continue
            simple = fqcn.split(".")[-1]
            entry = {
                "fqcn": fqcn,
                "tests": int(suite.attrib.get("tests", "0")),
                "failures": int(suite.attrib.get("failures", "0")),
                "errors": int(suite.attrib.get("errors", "0")),
                "skipped": int(suite.attrib.get("skipped", "0")),
                "mtime": mtime,
                "xml": str(xml_path),
            }
            # Also index any individual testcase classnames inside suites
            prev = results.get(simple)
            if prev is None or entry["mtime"] >= prev["mtime"]:
                results[simple] = entry
            tc_by_class: dict[str, dict[str, int]] = {}
            for tc in suite.findall("testcase"):
                tc_cls = str(tc.attrib.get("classname") or "").split(".")[-1]
                if not tc_cls or tc_cls == simple:
                    continue
                st = tc_by_class.setdefault(tc_cls, {"tests": 0, "failures": 0, "errors": 0, "skipped": 0})
                st["tests"] += 1
                if tc.find("failure") is not None:
                    st["failures"] += 1
                if tc.find("error") is not None:
                    st["errors"] += 1
                if tc.find("skipped") is not None:
                    st["skipped"] += 1
            for tc_cls, st in tc_by_class.items():
                if tc_cls not in results or mtime >= results[tc_cls]["mtime"]:
                    results[tc_cls] = {
                        "fqcn": tc_cls,
                        **st,
                        "mtime": mtime,
                        "xml": str(xml_path),
                    }
    return results


def _collect_junit_results(repo_root: Path, junit_dir: Path) -> dict[str, dict[str, Any]]:
    """Merges JUnit XML results from primary junit_dir and sibling Gradle subproject test-results dirs."""
    dirs: list[Path] = [junit_dir]
    seen: set[Path] = {junit_dir.resolve()} if junit_dir.exists() else set()
    for subproject in ("folia-api", "storage-daemon", "goldleaf-replay", "bluemap-lca-addon"):
        cand = repo_root / subproject / "build" / "test-results" / "test"
        if cand.is_dir():
            resolved = cand.resolve()
            if resolved not in seen:
                seen.add(resolved)
                dirs.append(cand)
    merged: dict[str, dict[str, Any]] = {}
    for d in dirs:
        for cls_name, rec in parse_junit_xml_dir(d).items():
            prev = merged.get(cls_name)
            if prev is None or rec["mtime"] >= prev["mtime"]:
                merged[cls_name] = rec
    return merged


def write_test_receipt(repo_root: Path, junit_dir: Path, receipt_path: Path, diff_base: str = "HEAD") -> int:
    """Emits content-hashed test-freshness receipt after Gradle test execution (DSN-1 fix)."""
    digest_info = compute_worktree_digest(repo_root, diff_base=diff_base)
    junit_results = _collect_junit_results(repo_root, junit_dir)
    payload = {
        "schema_version": 1,
        "generated_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "head_sha": digest_info["head_sha"],
        "worktree_digest": digest_info["worktree_digest"],
        "junit_dir": str(junit_dir),
        "test_classes": {
            k: {
                "tests": v["tests"],
                "failures": v["failures"],
                "errors": v["errors"],
                "skipped": v["skipped"],
            }
            for k, v in sorted(junit_results.items())
        },
    }
    receipt_path.parent.mkdir(parents=True, exist_ok=True)
    receipt_path.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")
    print(f"Wrote test freshness receipt: {receipt_path} ({len(junit_results)} test classes)")
    return 0


def _modified_adr_ids(touched_files: set[str]) -> set[str]:
    out: set[str] = set()
    for rel in touched_files:
        if rel.startswith("docs/adr/"):
            m = ADR_ID_RE.search(rel)
            if m:
                out.add(_canonical_adr_id(m.group(1)))
    return out


def _check_contracts_adr_reconciliation(
    repo_root: Path,
    contracts_rel: str,
    current_contracts: dict[str, Any],
    diff_base: str | None,
    modified_adrs: set[str],
) -> list[Finding]:
    """Lock 3b: editing/removing a predicate in INVARIANT_CONTRACTS.json requires editing its governing ADR."""
    findings: list[Finding] = []
    if not diff_base or diff_base.lower() == "none":
        return findings
    rc, base_text = _run_git(repo_root, "show", f"{diff_base}:{contracts_rel}")
    if rc != 0 or not base_text.strip():
        # Newly created INVARIANT_CONTRACTS.json in this diff — no prior baseline to reconcile
        return findings
    try:
        base_contracts = json.loads(base_text)
    except json.JSONDecodeError:
        return findings

    for section in ("config_defaults", "source_assertions", "forbid_patterns", "immutable_files", "contract_surfaces"):
        old_by_id = {item["id"]: item for item in base_contracts.get(section, []) if isinstance(item, dict) and "id" in item}
        new_by_id = {item["id"]: item for item in current_contracts.get(section, []) if isinstance(item, dict) and "id" in item}
        for cid, old_item in old_by_id.items():
            new_item = new_by_id.get(cid)
            if new_item is None or new_item != old_item:
                adr_id = _canonical_adr_id(str(old_item.get("adr_id", "")))
                sec_adrs = {_canonical_adr_id(a) for a in old_item.get("secondary_adrs", [])}
                allowed = {adr_id} | sec_adrs
                if not (allowed & modified_adrs):
                    action = "removed" if new_item is None else "modified"
                    findings.append(
                        Finding(
                            "GL-INV-012",
                            "ERROR",
                            str(old_item.get("req_id", "-")),
                            adr_id,
                            f"Contract predicate `{cid}` was {action} in `{contracts_rel}` without updating governing ADR `{adr_id}` in the same diff",
                            contracts_rel,
                        )
                    )
    return findings


def _check_adr_status_escalation(
    adrs_on_disk: dict[str, tuple[Path, str]],
    trace_rows: list[TraceRow],
) -> list[Finding]:
    findings: list[Finding] = []
    rows_by_adr: dict[str, list[TraceRow]] = {}
    for row in trace_rows:
        for a in row.adrs:
            rows_by_adr.setdefault(a, []).append(row)
    for adr_id, (adr_path, status_text) in sorted(adrs_on_disk.items()):
        low = status_text.lower()
        is_fully_implemented = (
            "accepted" in low
            and "implemented" in low
            and "partially" not in low
            and "pending" not in low
            and "proposed" not in low
        )
        if not is_fully_implemented:
            continue
        linked = rows_by_adr.get(adr_id, [])
        if linked and all(r.status == "PLANNED" for r in linked):
            findings.append(
                Finding(
                    "GL-INV-005",
                    "ERROR",
                    linked[0].req_id,
                    adr_id,
                    f"ADR `{adr_id}` has status `{status_text}` (Implemented) but all traced requirements remain `PLANNED`",
                    str(adr_path.name),
                )
            )
    return findings


def evaluate_all(
    repo_root: Path,
    junit_dir: Path,
    receipt_path: Path | None,
    diff_base: str | None,
    verify_test_results: bool,
    verify_all_tests: bool,
    require_receipt: bool,
) -> tuple[list[Finding], dict[str, Any]]:
    findings: list[Finding] = []
    req_path = repo_root / "docs" / "REQUIREMENTS.md"
    trace_path = repo_root / "docs" / "TRACEABILITY.md"
    contracts_rel = "docs/INVARIANT_CONTRACTS.json"
    contracts_path = repo_root / contracts_rel

    # --- Lock 1: ADR <-> REQUIREMENTS.md <-> TRACEABILITY.md completeness ---
    adrs_on_disk = discover_adrs(repo_root)
    if not adrs_on_disk:
        findings.append(Finding("GL-INV-001", "ERROR", "-", "-", "No goldleaf-ADR-*.md files found under docs/adr/", "docs/adr"))
    if not req_path.is_file():
        findings.append(Finding("GL-INV-001", "ERROR", "-", "-", "Missing docs/REQUIREMENTS.md", "docs/REQUIREMENTS.md"))

    reqs_in_spec, adrs_in_spec = parse_requirements_md(req_path)
    trace_rows, trace_parse_findings = parse_traceability_md(trace_path)
    findings.extend(trace_parse_findings)

    traced_by_id = {r.req_id: r for r in trace_rows}
    adrs_in_trace: set[str] = set()
    for row in trace_rows:
        adrs_in_trace.update(row.adrs)

    for req_id in sorted(reqs_in_spec):
        if req_id not in traced_by_id:
            findings.append(
                Finding("GL-INV-003", "ERROR", req_id, "-", f"Requirement `{req_id}` in REQUIREMENTS.md is missing from TRACEABILITY.md", "docs/TRACEABILITY.md")
            )
    for req_id in sorted(traced_by_id):
        if req_id not in reqs_in_spec:
            findings.append(
                Finding("GL-INV-003", "ERROR", req_id, traced_by_id[req_id].adrs[0] if traced_by_id[req_id].adrs else "-", f"Requirement `{req_id}` in TRACEABILITY.md is not defined in REQUIREMENTS.md", "docs/REQUIREMENTS.md")
            )

    for adr_id in sorted(adrs_on_disk):
        if adr_id not in adrs_in_spec:
            findings.append(
                Finding("GL-INV-004", "ERROR", "-", adr_id, f"Orphan ADR `{adr_id}` is not referenced by any requirement in REQUIREMENTS.md", f"docs/adr/{adrs_on_disk[adr_id][0].name}")
            )
        if adr_id not in adrs_in_trace:
            findings.append(
                Finding("GL-INV-004", "ERROR", "-", adr_id, f"Orphan ADR `{adr_id}` has no traced requirement row in TRACEABILITY.md", f"docs/adr/{adrs_on_disk[adr_id][0].name}")
            )
    for adr_id in sorted(adrs_in_trace):
        if adr_id not in adrs_on_disk:
            findings.append(
                Finding("GL-INV-004", "ERROR", "-", adr_id, f"TRACEABILITY.md references non-existent ADR `{adr_id}`", "docs/TRACEABILITY.md")
            )

    findings.extend(_check_adr_status_escalation(adrs_on_disk, trace_rows))

    # --- Lock 2: Implementing symbol & test existence for ACTIVE / PARTIAL rows ---
    main_idx, test_idx = build_symbol_index(repo_root)
    row_impl_files: dict[str, set[str]] = {}
    row_test_files: dict[str, set[str]] = {}
    test_file_to_rows: dict[str, list[TraceRow]] = {}
    impl_file_to_rows: dict[str, list[TraceRow]] = {}

    for row in trace_rows:
        primary_adr = row.adrs[0] if row.adrs else "-"
        enforce_existence = row.status in ("ACTIVE", "PARTIAL")
        if row.status == "ACTIVE" and not row.test_tokens:
            findings.append(
                Finding("GL-INV-007", "ERROR", row.req_id, primary_adr, f"ACTIVE requirement `{row.req_id}` has zero automated tests listed", "docs/TRACEABILITY.md")
            )
        impl_set: set[str] = set()
        for tok in row.impl_tokens:
            paths = _resolve_token_paths(tok, repo_root, main_idx, fallback_idx=test_idx)
            if not paths and enforce_existence:
                findings.append(
                    Finding("GL-INV-006", "ERROR", row.req_id, primary_adr, f"Implementing symbol/file `{tok}` for `{row.req_id}` ({row.status}) does not exist on disk", "docs/TRACEABILITY.md")
                )
            for p in paths:
                rel = p.relative_to(repo_root).as_posix()
                impl_set.add(rel)
                impl_file_to_rows.setdefault(rel, []).append(row)
        row_impl_files[row.req_id] = impl_set

        test_set: set[str] = set()
        for tok in row.test_tokens:
            paths = _resolve_token_paths(tok, repo_root, test_idx, fallback_idx=main_idx)
            if not paths and enforce_existence:
                findings.append(
                    Finding("GL-INV-007", "ERROR", row.req_id, primary_adr, f"Test symbol/file `{tok}` for `{row.req_id}` ({row.status}) does not exist on disk", "docs/TRACEABILITY.md")
                )
            for p in paths:
                rel = p.relative_to(repo_root).as_posix()
                test_set.add(rel)
                test_file_to_rows.setdefault(rel, []).append(row)
        row_test_files[row.req_id] = test_set

    # --- Lock 3: Declarative static invariant predicates (`INVARIANT_CONTRACTS.json`) ---
    contracts: dict[str, Any] = {}
    if not contracts_path.is_file():
        findings.append(Finding("GL-INV-008", "ERROR", "-", "-", f"Missing invariant contracts file: {contracts_rel}", contracts_rel))
    else:
        try:
            contracts = json.loads(contracts_path.read_text(encoding="utf-8"))
        except json.JSONDecodeError as exc:
            findings.append(Finding("GL-INV-008", "ERROR", "-", "-", f"Invalid JSON in {contracts_rel}: {exc}", contracts_rel))

    # 3a. config_defaults
    file_text_cache: dict[str, str] = {}

    def _read_cached(rel: str) -> str | None:
        if rel not in file_text_cache:
            fp = repo_root / rel
            if not fp.is_file():
                return None
            file_text_cache[rel] = fp.read_text(encoding="utf-8", errors="replace")
        return file_text_cache[rel]

    for pred in contracts.get("config_defaults", []):
        cid = pred["id"]
        req_id = pred["req_id"]
        adr_id = _canonical_adr_id(pred["adr_id"])
        rel = pred["file"]
        nested = pred["nested_class"]
        field = pred["field"]
        expected = pred["expected"]
        if req_id not in traced_by_id:
            findings.append(Finding("GL-INV-008", "ERROR", req_id, adr_id, f"Contract `{cid}` references unknown requirement `{req_id}`", contracts_rel))
        if adr_id not in adrs_on_disk:
            findings.append(Finding("GL-INV-008", "ERROR", req_id, adr_id, f"Contract `{cid}` references non-existent ADR `{adr_id}`", contracts_rel))
        txt = _read_cached(rel)
        if txt is None:
            findings.append(Finding("GL-INV-009", "ERROR", req_id, adr_id, f"Contract `{cid}` target file `{rel}` missing", rel))
            continue
        actual = _extract_nested_java_field(txt, nested, field)
        if actual != expected:
            findings.append(
                Finding(
                    "GL-INV-009",
                    "ERROR",
                    req_id,
                    adr_id,
                    f"Locked config default `{nested}.{field}` drifted (expected `{expected}`, found `{actual}`). "
                    f"Restore default or update BOTH `{adr_id}` and `{contracts_rel}`.",
                    rel,
                )
            )

    # 3b. source_assertions
    for pred in contracts.get("source_assertions", []):
        cid = pred["id"]
        req_id = pred["req_id"]
        adr_id = _canonical_adr_id(pred["adr_id"])
        rel = pred["file"]
        pat = pred["regex"]
        txt = _read_cached(rel)
        if txt is None:
            findings.append(Finding("GL-INV-010", "ERROR", req_id, adr_id, f"Source assertion `{cid}` target file `{rel}` missing", rel))
            continue
        if not re.search(pat, txt):
            findings.append(
                Finding(
                    "GL-INV-010",
                    "ERROR",
                    req_id,
                    adr_id,
                    f"Locked source invariant `{cid}` failed in `{rel}`: {pred.get('description', pat)}. "
                    f"Restore invariant or update BOTH `{adr_id}` and `{contracts_rel}`.",
                    rel,
                )
            )

    # 3c. forbid_patterns
    for pred in contracts.get("forbid_patterns", []):
        cid = pred["id"]
        req_id = pred["req_id"]
        adr_id = _canonical_adr_id(pred["adr_id"])
        pat = re.compile(pred["regex"])
        strip_comm = bool(pred.get("strip_comments", True))
        for fp in _expand_repo_globs(repo_root, list(pred.get("globs", []))):
            rel = fp.relative_to(repo_root).as_posix()
            raw = _read_cached(rel) or ""
            scan_txt = strip_c_java_comments(raw) if strip_comm else raw
            m = pat.search(scan_txt)
            if m:
                line_no = scan_txt.count("\n", 0, m.start()) + 1
                findings.append(
                    Finding(
                        "GL-INV-011",
                        "ERROR",
                        req_id,
                        adr_id,
                        f"Forbidden pattern `{cid}` matched `{m.group(0).strip()}`: {pred.get('description', '')}",
                        f"{rel}:{line_no}",
                    )
                )

    # --- Git Diff Locks (Locks 3d, 4, 5, 6) ---
    touched_files, per_file_diff, head_sha = collect_git_diff_info(repo_root, diff_base)
    modified_adrs = _modified_adr_ids(touched_files)

    # Lock 3d: editing/removing contract predicates requires editing governing ADR
    if contracts_rel in touched_files and contracts:
        findings.extend(
            _check_contracts_adr_reconciliation(repo_root, contracts_rel, contracts, diff_base, modified_adrs)
        )

    # Lock 4a: immutable upstream Folia base patches
    for imm in contracts.get("immutable_files", []):
        imm_path = imm["path"]
        if imm_path in touched_files:
            adr_id = _canonical_adr_id(imm["adr_id"])
            if adr_id not in modified_adrs:
                findings.append(
                    Finding(
                        "GL-INV-013",
                        "ERROR",
                        imm["req_id"],
                        adr_id,
                        f"Immutable upstream patch `{imm_path}` modified without updating `{adr_id}` ({imm.get('description', '')})",
                        imm_path,
                    )
                )

    # Lock 4b: protected ABI / Layer-1 SPI signature change requires governing ADR update
    for surf in contracts.get("contract_surfaces", []):
        if not surf.get("require_adr_on_signature_change", True):
            continue
        sig_re = re.compile(surf["signature_regex"])
        allowed_adrs = {_canonical_adr_id(surf["adr_id"])} | {_canonical_adr_id(a) for a in surf.get("secondary_adrs", [])}
        for rel in sorted(touched_files):
            if not any(_match_path_glob(rel, g) for g in surf.get("globs", [])):
                continue
            diff_txt = per_file_diff.get(rel, "")
            if not diff_txt:
                continue
            sig_hits = [ln for ln in diff_txt.splitlines() if sig_re.search(ln)]
            if sig_hits and not (allowed_adrs & modified_adrs):
                findings.append(
                    Finding(
                        "GL-INV-014",
                        "ERROR",
                        surf["req_id"],
                        _canonical_adr_id(surf["adr_id"]),
                        f"Contract surface `{surf['id']}` (`{rel}`) altered public ABI/SPI signature without updating governing ADR ({', '.join(sorted(allowed_adrs))})",
                        rel,
                    )
                )

    # Lock 5: Gate 9 test-weakening guard on traced test files
    for rel in sorted(touched_files):
        linked_rows = test_file_to_rows.get(rel)
        if not linked_rows:
            continue
        diff_txt = per_file_diff.get(rel, "")
        if not diff_txt:
            continue
        governing_adrs = {a for r in linked_rows for a in r.adrs}
        if governing_adrs & modified_adrs:
            continue
        primary_req = linked_rows[0].req_id
        primary_adr = linked_rows[0].adrs[0] if linked_rows[0].adrs else "-"
        weaken_hits = [ln for ln in diff_txt.splitlines() if TEST_WEAKEN_PLUS_RE.search(ln)]
        if weaken_hits:
            findings.append(
                Finding(
                    "GL-INV-015",
                    "ERROR",
                    primary_req,
                    primary_adr,
                    f"Gate 9 test-weakening detected in `{rel}` (`{weaken_hits[0].strip()}`) without updating governing ADR `{primary_adr}`",
                    rel,
                )
            )
        if rel.endswith(".java"):
            added_tests = sum(1 for ln in diff_txt.splitlines() if ln.startswith("+") and JAVA_TEST_ANNO_RE.search(ln))
            removed_tests = sum(1 for ln in diff_txt.splitlines() if ln.startswith("-") and JAVA_TEST_ANNO_RE.search(ln))
        elif rel.endswith(".py"):
            added_tests = sum(1 for ln in diff_txt.splitlines() if ln.startswith("+") and PY_TEST_DEF_RE.search(ln))
            removed_tests = sum(1 for ln in diff_txt.splitlines() if ln.startswith("-") and PY_TEST_DEF_RE.search(ln))
        else:
            added_tests = removed_tests = 0
        if removed_tests > added_tests:
            findings.append(
                Finding(
                    "GL-INV-015",
                    "ERROR",
                    primary_req,
                    primary_adr,
                    f"Gate 9 test deletion detected in `{rel}` (removed {removed_tests} test(s), added {added_tests}) without updating governing ADR `{primary_adr}`",
                    rel,
                )
            )

    # --- Lock 6: Diff-to-axis coupling + fresh verified test results ---
    affected_rows: list[TraceRow] = []
    seen_aff: set[str] = set()
    if verify_all_tests:
        affected_rows = [r for r in trace_rows if r.status == "ACTIVE"]
    else:
        for rel in sorted(touched_files):
            for r in impl_file_to_rows.get(rel, []) + test_file_to_rows.get(rel, []):
                if r.status in ("ACTIVE", "PARTIAL") and r.req_id not in seen_aff:
                    seen_aff.add(r.req_id)
                    affected_rows.append(r)

    verified_test_classes: list[str] = []
    if verify_test_results or verify_all_tests or require_receipt:
        receipt_data: dict[str, Any] | None = None
        receipt_valid = False
        if receipt_path and receipt_path.is_file():
            try:
                receipt_data = json.loads(receipt_path.read_text(encoding="utf-8"))
                live_digest = compute_worktree_digest(repo_root, diff_base=diff_base or "HEAD")["worktree_digest"]
                if receipt_data.get("worktree_digest") == live_digest:
                    receipt_valid = True
                elif require_receipt:
                    findings.append(
                        Finding(
                            "GL-INV-016",
                            "ERROR",
                            "-",
                            "-",
                            f"Test freshness receipt `{receipt_path}` is stale (worktree changed since last Gradle test run). Re-run `./gradlew :folia-server:test`.",
                            str(receipt_path),
                        )
                    )
            except (OSError, json.JSONDecodeError) as exc:
                if require_receipt:
                    findings.append(
                        Finding("GL-INV-016", "ERROR", "-", "-", f"Unreadable test freshness receipt `{receipt_path}`: {exc}", str(receipt_path))
                    )
        elif require_receipt:
            findings.append(
                Finding(
                    "GL-INV-016",
                    "ERROR",
                    "-",
                    "-",
                    f"Missing required test freshness receipt `{receipt_path}`. Run `./gradlew :folia-server:test`.",
                    str(receipt_path),
                )
            )

        required_java_tests: dict[str, list[TraceRow]] = {}
        for row in affected_rows:
            for tok in row.test_tokens:
                if "/" not in tok and "." not in tok and not tok.endswith("Suite"):
                    required_java_tests.setdefault(tok, []).append(row)

        if required_java_tests:
            if not junit_dir.is_dir():
                findings.append(
                    Finding(
                        "GL-INV-017",
                        "ERROR",
                        affected_rows[0].req_id,
                        affected_rows[0].adrs[0] if affected_rows[0].adrs else "-",
                        f"JUnit test-results directory `{junit_dir}` does not exist. Run `./gradlew :folia-server:test` before verification.",
                        str(junit_dir),
                    )
                )
            else:
                junit_results = _collect_junit_results(repo_root, junit_dir)
                newest_touched_mtime = 0.0
                for rel in touched_files:
                    if rel.endswith((".java", ".c", ".h", ".patch", ".kts", ".py")):
                        fp = repo_root / rel
                        if fp.is_file():
                            newest_touched_mtime = max(newest_touched_mtime, fp.stat().st_mtime)

                for test_cls, linked in sorted(required_java_tests.items()):
                    req0 = linked[0].req_id
                    adr0 = linked[0].adrs[0] if linked[0].adrs else "-"
                    rec = junit_results.get(test_cls)
                    if rec is None:
                        findings.append(
                            Finding(
                                "GL-INV-018",
                                "ERROR",
                                req0,
                                adr0,
                                f"Missing JUnit XML test result for affected requirement `{req0}` test `{test_cls}`. "
                                f"Run `./gradlew :folia-server:test --tests \"*{test_cls}\"`.",
                                str(junit_dir),
                            )
                        )
                        continue
                    if rec["tests"] <= 0 or rec["failures"] > 0 or rec["errors"] > 0 or rec["skipped"] > 0:
                        findings.append(
                            Finding(
                                "GL-INV-018",
                                "ERROR",
                                req0,
                                adr0,
                                f"Test `{test_cls}` for `{req0}` did not pass cleanly "
                                f"(tests={rec['tests']}, failures={rec['failures']}, errors={rec['errors']}, skipped={rec['skipped']}).",
                                rec["xml"],
                            )
                        )
                        continue
                    # Freshness: valid content-hashed receipt supersedes mtime heuristic (DSN-1)
                    if not receipt_valid and newest_touched_mtime > 0.0 and rec["mtime"] + 0.001 < newest_touched_mtime:
                        findings.append(
                            Finding(
                                "GL-INV-019",
                                "ERROR",
                                req0,
                                adr0,
                                f"Stale JUnit XML for `{test_cls}` (older than modified source files). "
                                f"Re-run `./gradlew :folia-server:test --tests \"*{test_cls}\" --rerun-tasks`.",
                                rec["xml"],
                            )
                        )
                        continue
                    verified_test_classes.append(test_cls)

    # --- Lock 7: Canonical Definitions, Link Integrity & Non-Drift Gate (`DEF-001`..`DEF-006`) ---
    scripts_dir = Path(__file__).resolve().parent
    if str(scripts_dir) not in sys.path:
        sys.path.insert(0, str(scripts_dir))
    import check_goldleaf_definitions as defs_gate

    defs_findings, defs_summary = defs_gate.evaluate_all(repo_root)
    for df in defs_findings:
        if df.severity == "ERROR":
            findings.append(
                Finding(
                    df.rule_id,
                    "ERROR",
                    "REQ-GL-ARCH-003",
                    "goldleaf-ADR-001",
                    df.message,
                    df.location,
                )
            )

    summary = {
        "repo_root": str(repo_root),
        "head_sha": head_sha,
        "adrs_total": len(adrs_on_disk),
        "requirements_total": len(trace_rows),
        "requirements_active": sum(1 for r in trace_rows if r.status == "ACTIVE"),
        "requirements_partial": sum(1 for r in trace_rows if r.status == "PARTIAL"),
        "requirements_planned": sum(1 for r in trace_rows if r.status == "PLANNED"),
        "config_default_predicates": len(contracts.get("config_defaults", [])),
        "source_assertions": len(contracts.get("source_assertions", [])),
        "forbid_patterns": len(contracts.get("forbid_patterns", [])),
        "definitions_count": defs_summary["definitions_count"],
        "definitions_warnings": defs_summary["warnings"],
        "touched_files": len(touched_files),
        "affected_requirements": [r.req_id for r in affected_rows],
        "verified_test_classes": verified_test_classes,
        "errors": sum(1 for f in findings if f.severity == "ERROR"),
        "warnings": sum(1 for f in findings if f.severity == "WARN"),
    }
    return findings, summary


def parse_args(argv: list[str]) -> argparse.Namespace:
    default_root = Path(os.environ.get("GOLDLEAF_REPO_ROOT") or Path(__file__).resolve().parent.parent)
    p = argparse.ArgumentParser(description="GoldLeaf ADR-to-Requirement Invariant & Regression-Lock Gate")
    p.add_argument("--repo-root", type=Path, default=default_root, help="GoldLeaf repository root (default: script parent)")
    p.add_argument("--junit-dir", type=Path, default=None, help="JUnit XML results directory (or GOLDLEAF_JUNIT_DIR)")
    p.add_argument("--receipt", type=Path, default=None, help="Gradle test-freshness receipt JSON path (or GOLDLEAF_TEST_RECEIPT)")
    p.add_argument("--diff-base", default="HEAD", help="Git ref to diff against (`HEAD`, `origin/ver/26.3.x`, or `none`)")
    p.add_argument("--verify-test-results", action="store_true", help="Verify fresh passing JUnit XML for all affected ACTIVE/PARTIAL requirements")
    p.add_argument("--verify-all-tests", action="store_true", help="Verify passing JUnit XML for ALL ACTIVE requirements regardless of diff")
    p.add_argument("--require-receipt", action="store_true", help="Require content-hashed Gradle test-freshness receipt matching current diff")
    p.add_argument("--write-receipt", action="store_true", help="Write content-hashed test-freshness receipt from JUnit XML dir and exit")
    p.add_argument("--json-out", type=Path, default=None, help="Optional JSON report output path")
    p.add_argument("--verbose", action="store_true", help="Print detailed gate summary")
    return p.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(sys.argv[1:] if argv is None else argv)
    repo_root = args.repo_root.resolve()
    junit_dir = (
        args.junit_dir
        or (Path(os.environ["GOLDLEAF_JUNIT_DIR"]) if os.environ.get("GOLDLEAF_JUNIT_DIR") else repo_root / "folia-server" / "build" / "test-results" / "test")
    )
    receipt_path = (
        args.receipt
        or (Path(os.environ["GOLDLEAF_TEST_RECEIPT"]) if os.environ.get("GOLDLEAF_TEST_RECEIPT") else repo_root / "build" / "reports" / "goldleaf-invariants" / "test-freshness-receipt.json")
    )

    if args.write_receipt:
        return write_test_receipt(repo_root, junit_dir, receipt_path, diff_base=args.diff_base)

    findings, summary = evaluate_all(
        repo_root=repo_root,
        junit_dir=junit_dir,
        receipt_path=receipt_path,
        diff_base=args.diff_base,
        verify_test_results=args.verify_test_results,
        verify_all_tests=args.verify_all_tests,
        require_receipt=args.require_receipt,
    )

    if args.json_out is not None:
        args.json_out.parent.mkdir(parents=True, exist_ok=True)
        payload = {
            "summary": summary,
            "findings": [dataclasses.asdict(f) for f in findings],
        }
        args.json_out.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")

    if args.verbose or summary["errors"] > 0:
        print(
            f"GoldLeaf Invariant Gate: {summary['adrs_total']} ADRs | "
            f"{summary['requirements_total']} REQs "
            f"({summary['requirements_active']} ACTIVE, {summary['requirements_partial']} PARTIAL, {summary['requirements_planned']} PLANNED) | "
            f"{summary['config_default_predicates']} config defaults, "
            f"{summary['source_assertions']} source assertions, "
            f"{summary['forbid_patterns']} prohibitions | "
            f"errors={summary['errors']}"
        )
        if args.verbose and summary["affected_requirements"]:
            print(f"  Affected requirements ({len(summary['affected_requirements'])}): {', '.join(summary['affected_requirements'][:20])}")
        if args.verbose and summary["verified_test_classes"]:
            print(f"  Verified test classes ({len(summary['verified_test_classes'])}): {', '.join(summary['verified_test_classes'][:20])}")

    for f in findings:
        loc = f" [{f.location}]" if f.location else ""
        print(f"  [{f.severity}] {f.rule_id} ({f.req_id} / {f.adr_id}){loc}: {f.message}", file=sys.stderr)

    if summary["errors"] == 0:
        print("PASS: GoldLeaf ADR-to-Requirement Invariant Gate cleared (0 errors).")
        return 0
    print(f"FAIL: GoldLeaf Invariant Gate found {summary['errors']} error(s).", file=sys.stderr)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
