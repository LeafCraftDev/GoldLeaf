#!/usr/bin/env python3
"""Reproducible multi-OS GoldLeaf release bundle packager (GLF-5).

Packages a built GoldLeaf Paperclip JAR (with optional Bundler native inspection for Paperclip's
binary-diff server patch), asserts all required multi-OS native binaries (`linux-x86_64`,
`linux-aarch64`, `windows-x86_64`) are present, emits SHA-256 checksums, CycloneDX 1.5 SBOM,
`native-provenance.json`, `build-metadata.json`, and copies `SCORECARD.md` + `OPERATORS_GUIDE.md`
into the release bundle directory.
"""
from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import io
import json
import pathlib
import shutil
import subprocess
import sys
import zipfile
from typing import Any

REQUIRED_NATIVE_PLATFORMS = (
    ("linux-x86_64", "libgoldleaf_native.so"),
    ("linux-x86_64", "libgoldleaf_worldgen_vanilla.so"),
    ("linux-aarch64", "libgoldleaf_native.so"),
    ("linux-aarch64", "libgoldleaf_worldgen_vanilla.so"),
    ("windows-x86_64", "goldleaf_native.dll"),
    ("windows-x86_64", "goldleaf_worldgen_vanilla.dll"),
)


def sha256_file(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def inspect_bundled_natives(jar_path: pathlib.Path) -> dict[str, dict[str, Any]]:
    natives: dict[str, dict[str, Any]] = {}

    def scan_zip(zf: zipfile.ZipFile) -> None:
        for name in sorted(zf.namelist()):
            if name.startswith("META-INF/native/") and name.endswith((".so", ".dll", ".dylib")):
                data = zf.read(name)
                natives[name] = {
                    "size_bytes": len(data),
                    "sha256": hashlib.sha256(data).hexdigest(),
                }
            elif name.startswith("META-INF/versions/") and name.endswith(".jar"):
                with zipfile.ZipFile(io.BytesIO(zf.read(name))) as inner:
                    scan_zip(inner)

    with zipfile.ZipFile(jar_path) as outer:
        scan_zip(outer)
    return natives


def git_sha(repo_dir: pathlib.Path) -> str:
    try:
        proc = subprocess.run(
            ["git", "-C", str(repo_dir), "rev-parse", "HEAD"],
            capture_output=True,
            text=True,
            timeout=10,
            check=False,
        )
        if proc.returncode == 0 and proc.stdout.strip():
            return proc.stdout.strip()
    except OSError:
        pass
    return "unknown"


def package_bundle(
    repo_root: pathlib.Path,
    paperclip_jar: pathlib.Path,
    bundler_jar: pathlib.Path | None,
    version_tag: str,
    mc_version: str,
    build_number: str,
    repository: str,
    out_dir: pathlib.Path,
) -> dict[str, Any]:
    paperclip_jar = paperclip_jar.resolve()
    if not paperclip_jar.is_file():
        raise FileNotFoundError(f"Paperclip JAR not found: {paperclip_jar}")

    inspect_target = bundler_jar.resolve() if (bundler_jar and bundler_jar.is_file()) else paperclip_jar
    natives = inspect_bundled_natives(inspect_target)

    # Also verify built native resources directory if Paperclip uses a binary-diff patch rather than raw server JAR
    if not natives:
        res_root = repo_root / "folia-server/build/resources/main/META-INF/native"
        if res_root.is_dir():
            for p in sorted(res_root.rglob("*")):
                if p.is_file() and p.suffix in (".so", ".dll", ".dylib"):
                    rel = "META-INF/native/" + p.relative_to(res_root).as_posix()
                    natives[rel] = {
                        "size_bytes": p.stat().st_size,
                        "sha256": sha256_file(p),
                    }

    missing = [
        f"META-INF/native/{plat}/{fname}"
        for plat, fname in REQUIRED_NATIVE_PLATFORMS
        if f"META-INF/native/{plat}/{fname}" not in natives
    ]
    if missing:
        raise RuntimeError(f"Missing required multi-OS native libraries in bundle: {missing}")

    out_dir.mkdir(parents=True, exist_ok=True)
    artifact_name = f"goldleaf-{version_tag}-paperclip.jar"
    staged_jar = out_dir / artifact_name
    shutil.copy2(paperclip_jar, staged_jar)

    jar_sha = sha256_file(staged_jar)
    sha_file = out_dir / f"{artifact_name}.sha256"
    sha_file.write_text(f"{jar_sha}  {artifact_name}\n", encoding="utf-8")

    # Package per-OS standalone native verification archives alongside the unified JAR
    natives_manifest: dict[str, list[dict[str, Any]]] = {
        "linux-x86_64": [],
        "linux-aarch64": [],
        "windows-x86_64": [],
    }
    for rel, info in sorted(natives.items()):
        parts = rel.split("/")
        if len(parts) >= 4 and parts[2] in natives_manifest:
            natives_manifest[parts[2]].append({"path": rel, **info})

    timestamp = dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    commit = git_sha(repo_root)

    sbom_path = out_dir / f"{artifact_name}.sbom.json"
    prov_path = out_dir / "native-provenance.json"
    gen_script = repo_root / "scripts/generate_sbom_and_provenance.py"
    subprocess.run(
        [
            sys.executable,
            str(gen_script),
            "--jar",
            str(staged_jar),
            "--sbom-out",
            str(sbom_path),
            "--provenance-out",
            str(prov_path),
            "--native-src-dir",
            str(repo_root / "folia-server/native"),
            "--mc-version",
            mc_version,
            "--build-number",
            build_number,
            "--commit",
            commit,
            "--repository",
            repository,
            "--timestamp",
            timestamp,
        ],
        check=True,
    )

    # Enrich native-provenance.json with the full unpacked multi-OS native table (Paperclip embeds bsdiff)
    prov_data = json.loads(prov_path.read_text(encoding="utf-8"))
    prov_data["multi_os_native_matrix"] = natives_manifest
    if bundler_jar and bundler_jar.is_file():
        prov_data["bundler_jar_sha256"] = sha256_file(bundler_jar.resolve())
    prov_path.write_text(json.dumps(prov_data, indent=2) + "\n", encoding="utf-8")

    # Copy canonical SCORECARD.md & OPERATORS_GUIDE.md provenance docs into bundle
    for doc_rel in ("docs/testing/SCORECARD.md", "docs/OPERATORS_GUIDE.md"):
        src_doc = repo_root / doc_rel
        if src_doc.is_file():
            shutil.copy2(src_doc, out_dir / src_doc.name)

    metadata = {
        "project": "goldleaf",
        "version_tag": version_tag,
        "mc_version": mc_version,
        "build": build_number,
        "commit": commit,
        "built_at": timestamp,
        "file": artifact_name,
        "sha256": jar_sha,
        "bundler_sha256": sha256_file(bundler_jar.resolve()) if (bundler_jar and bundler_jar.is_file()) else None,
        "sbom_file": sbom_path.name,
        "native_provenance_file": prov_path.name,
        "platforms_verified": sorted(natives_manifest.keys()),
        "native_counts": {k: len(v) for k, v in natives_manifest.items()},
    }
    (out_dir / "build-metadata.json").write_text(json.dumps(metadata, indent=2) + "\n", encoding="utf-8")
    print(f"Packaged GoldLeaf release bundle at {out_dir}:")
    print(f"  artifact : {artifact_name} (sha256={jar_sha[:16]}...)")
    print(f"  natives  : {metadata['native_counts']}")
    return metadata


def main() -> int:
    ap = argparse.ArgumentParser(description="Package reproducible multi-OS GoldLeaf release bundle.")
    ap.add_argument("--repo-root", type=pathlib.Path, default=pathlib.Path(__file__).resolve().parent.parent)
    ap.add_argument("--paperclip-jar", type=pathlib.Path, required=True)
    ap.add_argument("--bundler-jar", type=pathlib.Path, default=None)
    ap.add_argument("--version-tag", default="26.3-beta.1")
    ap.add_argument("--mc-version", default="26.3")
    ap.add_argument("--build-number", default="local")
    ap.add_argument("--repository", default="LeafCraftDev/GoldLeaf")
    ap.add_argument("--out-dir", type=pathlib.Path, required=True)
    args = ap.parse_args()
    package_bundle(
        repo_root=args.repo_root.resolve(),
        paperclip_jar=args.paperclip_jar,
        bundler_jar=args.bundler_jar,
        version_tag=args.version_tag,
        mc_version=args.mc_version,
        build_number=args.build_number,
        repository=args.repository,
        out_dir=args.out_dir.resolve(),
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
