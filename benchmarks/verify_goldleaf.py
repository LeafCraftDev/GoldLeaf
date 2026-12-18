#!/usr/bin/env python3
"""Portable third-party verification, .lca self-test, and benchmark kit for GoldLeaf.

Zero hardcoded paths and Python 3.10+ standard library only.

Subcommands:
  verify-artifact  Verify SHA-256, bundled native libraries, and optional GitHub/Sigstore attestations.
  lca-self-test    Run a 3-step .mca -> .lca -> .mca --verify round-trip + 1-bit Hamming SEC-DED
                   bit-flip self-healing test on a copy of a user world or a synthetic vanilla .mca.
  bench-server     Boot one or more Paper/Folia/GoldLeaf server JARs headlessly with identical
                   seed/properties, recording boot time, resting PSS/RSS, and clean shutdown.
  parity-suite     Run GoldLeaf's source-level non-GPU verification suite (ASan/UBSan, libFuzzer,
                   JUnit migration/preflight gates, Python tests) and emit JSON + Markdown reports.
"""

from __future__ import annotations

import argparse
import collections
import csv
import ctypes
import datetime as dt
import hashlib
import io
import json
import os
import pathlib
import platform
import re
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import zipfile
import zlib
from typing import Any

SCHEMA_VERSION = "goldleaf-third-party-verify-v1"
LCA_POINTER_DIRECTORY_OFFSET = 64
LCA_POINTER_DIRECTORY_SIZE = 1024 * 8
NATIVE_BINARY_SUFFIXES = (".so", ".dll", ".dylib")
NATIVE_SANITIZER_GATES = frozenset({"native_asan_ubsan", "native_libfuzzer_smoke"})
_GENERIC_CPU_LABELS = frozenset({"", "unknown", "-", "n/a", "arm", "aarch64", "arm64", "x86_64", "amd64", "i386", "i686"})


