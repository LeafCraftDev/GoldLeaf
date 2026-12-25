#!/usr/bin/env python3
"""Deterministic CycloneDX 1.5 SBOM and native-binary provenance generator for GoldLeaf.

Reads a built GoldLeaf Paperclip or Bundler JAR (plus the C11 source directory) using only
the Python standard library and emits:
  1. A CycloneDX 1.5 JSON SBOM listing the root GoldLeaf artifact, every Maven library entry
     recorded in META-INF/libraries.list, and every bundled native shared library under
     META-INF/native/ (inspecting nested server JARs when present).
  2. A native-provenance.json manifest hashing all C11 sources under folia-server/native/
     and all bundled native binaries so third parties can audit native provenance.
"""

from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import io
import json
import pathlib
import platform
import shutil
import subprocess
import sys
import uuid
import zipfile
from typing import Any

NATIVE_BINARY_SUFFIXES = (".so", ".dll", ".dylib")
NATIVE_SOURCE_SUFFIXES = (".c", ".h")


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: pathlib.Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(1024 * 1024)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def detect_compiler_versions() -> dict[str, str]:
    versions: dict[str, str] = {}
    for tool in (
        "gcc",
        "clang",
        "aarch64-linux-gnu-gcc",
        "x86_64-w64-mingw32-gcc",
        "java",
    ):
        resolved = shutil.which(tool)
        if not resolved:
            continue
        flag = "-version" if tool == "java" else "--version"
        try:
            proc = subprocess.run(
                [resolved, flag],
                capture_output=True,
                text=True,
                timeout=10,
                check=False,
            )
            combined = (proc.stdout or proc.stderr or "").strip()
            first_line = combined.splitlines()[0].strip() if combined else "unknown"
            versions[tool] = first_line
        except (OSError, subprocess.SubprocessError) as exc:
            versions[tool] = f"error: {exc}"
    return versions


def parse_paperclip_libraries_list(content: str) -> list[dict[str, Any]]:
    """Parse Paperclip META-INF/libraries.list rows: '<sha256>\\t<g:a:v[:c]>\\t<relpath>'."""
    components: list[dict[str, Any]] = []
    for raw_line in content.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split("\t")
        if len(parts) < 2:
            continue
        sha_hex = parts[0].strip().lower()
        coords = parts[1].strip()
        coord_parts = coords.split(":")
        if len(coord_parts) < 3:
            continue
        group_id, artifact_id, version = coord_parts[0], coord_parts[1], coord_parts[2]
        classifier = coord_parts[3] if len(coord_parts) >= 4 else None
        purl = f"pkg:maven/{group_id}/{artifact_id}@{version}"
        if classifier:
            purl += f"?classifier={classifier}"
        entry: dict[str, Any] = {
            "type": "library",
            "group": group_id,
            "name": artifact_id,
            "version": version,
            "purl": purl,
            "bom-ref": purl,
        }
        if len(sha_hex) == 64 and all(c in "0123456789abcdef" for c in sha_hex):
            entry["hashes"] = [{"alg": "SHA-256", "content": sha_hex}]
        if len(parts) >= 3 and parts[2].strip():
            entry["properties"] = [
                {"name": "paperclip:path", "value": parts[2].strip()}
            ]
        components.append(entry)
    return components


