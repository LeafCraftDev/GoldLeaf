#!/usr/bin/env python3
"""Shared portable topology discovery, target parsing, swarm compilation, and statistics helpers.

Stdlib Python 3.10+ only. Zero hardcoded user paths or fixed Threadripper/Ryzen CPU masks.
"""

from __future__ import annotations

import hashlib
import os
import pathlib
import platform
import shutil
import statistics
import subprocess
import sys
import tempfile
from dataclasses import dataclass
from typing import Any


@dataclass(frozen=True)
class TargetSpec:
    name: str
    path: pathlib.Path
    sha256: str


def parse_cpu_range_list(spec: str) -> list[int]:
    """Parses a Linux cpulist string (e.g. '0-3,8-11') into sorted unique CPU IDs."""
    cpus: set[int] = set()
    for part in spec.split(","):
        token = part.strip()
        if not token:
            continue
        if "-" in token:
            bounds = token.split("-", 1)
            lo = int(bounds[0].strip())
            hi = int(bounds[1].strip())
            if lo < 0 or hi < lo:
                raise ValueError(f"Invalid CPU range '{token}' in '{spec}'")
            cpus.update(range(lo, hi + 1))
        else:
            val = int(token)
            if val < 0:
                raise ValueError(f"Negative CPU ID '{token}' in '{spec}'")
            cpus.add(val)
    if not cpus:
        raise ValueError(f"Empty CPU list: '{spec}'")
    return sorted(cpus)


def format_cpu_list(cpus: list[int]) -> str:
    """Formats sorted CPU IDs into a compact Linux cpulist string."""
    if not cpus:
        return ""
    ordered = sorted(set(cpus))
    ranges: list[str] = []
    start = prev = ordered[0]
    for cpu in ordered[1:]:
        if cpu == prev + 1:
            prev = cpu
        else:
            ranges.append(f"{start}-{prev}" if start != prev else str(start))
            start = prev = cpu
    ranges.append(f"{start}-{prev}" if start != prev else str(start))
    return ",".join(ranges)


def discover_online_cpus() -> list[int]:
    """Discovers online logical CPU IDs portably across Linux, macOS, and Windows."""
    online_path = pathlib.Path("/sys/devices/system/cpu/online")
    if platform.system() == "Linux" and online_path.is_file():
        try:
            raw = online_path.read_text(encoding="utf-8", errors="replace").strip()
            if raw:
                return parse_cpu_range_list(raw)
        except (OSError, ValueError):
            pass
    count = max(1, os.cpu_count() or 1)
    return list(range(count))