def utc_now_iso() -> str:
    return dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def sha256_file(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def parse_expected_sha256(value: str) -> str:
    candidate = pathlib.Path(value)
    if candidate.is_file():
        text = candidate.read_text(encoding="utf-8", errors="replace").strip()
        first_token = text.split()[0] if text else ""
        return first_token.lower()
    return value.strip().lower()


def _run_text_cmd(cmd: list[str], timeout: float = 5.0, c_locale: bool = False) -> str | None:
    env = None
    if c_locale:
        env = dict(os.environ)
        env["LC_ALL"] = "C"
    try:
        proc = subprocess.run(
            cmd,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            env=env,
            timeout=timeout,
            check=False,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    if proc.returncode != 0:
        return None
    out = (proc.stdout or "").strip()
    return out or None


def _is_generic_cpu_label(value: str) -> bool:
    return value.strip().lower() in _GENERIC_CPU_LABELS


def _detect_windows_cpu_model() -> str | None:
    try:
        import winreg  # type: ignore[import-not-found]

        with winreg.OpenKey(
            winreg.HKEY_LOCAL_MACHINE,
            r"HARDWARE\DESCRIPTION\System\CentralProcessor\0",
        ) as key:
            val, _ = winreg.QueryValueEx(key, "ProcessorNameString")
            if isinstance(val, str) and val.strip():
                return val.strip()
    except (ImportError, OSError):
        pass

    if shutil.which("wmic"):
        out = _run_text_cmd(["wmic", "cpu", "get", "Name", "/value"])
        if out:
            for line in out.splitlines():
                if line.lower().startswith("name="):
                    candidate = line.split("=", 1)[1].strip()
                    if candidate:
                        return candidate

    ps_bin = shutil.which("powershell") or shutil.which("pwsh")
    if ps_bin:
        out = _run_text_cmd(
            [
                ps_bin,
                "-NoProfile",
                "-Command",
                "(Get-CimInstance Win32_Processor | Select-Object -First 1 -ExpandProperty Name)",
            ]
        )
        if out:
            return out.splitlines()[0].strip()
    return None


def _detect_windows_memory_gib() -> float | None:
    windll = getattr(ctypes, "windll", None)
    if windll is not None:
        class _MemoryStatusEx(ctypes.Structure):
            _fields_ = [
                ("dwLength", ctypes.c_uint32),
                ("dwMemoryLoad", ctypes.c_uint32),
                ("ullTotalPhys", ctypes.c_uint64),
                ("ullAvailPhys", ctypes.c_uint64),
                ("ullTotalPageFile", ctypes.c_uint64),
                ("ullAvailPageFile", ctypes.c_uint64),
                ("ullTotalVirtual", ctypes.c_uint64),
                ("ullAvailVirtual", ctypes.c_uint64),
                ("ullAvailExtendedVirtual", ctypes.c_uint64),
            ]

        try:
            stat = _MemoryStatusEx()
            stat.dwLength = ctypes.sizeof(_MemoryStatusEx)
            if windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(stat)) and stat.ullTotalPhys > 0:
                return round(stat.ullTotalPhys / (1024.0**3), 2)
        except (AttributeError, OSError):
            pass

    if shutil.which("wmic"):
        out = _run_text_cmd(["wmic", "computersystem", "get", "TotalPhysicalMemory", "/value"])
        if out:
            for line in out.splitlines():
                if line.lower().startswith("totalphysicalmemory="):
                    raw = line.split("=", 1)[1].strip()
                    if raw.isdigit():
                        return round(int(raw) / (1024.0**3), 2)

    ps_bin = shutil.which("powershell") or shutil.which("pwsh")
    if ps_bin:
        out = _run_text_cmd(
            [
                ps_bin,
                "-NoProfile",
                "-Command",
                "(Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory",
            ]
        )
        if out:
            first = out.splitlines()[0].strip()
            if first.isdigit():
                return round(int(first) / (1024.0**3), 2)
    return None


def _detect_cpu_model(os_name: str, arch: str) -> str:
    if os_name == "Linux":
        proc_cpuinfo = pathlib.Path("/proc/cpuinfo")
        if proc_cpuinfo.is_file():
            model_name: str | None = None
            board_model: str | None = None
            hardware: str | None = None
            try:
                for line in proc_cpuinfo.read_text(encoding="utf-8", errors="replace").splitlines():
                    if ":" not in line:
                        continue
                    key, val = line.split(":", 1)
                    key_l = key.strip().lower()
                    val_s = val.strip()
                    if not val_s:
                        continue
                    if key_l == "model name" and model_name is None:
                        model_name = val_s
                    elif key_l == "model" and board_model is None:
                        board_model = val_s
                    elif key_l == "hardware" and hardware is None:
                        hardware = val_s
            except OSError:
                pass
            for candidate in (model_name, board_model, hardware):
                if candidate and not _is_generic_cpu_label(candidate):
                    return candidate

        if shutil.which("lscpu"):
            out = _run_text_cmd(["lscpu"], c_locale=True)
            if out:
                for line in out.splitlines():
                    if ":" in line:
                        key, val = line.split(":", 1)
                        if key.strip().lower() == "model name":
                            candidate = val.strip()
                            if candidate and not _is_generic_cpu_label(candidate):
                                return candidate
                            break

        for dt_path in (
            pathlib.Path("/proc/device-tree/model"),
            pathlib.Path("/sys/firmware/devicetree/base/model"),
        ):
            if dt_path.is_file():
                try:
                    raw = dt_path.read_text(encoding="utf-8", errors="replace").replace("\x00", "").strip()
                    if raw and not _is_generic_cpu_label(raw):
                        return raw
                except OSError:
                    pass

    elif os_name == "Darwin":
        if shutil.which("sysctl"):
            for key in ("machdep.cpu.brand_string", "hw.model"):
                val = _run_text_cmd(["sysctl", "-n", key])
                if val and not _is_generic_cpu_label(val):
                    return val

    elif os_name == "Windows":
        win_cpu = _detect_windows_cpu_model()
        if win_cpu and not _is_generic_cpu_label(win_cpu):
            return win_cpu

    elif shutil.which("sysctl"):
        val = _run_text_cmd(["sysctl", "-n", "hw.model"])
        if val and not _is_generic_cpu_label(val):
            return val

    proc_name = (platform.processor() or "").strip()
    if proc_name and not _is_generic_cpu_label(proc_name):
        return proc_name
    return proc_name or arch or "unknown"


def _detect_memory_gib(os_name: str) -> float | None:
    if os_name == "Linux":
        proc_meminfo = pathlib.Path("/proc/meminfo")
        if proc_meminfo.is_file():
            try:
                for line in proc_meminfo.read_text(encoding="utf-8", errors="replace").splitlines():
                    if line.startswith("MemTotal:"):
                        parts = line.split()
                        if len(parts) >= 2:
                            return round(int(parts[1]) / (1024.0 * 1024.0), 2)
                        break
            except (OSError, ValueError):
                pass
    elif os_name == "Darwin":
        if shutil.which("sysctl"):
            raw = _run_text_cmd(["sysctl", "-n", "hw.memsize"])
            if raw and raw.isdigit():
                return round(int(raw) / (1024.0**3), 2)
    elif os_name == "Windows":
        return _detect_windows_memory_gib()
    elif shutil.which("sysctl"):
        raw = _run_text_cmd(["sysctl", "-n", "hw.physmem"])
        if raw and raw.isdigit():
            return round(int(raw) / (1024.0**3), 2)

    if hasattr(os, "sysconf"):
        try:
            page_size = int(os.sysconf("SC_PAGE_SIZE"))
            phys_pages = int(os.sysconf("SC_PHYS_PAGES"))
            if page_size > 0 and phys_pages > 0:
                return round((page_size * phys_pages) / (1024.0**3), 2)
        except (OSError, ValueError):
            pass
    return None


def collect_hardware_profile(java_bin: str | None = None) -> dict[str, Any]:
    """Collect reproducible host hardware & runtime metadata for GLF-12 submissions."""
    os_name = platform.system()
    arch = platform.machine()
    cpu_model = _detect_cpu_model(os_name, arch)
    mem_gib = _detect_memory_gib(os_name)

    java_version = "unavailable"
    resolved_java = java_bin or shutil.which("java")
    if resolved_java:
        try:
            proc = subprocess.run(
                [resolved_java, "-version"],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=10,
                check=False,
            )
            combined = (proc.stderr or proc.stdout or "").strip()
            if combined:
                java_version = combined.splitlines()[0].strip()
        except (OSError, subprocess.SubprocessError) as exc:
            java_version = f"error: {exc}"

    return {
        "os": os_name,
        "os_release": platform.release(),
        "arch": arch,
        "cpu_model": cpu_model,
        "logical_cpus": os.cpu_count() or 0,
        "memory_gib": mem_gib,
        "python_version": platform.python_version(),
        "java_version": java_version,
        "captured_at_utc": utc_now_iso(),
    }


def inspect_jar_natives(jar_path: pathlib.Path) -> list[dict[str, Any]]:
    """Inspect bundled native libraries inside a Paperclip or Bundler JAR."""
    natives: list[dict[str, Any]] = []

    def _scan(zf: zipfile.ZipFile, origin: str, depth: int) -> None:
        for name in sorted(zf.namelist()):
            if name.endswith("/"):
                continue
            lower = name.lower()
            if name.startswith("META-INF/native/") and lower.endswith(NATIVE_BINARY_SUFFIXES):
                payload = zf.read(name)
                natives.append(
                    {
                        "archive_path": name,
                        "origin": origin,
                        "size_bytes": len(payload),
                        "sha256": hashlib.sha256(payload).hexdigest(),
                    }
                )
            elif depth == 0 and name.startswith("META-INF/versions/") and lower.endswith(".jar"):
                with zipfile.ZipFile(io.BytesIO(zf.read(name)), "r") as nested:
                    _scan(nested, f"{origin}!/{name}", depth + 1)

    with zipfile.ZipFile(jar_path, "r") as zf:
        _scan(zf, jar_path.name, depth=0)

    natives.sort(key=lambda item: (item["archive_path"], item["origin"]))
    return natives


def _nbt_string(value: str) -> bytes:
    encoded = value.encode("utf-8")
    return struct.pack(">H", len(encoded)) + encoded


def build_synthetic_chunk_nbt(chunk_x: int, chunk_z: int, data_version: int = 4189) -> bytes:
    """Build a valid uncompressed root NBT CompoundTag for a minimal vanilla chunk."""
    out = bytearray()
    out.append(10)  # TAG_Compound (root)
    out.extend(_nbt_string(""))

    # DataVersion (TAG_Int)
    out.append(3)
    out.extend(_nbt_string("DataVersion"))
    out.extend(struct.pack(">i", data_version))

    # xPos / zPos / yPos (TAG_Int)
    for key, val in (("xPos", chunk_x), ("zPos", chunk_z), ("yPos", -4)):
        out.append(3)
        out.extend(_nbt_string(key))
        out.extend(struct.pack(">i", val))

    # Status (TAG_String)
    out.append(8)
    out.extend(_nbt_string("Status"))
    out.extend(_nbt_string("minecraft:full"))

    # LastUpdate / InhabitedTime (TAG_Long)
    for key, val in (("LastUpdate", 100), ("InhabitedTime", 42)):
        out.append(4)
        out.extend(_nbt_string(key))
        out.extend(struct.pack(">q", val))

    # sections (TAG_List of TAG_Compound, 1 simple stone/plains section at Y=0)
    out.append(9)
    out.extend(_nbt_string("sections"))
    out.append(10)  # element type: TAG_Compound
    out.extend(struct.pack(">i", 1))  # 1 section

    # section[0].Y = 0 (TAG_Byte)
    out.append(1)
    out.extend(_nbt_string("Y"))
    out.extend(struct.pack(">b", 0))

    # section[0].block_states = { palette: [ { Name: "minecraft:stone" } ] }
    out.append(10)
    out.extend(_nbt_string("block_states"))
    out.append(9)
    out.extend(_nbt_string("palette"))
    out.append(10)
    out.extend(struct.pack(">i", 1))
    out.append(8)
    out.extend(_nbt_string("Name"))
    out.extend(_nbt_string("minecraft:stone"))
    out.append(0)  # end palette[0]
    out.append(0)  # end block_states

    # section[0].biomes = { palette: [ "minecraft:plains" ] }
    out.append(10)
    out.extend(_nbt_string("biomes"))
    out.append(9)
    out.extend(_nbt_string("palette"))
    out.append(8)
    out.extend(struct.pack(">i", 1))
    out.extend(_nbt_string("minecraft:plains"))
    out.append(0)  # end biomes

    out.append(0)  # end section[0]
    out.append(0)  # end root compound
    return bytes(out)


def write_synthetic_mca_world(world_dir: pathlib.Path, chunk_count: int = 16) -> pathlib.Path:
    """Create a valid vanilla Anvil r.0.0.mca region with `chunk_count` real NBT chunks."""
    region_dir = world_dir / "region"
    region_dir.mkdir(parents=True, exist_ok=True)
    mca_path = region_dir / "r.0.0.mca"

    header = bytearray(8192)
    body = bytearray()
    next_sector = 2
    now_sec = int(time.time())

    clamped = max(1, min(chunk_count, 1024))
    for slot in range(clamped):
        local_x = slot & 31
        local_z = (slot >> 5) & 31
        raw_nbt = build_synthetic_chunk_nbt(local_x, local_z)
        compressed = zlib.compress(raw_nbt, level=6)
        total_len = 4 + 1 + len(compressed)
        sectors = (total_len + 4095) // 4096
        struct.pack_into(">I", header, slot * 4, (next_sector << 8) | sectors)
        struct.pack_into(">I", header, 4096 + slot * 4, now_sec)

        chunk_block = bytearray(sectors * 4096)
        struct.pack_into(">I", chunk_block, 0, len(compressed) + 1)
        chunk_block[4] = 2  # Zlib compression
        chunk_block[5 : 5 + len(compressed)] = compressed
        body.extend(chunk_block)
        next_sector += sectors

    mca_path.write_bytes(bytes(header) + bytes(body))
    return mca_path


def inject_single_bit_flip_in_lca_pointer(lca_file: pathlib.Path) -> dict[str, Any]:
    """Flip 1 bit inside the first non-zero 8-byte Hamming (72,64) SEC-DED pointer slot."""
    raw = bytearray(lca_file.read_bytes())
    if len(raw) < LCA_POINTER_DIRECTORY_OFFSET + LCA_POINTER_DIRECTORY_SIZE:
        raise ValueError(f"File too small to be a valid .lca region: {lca_file} ({len(raw)} bytes)")

    for slot in range(1024):
        off = LCA_POINTER_DIRECTORY_OFFSET + slot * 8
        ptr_val = struct.unpack_from(">Q", raw, off)[0]
        if ptr_val != 0:
            byte_offset = off + 3
            before = raw[byte_offset]
            raw[byte_offset] ^= 0x01
            lca_file.write_bytes(bytes(raw))
            return {
                "file": lca_file.name,
                "slot": slot,
                "byte_offset": byte_offset,
                "before_hex": f"0x{before:02x}",
                "after_hex": f"0x{raw[byte_offset]:02x}",
                "bit_mask": "0x01",
            }
    raise ValueError(f"No populated chunk pointer entries found in {lca_file}")


def dir_size_bytes(directory: pathlib.Path, suffix: str) -> int:
    total = 0
    if not directory.is_dir():
        return 0
    for path in directory.rglob(f"*{suffix}"):
        if path.is_file():
            total += path.stat().st_size
    return total


def pick_free_tcp_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


def _parse_tasklist_rss_mib(csv_output: str) -> float | None:
    for row in csv.reader(io.StringIO(csv_output)):
        if len(row) >= 5:
            digits = re.sub(r"[^0-9]", "", row[4])
            if digits:
                return round(int(digits) / 1024.0, 2)
    return None


def _read_windows_rss_mib(pid: int) -> float | None:
    windll = getattr(ctypes, "windll", None)
    if windll is not None:
        class _ProcessMemoryCounters(ctypes.Structure):
            _fields_ = [
                ("cb", ctypes.c_uint32),
                ("PageFaultCount", ctypes.c_uint32),
                ("PeakWorkingSetSize", ctypes.c_size_t),
                ("WorkingSetSize", ctypes.c_size_t),
                ("QuotaPeakPagedPoolUsage", ctypes.c_size_t),
                ("QuotaPagedPoolUsage", ctypes.c_size_t),
                ("QuotaPeakNonPagedPoolUsage", ctypes.c_size_t),
                ("QuotaNonPagedPoolUsage", ctypes.c_size_t),
                ("PagefileUsage", ctypes.c_size_t),
                ("PeakPagefileUsage", ctypes.c_size_t),
            ]

        handle = None
        try:
            # PROCESS_QUERY_LIMITED_INFORMATION (0x1000) | PROCESS_VM_READ (0x0010)
            handle = windll.kernel32.OpenProcess(0x1010, False, int(pid))
            if handle:
                counters = _ProcessMemoryCounters()
                counters.cb = ctypes.sizeof(_ProcessMemoryCounters)
                get_mem = getattr(windll.kernel32, "K32GetProcessMemoryInfo", None)
                if get_mem is None:
                    get_mem = getattr(windll.psapi, "GetProcessMemoryInfo", None)
                if get_mem is not None and get_mem(handle, ctypes.byref(counters), counters.cb):
                    return round(counters.WorkingSetSize / (1024.0 * 1024.0), 2)
        except (AttributeError, OSError):
            pass
        finally:
            if handle:
                try:
                    windll.kernel32.CloseHandle(handle)
                except (AttributeError, OSError):
                    pass

    if shutil.which("tasklist"):
        out = _run_text_cmd(["tasklist", "/FI", f"PID eq {pid}", "/FO", "CSV", "/NH"])
        if out:
            return _parse_tasklist_rss_mib(out)
    return None


def read_process_pss_rss_mib(pid: int) -> tuple[float | None, float | None]:
    """Read process PSS and RSS in MiB across Linux, macOS, and Windows.

    True kernel PSS is populated on Linux when `/proc/<pid>/smaps_rollup` is readable;
    on other kernels/OSes `pss_mib` remains `None` while `rss_mib` falls back to
    `/proc/<pid>/status` (`VmRSS`), `/proc/<pid>/statm`, POSIX `ps`, or Windows WorkingSetSize.
    """
    os_name = platform.system()
    if os_name == "Linux":
        rollup = pathlib.Path(f"/proc/{pid}/smaps_rollup")
        if rollup.is_file():
            pss_kb: int | None = None
            rss_kb: int | None = None
            try:
                for line in rollup.read_text(encoding="utf-8", errors="replace").splitlines():
                    if line.startswith("Pss:"):
                        pss_kb = int(line.split()[1])
                    elif line.startswith("Rss:"):
                        rss_kb = int(line.split()[1])
                if pss_kb is not None or rss_kb is not None:
                    return (
                        round(pss_kb / 1024.0, 2) if pss_kb is not None else None,
                        round(rss_kb / 1024.0, 2) if rss_kb is not None else None,
                    )
            except (OSError, ValueError):
                pass

        status_path = pathlib.Path(f"/proc/{pid}/status")
        if status_path.is_file():
            try:
                for line in status_path.read_text(encoding="utf-8", errors="replace").splitlines():
                    if line.startswith("VmRSS:"):
                        parts = line.split()
                        if len(parts) >= 2:
                            return None, round(int(parts[1]) / 1024.0, 2)
                        break
            except (OSError, ValueError):
                pass

        statm_path = pathlib.Path(f"/proc/{pid}/statm")
        if statm_path.is_file() and hasattr(os, "sysconf"):
            try:
                parts = statm_path.read_text(encoding="utf-8", errors="replace").split()
                if len(parts) >= 2:
                    rss_bytes = int(parts[1]) * int(os.sysconf("SC_PAGE_SIZE"))
                    return None, round(rss_bytes / (1024.0 * 1024.0), 2)
            except (OSError, ValueError):
                pass
        return None, None

    if os_name == "Windows":
        return None, _read_windows_rss_mib(pid)

    if shutil.which("ps"):
        out = _run_text_cmd(["ps", "-o", "rss=", "-p", str(pid)])
        if out:
            token = out.splitlines()[0].strip()
            if token.isdigit():
                return None, round(int(token) / 1024.0, 2)
    return None, None


def write_report_pair(
    out_dir: pathlib.Path,
    stem: str,
    payload: dict[str, Any],
    markdown: str,
) -> tuple[pathlib.Path, pathlib.Path]:
    out_dir.mkdir(parents=True, exist_ok=True)
    json_path = out_dir / f"{stem}.json"
    md_path = out_dir / f"{stem}.md"
    json_path.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")
    md_path.write_text(markdown, encoding="utf-8")
    return json_path, md_path


def cmd_verify_artifact(args: argparse.Namespace) -> int:
    jar_path: pathlib.Path = args.jar.resolve()
    if not jar_path.is_file():
        print(f"ERROR: JAR not found: {jar_path}", file=sys.stderr)
        return 1

    actual_sha = sha256_file(jar_path)
    sha_ok: bool | None = None
    expected_sha: str | None = None
    if args.sha256:
        expected_sha = parse_expected_sha256(args.sha256)
        sha_ok = actual_sha == expected_sha

    try:
        natives = inspect_jar_natives(jar_path)
    except (OSError, zipfile.BadZipFile) as exc:
        print(f"ERROR: Invalid JAR archive {jar_path}: {exc}", file=sys.stderr)
        return 1

    attestation_results: dict[str, Any] = {}
    attestation_ok = True
    if args.verify_attestation:
        gh_bin = shutil.which("gh")
        if not gh_bin:
            attestation_ok = False
            attestation_results["error"] = "GitHub CLI (`gh`) not found in PATH"
        else:
            checks = [
                ("slsa_provenance", [gh_bin, "attestation", "verify", str(jar_path), "-R", args.repo]),
                (
                    "cyclonedx_sbom",
                    [
                        gh_bin,
                        "attestation",
                        "verify",
                        str(jar_path),
                        "-R",
                        args.repo,
                        "--predicate-type",
                        "https://cyclonedx.org/bom",
                    ],
                ),
            ]
            for name, cmd in checks:
                try:
                    proc = subprocess.run(
                        cmd,
                        capture_output=True,
                        text=True,
                        encoding="utf-8",
                        errors="replace",
                        timeout=60,
                        check=False,
                    )
                    passed = proc.returncode == 0
                    exit_code = proc.returncode
                    stdout_txt = proc.stdout.strip()
                    stderr_txt = proc.stderr.strip()
                except (OSError, subprocess.SubprocessError) as exc:
                    passed = False
                    exit_code = -1
                    stdout_txt = ""
                    stderr_txt = str(exc)
                if not passed:
                    attestation_ok = False
                attestation_results[name] = {
                    "passed": passed,
                    "exit_code": exit_code,
                    "stdout": stdout_txt,
                    "stderr": stderr_txt,
                }

    overall_pass = (sha_ok is not False) and attestation_ok
    report: dict[str, Any] = {
        "schema": SCHEMA_VERSION,
        "suite": "verify-artifact",
        "status": "PASS" if overall_pass else "FAIL",
        "hardware": collect_hardware_profile(),
        "artifact": {
            "path": str(jar_path),
            "name": jar_path.name,
            "size_bytes": jar_path.stat().st_size,
            "sha256": actual_sha,
            "expected_sha256": expected_sha,
            "sha256_match": sha_ok,
        },
        "bundled_natives": natives,
        "attestations": attestation_results,
    }

    md_lines = [
        f"# GoldLeaf Artifact Verification (`{report['status']}`)",
        "",
        f"- **Artifact:** `{jar_path.name}` ({jar_path.stat().st_size:,} bytes)",
        f"- **SHA-256:** `{actual_sha}`",
        f"- **Checksum Match:** `{sha_ok if sha_ok is not None else 'not requested'}`",
        f"- **Bundled Native Libraries:** `{len(natives)}`",
        "",
    ]
    if natives:
        md_lines.extend(
            [
                "| Archive Path | Size (B) | SHA-256 |",
                "| :--- | ---: | :--- |",
            ]
        )
        for item in natives:
            md_lines.append(
                f"| `{item['archive_path']}` | {item['size_bytes']:,} | `{item['sha256'][:16]}...` |"
            )
        md_lines.append("")

    if args.out_dir:
        json_p, md_p = write_report_pair(args.out_dir, "artifact-verification", report, "\n".join(md_lines))
        print(f"Wrote {json_p} and {md_p}")
    else:
        print(json.dumps(report, indent=2))

    return 0 if overall_pass else 1


def _run_migrate(
    java_bin: str,
    jar_path: pathlib.Path,
    src_fmt: str,
    dst_fmt: str,
    world_dir: pathlib.Path,
    out_dir: pathlib.Path,
) -> dict[str, Any]:
    cmd = [
        java_bin,
        "--enable-native-access=ALL-UNNAMED",
        "-jar",
        str(jar_path),
        "--goldleaf-migrate",
        "--from",
        src_fmt,
        "--to",
        dst_fmt,
        "--world",
        str(world_dir),
        "--output",
        str(out_dir),
        "--verify",
    ]
    t0 = time.monotonic()
    try:
        proc = subprocess.run(
            cmd,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=600,
            check=False,
        )
        elapsed_ms = round((time.monotonic() - t0) * 1000.0, 2)
        return {
            "command": cmd,
            "exit_code": proc.returncode,
            "elapsed_ms": elapsed_ms,
            "stdout": proc.stdout.strip(),
            "stderr": proc.stderr.strip(),
        }
    except (OSError, subprocess.SubprocessError) as exc:
        elapsed_ms = round((time.monotonic() - t0) * 1000.0, 2)
        return {
            "command": cmd,
            "exit_code": -1,
            "elapsed_ms": elapsed_ms,
            "stdout": "",
            "stderr": str(exc),
        }


def cmd_lca_self_test(args: argparse.Namespace) -> int:
    jar_path: pathlib.Path = args.jar.resolve()
    if not jar_path.is_file():
        print(f"ERROR: GoldLeaf JAR not found: {jar_path}", file=sys.stderr)
        return 1

    java_bin = args.java or shutil.which("java")
    if not java_bin:
        print("ERROR: `java` executable not found in PATH (pass --java)", file=sys.stderr)
        return 1

    if not args.world and not args.synthetic:
        print("ERROR: Specify either --world <world-dir> or --synthetic", file=sys.stderr)
        return 1

    with tempfile.TemporaryDirectory(prefix="goldleaf-lca-self-test-") as tmp:
        work = pathlib.Path(tmp)
        src_world = work / "01-src-mca"
        lca_world = work / "02-lca"
        restored_world = work / "03-restored-mca"
        bitflip_lca_world = work / "04-bitflipped-lca"
        healed_world = work / "05-healed-mca"

        if args.world:
            user_world = args.world.resolve()
            if not user_world.is_dir():
                print(f"ERROR: World directory not found: {user_world}", file=sys.stderr)
                return 1
            for sub in ("region", "entities", "poi"):
                if (user_world / sub).is_dir():
                    shutil.copytree(user_world / sub, src_world / sub)
            source_mode = f"user-world-copy:{user_world.name}"
        else:
            write_synthetic_mca_world(src_world, chunk_count=args.synthetic_chunks)
            source_mode = f"synthetic-mca:{args.synthetic_chunks}-chunks"

        src_bytes = dir_size_bytes(src_world, ".mca")
        step1 = _run_migrate(java_bin, jar_path, "mca", "lca", src_world, lca_world)
        lca_bytes = dir_size_bytes(lca_world, ".lca")
        step2 = _run_migrate(java_bin, jar_path, "lca", "mca", lca_world, restored_world)
        restored_bytes = dir_size_bytes(restored_world, ".mca")

        bitflip_info: dict[str, Any] | None = None
        step3: dict[str, Any] | None = None
        if args.flip_bit_test and step1["exit_code"] == 0:
            lca_files: list[pathlib.Path] = []
            if lca_world.is_dir():
                shutil.copytree(lca_world, bitflip_lca_world)
                lca_files = sorted(bitflip_lca_world.rglob("*.lca"))
            if not lca_files:
                step3 = {
                    "exit_code": 1,
                    "elapsed_ms": 0.0,
                    "stderr": "No .lca files produced for bit-flip test",
                }
            else:
                bitflip_info = inject_single_bit_flip_in_lca_pointer(lca_files[0])
                step3 = _run_migrate(java_bin, jar_path, "lca", "mca", bitflip_lca_world, healed_world)

        passed = (
            step1["exit_code"] == 0
            and step2["exit_code"] == 0
            and (step3 is None or step3["exit_code"] == 0)
        )
        size_delta_pct = (
            round(((lca_bytes - src_bytes) / src_bytes) * 100.0, 2) if src_bytes > 0 else 0.0
        )

        report: dict[str, Any] = {
            "schema": SCHEMA_VERSION,
            "suite": "lca-self-test",
            "status": "PASS" if passed else "FAIL",
            "hardware": collect_hardware_profile(java_bin),
            "jar": {"name": jar_path.name, "sha256": sha256_file(jar_path)},
            "source_mode": source_mode,
            "storage_bytes": {
                "source_mca_bytes": src_bytes,
                "converted_lca_bytes": lca_bytes,
                "restored_mca_bytes": restored_bytes,
                "lca_vs_mca_delta_pct": size_delta_pct,
            },
            "step1_mca_to_lca_verify": step1,
            "step2_lca_to_mca_verify": step2,
            "step3_hamming_secded_1bit_flip": {
                "injected": bitflip_info,
                "result": step3,
            },
        }

        md = "\n".join(
            [
                f"# GoldLeaf `.lca` Zero-Lock-In Self-Verification (`{report['status']}`)",
                "",
                f"- **Source:** `{source_mode}` (`{src_bytes:,}` B `.mca` -> `{lca_bytes:,}` B `.lca`, `{size_delta_pct:+.2f}%`)",
                f"- **Step 1 (`.mca -> .lca --verify`):** exit `{step1['exit_code']}` ({step1['elapsed_ms']} ms)",
                f"- **Step 2 (`.lca -> .mca --verify`):** exit `{step2['exit_code']}` ({step2['elapsed_ms']} ms)",
                f"- **Step 3 (1-bit Hamming `(72,64)` SEC-DED flip -> heal):** "
                + (
                    f"exit `{step3['exit_code']}` ({step3['elapsed_ms']} ms, flipped `{bitflip_info}`)"
                    if step3 is not None
                    else "skipped"
                ),
                "",
            ]
        )

        if args.out_dir:
            json_p, md_p = write_report_pair(args.out_dir, "lca-self-test", report, md)
            print(f"Wrote {json_p} and {md_p}")
        else:
            print(json.dumps(report, indent=2))
        return 0 if passed else 1


def _boot_server_once(
    *,
    java_bin: str,
    jar_path: pathlib.Path,
    workdir: pathlib.Path,
    heap: str,
    seed: int,
    view_distance: int,
    soak_seconds: int,
    boot_timeout_s: int,
    shutdown_timeout_s: int = 60,
) -> dict[str, Any]:
    port = pick_free_tcp_port()
    workdir.mkdir(parents=True, exist_ok=True)
    (workdir / "eula.txt").write_text("eula=true\n", encoding="utf-8")
    (workdir / "server.properties").write_text(
        "\n".join(
            [
                f"server-port={port}",
                "online-mode=false",
                f"level-seed={seed}",
                f"view-distance={view_distance}",
                f"simulation-distance={min(view_distance, 10)}",
                "enable-rcon=false",
                "spawn-protection=0",
                "max-players=50",
            ]
        )
        + "\n",
        encoding="utf-8",
    )

    cmd = [
        java_bin,
        f"-Xms{heap}",
        f"-Xmx{heap}",
        "--enable-native-access=ALL-UNNAMED",
        "-jar",
        str(jar_path),
        "--nogui",
    ]
    t0 = time.monotonic()
    proc = subprocess.Popen(
        cmd,
        cwd=str(workdir),
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        bufsize=1,
    )

    done_re = re.compile(r"Done \(([0-9.]+)s\)!")
    log_tail: collections.deque[str] = collections.deque(maxlen=40)
    log_lock = threading.Lock()
    done_or_eof = threading.Event()
    eof_event = threading.Event()
    boot_wall_ms: float | None = None
    reported_done_s: float | None = None

    def _drain_stdout() -> None:
        nonlocal boot_wall_ms, reported_done_s
        assert proc.stdout is not None
        try:
            for line in proc.stdout:
                clean = line.rstrip("\r\n")
                with log_lock:
                    log_tail.append(clean)
                    if boot_wall_ms is None:
                        m = done_re.search(clean)
                        if m:
                            boot_wall_ms = round((time.monotonic() - t0) * 1000.0, 2)
                            reported_done_s = float(m.group(1))
                            done_or_eof.set()
        except (OSError, ValueError):
            pass
        finally:
            eof_event.set()
            done_or_eof.set()

    reader = threading.Thread(target=_drain_stdout, name="goldleaf-stdout-drain", daemon=True)
    reader.start()

    try:
        remaining = max(0.0, (t0 + boot_timeout_s) - time.monotonic())
        done_or_eof.wait(timeout=remaining)
        with log_lock:
            boot_ms = boot_wall_ms
            done_s = reported_done_s

        if boot_ms is None:
            early_rc = proc.poll()
            if early_rc is None:
                proc.kill()
                try:
                    proc.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    pass
                err_msg = f"Server did not reach Done() within {boot_timeout_s}s"
            else:
                err_msg = f"Server exited before Done() (exit_code={early_rc})"
            reader.join(timeout=2)
            with log_lock:
                tail_snapshot = list(log_tail)
            return {
                "passed": False,
                "exit_code": early_rc,
                "error": err_msg,
                "log_tail": tail_snapshot,
            }

        if soak_seconds > 0:
            eof_event.wait(timeout=soak_seconds)

        if proc.poll() is not None:
            reader.join(timeout=2)
            with log_lock:
                tail_snapshot = list(log_tail)
            return {
                "passed": False,
                "exit_code": proc.returncode,
                "boot_wall_ms": boot_ms,
                "reported_done_s": done_s,
                "error": f"Server exited prematurely during soak (exit_code={proc.returncode})",
                "log_tail": tail_snapshot,
            }

        pss_mib, rss_mib = read_process_pss_rss_mib(proc.pid)

        t_stop = time.monotonic()
        if proc.stdin is not None:
            try:
                proc.stdin.write("stop\n")
                proc.stdin.flush()
            except (BrokenPipeError, OSError):
                pass

        try:
            exit_code = proc.wait(timeout=shutdown_timeout_s)
        except subprocess.TimeoutExpired:
            proc.kill()
            try:
                proc.wait(timeout=15)
            except subprocess.TimeoutExpired:
                pass
            reader.join(timeout=2)
            with log_lock:
                tail_snapshot = list(log_tail)
            return {
                "passed": False,
                "boot_wall_ms": boot_ms,
                "reported_done_s": done_s,
                "resting_pss_mib": pss_mib,
                "resting_rss_mib": rss_mib,
                "error": f"Server did not exit cleanly within {shutdown_timeout_s}s after stop",
                "log_tail": tail_snapshot,
            }

        shutdown_ms = round((time.monotonic() - t_stop) * 1000.0, 2)
        reader.join(timeout=5)
        return {
            "passed": exit_code == 0,
            "exit_code": exit_code,
            "boot_wall_ms": boot_ms,
            "reported_done_s": done_s,
            "resting_pss_mib": pss_mib,
            "resting_rss_mib": rss_mib,
            "shutdown_ms": shutdown_ms,
        }
    finally:
        if proc.poll() is None:
            proc.kill()
            try:
                proc.wait(timeout=15)
            except subprocess.TimeoutExpired:
                pass
        if proc.stdin is not None:
            try:
                proc.stdin.close()
            except OSError:
                pass
        reader.join(timeout=5)
        if proc.stdout is not None:
            try:
                proc.stdout.close()
            except OSError:
                pass


def cmd_bench_server(args: argparse.Namespace) -> int:
    java_bin = args.java or shutil.which("java")
    if not java_bin:
        print("ERROR: `java` executable not found in PATH (pass --java)", file=sys.stderr)
        return 1

    targets: list[tuple[str, pathlib.Path]] = []
    for spec in args.target:
        if "=" in spec:
            label, raw_path = spec.split("=", 1)
        else:
            raw_path = spec
            label = pathlib.Path(raw_path).stem
        p = pathlib.Path(raw_path).resolve()
        if not p.is_file():
            print(f"ERROR: Target server JAR not found: {p}", file=sys.stderr)
            return 1
        targets.append((label.strip(), p))

    results: list[dict[str, Any]] = []
    all_passed = True
    with tempfile.TemporaryDirectory(prefix="goldleaf-bench-") as tmp:
        root = pathlib.Path(tmp)
        for idx, (label, jar_path) in enumerate(targets):
            safe_label = re.sub(r"[^A-Za-z0-9_.-]+", "_", label) or f"target_{idx}"
            workdir = root / f"{idx:02d}_{safe_label}"
            cold = _boot_server_once(
                java_bin=java_bin,
                jar_path=jar_path,
                workdir=workdir,
                heap=args.heap,
                seed=args.seed,
                view_distance=args.view_distance,
                soak_seconds=args.soak_seconds,
                boot_timeout_s=args.boot_timeout_s,
            )
            warm = None
            if args.warm_run and cold.get("passed"):
                warm = _boot_server_once(
                    java_bin=java_bin,
                    jar_path=jar_path,
                    workdir=workdir,
                    heap=args.heap,
                    seed=args.seed,
                    view_distance=args.view_distance,
                    soak_seconds=args.soak_seconds,
                    boot_timeout_s=args.boot_timeout_s,
                )
            passed = bool(cold.get("passed")) and (warm is None or bool(warm.get("passed")))
            if not passed:
                all_passed = False
            results.append(
                {
                    "label": label,
                    "jar_name": jar_path.name,
                    "jar_sha256": sha256_file(jar_path),
                    "passed": passed,
                    "cold_boot": cold,
                    "warm_boot": warm,
                }
            )

    hw = collect_hardware_profile(java_bin)
    report: dict[str, Any] = {
        "schema": SCHEMA_VERSION,
        "suite": "bench-server",
        "status": "PASS" if all_passed else "FAIL",
        "hardware": hw,
        "config": {
            "seed": args.seed,
            "heap": args.heap,
            "view_distance": args.view_distance,
            "soak_seconds": args.soak_seconds,
            "warm_run": args.warm_run,
        },
        "results": results,
    }

    def _fmt(val: Any) -> str:
        return "N/A" if val is None else str(val)

    mem_label = f"{hw['memory_gib']} GiB RAM" if hw["memory_gib"] is not None else "unknown RAM"
    md_lines = [
        f"# GoldLeaf Portable Server Benchmark (`{report['status']}`)",
        "",
        f"- **Host:** `{hw['cpu_model']}` (`{hw['logical_cpus']}` vCPU, `{mem_label}`, `{hw['os']} {hw['os_release']} {hw['arch']}`)",
        f"- **JDK:** `{hw['java_version']}`",
        f"- **Parameters:** `seed={args.seed}`, `heap={args.heap}`, `view-distance={args.view_distance}`, `soak={args.soak_seconds}s`",
        "",
        "| Target | JAR SHA-256 (12) | Cold Boot (ms) | Warm Boot (ms) | Resting PSS (MiB) | Resting RSS (MiB) | Shutdown (ms) | Status |",
        "| :--- | :--- | ---: | ---: | ---: | ---: | ---: | :---: |",
    ]
    for r in results:
        c = r["cold_boot"]
        w = r["warm_boot"] or {}
        md_lines.append(
            f"| `{r['label']}` | `{r['jar_sha256'][:12]}` | "
            f"{_fmt(c.get('boot_wall_ms'))} | {_fmt(w.get('boot_wall_ms'))} | "
            f"{_fmt(c.get('resting_pss_mib'))} | {_fmt(c.get('resting_rss_mib'))} | "
            f"{_fmt(c.get('shutdown_ms'))} | "
            f"{'PASS' if r['passed'] else 'FAIL'} |"
        )
    md_lines.append("")

    if args.out_dir:
        json_p, md_p = write_report_pair(args.out_dir, "benchmark-report", report, "\n".join(md_lines))
        print(f"Wrote {json_p} and {md_p}")
    else:
        print(json.dumps(report, indent=2))
    return 0 if all_passed else 1


def check_native_sanitizer_prerequisites() -> tuple[bool, str | None]:
    """Verify host OS and C11 compiler prerequisites for Linux ASan/UBSan/libFuzzer gates."""
    os_name = platform.system()
    if os_name != "Linux":
        return False, f"Native ASan/UBSan/libFuzzer gates require Linux (detected {os_name})"
    if not (shutil.which("clang") or shutil.which("gcc")):
        return False, "Native ASan/UBSan/libFuzzer gates require clang or gcc in PATH"
    return True, None


def cmd_parity_suite(args: argparse.Namespace) -> int:
    repo_root: pathlib.Path = args.repo_root.resolve()
    gradlew = repo_root / ("gradlew.bat" if platform.system() == "Windows" else "gradlew")
    if not gradlew.is_file():
        print(f"ERROR: Gradle wrapper not found in {repo_root}", file=sys.stderr)
        return 1

    skip_native = bool(getattr(args, "skip_native_sanitizers", False))
    native_ok, native_reason = check_native_sanitizer_prerequisites()

    steps: list[tuple[str, list[str]]] = [
        (
            "native_asan_ubsan",
            [
                str(gradlew),
                ":folia-server:testGoldLeafNativeSanitizers",
                ":folia-server:testGoldLeafWorldgenVanillaSanitizers",
                "--console=plain",
            ],
        ),
        (
            "native_libfuzzer_smoke",
            [
                str(gradlew),
                "fuzzGoldLeafNativeSmoke",
                f"-PgoldleafFuzzMaxTimeSec={args.fuzz_seconds}",
                f"-PgoldleafFuzzRuns={args.fuzz_runs}",
                "--console=plain",
            ],
        ),
        (
            "java_lca_migration_and_preflight",
            [
                str(gradlew),
                ":folia-server:test",
                "--tests",
                "dev.leafcraft.goldleaf.storage.LcaMigrationAndAdvisorTest",
                "--tests",
                "dev.leafcraft.goldleaf.diagnostics.PluginPreflightAndHazardTest",
                "--tests",
                "dev.leafcraft.goldleaf.diagnostics.Stage5WiringTest",
                "--console=plain",
            ],
        ),
        (
            "python_tooling_tests",
            [
                sys.executable,
                "-m",
                "unittest",
                "discover",
                "-s",
                str(repo_root / "scripts"),
                "-p",
                "test_*.py",
                "-v",
            ],
        ),
        (
            "benchmark_kit_tests",
            [
                sys.executable,
                "-m",
                "unittest",
                "discover",
                "-s",
                str(repo_root / "benchmarks"),
                "-p",
                "test_*.py",
                "-v",
            ],
        ),
    ]

    results: list[dict[str, Any]] = []
    skipped_gates: list[str] = []
    all_passed = True
    for name, cmd in steps:
        if name in NATIVE_SANITIZER_GATES:
            if skip_native:
                reason = native_reason or "Skipped explicitly via --skip-native-sanitizers"
                skipped_gates.append(name)
                results.append(
                    {
                        "gate": name,
                        "status": "SKIPPED",
                        "skipped": True,
                        "passed": None,
                        "exit_code": None,
                        "elapsed_s": 0.0,
                        "skip_reason": reason,
                        "output_tail": [reason],
                    }
                )
                print(f"[parity-suite] {name}: SKIPPED ({reason})")
                continue
            if not native_ok:
                all_passed = False
                msg = (
                    f"{native_reason}. Pass --skip-native-sanitizers to skip native C11 gates "
                    "and run JVM/Python parity gates on this host."
                )
                results.append(
                    {
                        "gate": name,
                        "status": "FAIL",
                        "skipped": False,
                        "passed": False,
                        "exit_code": 1,
                        "elapsed_s": 0.0,
                        "output_tail": [msg],
                    }
                )
                print(f"[parity-suite] {name}: FAIL ({msg})")
                continue

        t0 = time.monotonic()
        try:
            proc = subprocess.run(
                cmd,
                cwd=str(repo_root),
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                check=False,
            )
            exit_code = proc.returncode
            combined_out = (proc.stdout + "\n" + proc.stderr).strip()
        except (OSError, subprocess.SubprocessError) as exc:
            exit_code = -1
            combined_out = str(exc)
        elapsed_s = round(time.monotonic() - t0, 2)
        passed = exit_code == 0
        if not passed:
            all_passed = False
        tail_lines = combined_out.splitlines()[-12:]
        results.append(
            {
                "gate": name,
                "status": "PASS" if passed else "FAIL",
                "skipped": False,
                "passed": passed,
                "exit_code": exit_code,
                "elapsed_s": elapsed_s,
                "output_tail": tail_lines,
            }
        )
        print(f"[parity-suite] {name}: {'PASS' if passed else 'FAIL'} ({elapsed_s}s)")

    hw = collect_hardware_profile()
    report: dict[str, Any] = {
        "schema": SCHEMA_VERSION,
        "suite": "parity-suite",
        "status": "PASS" if all_passed else "FAIL",
        "hardware": hw,
        "skipped_gates": skipped_gates,
        "gates": results,
    }

    mem_label = f"{hw['memory_gib']} GiB RAM" if hw["memory_gib"] is not None else "unknown RAM"
    md_lines = [
        f"# GoldLeaf Public Verification & Parity Report (`{report['status']}`)",
        "",
        f"- **Host:** `{hw['cpu_model']}` (`{hw['logical_cpus']}` vCPU, `{mem_label}`, `{hw['os']} {hw['os_release']} {hw['arch']}`)",
        f"- **JDK:** `{hw['java_version']}`",
        f"- **UTC Timestamp:** `{hw['captured_at_utc']}`",
    ]
    if skipped_gates:
        md_lines.append(
            f"- **Skipped Gates:** `{', '.join(skipped_gates)}` (`--skip-native-sanitizers`)"
        )
    md_lines.extend(
        [
            "",
            "| Gate | Duration (s) | Verdict |",
            "| :--- | ---: | :---: |",
        ]
    )
    for r in results:
        md_lines.append(f"| `{r['gate']}` | {r['elapsed_s']:.2f} | {r['status']} |")
    md_lines.append("")

    if args.out_dir:
        json_p, md_p = write_report_pair(args.out_dir, "parity-report", report, "\n".join(md_lines))
        print(f"Wrote {json_p} and {md_p}")
    else:
        print(json.dumps(report, indent=2))
    return 0 if all_passed else 1


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Portable third-party verification, .lca self-test, and benchmark kit for GoldLeaf."
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_art = sub.add_parser("verify-artifact", help="Verify JAR checksum, bundled natives, and GitHub attestations")
    p_art.add_argument("--jar", required=True, type=pathlib.Path)
    p_art.add_argument("--sha256", default=None, help="Expected hex SHA-256 or path to .sha256 file")
    p_art.add_argument("--repo", default="LeafCraftDev/GoldLeaf")
    p_art.add_argument("--verify-attestation", action="store_true")
    p_art.add_argument("--out-dir", type=pathlib.Path, default=None)
    p_art.set_defaults(func=cmd_verify_artifact)

    p_lca = sub.add_parser("lca-self-test", help="Run 3-step .mca <-> .lca --verify + 1-bit Hamming ECC heal proof")
    p_lca.add_argument("--jar", required=True, type=pathlib.Path, help="Path to GoldLeaf Paperclip or Bundler JAR")
    p_lca.add_argument("--world", type=pathlib.Path, default=None, help="User world dir (copied non-destructively)")
    p_lca.add_argument("--synthetic", action="store_true", help="Generate a valid vanilla .mca test region automatically")
    p_lca.add_argument("--synthetic-chunks", type=int, default=16)
    p_lca.add_argument("--no-flip-bit-test", dest="flip_bit_test", action="store_false", default=True)
    p_lca.add_argument("--java", default=None)
    p_lca.add_argument("--out-dir", type=pathlib.Path, default=None)
    p_lca.set_defaults(func=cmd_lca_self_test)

    p_bench = sub.add_parser("bench-server", help="Headless boot/PSS/shutdown benchmark across one or more server JARs")
    p_bench.add_argument(
        "--target",
        required=True,
        action="append",
        help="Server target as label=/path/to/server.jar or /path/to/server.jar (repeatable)",
    )
    p_bench.add_argument("--seed", type=int, default=20260601)
    p_bench.add_argument("--heap", default="2G")
    p_bench.add_argument("--view-distance", type=int, default=10)
    p_bench.add_argument("--soak-seconds", type=int, default=10)
    p_bench.add_argument("--boot-timeout-s", type=int, default=180)
    p_bench.add_argument("--warm-run", action="store_true")
    p_bench.add_argument("--java", default=None)
    p_bench.add_argument("--out-dir", type=pathlib.Path, default=None)
    p_bench.set_defaults(func=cmd_bench_server)

    p_par = sub.add_parser("parity-suite", help="Run source-level ASan/UBSan, libFuzzer, and JUnit parity gates")
    p_par.add_argument("--repo-root", type=pathlib.Path, default=pathlib.Path("."))
    p_par.add_argument("--fuzz-seconds", type=int, default=5)
    p_par.add_argument("--fuzz-runs", type=int, default=20000)
    p_par.add_argument(
        "--skip-native-sanitizers",
        action="store_true",
        default=False,
        help="Skip Linux C11 ASan/UBSan and libFuzzer gates (recorded explicitly as SKIPPED in reports)",
    )
    p_par.add_argument("--out-dir", type=pathlib.Path, default=None)
    p_par.set_defaults(func=cmd_parity_suite)

    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    return int(args.func(args))


if __name__ == "__main__":
    raise SystemExit(main())