def scan_jar_for_metadata(
    jar_path: pathlib.Path,
) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    """Return (maven_components, bundled_natives) discovered inside a JAR and nested version JARs."""
    if not jar_path.is_file():
        raise FileNotFoundError(f"JAR does not exist: {jar_path}")

    maven_components: list[dict[str, Any]] = []
    bundled_natives: list[dict[str, Any]] = []

    def _inspect_zip(zf: zipfile.ZipFile, origin_label: str, depth: int) -> None:
        names = sorted(zf.namelist())
        if "META-INF/libraries.list" in names and not maven_components:
            raw_list = zf.read("META-INF/libraries.list").decode("utf-8", errors="replace")
            maven_components.extend(parse_paperclip_libraries_list(raw_list))

        for name in names:
            if name.endswith("/"):
                continue
            lower = name.lower()
            if name.startswith("META-INF/native/") and lower.endswith(NATIVE_BINARY_SUFFIXES):
                payload = zf.read(name)
                bundled_natives.append(
                    {
                        "archive_path": name,
                        "origin": origin_label,
                        "size_bytes": len(payload),
                        "sha256": sha256_bytes(payload),
                    }
                )
            elif (
                depth == 0
                and name.startswith("META-INF/versions/")
                and lower.endswith(".jar")
            ):
                nested_bytes = zf.read(name)
                with zipfile.ZipFile(io.BytesIO(nested_bytes), "r") as nested_zf:
                    _inspect_zip(nested_zf, f"{origin_label}!/{name}", depth + 1)

    with zipfile.ZipFile(jar_path, "r") as zf:
        _inspect_zip(zf, jar_path.name, depth=0)

    bundled_natives.sort(key=lambda item: (item["archive_path"], item["origin"]))
    return maven_components, bundled_natives


def scan_native_sources(native_dir: pathlib.Path | None) -> dict[str, str]:
    """Hash all C11 .c/.h sources under folia-server/native (excluding prebuilt/)."""
    if native_dir is None or not native_dir.is_dir():
        return {}
    hashes: dict[str, str] = {}
    for path in sorted(native_dir.rglob("*")):
        if not path.is_file():
            continue
        rel = path.relative_to(native_dir)
        if "prebuilt" in rel.parts:
            continue
        if path.suffix.lower() in NATIVE_SOURCE_SUFFIXES:
            hashes[rel.as_posix()] = sha256_file(path)
    return hashes


def build_cyclonedx_sbom(
    *,
    jar_path: pathlib.Path,
    jar_sha256: str,
    mc_version: str,
    build_number: str,
    commit_sha: str,
    repository: str,
    timestamp_utc: str,
    maven_components: list[dict[str, Any]],
    bundled_natives: list[dict[str, Any]],
) -> dict[str, Any]:
    version_label = f"{mc_version}-b{build_number}" if build_number else mc_version
    components: list[dict[str, Any]] = list(maven_components)
    for native in bundled_natives:
        arch_path = native["archive_path"]
        components.append(
            {
                "type": "library",
                "name": pathlib.PurePosixPath(arch_path).name,
                "version": version_label,
                "bom-ref": f"native:{arch_path}",
                "hashes": [{"alg": "SHA-256", "content": native["sha256"]}],
                "properties": [
                    {"name": "goldleaf:archive_path", "value": arch_path},
                    {"name": "goldleaf:origin", "value": native["origin"]},
                    {"name": "goldleaf:size_bytes", "value": str(native["size_bytes"])},
                ],
            }
        )

    serial_uuid = uuid.uuid5(
        uuid.NAMESPACE_URL,
        f"https://github.com/{repository}/releases/{version_label}/{jar_sha256}",
    )

    return {
        "bomFormat": "CycloneDX",
        "specVersion": "1.5",
        "serialNumber": f"urn:uuid:{serial_uuid}",
        "version": 1,
        "metadata": {
            "timestamp": timestamp_utc,
            "tools": [
                {
                    "vendor": "LeafCraftDev",
                    "name": "generate_sbom_and_provenance.py",
                    "version": "1.0.0",
                }
            ],
            "component": {
                "type": "application",
                "group": "dev.leafcraft.goldleaf",
                "name": "goldleaf",
                "version": version_label,
                "bom-ref": f"pkg:generic/goldleaf@{version_label}",
                "hashes": [{"alg": "SHA-256", "content": jar_sha256}],
                "licenses": [{"license": {"id": "GPL-3.0-only"}}],
                "externalReferences": [
                    {
                        "type": "vcs",
                        "url": f"https://github.com/{repository}",
                        "comment": f"commit={commit_sha}",
                    }
                ],
                "properties": [
                    {"name": "goldleaf:artifact_name", "value": jar_path.name},
                    {"name": "goldleaf:mc_version", "value": mc_version},
                    {"name": "goldleaf:git_commit", "value": commit_sha},
                ],
            },
        },
        "components": components,
    }


