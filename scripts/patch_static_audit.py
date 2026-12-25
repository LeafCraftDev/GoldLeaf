#!/usr/bin/env python3
"""Patch-hunk-scoped static analysis and diagnostic filter for GoldLeaf.

Parses GoldLeaf-authored unified diff patches (folia-api, folia-server
minecraft-patches, and folia-server paper-patches), applies GoldLeaf
architectural & hygiene rules strictly to added (`+`) lines, optionally
filters external javac / SpotBugs / clang-tidy diagnostics to those added
lines, and emits SARIF 2.1.0 (for GitHub Code Scanning) plus SonarQube
Generic Issue Import JSON (for `sonar.externalIssuesReportPaths`).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable, Sequence

# Minimum numeric patch prefix considered GoldLeaf-authored (vs Folia base patches).
DEFAULT_GOLDLEAF_MIN_PATCH: dict[str, int] = {
    "folia-api/paper-patches/features": 5,
    "folia-server/minecraft-patches/features": 11,
    "folia-server/paper-patches/features": 7,
}

# Maps each patch directory to the applied source root inside the repository.
PATCH_DIR_TO_APPLIED_ROOT: dict[str, str] = {
    "folia-api/paper-patches/features": "paper-api",
    "folia-server/minecraft-patches/features": "folia-server/src/minecraft/java",
    "folia-server/paper-patches/features": "paper-server",
}

HUNK_HEADER_RE = re.compile(r"^@@ -(\d+)(?:,(\d+))? \+(\d+|_)(?:,(\d+))? @@")
SUPPRESS_RE = re.compile(r"goldleaf-audit-ok:\s*([A-Za-z0-9_,-]+)")
LAYER1_PATCH_RE = re.compile(r"Paper-Layer-1", re.IGNORECASE)
PATCH_NUM_PREFIX_RE = re.compile(r"(^|/)(\d{4})-(?=[^/]+\.patch$)")

# Rule regexes
RE_GOLDLEAF_PKG = re.compile(r"\bdev\.leafcraft\.goldleaf\b")
RE_DEBUG_STDIO = re.compile(r"\bSystem\.(?:out|err)\.print(?:ln|f)?\s*\(|\.\s*printStackTrace\s*\(")
RE_CATCH_INTERRUPTED = re.compile(r"\bcatch\s*\([^)]*\bInterruptedException\b")
RE_INTERRUPT_RESTORE = re.compile(r"Thread\.currentThread\(\)\.interrupt\(\)|\bthrow\b")
RE_BLOCKING_SLEEP = re.compile(r"\bThread\.sleep\s*\(")
RE_BLOCKING_FILES_IO = re.compile(r"\bFiles\.(?:read|write)[A-Za-z]*\s*\(")
RE_EMPTY_CATCH_SINGLE = re.compile(r"\bcatch\s*\(([^)]+)\)\s*\{\s*\}")
RE_CATCH_OPEN = re.compile(r"\bcatch\s*\(([^)]+)\)\s*\{\s*$")

# External tool diagnostic regexes
JAVAC_DIAG_RE = re.compile(
    r"^(?P<file>(?:[A-Za-z]:)?[^:\r\n]+\.java):(?P<line>\d+):[ \t]*(?P<sev>error|warning):[ \t]*(?P<msg>\S[^\r\n]*)$"
)
JAVAC_LINT_TAG_RE = re.compile(r"^\[([A-Za-z0-9_.-]+)\][ \t]*(\S[^\r\n]*)$")
CLANG_TIDY_RE = re.compile(
    r"^(?P<file>(?:[A-Za-z]:)?[^:\r\n]+\.(?:c|h)):(?P<line>\d+):(?P<col>\d+):[ \t]*(?P<sev>error|warning):[ \t]*(?P<msg>\S[^\r\n]*)$"
)


@dataclass(frozen=True)
class RuleSpec:
    rule_id: str
    name: str
    sarif_level: str  # "error" | "warning" | "note"
    sonar_severity: str  # "BLOCKER" | "CRITICAL" | "MAJOR" | "MINOR" | "INFO"
    sonar_type: str  # "BUG" | "VULNERABILITY" | "CODE_SMELL"
    description: str


RULES: dict[str, RuleSpec] = {
    "GL-PATCH-001": RuleSpec(
        rule_id="GL-PATCH-001",
        name="Layer1ThinSpiBoundary",
        sarif_level="warning",
        sonar_severity="MAJOR",
        sonar_type="CODE_SMELL",
        description=(
            "Layer 1 upstream-candidate patches (Paper-Layer-1-*) should not "
            "reference dev.leafcraft.goldleaf internals directly (goldleaf-ADR-001)."
        ),
    ),
    "GL-PATCH-002": RuleSpec(
        rule_id="GL-PATCH-002",
        name="PatchDebugConsoleOutput",
        sarif_level="error",
        sonar_severity="MAJOR",
        sonar_type="CODE_SMELL",
        description=(
            "Avoid System.out/System.err printing or printStackTrace() in patch "
            "hunks; use structured logging instead (S-004)."
        ),
    ),
    "GL-PATCH-003": RuleSpec(
        rule_id="GL-PATCH-003",
        name="PatchSwallowedInterruptedException",
        sarif_level="error",
        sonar_severity="CRITICAL",
        sonar_type="BUG",
        description=(
            "Catch blocks handling InterruptedException in patches must restore "
            "the interrupt status via Thread.currentThread().interrupt() or rethrow."
        ),
    ),
    "GL-PATCH-004": RuleSpec(
        rule_id="GL-PATCH-004",
        name="PatchThreadSleepOnTickPath",
        sarif_level="error",
        sonar_severity="CRITICAL",
        sonar_type="BUG",
        description=(
            "Avoid blocking Thread.sleep() in minecraft-patches hunks "
            "(S-005 / region-threading safety)."
        ),
    ),
    "GL-PATCH-007": RuleSpec(
        rule_id="GL-PATCH-007",
        name="PatchSyncFileIoOnTickPath",
        sarif_level="warning",
        sonar_severity="MAJOR",
        sonar_type="BUG",
        description=(
            "Synchronous java.nio.file.Files read/write added in minecraft-patches; "
            "verify off-tick execution or opt-in diagnostic gating (S-005)."
        ),
    ),
    "GL-PATCH-005": RuleSpec(
        rule_id="GL-PATCH-005",
        name="PatchEmptyCatchBlock",
        sarif_level="error",
        sonar_severity="MAJOR",
        sonar_type="BUG",
        description=(
            "Do not silently swallow exceptions in empty catch blocks; log, "
            "rethrow, or document with an explicit 'ignored' parameter (S-004)."
        ),
    ),
    "GL-PATCH-006": RuleSpec(
        rule_id="GL-PATCH-006",
        name="OversizedPatchHunk",
        sarif_level="note",
        sonar_severity="MINOR",
        sonar_type="CODE_SMELL",
        description=(
            "Large patch hunks increase upstream rebase friction; consider "
            "extracting logic behind a thin Layer 1 SPI (goldleaf-ADR-001)."
        ),
    ),
    "GL-JAVAC-PATCH": RuleSpec(
        rule_id="GL-JAVAC-PATCH",
        name="JavacDiagnosticOnPatchLine",
        sarif_level="warning",
        sonar_severity="MAJOR",
        sonar_type="CODE_SMELL",
        description="Compiler (-Xlint / Error Prone) diagnostic landing on a GoldLeaf patch '+' line.",
    ),
    "GL-SPOTBUGS-PATCH": RuleSpec(
        rule_id="GL-SPOTBUGS-PATCH",
        name="SpotBugsFindingOnPatchLine",
        sarif_level="warning",
        sonar_severity="MAJOR",
        sonar_type="BUG",
        description="SpotBugs bytecode diagnostic landing on a GoldLeaf patch '+' line.",
    ),
    "GL-CLANG-TIDY": RuleSpec(
        rule_id="GL-CLANG-TIDY",
        name="ClangTidyNativeDiagnostic",
        sarif_level="warning",
        sonar_severity="MAJOR",
        sonar_type="BUG",
        description="clang-tidy static analysis finding in folia-server/native C11 sources.",
    ),
}


@dataclass(frozen=True)
class AddedLine:
    patch_rel: str
    patch_line: int
    target_rel: str
    target_line: int | None
    text: str
    is_layer1: bool
    is_minecraft_patch: bool


@dataclass(frozen=True)
class PatchHunk:
    patch_rel: str
    header_patch_line: int
    target_rel: str
    added_lines: tuple[AddedLine, ...]


@dataclass(frozen=True)
class Finding:
    rule_id: str
    file_path: str
    line: int
    message: str
    sarif_level: str
    sonar_severity: str
    sonar_type: str
    engine_id: str = "goldleaf-patch-audit"
    fingerprint_key: str | None = None


def is_goldleaf_patch(patch_dir_rel: str, patch_name: str, include_all: bool = False) -> bool:
    if include_all:
        return True
    prefix = patch_name[:4]
    if not prefix.isdigit():
        return False
    min_num = DEFAULT_GOLDLEAF_MIN_PATCH.get(patch_dir_rel, 1)
    return int(prefix) >= min_num


def resolve_target_path(patch_dir_rel: str, raw_b_path: str) -> str:
    cleaned = raw_b_path.strip()
    if cleaned.startswith("b/"):
        cleaned = cleaned[2:]
    applied_root = PATCH_DIR_TO_APPLIED_ROOT.get(patch_dir_rel, "")
    if not applied_root:
        return cleaned
    if cleaned.startswith(applied_root + "/"):
        return cleaned
    return f"{applied_root}/{cleaned}"


def parse_patch_file(
    patch_path: Path,
    repo_root: Path,
    patch_dir_rel: str,
) -> list[PatchHunk]:
    """Parse a unified diff patch file into structured PatchHunk records."""
    patch_rel = patch_path.relative_to(repo_root).as_posix()
    is_layer1 = bool(LAYER1_PATCH_RE.search(patch_path.name))
    is_mc = "minecraft-patches" in patch_dir_rel

    hunks: list[PatchHunk] = []
    current_target: str | None = None
    in_hunk = False
    hunk_header_line = 0
    target_line_cursor: int | None = None
    current_added: list[AddedLine] = []

    def flush_hunk() -> None:
        nonlocal current_added
        if in_hunk and current_target is not None and current_added:
            hunks.append(
                PatchHunk(
                    patch_rel=patch_rel,
                    header_patch_line=hunk_header_line,
                    target_rel=current_target,
                    added_lines=tuple(current_added),
                )
            )
        current_added = []

    lines = patch_path.read_text(encoding="utf-8", errors="replace").splitlines()
    for idx, raw in enumerate(lines, start=1):
        if raw.startswith("+++ "):
            flush_hunk()
            in_hunk = False
            b_path = raw[4:].split("\t", 1)[0].strip()
            if b_path == "/dev/null":
                current_target = None
            else:
                current_target = resolve_target_path(patch_dir_rel, b_path)
            continue

        if raw.startswith("--- ") or raw.startswith("diff --git "):
            flush_hunk()
            in_hunk = False
            continue

        hunk_match = HUNK_HEADER_RE.match(raw)
        if hunk_match:
            flush_hunk()
            in_hunk = True
            hunk_header_line = idx
            new_start = hunk_match.group(3)
            target_line_cursor = None if new_start == "_" else int(new_start)
            continue

        if not in_hunk or current_target is None:
            continue

        if raw.startswith("+") and not raw.startswith("+++"):
            current_added.append(
                AddedLine(
                    patch_rel=patch_rel,
                    patch_line=idx,
                    target_rel=current_target,
                    target_line=target_line_cursor,
                    text=raw[1:],
                    is_layer1=is_layer1,
                    is_minecraft_patch=is_mc,
                )
            )
            if target_line_cursor is not None:
                target_line_cursor += 1
        elif raw.startswith(" "):
            if target_line_cursor is not None:
                target_line_cursor += 1
        elif raw.startswith("-") and not raw.startswith("---"):
            pass
        elif raw.startswith("\\ No newline"):
            pass
        else:
            # End of diff body (e.g. git format-patch footer)
            flush_hunk()
            in_hunk = False

    flush_hunk()
    return hunks


def _is_suppressed(text: str, rule_id: str) -> bool:
    match = SUPPRESS_RE.search(text)
    if not match:
        return False
    tokens = {t.strip() for t in match.group(1).split(",") if t.strip()}
    return rule_id in tokens or "ALL" in tokens


def _strip_line_comment(code: str) -> str:
    idx = code.find("//")
    return code[:idx] if idx >= 0 else code


def _is_comment_only(code: str) -> bool:
    stripped = code.strip()
    return (
        not stripped
        or stripped.startswith("//")
        or stripped.startswith("/*")
        or stripped.startswith("*")
    )


def _normalize_patch_identity(file_path: str) -> str:
    """Strip the leading 4-digit patch sequence prefix so renumbering preserves SARIF identity."""
    if not file_path.endswith(".patch"):
        return file_path
    return PATCH_NUM_PREFIX_RE.sub(r"\1", file_path)


def _sarif_partial_fingerprints(finding: Finding) -> dict[str, str]:
    if finding.fingerprint_key is not None:
        raw_key = finding.fingerprint_key
    elif finding.file_path.endswith(".patch"):
        raw_key = f"{finding.rule_id}|{_normalize_patch_identity(finding.file_path)}|{finding.message}"
    else:
        raw_key = f"{finding.rule_id}|{finding.file_path}|{finding.line}|{finding.message}"
    digest = hashlib.sha256(raw_key.encode("utf-8")).hexdigest()[:32]
    return {
        "primaryLocationLineHash": f"{digest}:1",
        "goldleafPatchHunk/v1": digest,
    }


def audit_hunks(hunks: Sequence[PatchHunk], max_hunk_lines: int = 120) -> list[Finding]:
    findings: list[Finding] = []
    oversized_occurrence: dict[tuple[str, str], int] = {}

    for hunk in hunks:
        if len(hunk.added_lines) > max_hunk_lines and not any(
            _is_suppressed(item.text, "GL-PATCH-006") for item in hunk.added_lines
        ):
            spec = RULES["GL-PATCH-006"]
            patch_slug = _normalize_patch_identity(hunk.patch_rel)
            occ_key = (patch_slug, hunk.target_rel)
            occ = oversized_occurrence.get(occ_key, 0) + 1
            oversized_occurrence[occ_key] = occ
            findings.append(
                Finding(
                    rule_id=spec.rule_id,
                    file_path=hunk.patch_rel,
                    line=hunk.header_patch_line,
                    message=(
                        f"Patch hunk adds {len(hunk.added_lines)} lines to {hunk.target_rel} "
                        f"(threshold: {max_hunk_lines}). Consider moving logic behind a thin Layer 1 SPI."
                    ),
                    sarif_level=spec.sarif_level,
                    sonar_severity=spec.sonar_severity,
                    sonar_type=spec.sonar_type,
                    fingerprint_key=f"{spec.rule_id}|{patch_slug}|{hunk.target_rel}|{occ}",
                )
            )

        added = hunk.added_lines
        n = len(added)
        for i, item in enumerate(added):
            raw_text = item.text
            if _is_comment_only(raw_text):
                continue
            code = _strip_line_comment(raw_text)

            # GL-PATCH-001: Layer 1 thin-SPI boundary
            if item.is_layer1 and RE_GOLDLEAF_PKG.search(code) and not _is_suppressed(raw_text, "GL-PATCH-001"):
                spec = RULES["GL-PATCH-001"]
                findings.append(
                    Finding(
                        rule_id=spec.rule_id,
                        file_path=item.patch_rel,
                        line=item.patch_line,
                        message=(
                            f"Layer 1 patch references dev.leafcraft.goldleaf directly in {item.target_rel}; "
                            "keep Paper-Layer-1 patches free of GoldLeaf product packages (goldleaf-ADR-001)."
                        ),
                        sarif_level=spec.sarif_level,
                        sonar_severity=spec.sonar_severity,
                        sonar_type=spec.sonar_type,
                    )
                )

            # GL-PATCH-002: System.out / System.err / printStackTrace (exempt CLI Main.java)
            if (
                not item.target_rel.endswith("/Main.java")
                and RE_DEBUG_STDIO.search(code)
                and not _is_suppressed(raw_text, "GL-PATCH-002")
            ):
                spec = RULES["GL-PATCH-002"]
                findings.append(
                    Finding(
                        rule_id=spec.rule_id,
                        file_path=item.patch_rel,
                        line=item.patch_line,
                        message=(
                            f"Direct console output or printStackTrace() added in {item.target_rel}; "
                            "use a logger instead."
                        ),
                        sarif_level=spec.sarif_level,
                        sonar_severity=spec.sonar_severity,
                        sonar_type=spec.sonar_type,
                    )
                )

            # GL-PATCH-003: Swallowed InterruptedException
            if RE_CATCH_INTERRUPTED.search(code) and not _is_suppressed(raw_text, "GL-PATCH-003"):
                window = "\n".join(added[j].text for j in range(i, min(n, i + 8)))
                if not RE_INTERRUPT_RESTORE.search(window):
                    spec = RULES["GL-PATCH-003"]
                    findings.append(
                        Finding(
                            rule_id=spec.rule_id,
                            file_path=item.patch_rel,
                            line=item.patch_line,
                            message=(
                                f"InterruptedException caught in {item.target_rel} without restoring "
                                "Thread.currentThread().interrupt() or rethrowing."
                            ),
                            sarif_level=spec.sarif_level,
                            sonar_severity=spec.sonar_severity,
                            sonar_type=spec.sonar_type,
                        )
                    )

            # GL-PATCH-004: Thread.sleep on minecraft-patches tick paths
            if (
                item.is_minecraft_patch
                and RE_BLOCKING_SLEEP.search(code)
                and not _is_suppressed(raw_text, "GL-PATCH-004")
            ):
                spec = RULES["GL-PATCH-004"]
                findings.append(
                    Finding(
                        rule_id=spec.rule_id,
                        file_path=item.patch_rel,
                        line=item.patch_line,
                        message=(
                            f"Blocking Thread.sleep() added in minecraft-patch {item.target_rel}; "
                            "verify off-tick execution or annotate with '// goldleaf-audit-ok: GL-PATCH-004'."
                        ),
                        sarif_level=spec.sarif_level,
                        sonar_severity=spec.sonar_severity,
                        sonar_type=spec.sonar_type,
                    )
                )

            # GL-PATCH-007: Synchronous Files read/write on minecraft-patches tick paths
            if (
                item.is_minecraft_patch
                and RE_BLOCKING_FILES_IO.search(code)
                and not _is_suppressed(raw_text, "GL-PATCH-007")
            ):
                spec = RULES["GL-PATCH-007"]
                findings.append(
                    Finding(
                        rule_id=spec.rule_id,
                        file_path=item.patch_rel,
                        line=item.patch_line,
                        message=(
                            f"Synchronous Files read/write added in minecraft-patch {item.target_rel}; "
                            "verify off-tick or opt-in diagnostic gating or annotate with "
                            "'// goldleaf-audit-ok: GL-PATCH-007'."
                        ),
                        sarif_level=spec.sarif_level,
                        sonar_severity=spec.sonar_severity,
                        sonar_type=spec.sonar_type,
                    )
                )

            # GL-PATCH-005: Empty catch block (single-line or immediately closed next line)
            if not _is_suppressed(raw_text, "GL-PATCH-005"):
                single_m = RE_EMPTY_CATCH_SINGLE.search(code)
                if single_m and "ignored" not in single_m.group(1):
                    spec = RULES["GL-PATCH-005"]
                    findings.append(
                        Finding(
                            rule_id=spec.rule_id,
                            file_path=item.patch_rel,
                            line=item.patch_line,
                            message=(
                                f"Empty catch block added in {item.target_rel}; handle/log the exception "
                                "or name the variable 'ignored' with rationale."
                            ),
                            sarif_level=spec.sarif_level,
                            sonar_severity=spec.sonar_severity,
                            sonar_type=spec.sonar_type,
                        )
                    )
                else:
                    open_m = RE_CATCH_OPEN.search(code)
                    if (
                        open_m
                        and "ignored" not in open_m.group(1)
                        and i + 1 < n
                        and added[i + 1].text.strip() == "}"
                    ):
                        spec = RULES["GL-PATCH-005"]
                        findings.append(
                            Finding(
                                rule_id=spec.rule_id,
                                file_path=item.patch_rel,
                                line=item.patch_line,
                                message=(
                                    f"Empty catch block added in {item.target_rel}; handle/log the exception "
                                    "or name the variable 'ignored' with rationale."
                                ),
                                sarif_level=spec.sarif_level,
                                sonar_severity=spec.sonar_severity,
                                sonar_type=spec.sonar_type,
                            )
                        )

    return findings


def build_target_line_index(hunks: Sequence[PatchHunk]) -> dict[tuple[str, int], AddedLine]:
    """Index (applied_target_rel, applied_line) -> AddedLine for fast hunk filtering."""
    index: dict[tuple[str, int], AddedLine] = {}
    for hunk in hunks:
        for item in hunk.added_lines:
            if item.target_line is not None:
                index[(item.target_rel, item.target_line)] = item
    return index


def _normalize_repo_path(raw_path: str, repo_root: Path) -> str:
    p = Path(raw_path.strip())
    if p.is_absolute():
        try:
            return p.resolve().relative_to(repo_root.resolve()).as_posix()
        except ValueError:
            return p.as_posix()
    return p.as_posix().lstrip("./")


def filter_javac_log(
    log_path: Path,
    repo_root: Path,
    line_index: dict[tuple[str, int], AddedLine],
) -> list[Finding]:
    findings: list[Finding] = []
    if not log_path.is_file():
        return findings
    spec = RULES["GL-JAVAC-PATCH"]
    for raw in log_path.read_text(encoding="utf-8", errors="replace").splitlines():
        m = JAVAC_DIAG_RE.match(raw.strip())
        if not m:
            continue
        rel = _normalize_repo_path(m.group("file"), repo_root)
        line_no = int(m.group("line"))
        matched = line_index.get((rel, line_no))
        if matched is None:
            continue
        sev = m.group("sev")
        msg = m.group("msg").strip()
        tag_m = JAVAC_LINT_TAG_RE.match(msg)
        tag = f"[{tag_m.group(1)}] " if tag_m else ""
        body = tag_m.group(2) if tag_m else msg
        findings.append(
            Finding(
                rule_id=spec.rule_id,
                file_path=matched.patch_rel,
                line=matched.patch_line,
                message=f"javac {tag}{body} ({rel}:{line_no})",
                sarif_level="error" if sev == "error" else "warning",
                sonar_severity="CRITICAL" if sev == "error" else "MAJOR",
                sonar_type="BUG" if sev == "error" else "CODE_SMELL",
            )
        )
    return findings


def filter_spotbugs_xml(
    xml_path: Path,
    line_index: dict[tuple[str, int], AddedLine],
) -> list[Finding]:
    findings: list[Finding] = []
    if not xml_path.is_file():
        return findings
    spec = RULES["GL-SPOTBUGS-PATCH"]
    tree = ET.parse(xml_path)
    root = tree.getroot()
    # Build suffix lookup so SpotBugs package-relative sourcepath matches applied paths.
    by_suffix: dict[tuple[str, int], AddedLine] = {}
    for (target_rel, line_no), added in line_index.items():
        for marker in ("src/minecraft/java/", "src/main/java/", "src/test/java/"):
            if marker in target_rel:
                suffix = target_rel.split(marker, 1)[1]
                by_suffix[(suffix, line_no)] = added

    for bug in root.findall(".//BugInstance"):
        bug_type = bug.attrib.get("type", "SPOTBUGS")
        priority = int(bug.attrib.get("priority", "2"))
        long_msg_el = bug.find("LongMessage")
        msg = long_msg_el.text.strip() if long_msg_el is not None and long_msg_el.text else bug_type
        src_line = bug.find("SourceLine")
        if src_line is None:
            continue
        sourcepath = src_line.attrib.get("sourcepath", "")
        start_str = src_line.attrib.get("start")
        if not sourcepath or not start_str or not start_str.isdigit():
            continue
        line_no = int(start_str)
        matched = by_suffix.get((sourcepath, line_no))
        if matched is None:
            continue
        findings.append(
            Finding(
                rule_id=spec.rule_id,
                file_path=matched.patch_rel,
                line=matched.patch_line,
                message=f"SpotBugs [{bug_type}] {msg} ({matched.target_rel}:{line_no})",
                sarif_level="error" if priority == 1 else "warning",
                sonar_severity="CRITICAL" if priority == 1 else "MAJOR",
                sonar_type="BUG",
            )
        )
    return findings


def parse_clang_tidy_log(log_path: Path, repo_root: Path) -> list[Finding]:
    findings: list[Finding] = []
    if not log_path.is_file():
        return findings
    spec = RULES["GL-CLANG-TIDY"]
    seen: set[tuple[str, int, str, str]] = set()
    for raw in log_path.read_text(encoding="utf-8", errors="replace").splitlines():
        m = CLANG_TIDY_RE.match(raw.strip())
        if not m:
            continue
        rel = _normalize_repo_path(m.group("file"), repo_root)
        if not rel.startswith("folia-server/native/"):
            continue
        line_no = int(m.group("line"))
        sev = m.group("sev")
        raw_msg = m.group("msg").strip()
        if not raw_msg.endswith("]"):
            continue
        lb = raw_msg.rfind("[")
        if lb <= 0:
            continue
        check = raw_msg[lb + 1 : -1].strip()
        msg = raw_msg[:lb].strip()
        if not check or not msg:
            continue
        key = (rel, line_no, check, msg)
        if key in seen:
            continue
        seen.add(key)
        findings.append(
            Finding(
                rule_id=spec.rule_id,
                file_path=rel,
                line=line_no,
                message=f"clang-tidy [{check}] {msg}",
                sarif_level="error" if sev == "error" else "warning",
                sonar_severity="CRITICAL" if sev == "error" else "MAJOR",
                sonar_type="BUG",
                engine_id="clang-tidy",
            )
        )
    return findings


def to_sarif(findings: Sequence[Finding]) -> dict:
    rules_payload = [
        {
            "id": spec.rule_id,
            "name": spec.name,
            "shortDescription": {"text": spec.description},
            "defaultConfiguration": {"level": spec.sarif_level},
        }
        for spec in RULES.values()
    ]
    results_payload = [
        {
            "ruleId": f.rule_id,
            "level": f.sarif_level,
            "message": {"text": f.message},
            "partialFingerprints": _sarif_partial_fingerprints(f),
            "locations": [
                {
                    "physicalLocation": {
                        "artifactLocation": {"uri": f.file_path},
                        "region": {"startLine": max(1, f.line)},
                    }
                }
            ],
        }
        for f in findings
    ]
    return {
        "$schema": "https://json.schemastore.org/sarif-2.1.0.json",
        "version": "2.1.0",
        "runs": [
            {
                "tool": {
                    "driver": {
                        "name": "GoldLeaf Patch Static Audit",
                        "informationUri": "https://github.com/LeafCraftDev/GoldLeaf",
                        "rules": rules_payload,
                    }
                },
                "results": results_payload,
            }
        ],
    }


def to_sonar_generic_issues(
    findings: Sequence[Finding],
    *,
    include_patches: bool = False,
) -> dict:
    # SonarCloud only accepts external issues on files indexed by a language
    # analyzer (Java, C/C++, Python, etc.). Keep `.patch` findings in SARIF for
    # GitHub Code Scanning PR annotations unless explicitly requested.
    issues = [
        {
            "engineId": f.engine_id,
            "ruleId": f.rule_id,
            "severity": f.sonar_severity,
            "type": f.sonar_type,
            "primaryLocation": {
                "message": f.message,
                "filePath": f.file_path,
                "textRange": {"startLine": max(1, f.line)},
            },
        }
        for f in findings
        if include_patches or not f.file_path.endswith(".patch")
    ]
    return {"issues": issues}


def collect_hunks(repo_root: Path, include_all_patches: bool = False) -> list[PatchHunk]:
    hunks: list[PatchHunk] = []
    for patch_dir_rel in DEFAULT_GOLDLEAF_MIN_PATCH:
        patch_dir = repo_root / patch_dir_rel
        if not patch_dir.is_dir():
            continue
        for patch_file in sorted(patch_dir.glob("*.patch")):
            if not is_goldleaf_patch(patch_dir_rel, patch_file.name, include_all=include_all_patches):
                continue
            hunks.extend(parse_patch_file(patch_file, repo_root, patch_dir_rel))
    return hunks


def run_audit(
    repo_root: Path,
    *,
    include_all_patches: bool = False,
    max_hunk_lines: int = 120,
    javac_logs: Iterable[Path] = (),
    spotbugs_xmls: Iterable[Path] = (),
    clang_tidy_logs: Iterable[Path] = (),
) -> tuple[list[PatchHunk], list[Finding]]:
    hunks = collect_hunks(repo_root, include_all_patches=include_all_patches)
    findings = audit_hunks(hunks, max_hunk_lines=max_hunk_lines)
    line_index = build_target_line_index(hunks)
    for log_path in javac_logs:
        findings.extend(filter_javac_log(log_path, repo_root, line_index))
    for xml_path in spotbugs_xmls:
        findings.extend(filter_spotbugs_xml(xml_path, line_index))
    for tidy_log in clang_tidy_logs:
        findings.extend(parse_clang_tidy_log(tidy_log, repo_root))
    findings.sort(key=lambda f: (f.file_path, f.line, f.rule_id))
    return hunks, findings


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--repo-root",
        type=Path,
        default=Path(__file__).resolve().parents[1],
        help="Path to the GoldLeaf repository root.",
    )
    parser.add_argument(
        "--all-patches",
        action="store_true",
        help="Audit all patches including upstream Folia patches.",
    )
    parser.add_argument(
        "--max-hunk-lines",
        type=int,
        default=120,
        help="Threshold for GL-PATCH-006 oversized patch hunk advisory.",
    )
    parser.add_argument(
        "--javac-log",
        type=Path,
        action="append",
        default=[],
        help="Optional javac log file to filter strictly to GoldLeaf patch '+' lines.",
    )
    parser.add_argument(
        "--spotbugs-xml",
        type=Path,
        action="append",
        default=[],
        help="Optional SpotBugs XML report to filter strictly to GoldLeaf patch '+' lines.",
    )
    parser.add_argument(
        "--clang-tidy-log",
        type=Path,
        action="append",
        default=[],
        help="Optional clang-tidy log file for folia-server/native C11 sources.",
    )
    parser.add_argument(
        "--sarif",
        type=Path,
        default=None,
        help="Output path for SARIF 2.1.0 JSON report.",
    )
    parser.add_argument(
        "--sonar-json",
        type=Path,
        default=None,
        help="Output path for SonarQube Generic Issue Import JSON report.",
    )
    parser.add_argument(
        "--fail-on-error",
        action="store_true",
        help="Exit with code 1 if any error-level findings are reported.",
    )
    args = parser.parse_args(argv)

    hunks, findings = run_audit(
        args.repo_root,
        include_all_patches=args.all_patches,
        max_hunk_lines=args.max_hunk_lines,
        javac_logs=args.javac_log,
        spotbugs_xmls=args.spotbugs_xml,
        clang_tidy_logs=args.clang_tidy_log,
    )

    if args.sarif is not None:
        args.sarif.parent.mkdir(parents=True, exist_ok=True)
        args.sarif.write_text(json.dumps(to_sarif(findings), indent=2) + "\n", encoding="utf-8")

    if args.sonar_json is not None:
        args.sonar_json.parent.mkdir(parents=True, exist_ok=True)
        args.sonar_json.write_text(
            json.dumps(to_sonar_generic_issues(findings), indent=2) + "\n", encoding="utf-8"
        )

    errors = [f for f in findings if f.sarif_level == "error"]
    warnings = [f for f in findings if f.sarif_level == "warning"]
    notes = [f for f in findings if f.sarif_level == "note"]
    total_added = sum(len(h.added_lines) for h in hunks)

    print(
        f"GoldLeaf patch static audit: {len(hunks)} hunks ({total_added} '+' lines) -> "
        f"{len(errors)} errors, {len(warnings)} warnings, {len(notes)} notes"
    )
    for f in findings:
        print(f"  [{f.sarif_level.upper()}] {f.rule_id} {f.file_path}:{f.line} - {f.message}")

    if args.fail_on_error and errors:
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