def resolve_cpu_pinning(
    requested_server_cpus: str | None,
    requested_swarm_cpus: str | None = None,
    online_cpus: list[int] | None = None,
) -> tuple[str | None, str | None]:
    """Validates or auto-partitions CPU masks without ever assuming fixed host topology.

    Returns `(server_mask, swarm_mask)`. Returns `(None, None)` on non-Linux hosts or
    when `taskset` is unavailable or `requested_server_cpus == "none"`.
    """
    if platform.system() != "Linux" or shutil.which("taskset") is None:
        return (None, None)

    online = online_cpus if online_cpus is not None else discover_online_cpus()
    online_set = set(online)

    if requested_server_cpus and requested_server_cpus.strip().lower() == "none":
        return (None, None)

    if requested_server_cpus and requested_server_cpus.strip().lower() != "auto":
        srv = parse_cpu_range_list(requested_server_cpus)
        invalid = [c for c in srv if c not in online_set]
        if invalid:
            raise ValueError(
                f"Requested --server-cpus '{requested_server_cpus}' includes offline CPUs {invalid} "
                f"(online: {format_cpu_list(online)})"
            )
        if requested_swarm_cpus and requested_swarm_cpus.strip().lower() not in ("auto", "none"):
            swm = parse_cpu_range_list(requested_swarm_cpus)
            bad_swm = [c for c in swm if c not in online_set]
            if bad_swm:
                raise ValueError(f"Requested --swarm-cpus includes offline CPUs {bad_swm}")
            return (format_cpu_list(srv), format_cpu_list(swm))
        remaining = [c for c in online if c not in set(srv)]
        return (format_cpu_list(srv), format_cpu_list(remaining) if remaining else None)

    # Auto mode: only partition when >= 4 logical CPUs exist (75% server, 25% swarm).
    if len(online) < 4:
        return (None, None)
    swarm_count = max(1, len(online) // 4)
    server_count = len(online) - swarm_count
    return (format_cpu_list(online[:server_count]), format_cpu_list(online[server_count:]))


def wrap_with_taskset(cmd: list[str], cpu_mask: str | None) -> list[str]:
    if cpu_mask and platform.system() == "Linux" and shutil.which("taskset"):
        return ["taskset", "-c", cpu_mask, *cmd]
    return list(cmd)


def sha256_file(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def parse_target_specs(raw_specs: list[str]) -> list[TargetSpec]:
    """Parses repeatable `--target name=/path/to/server.jar` flags and hashes each file."""
    targets: list[TargetSpec] = []
    seen_names: set[str] = set()
    for raw in raw_specs:
        if "=" not in raw:
            raise ValueError(f"Invalid --target '{raw}': expected NAME=/path/to/server.jar")
        name, path_str = raw.split("=", 1)
        clean_name = name.strip()
        if not clean_name:
            raise ValueError(f"Empty target name in '{raw}'")
        if clean_name in seen_names:
            raise ValueError(f"Duplicate --target name '{clean_name}'")
        path = pathlib.Path(path_str.strip()).expanduser().resolve()
        if not path.is_file():
            raise FileNotFoundError(f"Target binary not found for '{clean_name}': {path}")
        seen_names.add(clean_name)
        targets.append(TargetSpec(name=clean_name, path=path, sha256=sha256_file(path)))
    if not targets:
        raise ValueError("At least one --target NAME=PATH is required")
    return targets


def resolve_java_bin(explicit: str | None = None) -> str:
    if explicit:
        return explicit
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidate = pathlib.Path(java_home) / "bin" / ("java.exe" if platform.system() == "Windows" else "java")
        if candidate.is_file():
            return str(candidate)
    found = shutil.which("java")
    if found:
        return found
    raise FileNotFoundError("Could not locate JDK 25 'java' binary via --java, JAVA_HOME, or PATH")


def ensure_bot_swarm_binary(benchmarks_dir: pathlib.Path, cache_dir: pathlib.Path | None = None) -> pathlib.Path:
    """Returns a compiled `mc_bot_swarm` binary, compiling from vendored `mc_bot_swarm.c` if needed."""
    prebuilt = benchmarks_dir / "mc_bot_swarm"
    src = benchmarks_dir / "mc_bot_swarm.c"
    if prebuilt.is_file() and os.access(prebuilt, os.X_OK):
        if not src.is_file() or prebuilt.stat().st_mtime >= src.stat().st_mtime:
            return prebuilt
    if not src.is_file():
        raise FileNotFoundError(f"Missing vendored swarm source: {src}")
    if platform.system() != "Linux":
        raise RuntimeError("mc_bot_swarm.c requires Linux epoll (run inside benchmarks/Containerfile on non-Linux hosts)")
    cc = shutil.which("gcc") or shutil.which("cc") or shutil.which("clang")
    if not cc:
        raise RuntimeError("C compiler (gcc/clang) not found; install gcc + zlib headers or use benchmarks/Containerfile")

    out_dir = cache_dir if cache_dir is not None else pathlib.Path(tempfile.gettempdir()) / "goldleaf-bench-bin"
    out_dir.mkdir(parents=True, exist_ok=True)
    src_hash = sha256_file(src)[:12]
    out_bin = out_dir / f"mc_bot_swarm_{src_hash}"
    if out_bin.is_file() and os.access(out_bin, os.X_OK):
        return out_bin

    cmd = [cc, "-O3", "-Wall", "-Wextra", "-pthread", str(src), "-lz", "-lm", "-o", str(out_bin)]
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        raise RuntimeError(
            f"Failed to compile {src} with {' '.join(cmd)} (exit={proc.returncode}):\n{proc.stderr}"
        )
    return out_bin


def aggregate_numeric_runs(values: list[float]) -> dict[str, float | int | None]:
    """Computes count, median, min, and max across multi-run benchmark samples."""
    clean = [float(v) for v in values if v is not None]
    if not clean:
        return {"n": 0, "median": None, "min": None, "max": None}
    return {
        "n": len(clean),
        "median": round(statistics.median(clean), 3),
        "min": round(min(clean), 3),
        "max": round(max(clean), 3),
    }