def build_native_provenance(
    *,
    jar_path: pathlib.Path,
    jar_sha256: str,
    mc_version: str,
    build_number: str,
    commit_sha: str,
    repository: str,
    timestamp_utc: str,
    native_sources: dict[str, str],
    bundled_natives: list[dict[str, Any]],
) -> dict[str, Any]:
    return {
        "schema": "goldleaf-native-provenance-v1",
        "generated_at_utc": timestamp_utc,
        "repository": repository,
        "mc_version": mc_version,
        "build_number": build_number,
        "commit": commit_sha,
        "artifact": {
            "file": jar_path.name,
            "sha256": jar_sha256,
            "size_bytes": jar_path.stat().st_size,
        },
        "build_host": {
            "system": platform.system(),
            "release": platform.release(),
            "machine": platform.machine(),
            "compilers": detect_compiler_versions(),
        },
        "native_source_count": len(native_sources),
        "native_sources_sha256": native_sources,
        "bundled_native_count": len(bundled_natives),
        "bundled_natives": bundled_natives,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Generate CycloneDX 1.5 SBOM and native-provenance.json for a GoldLeaf JAR."
    )
    parser.add_argument("--jar", required=True, type=pathlib.Path, help="Path to Paperclip or Bundler JAR")
    parser.add_argument("--sbom-out", required=True, type=pathlib.Path, help="Output path for CycloneDX JSON SBOM")
    parser.add_argument("--provenance-out", required=True, type=pathlib.Path, help="Output path for native-provenance.json")
    parser.add_argument("--native-src-dir", type=pathlib.Path, default=None, help="Path to folia-server/native directory")
    parser.add_argument("--mc-version", default="26.3", help="Minecraft version")
    parser.add_argument("--build-number", default="0", help="CI build number")
    parser.add_argument("--commit", default="unknown", help="Git commit SHA")
    parser.add_argument("--repository", default="LeafCraftDev/GoldLeaf", help="GitHub owner/repo")
    parser.add_argument(
        "--timestamp",
        default=None,
        help="Optional ISO-8601 UTC timestamp override (default: current UTC time)",
    )
    args = parser.parse_args(argv)

    jar_path: pathlib.Path = args.jar
    if not jar_path.is_file():
        print(f"ERROR: JAR not found: {jar_path}", file=sys.stderr)
        return 1

    try:
        jar_sha = sha256_file(jar_path)
        maven_components, bundled_natives = scan_jar_for_metadata(jar_path)
    except (OSError, zipfile.BadZipFile) as exc:
        print(f"ERROR: Failed to inspect JAR {jar_path}: {exc}", file=sys.stderr)
        return 1

    native_sources = scan_native_sources(args.native_src_dir)
    timestamp_utc = args.timestamp or dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    sbom = build_cyclonedx_sbom(
        jar_path=jar_path,
        jar_sha256=jar_sha,
        mc_version=args.mc_version,
        build_number=args.build_number,
        commit_sha=args.commit,
        repository=args.repository,
        timestamp_utc=timestamp_utc,
        maven_components=maven_components,
        bundled_natives=bundled_natives,
    )
    provenance = build_native_provenance(
        jar_path=jar_path,
        jar_sha256=jar_sha,
        mc_version=args.mc_version,
        build_number=args.build_number,
        commit_sha=args.commit,
        repository=args.repository,
        timestamp_utc=timestamp_utc,
        native_sources=native_sources,
        bundled_natives=bundled_natives,
    )

    args.sbom_out.parent.mkdir(parents=True, exist_ok=True)
    args.provenance_out.parent.mkdir(parents=True, exist_ok=True)
    args.sbom_out.write_text(json.dumps(sbom, indent=2) + "\n", encoding="utf-8")
    args.provenance_out.write_text(json.dumps(provenance, indent=2) + "\n", encoding="utf-8")
    print(
        f"Generated CycloneDX 1.5 SBOM ({len(sbom['components'])} components) -> {args.sbom_out} "
        f"and native provenance ({len(bundled_natives)} bundled natives, {len(native_sources)} C11 sources) -> {args.provenance_out}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
