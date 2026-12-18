#!/usr/bin/env python3
"""GoldLeaf direct-classpath JDK 25 Leyden AOT launcher (goldleaf-ADR-016 Layer A).

Unpacks Paperclip's versions/ and libraries/ once per bundler SHA-256, constructs the exact
META-INF/versions.list + META-INF/libraries.list classpath order, and manages a content-addressed
JDK 25 -XX:AOTCache archive with explicit 2-step AOTMode=record/create and atomic promotion.

Why 2-step + warm-world priming?
Training on a brand-new world runs spawn chunk worldgen inside -XX:AOTMode=record, pushing JDK 25's
ReferencedKeySet ConcurrentHashMap past its 32,768*0.75 resize threshold to 65,536 buckets
(262,160 bytes), which exceeds OpenJDK 25's 256 KiB (262,144 B) archived-heap single-object cap.
Training against an existing (or disposable pre-primed) warm world stays below the cap and retains
full AOTClassLinking (~2.6s warm boot vs ~7.1s stock).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import pathlib
import re
import shlex
import signal
import subprocess
import sys
import tempfile
import time
import zipfile
from dataclasses import dataclass

DEFAULT_MAIN_CLASS = "org.bukkit.craftbukkit.Main"
MIN_LEYDEN_JAVA_MAJOR = 25
DEFAULT_UNCOMMIT_DELAY_SEC = 30
DEFAULT_MIN_HEAP_BYTES = 256 * 1024 * 1024
DEFAULT_CODE_CACHE_SIZE = "128m"
TIGHT_1G_CODE_CACHE_SIZE = "64m"
TIGHT_2G_CODE_CACHE_SIZE = "96m"
DEFAULT_NETTY_DIRECT_ARENAS = 4
TIGHT_1G_NETTY_DIRECT_ARENAS = 1
TIGHT_2G_NETTY_DIRECT_ARENAS = 2
DEFAULT_NETTY_MAX_ORDER = 9
TIGHT_2G_NETTY_MAX_ORDER = 8
TIGHT_HEAP_1G_BYTES = 1024 * 1024 * 1024
TIGHT_HEAP_2G_BYTES = 2 * 1024 * 1024 * 1024
HIGH_CORE_CAP_THRESHOLD = 8
LINUX_MALLOC_ENV_DEFAULTS = (
    ("MALLOC_ARENA_MAX", "2"),
    ("MALLOC_MMAP_THRESHOLD_", "131072"),
)
TIGHT_2G_MALLOC_MMAP_THRESHOLD = "65536"
ALLOCATOR_LIB_CANDIDATES = {
    "mimalloc": (
        "/usr/lib/x86_64-linux-gnu/libmimalloc.so.2",
        "/usr/lib/aarch64-linux-gnu/libmimalloc.so.2",
        "/usr/lib64/libmimalloc.so.2",
        "/usr/lib/libmimalloc.so.2",
        "/usr/lib/x86_64-linux-gnu/libmimalloc.so",
        "/usr/lib/aarch64-linux-gnu/libmimalloc.so",
        "/usr/lib64/libmimalloc.so",
        "/usr/lib/libmimalloc.so",
    ),
    "jemalloc": (
        "/usr/lib/x86_64-linux-gnu/libjemalloc.so.2",
        "/usr/lib/aarch64-linux-gnu/libjemalloc.so.2",
        "/usr/lib64/libjemalloc.so.2",
        "/usr/lib/libjemalloc.so.2",
        "/usr/lib/x86_64-linux-gnu/libjemalloc.so",
        "/usr/lib/aarch64-linux-gnu/libjemalloc.so",
        "/usr/lib64/libjemalloc.so",
        "/usr/lib/libjemalloc.so",
    ),
}
ZGC_MIN_LOGICAL_CORES = 6
ZGC_MIN_MAX_HEAP_BYTES = 4 * 1024 * 1024 * 1024
STATIC_SHARD_ZGC_MIN_HEAP_BYTES = 1536 * 1024 * 1024
STATIC_SHARD_PRETOUCH_HOST_RAM_BYTES = 8 * 1024 * 1024 * 1024
GC_PROFILE_CHOICES = ("auto", "zgc", "g1", "static-shard", "static-shard-g1", "none")
DISPOSABLE_SERVER_ARGS = ("--nogui", "--nojline")
AOT_CONTROL_PREFIXES = (
    "-XX:AOTCache=",
    "-XX:AOTCacheOutput=",
    "-XX:AOTMode=",
    "-XX:AOTConfiguration=",
)
GC_SELECTOR_FLAGS = (
    "-XX:+UseG1GC",
    "-XX:+UseZGC",
    "-XX:+UseParallelGC",
    "-XX:+UseSerialGC",
    "-XX:+UseShenandoahGC",
    "-XX:+UseEpsilonGC",
)
COMPACT_HEADERS_FLAGS = (
    "-XX:+UseCompactObjectHeaders",
    "-XX:-UseCompactObjectHeaders",
)
RAM_SIZE_RE = re.compile(r"^(\d+)\s*([kKmMgGtT]?)$")
RAM_UNIT_MULTIPLIERS = {
    "": 1,
    "k": 1024,
    "m": 1024 * 1024,
    "g": 1024 * 1024 * 1024,
    "t": 1024 * 1024 * 1024 * 1024,
}


@dataclass(frozen=True)
class BundlerManifest:
    main_class: str
    version_jars: tuple[str, ...]
    library_jars: tuple[str, ...]


@dataclass(frozen=True)
class TrainingOutcome:
    ok: bool
    mode: str
    aot_class_linking: bool
    detail: str = ""


def sha256_file(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def parse_bundler_manifest(jar_path: pathlib.Path) -> BundlerManifest:
    with zipfile.ZipFile(jar_path, "r") as zf:
        main_class = DEFAULT_MAIN_CLASS
        if "META-INF/main-class" in zf.namelist():
            raw_main = zf.read("META-INF/main-class").decode("utf-8").strip()
            if raw_main:
                main_class = raw_main

        def _read_list(entry_name: str) -> tuple[str, ...]:
            if entry_name not in zf.namelist():
                raise ValueError(f"Bundler JAR {jar_path} is missing {entry_name}")
            items: list[str] = []
            for raw_line in zf.read(entry_name).decode("utf-8").splitlines():
                line = raw_line.strip()
                if not line:
                    continue
                parts = line.split("\t")
                if len(parts) < 3:
                    raise ValueError(f"Malformed entry in {entry_name}: {raw_line!r}")
                items.append(parts[2])
            return tuple(items)

        return BundlerManifest(
            main_class=main_class,
            version_jars=_read_list("META-INF/versions.list"),
            library_jars=_read_list("META-INF/libraries.list"),
        )


def parse_java_major(version_output: str) -> int:
    match = re.search(r'version\s+"(\d+)(?:\.(\d+))?', version_output)
    if not match:
        return 0
    major = int(match.group(1))
    if major == 1 and match.group(2):
        return int(match.group(2))
    return major


def detect_java_version(java_bin: str) -> tuple[int, str]:
    proc = subprocess.run(
        [java_bin, "-version"],
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        raise RuntimeError(
            f"Failed to query Java version via {java_bin!r} (rc={proc.returncode}): {proc.stderr.strip()}"
        )
    combined = (proc.stderr or proc.stdout).strip()
    first_line = combined.splitlines()[0] if combined else ""
    return parse_java_major(combined), first_line


def normalize_jvm_args_for_key(jvm_args: list[str]) -> list[str]:
    normalized: list[str] = []
    for arg in jvm_args:
        if any(arg.startswith(prefix) for prefix in AOT_CONTROL_PREFIXES):
            continue
        normalized.append(arg)
    return normalized


def parse_ram_bytes(spec: str) -> int:
    match = RAM_SIZE_RE.match(spec.strip())
    if not match:
        raise ValueError(f"Invalid RAM size specification: {spec!r} (expected e.g. 4G, 6144M, 512K)")
    amount = int(match.group(1))
    unit = match.group(2).lower()
    if amount <= 0:
        raise ValueError(f"RAM size must be positive: {spec!r}")
    return amount * RAM_UNIT_MULTIPLIERS[unit]


def detect_host_ram_bytes() -> int:
    meminfo = pathlib.Path("/proc/meminfo")
    if meminfo.is_file():
        try:
            for line in meminfo.read_text(encoding="utf-8", errors="replace").splitlines():
                if line.startswith("MemTotal:"):
                    parts = line.split()
                    if len(parts) >= 2 and parts[1].isdigit():
                        return int(parts[1]) * 1024
        except OSError:
            pass
    try:
        if hasattr(os, "sysconf"):
            pages = os.sysconf("SC_PHYS_PAGES")
            page_size = os.sysconf("SC_PAGE_SIZE")
            if isinstance(pages, int) and isinstance(page_size, int) and pages > 0 and page_size > 0:
                return pages * page_size
    except (OSError, ValueError):
        pass
    return 0


def format_ram_flag_value(num_bytes: int) -> str:
    if num_bytes <= 0:
        raise ValueError(f"num_bytes must be positive, got {num_bytes}")
    if num_bytes % (1024 * 1024 * 1024) == 0:
        return f"{num_bytes // (1024 * 1024 * 1024)}G"
    if num_bytes % (1024 * 1024) == 0:
        return f"{num_bytes // (1024 * 1024)}m"
    if num_bytes % 1024 == 0:
        return f"{num_bytes // 1024}k"
    return str(num_bytes)


def detect_allocator_library(
    allocator: str,
    *,
    search_paths: dict[str, tuple[str, ...]] | None = None,
) -> str | None:
    if allocator not in ("mimalloc", "jemalloc"):
        return None
    table = ALLOCATOR_LIB_CANDIDATES if search_paths is None else search_paths
    for candidate in table.get(allocator, ()):
        if pathlib.Path(candidate).is_file():
            return candidate
    return None


def resolve_effective_max_heap_bytes(
    user_jvm_args: list[str],
    *,
    max_ram: str | None = None,
    host_ram_bytes: int | None = None,
) -> int:
    user_xmx_spec: str | None = None
    for arg in user_jvm_args:
        if arg.startswith("-Xmx") and len(arg) > 4:
            user_xmx_spec = arg[4:]
    if user_xmx_spec is not None:
        try:
            return parse_ram_bytes(user_xmx_spec)
        except ValueError:
            return 0
    if max_ram is not None:
        return parse_ram_bytes(max_ram)
    detected_ram = detect_host_ram_bytes() if host_ram_bytes is None else max(0, host_ram_bytes)
    return detected_ram // 4


def resolve_launch_env(
    base_env: dict[str, str] | None = None,
    *,
    gc_profile: str = "auto",
    no_native_caps: bool = False,
    platform_name: str | None = None,
    max_heap_bytes: int | None = None,
    allocator: str = "glibc",
    allocator_search_paths: dict[str, tuple[str, ...]] | None = None,
) -> tuple[dict[str, str], dict[str, str]]:
    if allocator not in ("glibc", "auto", "jemalloc", "mimalloc"):
        raise ValueError(f"Unsupported --allocator value: {allocator!r}")
    env = dict(os.environ if base_env is None else base_env)
    injected: dict[str, str] = {}
    plat = sys.platform if platform_name is None else platform_name
    if plat.startswith("linux"):
        preload_lib: str | None = None
        if allocator in ("jemalloc", "mimalloc"):
            preload_lib = detect_allocator_library(allocator, search_paths=allocator_search_paths)
            if preload_lib is None:
                raise ValueError(
                    f"Requested --allocator={allocator}, but no shared library was found on this host"
                )
        elif allocator == "auto":
            preload_lib = (
                detect_allocator_library("mimalloc", search_paths=allocator_search_paths)
                or detect_allocator_library("jemalloc", search_paths=allocator_search_paths)
            )

        if preload_lib is not None:
            existing_preload = env.get("LD_PRELOAD", "").strip()
            existing_parts = [p for p in re.split(r"[:\s]+", existing_preload) if p]
            if preload_lib not in existing_parts:
                new_preload = f"{preload_lib}:{existing_preload}" if existing_preload else preload_lib
                env["LD_PRELOAD"] = new_preload
                injected["LD_PRELOAD"] = new_preload
        elif gc_profile != "none" and not no_native_caps:
            tight_2g = max_heap_bytes is not None and 0 < max_heap_bytes <= TIGHT_HEAP_2G_BYTES
            for key, default_value in LINUX_MALLOC_ENV_DEFAULTS:
                value = (
                    TIGHT_2G_MALLOC_MMAP_THRESHOLD
                    if (key == "MALLOC_MMAP_THRESHOLD_" and tight_2g)
                    else default_value
                )
                if key not in env:
                    env[key] = value
                    injected[key] = value
    return env, injected


def format_cmd_for_print(cmd: list[str], injected_env: dict[str, str] | None = None) -> str:
    if not injected_env:
        return shlex.join(cmd)
    env_prefix = " ".join(f"{k}={shlex.quote(v)}" for k, v in injected_env.items())
    return f"{env_prefix} {shlex.join(cmd)}"


def compute_ram_limit_budget(
    ram_limit_spec: str,
    *,
    gpu_enabled: bool = False,
    gc_profile: str = "g1",
) -> dict[str, int | bool]:
    """Mirrors scripts/goldleaf_ram_budget.py so launcher and benchmark budgets match 1:1."""
    total_bytes = parse_ram_bytes(ram_limit_spec)
    total_mb = total_bytes // (1024 * 1024)
    if total_mb < 1024:
        raise ValueError(f"--ram-limit must be >= 1024M (1G), got {ram_limit_spec!r}")
    gc_norm = (gc_profile or "g1").strip().lower()
    is_static = gc_norm in ("static-shard", "static-shard-g1")
    if gc_norm == "zgc":
        is_zgc = True
    elif gc_norm == "static-shard":
        is_zgc = total_mb >= 4096
    elif gc_norm == "auto":
        is_zgc = total_mb >= 6144
    else:
        is_zgc = False
    if total_mb <= 2048:
        jvm_overhead_mb = 1216 if is_zgc else 640
        offheap_slab_mb = 96
    elif total_mb <= 4096:
        jvm_overhead_mb = 1920 if is_zgc else 1280
        offheap_slab_mb = 256 if is_zgc else 384
    elif total_mb <= 6144:
        jvm_overhead_mb = 2176 if is_zgc else 1408
        offheap_slab_mb = 384 if is_zgc else 512
    elif total_mb <= 8192:
        jvm_overhead_mb = 2432 if is_zgc else 1600
        offheap_slab_mb = 384 if is_zgc else 768
    else:
        jvm_overhead_mb = 2816 if is_zgc else 1920
        offheap_slab_mb = 512 if is_zgc else 1024
    gpu_driver_mb = 384 if gpu_enabled else 0
    raw_xmx = total_mb - jvm_overhead_mb - gpu_driver_mb - offheap_slab_mb
    if raw_xmx < 512:
        raise ValueError(
            f"--ram-limit {ram_limit_spec!r} ({total_mb} MiB) leaves only {raw_xmx} MiB for heap (< 512 MiB)"
        )
    xmx_mb = (raw_xmx // 64) * 64
    if is_static:
        xms_mb = xmx_mb
    elif xmx_mb <= 1536:
        xms_mb = 256
    elif xmx_mb <= 4096:
        xms_mb = 512
    else:
        xms_mb = 1024
    xms_mb = min(xms_mb, xmx_mb)
    return {
        "total_mb": total_mb,
        "xms_mb": xms_mb,
        "xmx_mb": xmx_mb,
        "offheap_slab_mb": offheap_slab_mb,
        "jvm_overhead_mb": jvm_overhead_mb,
        "gpu_driver_mb": gpu_driver_mb,
        "malloc_arena_max": 4,
        "recommend_dynamic_sim": total_mb <= 4096,
    }


def resolve_jvm_args(
    user_jvm_args: list[str],
    *,
    java_major: int,
    gc_profile: str = "auto",
    max_ram: str | None = None,
    min_ram: str | None = None,
    soft_max_ram: str | None = None,
    uncommit_delay: int = DEFAULT_UNCOMMIT_DELAY_SEC,
    no_compact_headers: bool = False,
    no_native_caps: bool = False,
    logical_cores: int | None = None,
    host_ram_bytes: int | None = None,
) -> tuple[list[str], str]:
    if gc_profile not in GC_PROFILE_CHOICES:
        raise ValueError(f"Unsupported --gc-profile value: {gc_profile!r}")
    if uncommit_delay < 0:
        raise ValueError(f"--uncommit-delay must be >= 0, got {uncommit_delay}")

    user_args = normalize_jvm_args_for_key(list(user_jvm_args))
    user_xmx_spec: str | None = None
    for arg in user_args:
        if arg.startswith("-Xmx") and len(arg) > 4:
            user_xmx_spec = arg[4:]

    parsed_max_ram: int | None = parse_ram_bytes(max_ram) if max_ram is not None else None
    if min_ram is not None:
        parse_ram_bytes(min_ram)
    if soft_max_ram is not None:
        parse_ram_bytes(soft_max_ram)

    detected_ram = detect_host_ram_bytes() if host_ram_bytes is None else max(0, host_ram_bytes)
    if user_xmx_spec is not None:
        try:
            resolved_max_heap_bytes = parse_ram_bytes(user_xmx_spec)
        except ValueError:
            resolved_max_heap_bytes = 0
    elif parsed_max_ram is not None:
        resolved_max_heap_bytes = parsed_max_ram
    else:
        resolved_max_heap_bytes = detected_ram // 4

    cores = logical_cores if logical_cores is not None else (os.cpu_count() or 1)
    is_static_profile = gc_profile in ("static-shard", "static-shard-g1")

    has_user_xms = any(
        (arg.startswith("-Xms") and len(arg) > 4) or arg.startswith("-XX:InitialHeapSize=") for arg in user_args
    )
    has_user_gc = any(arg in GC_SELECTOR_FLAGS for arg in user_args)
    has_user_compact_headers = any(arg in COMPACT_HEADERS_FLAGS for arg in user_args)
    has_user_soft_max = any(arg.startswith("-XX:SoftMaxHeapSize=") for arg in user_args)
    has_user_z_uncommit = any(arg in ("-XX:+ZUncommit", "-XX:-ZUncommit") for arg in user_args)
    has_user_z_uncommit_delay = any(arg.startswith("-XX:ZUncommitDelay=") for arg in user_args)
    has_user_disable_explicit_gc = any(
        arg in ("-XX:+DisableExplicitGC", "-XX:-DisableExplicitGC") for arg in user_args
    )
    has_user_perf_shared_mem = any(
        arg in ("-XX:+PerfDisableSharedMem", "-XX:-PerfDisableSharedMem") for arg in user_args
    )
    has_user_pre_touch = any(
        arg in ("-XX:+AlwaysPreTouch", "-XX:-AlwaysPreTouch") for arg in user_args
    )
    has_user_unlock_exp = any(arg == "-XX:+UnlockExperimentalVMOptions" for arg in user_args)
    has_user_parallel_ref = any(
        arg in ("-XX:+ParallelRefProcEnabled", "-XX:-ParallelRefProcEnabled") for arg in user_args
    )
    has_user_max_pause = any(arg.startswith("-XX:MaxGCPauseMillis=") for arg in user_args)
    has_user_max_tenuring = any(arg.startswith("-XX:MaxTenuringThreshold=") for arg in user_args)
    has_user_g1_region_size = any(arg.startswith("-XX:G1HeapRegionSize=") for arg in user_args)
    has_user_g1_new_size = any(arg.startswith("-XX:G1NewSizePercent=") for arg in user_args)
    has_user_g1_max_new_size = any(arg.startswith("-XX:G1MaxNewSizePercent=") for arg in user_args)
    has_user_g1_reserve = any(arg.startswith("-XX:G1ReservePercent=") for arg in user_args)
    has_user_g1_waste = any(arg.startswith("-XX:G1HeapWastePercent=") for arg in user_args)
    has_user_g1_mixed_count = any(arg.startswith("-XX:G1MixedGCCountTarget=") for arg in user_args)
    has_user_g1_mixed_live = any(arg.startswith("-XX:G1MixedGCLiveThresholdPercent=") for arg in user_args)
    has_user_g1_rset_pct = any(arg.startswith("-XX:G1RSetUpdatingPauseTimePercent=") for arg in user_args)
    has_user_ihop = any(arg.startswith("-XX:InitiatingHeapOccupancyPercent=") for arg in user_args)
    has_user_g1_periodic = any(arg.startswith("-XX:G1PeriodicGCInterval=") for arg in user_args)
    has_user_g1_periodic_load = any(
        arg.startswith("-XX:G1PeriodicGCSystemLoadThreshold=") for arg in user_args
    )
    has_user_max_heap_free = any(arg.startswith("-XX:MaxHeapFreeRatio=") for arg in user_args)
    has_user_min_heap_free = any(arg.startswith("-XX:MinHeapFreeRatio=") for arg in user_args)
    has_user_code_cache = any(arg.startswith("-XX:ReservedCodeCacheSize=") for arg in user_args)
    has_user_parallel_gc_threads = any(arg.startswith("-XX:ParallelGCThreads=") for arg in user_args)
    has_user_conc_gc_threads = any(arg.startswith("-XX:ConcGCThreads=") for arg in user_args)
    has_user_g1_refinement = any(arg.startswith("-XX:G1ConcRefinementThreads=") for arg in user_args)
    has_user_ci_compiler = any(arg.startswith("-XX:CICompilerCount=") for arg in user_args)
    has_user_netty_arenas = any(arg.startswith("-Dio.netty.allocator.numDirectArenas=") for arg in user_args)
    has_user_netty_max_order = any(arg.startswith("-Dio.netty.allocator.maxOrder=") for arg in user_args)
    has_user_trim_native_heap = any(arg.startswith("-XX:TrimNativeHeapInterval=") for arg in user_args)

    injected: list[str] = []
    if max_ram is not None and user_xmx_spec is None:
        injected.append(f"-Xmx{max_ram.strip()}")

    if min_ram is not None and not has_user_xms:
        injected.append(f"-Xms{min_ram.strip()}")
    elif is_static_profile and not has_user_xms:
        if user_xmx_spec is not None:
            injected.append(f"-Xms{user_xmx_spec.strip()}")
        elif max_ram is not None:
            injected.append(f"-Xms{max_ram.strip()}")
        elif resolved_max_heap_bytes > 0:
            injected.append(f"-Xms{format_ram_flag_value(resolved_max_heap_bytes)}")
    elif gc_profile != "none" and not has_user_xms:
        xms_bytes = (
            min(DEFAULT_MIN_HEAP_BYTES, resolved_max_heap_bytes)
            if resolved_max_heap_bytes > 0
            else DEFAULT_MIN_HEAP_BYTES
        )
        injected.append(f"-Xms{format_ram_flag_value(xms_bytes)}")

    if (
        gc_profile != "none"
        and java_major >= MIN_LEYDEN_JAVA_MAJOR
        and not no_compact_headers
        and not has_user_compact_headers
    ):
        injected.append("-XX:+UseCompactObjectHeaders")

    if gc_profile == "none":
        selected_profile = "none"
        if soft_max_ram is not None and not has_user_soft_max:
            injected.append(f"-XX:SoftMaxHeapSize={soft_max_ram.strip()}")
    elif has_user_gc:
        selected_profile = "user-override"
        if soft_max_ram is not None and not has_user_soft_max:
            injected.append(f"-XX:SoftMaxHeapSize={soft_max_ram.strip()}")
    else:
        if gc_profile == "zgc":
            selected_profile = "zgc"
        elif gc_profile == "g1":
            selected_profile = "g1"
        elif gc_profile == "static-shard-g1":
            selected_profile = "static-shard-g1"
        elif gc_profile == "static-shard":
            selected_profile = (
                "static-shard"
                if (cores >= ZGC_MIN_LOGICAL_CORES and resolved_max_heap_bytes >= STATIC_SHARD_ZGC_MIN_HEAP_BYTES)
                else "static-shard-g1"
            )
        else:
            selected_profile = (
                "zgc"
                if (cores >= ZGC_MIN_LOGICAL_CORES and resolved_max_heap_bytes >= ZGC_MIN_MAX_HEAP_BYTES)
                else "g1"
            )

        if selected_profile == "zgc":
            injected.append("-XX:+UseZGC")
            if not has_user_z_uncommit:
                injected.append("-XX:+ZUncommit")
            if not has_user_z_uncommit_delay:
                injected.append(f"-XX:ZUncommitDelay={uncommit_delay}")
            if soft_max_ram is not None and not has_user_soft_max:
                injected.append(f"-XX:SoftMaxHeapSize={soft_max_ram.strip()}")
        elif selected_profile == "static-shard":
            injected.append("-XX:+UseZGC")
            if not has_user_z_uncommit:
                if uncommit_delay >= 300:
                    injected.append("-XX:+ZUncommit")
                    if not has_user_z_uncommit_delay:
                        injected.append(f"-XX:ZUncommitDelay={uncommit_delay}")
                else:
                    injected.append("-XX:-ZUncommit")
            if not has_user_disable_explicit_gc:
                injected.append("-XX:+DisableExplicitGC")
            if not has_user_perf_shared_mem:
                injected.append("-XX:+PerfDisableSharedMem")
            if detected_ram > STATIC_SHARD_PRETOUCH_HOST_RAM_BYTES and not has_user_pre_touch:
                injected.append("-XX:+AlwaysPreTouch")
            if soft_max_ram is not None and not has_user_soft_max:
                injected.append(f"-XX:SoftMaxHeapSize={soft_max_ram.strip()}")
        elif selected_profile == "static-shard-g1":
            injected.append("-XX:+UseG1GC")
            if not has_user_parallel_ref:
                injected.append("-XX:+ParallelRefProcEnabled")
            if not has_user_disable_explicit_gc:
                injected.append("-XX:+DisableExplicitGC")
            if not has_user_perf_shared_mem:
                injected.append("-XX:+PerfDisableSharedMem")
            if not has_user_unlock_exp:
                injected.append("-XX:+UnlockExperimentalVMOptions")
            if not has_user_max_pause:
                injected.append("-XX:MaxGCPauseMillis=25")
            if not has_user_max_tenuring:
                injected.append("-XX:MaxTenuringThreshold=12")
            if not has_user_g1_region_size:
                injected.append("-XX:G1HeapRegionSize=8M")
            if not has_user_g1_new_size:
                injected.append("-XX:G1NewSizePercent=30")
            if not has_user_g1_max_new_size:
                injected.append("-XX:G1MaxNewSizePercent=45")
            if not has_user_g1_reserve:
                injected.append("-XX:G1ReservePercent=20")
            if not has_user_g1_waste:
                injected.append("-XX:G1HeapWastePercent=5")
            if not has_user_g1_mixed_count:
                injected.append("-XX:G1MixedGCCountTarget=4")
            if not has_user_ihop:
                injected.append("-XX:InitiatingHeapOccupancyPercent=30")
            if not has_user_g1_mixed_live:
                injected.append("-XX:G1MixedGCLiveThresholdPercent=90")
            if not has_user_g1_rset_pct:
                injected.append("-XX:G1RSetUpdatingPauseTimePercent=5")
            if detected_ram > STATIC_SHARD_PRETOUCH_HOST_RAM_BYTES and not has_user_pre_touch:
                injected.append("-XX:+AlwaysPreTouch")
            if soft_max_ram is not None and not has_user_soft_max:
                injected.append(f"-XX:SoftMaxHeapSize={soft_max_ram.strip()}")
        else:
            injected.append("-XX:+UseG1GC")
            if not has_user_parallel_ref:
                injected.append("-XX:+ParallelRefProcEnabled")
            if not has_user_max_pause:
                injected.append("-XX:MaxGCPauseMillis=100")
            if not has_user_g1_reserve:
                injected.append("-XX:G1ReservePercent=15")
            if not has_user_ihop:
                injected.append("-XX:InitiatingHeapOccupancyPercent=25")
            if not has_user_g1_periodic:
                injected.append("-XX:G1PeriodicGCInterval=15000")
            if not has_user_g1_periodic_load:
                injected.append("-XX:G1PeriodicGCSystemLoadThreshold=0")
            if not has_user_max_heap_free:
                tight_heap_2g = 0 < resolved_max_heap_bytes <= TIGHT_HEAP_2G_BYTES
                injected.append(f"-XX:MaxHeapFreeRatio={35 if tight_heap_2g else 50}")
            if not has_user_min_heap_free:
                injected.append("-XX:MinHeapFreeRatio=15")
            if soft_max_ram is not None and not has_user_soft_max:
                injected.append(f"-XX:SoftMaxHeapSize={soft_max_ram.strip()}")

    if gc_profile != "none" and not no_native_caps:
        tight_1g = 0 < resolved_max_heap_bytes <= TIGHT_HEAP_1G_BYTES
        tight_2g = 0 < resolved_max_heap_bytes <= TIGHT_HEAP_2G_BYTES
        if not has_user_code_cache:
            code_cache = (
                TIGHT_1G_CODE_CACHE_SIZE
                if tight_1g
                else (TIGHT_2G_CODE_CACHE_SIZE if tight_2g else DEFAULT_CODE_CACHE_SIZE)
            )
            injected.append(f"-XX:ReservedCodeCacheSize={code_cache}")
        if cores > HIGH_CORE_CAP_THRESHOLD:
            if selected_profile in ("g1", "zgc", "static-shard", "static-shard-g1"):
                if not has_user_parallel_gc_threads:
                    injected.append(f"-XX:ParallelGCThreads={min(cores, 8)}")
                if not has_user_conc_gc_threads:
                    injected.append(f"-XX:ConcGCThreads={min(max(1, cores // 4), 2)}")
            if selected_profile in ("g1", "static-shard-g1") and not has_user_g1_refinement:
                injected.append(f"-XX:G1ConcRefinementThreads={min(cores, 4)}")
            if not has_user_ci_compiler:
                injected.append(f"-XX:CICompilerCount={min(max(2, cores // 2), 4)}")
        if not has_user_netty_arenas:
            netty_arenas = (
                TIGHT_1G_NETTY_DIRECT_ARENAS
                if tight_1g
                else (TIGHT_2G_NETTY_DIRECT_ARENAS if tight_2g else DEFAULT_NETTY_DIRECT_ARENAS)
            )
            injected.append(f"-Dio.netty.allocator.numDirectArenas={netty_arenas}")
        if not has_user_netty_max_order:
            netty_max_order = TIGHT_2G_NETTY_MAX_ORDER if tight_2g else DEFAULT_NETTY_MAX_ORDER
            injected.append(f"-Dio.netty.allocator.maxOrder={netty_max_order}")
        if sys.platform == "linux" and java_major >= MIN_LEYDEN_JAVA_MAJOR and not has_user_trim_native_heap:
            injected.append("-XX:TrimNativeHeapInterval=30000")

    return [*injected, *user_args], selected_profile


def compute_cache_key(
    bundler_sha256: str,
    java_version_line: str,
    jvm_args: list[str],
    main_class: str,
) -> str:
    payload = json.dumps(
        {
            "bundler_sha256": bundler_sha256,
            "java_version": java_version_line,
            "jvm_args": normalize_jvm_args_for_key(jvm_args),
            "main_class": main_class,
        },
        sort_keys=True,
        separators=(",", ":"),
    ).encode("utf-8")
    return hashlib.sha256(payload).hexdigest()[:16]


def build_direct_classpath(workdir: pathlib.Path, manifest: BundlerManifest) -> list[pathlib.Path]:
    jars: list[pathlib.Path] = []
    for rel in manifest.version_jars:
        jars.append(workdir / "versions" / rel)
    for rel in manifest.library_jars:
        jars.append(workdir / "libraries" / rel)
    return jars


def ensure_unpacked(
    java_bin: str,
    jar_path: pathlib.Path,
    bundler_sha256: str,
    workdir: pathlib.Path,
    manifest: BundlerManifest,
) -> list[pathlib.Path]:
    workdir.mkdir(parents=True, exist_ok=True)
    cp_jars = build_direct_classpath(workdir, manifest)
    stamp_path = workdir / ".goldleaf-unpacked.json"
    if stamp_path.is_file():
        try:
            stamp = json.loads(stamp_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            stamp = {}
        if stamp.get("bundler_sha256") == bundler_sha256 and all(p.is_file() for p in cp_jars):
            return cp_jars

    print(
        "[GoldLeaf Launcher] Unpacking server JAR libraries (one-time per bundler build)...",
        file=sys.stderr,
    )
    t_unpack = time.monotonic()
    proc = subprocess.run(
        [java_bin, "-Dpaperclip.patchonly=true", "-jar", str(jar_path)],
        cwd=str(workdir),
        check=False,
    )
    if proc.returncode != 0:
        raise RuntimeError(
            f"Paperclip patchonly unpack failed for {jar_path} (rc={proc.returncode})"
        )
    missing = [str(p) for p in cp_jars if not p.is_file()]
    if missing:
        raise RuntimeError(
            f"Paperclip unpack completed but {len(missing)} expected JAR(s) are missing, e.g. {missing[0]}"
        )
    print(
        f"[GoldLeaf Launcher] Unpacked {len(cp_jars)} classpath JARs in {time.monotonic() - t_unpack:.1f}s.",
        file=sys.stderr,
    )
    tmp_stamp = workdir / f".goldleaf-unpacked-{os.getpid()}.json.tmp"
    tmp_stamp.write_text(
        json.dumps({"bundler_sha256": bundler_sha256, "unpacked_at": time.time()}, indent=2) + "\n",
        encoding="utf-8",
    )
    os.replace(tmp_stamp, stamp_path)
    return cp_jars


def is_eula_accepted(workdir: pathlib.Path) -> bool:
    eula_path = workdir / "eula.txt"
    if not eula_path.is_file():
        return False
    try:
        content = eula_path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return False
    for raw_line in content.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        if key.strip().lower() == "eula" and value.strip().lower() == "true":
            return True
    return False


def _read_level_name_from_properties(workdir: pathlib.Path) -> str:
    props_path = workdir / "server.properties"
    if not props_path.is_file():
        return "world"
    try:
        content = props_path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return "world"
    for raw_line in content.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        if key.strip() == "level-name" and value.strip():
            return value.strip()
    return "world"


def has_existing_world(workdir: pathlib.Path, server_args: list[str]) -> bool:
    universe = workdir
    level_name = _read_level_name_from_properties(workdir)
    idx = 0
    while idx < len(server_args):
        arg = server_args[idx]
        if arg in ("--world", "-W", "--level-name") and idx + 1 < len(server_args):
            level_name = server_args[idx + 1]
            idx += 2
            continue
        if arg.startswith("--world=") or arg.startswith("--level-name="):
            level_name = arg.split("=", 1)[1]
            idx += 1
            continue
        if arg in ("--universe", "-U") and idx + 1 < len(server_args):
            u_path = pathlib.Path(server_args[idx + 1])
            universe = u_path if u_path.is_absolute() else (workdir / u_path)
            idx += 2
            continue
        if arg.startswith("--universe="):
            u_path = pathlib.Path(arg.split("=", 1)[1])
            universe = u_path if u_path.is_absolute() else (workdir / u_path)
            idx += 1
            continue
        idx += 1

    world_path = pathlib.Path(level_name)
    world_dir = world_path if world_path.is_absolute() else (universe / world_path)
    return (world_dir / "level.dat").is_file()


def is_aot_heap_limit_error(output: str) -> bool:
    return "Cannot archive the sub-graph" in output


def is_aot_gc_incompat_error(output: str) -> bool:
    lower = output.lower()
    incompat_markers = (
        "aotclasslinking is not supported",
        "cannot use aotclasslinking",
        "heap archiving is not supported",
        "archived heap objects are not supported",
        "archived java heap is not supported",
        "cds heap is not supported",
        "does not support archived heap",
        "cannot archive java heap",
    )
    if any(marker in lower for marker in incompat_markers):
        return True
    return "usezgc" in lower and ("aotclasslinking" in lower or "archived heap" in lower or "aot" in lower)


def _summarize_aot_error(output: str) -> str:
    lines = [line.strip() for line in output.splitlines() if line.strip()]
    err_lines = [line for line in lines if "[error" in line.lower() or "error" in line.lower()]
    chosen = err_lines[-4:] if err_lines else lines[-4:]
    return " | ".join(chosen)


def prepare_disposable_train_dir(scratch_dir: pathlib.Path, workdir: pathlib.Path) -> pathlib.Path:
    scratch_dir.mkdir(parents=True, exist_ok=True)
    for subdir in ("versions", "libraries"):
        src = workdir / subdir
        dst = scratch_dir / subdir
        if src.exists() and not dst.exists():
            try:
                dst.symlink_to(src)
            except OSError:
                pass
    (scratch_dir / "eula.txt").write_text("eula=true\n", encoding="utf-8")
    (scratch_dir / "server.properties").write_text(
        "online-mode=false\nserver-port=0\nlevel-seed=0\nspawn-protection=0\n",
        encoding="utf-8",
    )
    cfg_dir = scratch_dir / "config"
    cfg_dir.mkdir(exist_ok=True)
    (cfg_dir / "goldleaf.yml").write_text(
        "worldgen:\n  opencl-gpu-enabled: false\n",
        encoding="utf-8",
    )
    return scratch_dir


def read_aot_metadata(meta_path: pathlib.Path) -> dict[str, object]:
    if not meta_path.is_file():
        return {}
    try:
        data = json.loads(meta_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return {}
    return data if isinstance(data, dict) else {}


def is_valid_aot_cache(aot_path: pathlib.Path, meta_path: pathlib.Path, expected_key: str) -> bool:
    if not aot_path.is_file() or aot_path.stat().st_size <= 0 or not meta_path.is_file():
        return False
    return read_aot_metadata(meta_path).get("cache_key") == expected_key


def cleanup_aot_temps(tmp_aot: pathlib.Path, tmp_cfg: pathlib.Path | None = None) -> None:
    tmp_aot.unlink(missing_ok=True)
    pathlib.Path(f"{tmp_aot}.config").unlink(missing_ok=True)
    if tmp_cfg is not None:
        tmp_cfg.unlink(missing_ok=True)


def promote_aot_atomically(
    tmp_aot: pathlib.Path,
    final_aot: pathlib.Path,
    meta_path: pathlib.Path,
    meta_payload: dict[str, object],
) -> bool:
    if not tmp_aot.is_file() or tmp_aot.stat().st_size <= 0:
        cleanup_aot_temps(tmp_aot)
        return False
    os.replace(tmp_aot, final_aot)
    pathlib.Path(f"{tmp_aot}.config").unlink(missing_ok=True)
    tmp_meta = meta_path.parent / f".{meta_path.name}.{os.getpid()}.tmp"
    tmp_meta.write_text(json.dumps(meta_payload, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    os.replace(tmp_meta, meta_path)
    return True


def run_headless_boot(
    cmd: list[str],
    workdir: pathlib.Path,
    timeout_sec: int,
    *,
    stop_on_done: bool = True,
    env: dict[str, str] | None = None,
) -> int:
    proc = subprocess.Popen(
        cmd,
        cwd=str(workdir),
        env=env,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        bufsize=1,
    )
    sent_stop = False
    deadline = time.monotonic() + max(30, timeout_sec)
    assert proc.stdout is not None
    assert proc.stdin is not None
    try:
        for line in proc.stdout:
            sys.stdout.write(line)
            sys.stdout.flush()
            if stop_on_done and not sent_stop and "Done (" in line and "For help, type" in line:
                sent_stop = True
                proc.stdin.write("stop\n")
                proc.stdin.flush()
            if time.monotonic() > deadline:
                proc.terminate()
                try:
                    proc.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait(timeout=5)
                raise TimeoutError(f"AOT training exceeded {timeout_sec}s timeout")
        return proc.wait(timeout=max(10, int(deadline - time.monotonic())))
    except KeyboardInterrupt:
        proc.terminate()
        try:
            proc.wait(timeout=15)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=5)
        raise


def run_headless_training(cmd: list[str], workdir: pathlib.Path, timeout_sec: int) -> int:
    return run_headless_boot(cmd, workdir, timeout_sec, stop_on_done=True)


def run_aot_create(
    java_bin: str,
    jvm_args: list[str],
    classpath: str,
    cfg_path: pathlib.Path,
    out_aot: pathlib.Path,
    timeout_sec: int,
    extra_args: list[str] | None = None,
    env: dict[str, str] | None = None,
) -> tuple[int, str]:
    cmd = [
        java_bin,
        *jvm_args,
        *(extra_args or []),
        "-XX:AOTMode=create",
        f"-XX:AOTConfiguration={cfg_path}",
        f"-XX:AOTCache={out_aot}",
        "-cp",
        classpath,
    ]
    proc = subprocess.run(
        cmd,
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        timeout=max(30, timeout_sec),
        check=False,
    )
    output = proc.stdout or ""
    if proc.returncode != 0:
        out_aot.unlink(missing_ok=True)
    return proc.returncode, output


def _retry_without_class_linking(
    java_bin: str,
    jvm_args: list[str],
    classpath: str,
    cfg_path: pathlib.Path,
    tmp_aot: pathlib.Path,
    timeout_sec: int,
    *,
    mode_label: str,
    reason: str = (
        "AOTMode=create hit JDK 25's 256 KiB archived-heap object cap "
        "(ReferencedKeySet overflow from worldgen/heavy load)"
    ),
) -> TrainingOutcome:
    print(
        f"[GoldLeaf Launcher] WARN: {reason}; retrying with -XX:-AOTClassLinking.",
        file=sys.stderr,
    )
    retry_rc, retry_out = run_aot_create(
        java_bin,
        jvm_args,
        classpath,
        cfg_path,
        tmp_aot,
        timeout_sec,
        extra_args=["-XX:-AOTClassLinking"],
    )
    if retry_rc == 0 and tmp_aot.is_file() and tmp_aot.stat().st_size > 0:
        return TrainingOutcome(
            ok=True,
            mode=f"{mode_label}-no-class-linking",
            aot_class_linking=False,
        )
    return TrainingOutcome(
        ok=False,
        mode=f"{mode_label}-no-class-linking",
        aot_class_linking=False,
        detail=_summarize_aot_error(retry_out),
    )


def finalize_recorded_aot_config(
    java_bin: str,
    jvm_args: list[str],
    classpath: str,
    cfg_path: pathlib.Path,
    tmp_aot: pathlib.Path,
    timeout_sec: int,
    *,
    mode_label: str,
    allow_no_class_linking_fallback: bool = True,
) -> TrainingOutcome:
    if not cfg_path.is_file() or cfg_path.stat().st_size <= 0:
        return TrainingOutcome(
            ok=False,
            mode=mode_label,
            aot_class_linking=True,
            detail=f"AOT configuration was not created: {cfg_path}",
        )

    print(
        "[GoldLeaf Launcher] Assembling Leyden AOTCache archive (~5-10s)...",
        file=sys.stderr,
    )
    t_create = time.monotonic()
    rc, output = run_aot_create(
        java_bin, jvm_args, classpath, cfg_path, tmp_aot, timeout_sec, extra_args=None
    )
    if rc == 0 and tmp_aot.is_file() and tmp_aot.stat().st_size > 0:
        print(
            f"[GoldLeaf Launcher] Assembled Leyden AOTCache in {time.monotonic() - t_create:.1f}s.",
            file=sys.stderr,
        )
        return TrainingOutcome(ok=True, mode=mode_label, aot_class_linking=True)

    if allow_no_class_linking_fallback and is_aot_gc_incompat_error(output):
        return _retry_without_class_linking(
            java_bin,
            jvm_args,
            classpath,
            cfg_path,
            tmp_aot,
            timeout_sec,
            mode_label=mode_label,
            reason="AOTMode=create rejected archived heap objects under the selected GC (e.g. ZGC)",
        )

    if is_aot_heap_limit_error(output) and allow_no_class_linking_fallback:
        return _retry_without_class_linking(
            java_bin, jvm_args, classpath, cfg_path, tmp_aot, timeout_sec, mode_label=mode_label
        )

    return TrainingOutcome(
        ok=False,
        mode=mode_label,
        aot_class_linking=True,
        detail=_summarize_aot_error(output),
    )


def _record_init_settings_config(
    java_bin: str,
    jvm_args: list[str],
    classpath: str,
    main_class: str,
    workdir: pathlib.Path,
    scratch_root: pathlib.Path,
    cfg_path: pathlib.Path,
    timeout_sec: int,
    env: dict[str, str] | None = None,
) -> int:
    init_dir = prepare_disposable_train_dir(scratch_root / "init", workdir)
    cmd = [
        java_bin,
        *jvm_args,
        "-XX:AOTMode=record",
        f"-XX:AOTConfiguration={cfg_path}",
        "-cp",
        classpath,
        main_class,
        *DISPOSABLE_SERVER_ARGS,
        "--initSettings",
    ]
    if env is not None:
        return run_headless_boot(cmd, init_dir, timeout_sec, stop_on_done=False, env=env)
    return run_headless_boot(cmd, init_dir, timeout_sec, stop_on_done=False)


def train_aot_cache(
    java_bin: str,
    jvm_args: list[str],
    classpath: str,
    main_class: str,
    server_args: list[str],
    workdir: pathlib.Path,
    aot_dir: pathlib.Path,
    tmp_aot: pathlib.Path,
    timeout_sec: int,
    train_mode: str = "auto",
    env: dict[str, str] | None = None,
) -> TrainingOutcome:
    aot_dir.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".goldleaf-train-", dir=str(aot_dir)) as tmp_dir_str:
        scratch_root = pathlib.Path(tmp_dir_str)

        if train_mode == "init":
            init_cfg = scratch_root / "init.aotconfig"
            print(
                "[GoldLeaf Launcher] Recording AOT startup profile via --initSettings...",
                file=sys.stderr,
            )
            t_rec = time.monotonic()
            rc = _record_init_settings_config(
                java_bin, jvm_args, classpath, main_class, workdir, scratch_root, init_cfg, timeout_sec, env=env
            )
            if rc != 0:
                return TrainingOutcome(
                    ok=False,
                    mode="init",
                    aot_class_linking=True,
                    detail=f"--initSettings record exited with rc={rc}",
                )
            print(
                f"[GoldLeaf Launcher] Recorded --initSettings AOT profile in {time.monotonic() - t_rec:.1f}s.",
                file=sys.stderr,
            )
            return finalize_recorded_aot_config(
                java_bin, jvm_args, classpath, init_cfg, tmp_aot, timeout_sec, mode_label="init"
            )

        # Warm-world training ("auto" or "warm"): use existing world when ready, else prime a
        # disposable world in scratch_root so we never pollute workdir or hit cold-worldgen overflow.
        warm_cfg = scratch_root / "warm.aotconfig"
        if is_eula_accepted(workdir) and has_existing_world(workdir, server_args):
            mode_label = "warm"
            record_cwd = workdir
            record_server_args = server_args
            print(
                "[GoldLeaf Launcher] Recording AOT startup profile against existing warm world "
                "(server will boot and stop automatically)...",
                file=sys.stderr,
            )
        else:
            mode_label = "disposable-warm"
            disposable_dir = prepare_disposable_train_dir(scratch_root / "warm-world", workdir)
            record_cwd = disposable_dir
            record_server_args = list(DISPOSABLE_SERVER_ARGS)
            print(
                "[GoldLeaf Launcher] Priming temporary warm world so AOT training avoids "
                "cold-worldgen heap limits (workdir stays untouched)...",
                file=sys.stderr,
            )
            t_prime = time.monotonic()
            prime_cmd = [java_bin, *jvm_args, "-cp", classpath, main_class, *record_server_args]
            prime_rc = (
                run_headless_boot(prime_cmd, disposable_dir, timeout_sec, stop_on_done=True, env=env)
                if env is not None
                else run_headless_boot(prime_cmd, disposable_dir, timeout_sec, stop_on_done=True)
            )
            if prime_rc != 0:
                return TrainingOutcome(
                    ok=False,
                    mode=mode_label,
                    aot_class_linking=True,
                    detail=f"Disposable warm-world prime exited with rc={prime_rc}",
                )
            print(
                f"[GoldLeaf Launcher] Temporary warm world primed in {time.monotonic() - t_prime:.1f}s; "
                "recording AOT startup profile (server will boot and stop automatically)...",
                file=sys.stderr,
            )

        t_rec = time.monotonic()
        record_cmd = [
            java_bin,
            *jvm_args,
            "-XX:AOTMode=record",
            f"-XX:AOTConfiguration={warm_cfg}",
            "-cp",
            classpath,
            main_class,
            *record_server_args,
        ]
        record_rc = (
            run_headless_boot(record_cmd, record_cwd, timeout_sec, stop_on_done=True, env=env)
            if env is not None
            else run_headless_boot(record_cmd, record_cwd, timeout_sec, stop_on_done=True)
        )
        if record_rc != 0:
            return TrainingOutcome(
                ok=False,
                mode=mode_label,
                aot_class_linking=True,
                detail=f"AOTMode=record exited with rc={record_rc}",
            )
        print(
            f"[GoldLeaf Launcher] Recorded AOT profile in {time.monotonic() - t_rec:.1f}s; "
            "assembling Leyden AOTCache archive (~5-10s)...",
            file=sys.stderr,
        )
        t_create = time.monotonic()
        create_rc, create_out = run_aot_create(
            java_bin, jvm_args, classpath, warm_cfg, tmp_aot, timeout_sec, extra_args=None
        )
        if create_rc == 0 and tmp_aot.is_file() and tmp_aot.stat().st_size > 0:
            print(
                f"[GoldLeaf Launcher] Assembled Leyden AOTCache in {time.monotonic() - t_create:.1f}s.",
                file=sys.stderr,
            )
            return TrainingOutcome(ok=True, mode=mode_label, aot_class_linking=True)

        if is_aot_gc_incompat_error(create_out):
            return _retry_without_class_linking(
                java_bin,
                jvm_args,
                classpath,
                warm_cfg,
                tmp_aot,
                timeout_sec,
                mode_label=mode_label,
                reason="AOTMode=create rejected archived heap objects under the selected GC (e.g. ZGC)",
            )

        if is_aot_heap_limit_error(create_out):
            if train_mode == "auto":
                print(
                    "[GoldLeaf Launcher] WARN: Warm-world AOTMode=create hit JDK 25's 256 KiB "
                    "archived-heap object cap; falling back to --initSettings full AOTClassLinking.",
                    file=sys.stderr,
                )
                init_cfg = scratch_root / "init-fallback.aotconfig"
                init_rc = _record_init_settings_config(
                    java_bin,
                    jvm_args,
                    classpath,
                    main_class,
                    workdir,
                    scratch_root,
                    init_cfg,
                    timeout_sec,
                    env=env,
                )
                if init_rc == 0 and init_cfg.is_file() and init_cfg.stat().st_size > 0:
                    print(
                        "[GoldLeaf Launcher] Assembling --initSettings AOTCache archive (~5-8s)...",
                        file=sys.stderr,
                    )
                    init_create_rc, _ = run_aot_create(
                        java_bin, jvm_args, classpath, init_cfg, tmp_aot, timeout_sec, extra_args=None
                    )
                    if init_create_rc == 0 and tmp_aot.is_file() and tmp_aot.stat().st_size > 0:
                        return TrainingOutcome(ok=True, mode="init-fallback", aot_class_linking=True)

            # Last resort: retain recorded warm classes without AOTClassLinking archived heap
            return _retry_without_class_linking(
                java_bin,
                jvm_args,
                classpath,
                warm_cfg,
                tmp_aot,
                timeout_sec,
                mode_label=mode_label,
            )

        return TrainingOutcome(
            ok=False,
            mode=mode_label,
            aot_class_linking=True,
            detail=_summarize_aot_error(create_out),
        )


def parse_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Launch GoldLeaf via exact Paperclip-order direct classpath + JDK 25 Leyden AOTCache."
    )
    parser.add_argument("--jar", required=True, help="Path to folia-bundler-*.jar")
    parser.add_argument("--workdir", default=".", help="Server working directory (default: current directory)")
    parser.add_argument("--aot-dir", default=None, help="Directory for .aot cache files (default: <workdir>/.goldleaf-aot)")
    parser.add_argument("--java", default="java", help="Path to java binary (default: java)")
    parser.add_argument(
        "--jvm-arg",
        action="append",
        default=[],
        help="Repeatable JVM flag (e.g. --jvm-arg=-Xms2G --jvm-arg=-Xmx2G)",
    )
    parser.add_argument(
        "--gc-profile",
        choices=GC_PROFILE_CHOICES,
        default="auto",
        help=(
            "JDK 25 GC/memory profile (default: auto). auto optimizes workstation idle RSS "
            "(GenZGC + ZUncommit on >= 6 cores and >= 4 GiB heap, G1 otherwise); static-shard "
            "uses zero-Full-GC Generational ZGC with -Xms == -Xmx, -XX:-ZUncommit, and PreTouch "
            "on > 8 GiB hosts (goldleaf-ADR-053); static-shard-g1 uses G1 Tuned "
            "(MaxGCPauseMillis=25, MaxTenuringThreshold=12, -Xms == -Xmx) for strict-RSS or "
            "low-core shards; none injects no GC/header flags."
        ),
    )
    parser.add_argument(
        "--max-ram",
        default=None,
        help="Optional max JVM heap size (e.g. 4G, 6144M); adds -Xmx unless overridden via --jvm-arg",
    )
    parser.add_argument(
        "--ram-limit",
        default=None,
        help=(
            "Optional total process RAM ceiling (e.g. 4G, 8G). Automatically derives dynamic -Xms, "
            "budgeted -Xmx, recommended storage.max-offheap-slab-mb, and MALLOC_ARENA_MAX=4 "
            "while leaving --max-ram behavior unchanged when omitted."
        ),
    )
    parser.add_argument(
        "--ram-limit-gpu",
        action="store_true",
        help="Reserve discrete OpenCL GPU driver/context headroom (384 MiB) when computing --ram-limit",
    )
    parser.add_argument(
        "--min-ram",
        default=None,
        help="Optional initial JVM heap size (e.g. 256M); defaults to -Xms256m (clamped to <= -Xmx) unless overridden",
    )
    parser.add_argument(
        "--soft-max-ram",
        default=None,
        help="Optional -XX:SoftMaxHeapSize target (e.g. 3G) for ZGC/dynamic heap sizing",
    )
    parser.add_argument(
        "--uncommit-delay",
        type=int,
        default=DEFAULT_UNCOMMIT_DELAY_SEC,
        help=f"Seconds before ZGC uncommits unused heap pages (default: {DEFAULT_UNCOMMIT_DELAY_SEC})",
    )
    parser.add_argument(
        "--no-compact-headers",
        action="store_true",
        help="Disable automatic -XX:+UseCompactObjectHeaders on JDK 25+",
    )
    parser.add_argument(
        "--no-native-caps",
        action="store_true",
        help="Disable automatic Netty arena, code-cache, high-core GC/JIT thread, and Linux glibc malloc caps",
    )
    parser.add_argument(
        "--allocator",
        choices=("glibc", "auto", "jemalloc", "mimalloc"),
        default="glibc",
        help=(
            "Linux native C allocator strategy (default: glibc with MALLOC_ARENA_MAX/MALLOC_MMAP_THRESHOLD_). "
            "auto probes system mimalloc/jemalloc for LD_PRELOAD and falls back to glibc; "
            "jemalloc/mimalloc require the shared library to be installed."
        ),
    )
    parser.add_argument("--no-aot", action="store_true", help="Disable Leyden AOTCache (still uses direct classpath)")
    parser.add_argument("--retrain", action="store_true", help="Force retraining the AOTCache archive")
    parser.add_argument(
        "--train-now",
        action="store_true",
        help="Run an automated boot->stop training pass first if AOT cache is absent or --retrain is set",
    )
    parser.add_argument(
        "--train-only",
        action="store_true",
        help="Exit after training completes (implies --train-now)",
    )
    parser.add_argument(
        "--train-mode",
        choices=("auto", "warm", "init"),
        default="auto",
        help=(
            "AOT training strategy for --train-now/--train-only (default: auto). "
            "auto/warm train against an existing or disposable pre-primed warm world for full "
            "AOTClassLinking (~2.6s boot); init trains via --initSettings (~15s train, ~3.5s boot)."
        ),
    )
    parser.add_argument("--train-timeout", type=int, default=180, help="Timeout in seconds for --train-now (default: 180)")
    parser.add_argument("--print-cmd", action="store_true", help="Print resolved launch command and exit without running")
    parser.add_argument(
        "server_args",
        nargs=argparse.REMAINDER,
        help="Arguments passed to GoldLeaf (prefix with --, e.g. -- --nogui)",
    )
    return parser.parse_args(argv)


def run_server_subprocess(
    cmd: list[str],
    workdir: pathlib.Path,
    env: dict[str, str],
) -> int:
    """Runs the GoldLeaf JVM child process and forwards SIGTERM/SIGINT so terminating the
    launcher never orphans a live JVM child (S-002)."""
    proc = subprocess.Popen(cmd, cwd=str(workdir), env=env)
    prev_handlers: dict[int, object] = {}

    def _forward_signal(signum: int, _frame: object) -> None:
        if proc.poll() is None:
            try:
                proc.send_signal(signum)
            except OSError:
                pass

    signals_to_hook = [signal.SIGINT]
    if hasattr(signal, "SIGTERM"):
        signals_to_hook.append(signal.SIGTERM)
    for sig in signals_to_hook:
        try:
            prev_handlers[sig] = signal.signal(sig, _forward_signal)
        except (ValueError, OSError):
            pass

    try:
        while True:
            try:
                return proc.wait()
            except KeyboardInterrupt:
                _forward_signal(signal.SIGINT, None)
    finally:
        if proc.poll() is None:
            try:
                proc.terminate()
                proc.wait(timeout=10)
            except Exception:
                try:
                    proc.kill()
                    proc.wait(timeout=5)
                except Exception:
                    pass
        for sig, prev in prev_handlers.items():
            try:
                signal.signal(sig, prev)  # type: ignore[arg-type]
            except (ValueError, OSError):
                pass


def main(argv: list[str] | None = None) -> int:
    args = parse_args(sys.argv[1:] if argv is None else argv)
    jar_path = pathlib.Path(args.jar).resolve()
    if not jar_path.is_file():
        print(f"[GoldLeaf Launcher] ERROR: Bundler JAR not found: {jar_path}", file=sys.stderr)
        return 2

    workdir = pathlib.Path(args.workdir).resolve()
    aot_dir = pathlib.Path(args.aot_dir).resolve() if args.aot_dir else (workdir / ".goldleaf-aot")
    server_args = list(args.server_args)
    if server_args and server_args[0] == "--":
        server_args = server_args[1:]
    if not server_args:
        server_args = ["--nogui"]

    manifest = parse_bundler_manifest(jar_path)
    bundler_sha = sha256_file(jar_path)
    java_major, java_version_line = detect_java_version(args.java)
    cp_jars = ensure_unpacked(args.java, jar_path, bundler_sha, workdir, manifest)
    classpath = os.pathsep.join(str(p) for p in cp_jars)

    use_aot = not args.no_aot
    if use_aot and java_major < MIN_LEYDEN_JAVA_MAJOR:
        print(
            f"[GoldLeaf Launcher] WARN: Java {java_major} detected ({java_version_line}); "
            f"Leyden -XX:AOTCache requires JDK {MIN_LEYDEN_JAVA_MAJOR}+. Falling back to direct-CP JIT.",
            file=sys.stderr,
        )
        use_aot = False

    effective_max_ram = args.max_ram
    effective_min_ram = args.min_ram
    ram_budget: dict[str, int | bool] | None = None
    try:
        if args.ram_limit:
            ram_budget = compute_ram_limit_budget(
                args.ram_limit,
                gpu_enabled=args.ram_limit_gpu,
                gc_profile=args.gc_profile,
            )
            if effective_max_ram is None:
                effective_max_ram = f"{ram_budget['xmx_mb']}m"
            if effective_min_ram is None:
                effective_min_ram = f"{ram_budget['xms_mb']}m"
            print(
                f"[GoldLeaf Launcher] Total RAM budget ({args.ram_limit}): "
                f"-Xms{ram_budget['xms_mb']}m -Xmx{ram_budget['xmx_mb']}m | "
                f"offheap={ram_budget['offheap_slab_mb']}MiB | "
                f"jvm_overhead={ram_budget['jvm_overhead_mb']}MiB | "
                f"gpu_driver={ram_budget['gpu_driver_mb']}MiB | "
                f"MALLOC_ARENA_MAX={ram_budget['malloc_arena_max']}",
                file=sys.stderr,
            )
        effective_jvm_args = list(args.jvm_arg)
        if ram_budget is not None and not any(a.startswith("-Dgoldleaf.ramLimitMb=") for a in effective_jvm_args):
            effective_jvm_args.append(f"-Dgoldleaf.ramLimitMb={ram_budget['total_mb']}")
        jvm_args, selected_gc_profile = resolve_jvm_args(
            effective_jvm_args,
            java_major=java_major,
            gc_profile=args.gc_profile,
            max_ram=effective_max_ram,
            min_ram=effective_min_ram,
            soft_max_ram=args.soft_max_ram,
            uncommit_delay=args.uncommit_delay,
            no_compact_headers=args.no_compact_headers,
            no_native_caps=args.no_native_caps,
        )
        resolved_max_heap_bytes = resolve_effective_max_heap_bytes(
            list(args.jvm_arg),
            max_ram=effective_max_ram,
        )
        launch_env, injected_env = resolve_launch_env(
            gc_profile=args.gc_profile,
            no_native_caps=args.no_native_caps,
            max_heap_bytes=resolved_max_heap_bytes,
            allocator=args.allocator,
        )
        if ram_budget is not None and "MALLOC_ARENA_MAX" not in os.environ:
            launch_env["MALLOC_ARENA_MAX"] = str(ram_budget["malloc_arena_max"])
            injected_env["MALLOC_ARENA_MAX"] = str(ram_budget["malloc_arena_max"])
    except ValueError as exc:
        print(f"[GoldLeaf Launcher] ERROR: {exc}", file=sys.stderr)
        return 2
    cache_key = compute_cache_key(bundler_sha, java_version_line, jvm_args, manifest.main_class)
    final_aot = aot_dir / f"goldleaf-{cache_key}.aot"
    meta_path = aot_dir / f"goldleaf-{cache_key}.meta.json"
    meta_payload: dict[str, object] = {
        "cache_key": cache_key,
        "bundler_sha256": bundler_sha,
        "java_version": java_version_line,
        "gc_profile": selected_gc_profile,
        "jvm_args": jvm_args,
        "main_class": manifest.main_class,
        "created_at": time.time(),
    }

    has_cache = use_aot and (not args.retrain) and is_valid_aot_cache(final_aot, meta_path, cache_key)
    if use_aot and (args.train_now or args.train_only) and not has_cache:
        aot_dir.mkdir(parents=True, exist_ok=True)
        tmp_aot = aot_dir / f".goldleaf-{cache_key}-{os.getpid()}.aot.tmp"
        if args.print_cmd:
            tmp_cfg = aot_dir / f".goldleaf-{cache_key}-{os.getpid()}.aotconfig"
            preview_args = [*server_args, "--initSettings"] if args.train_mode == "init" else server_args
            train_cmd = [
                args.java,
                *jvm_args,
                "-XX:AOTMode=record",
                f"-XX:AOTConfiguration={tmp_cfg}",
                "-cp",
                classpath,
                manifest.main_class,
                *preview_args,
            ]
            print(format_cmd_for_print(train_cmd, injected_env))
            return 0
        train_reason = "--retrain requested" if args.retrain else "no cached archive for this JAR/JVM/flag set"
        print(
            f"[GoldLeaf Launcher] One-time Leyden AOT training ({cache_key}, mode={args.train_mode}; "
            f"{train_reason}) — this adds ~15-35s now so future startups are ~2-3x faster.",
            file=sys.stderr,
        )
        t_train_total = time.monotonic()
        try:
            outcome = train_aot_cache(
                java_bin=args.java,
                jvm_args=jvm_args,
                classpath=classpath,
                main_class=manifest.main_class,
                server_args=server_args,
                workdir=workdir,
                aot_dir=aot_dir,
                tmp_aot=tmp_aot,
                timeout_sec=args.train_timeout,
                train_mode=args.train_mode,
                env=launch_env,
            )
        except BaseException:
            cleanup_aot_temps(tmp_aot)
            raise
        if outcome.ok:
            meta_payload["train_mode"] = outcome.mode
            meta_payload["aot_class_linking"] = outcome.aot_class_linking
            if promote_aot_atomically(tmp_aot, final_aot, meta_path, meta_payload):
                size_mib = final_aot.stat().st_size / (1024 * 1024)
                print(
                    f"[GoldLeaf Launcher] Promoted AOTCache {final_aot.name} "
                    f"({size_mib:.1f} MiB, mode={outcome.mode}, classLinking={outcome.aot_class_linking}) "
                    f"in {time.monotonic() - t_train_total:.1f}s.",
                    file=sys.stderr,
                )
                has_cache = True
            else:
                print(
                    "[GoldLeaf Launcher] ERROR: AOT training reported success but produced no archive.",
                    file=sys.stderr,
                )
        else:
            cleanup_aot_temps(tmp_aot)
            detail_suffix = f": {outcome.detail}" if outcome.detail else ""
            print(
                f"[GoldLeaf Launcher] ERROR: AOT training failed (mode={outcome.mode}){detail_suffix}",
                file=sys.stderr,
            )
        if args.train_only:
            return 0 if has_cache else 1

    if not use_aot:
        cmd = [args.java, *jvm_args, "-cp", classpath, manifest.main_class, *server_args]
        if args.print_cmd:
            print(format_cmd_for_print(cmd, injected_env))
            return 0
        return run_server_subprocess(cmd, workdir, launch_env)

    if has_cache:
        cmd = [args.java, *jvm_args, f"-XX:AOTCache={final_aot}", "-cp", classpath, manifest.main_class, *server_args]
        if args.print_cmd:
            print(format_cmd_for_print(cmd, injected_env))
            return 0
        cached_meta = read_aot_metadata(meta_path)
        cached_mode = cached_meta.get("train_mode", "cached")
        cached_mib = final_aot.stat().st_size / (1024 * 1024)
        print(
            f"[GoldLeaf Launcher] Using cached Leyden AOTCache {final_aot.name} "
            f"({cached_mib:.1f} MiB, mode={cached_mode}).",
            file=sys.stderr,
        )
        return run_server_subprocess(cmd, workdir, launch_env)

    # Live-run training (2-step): serve normally under AOTMode=record and assemble AOTCache on clean /stop
    aot_dir.mkdir(parents=True, exist_ok=True)
    tmp_aot = aot_dir / f".goldleaf-{cache_key}-{os.getpid()}.aot.tmp"
    tmp_cfg = aot_dir / f".goldleaf-{cache_key}-{os.getpid()}.aotconfig"
    cmd = [
        args.java,
        *jvm_args,
        "-XX:AOTMode=record",
        f"-XX:AOTConfiguration={tmp_cfg}",
        "-cp",
        classpath,
        manifest.main_class,
        *server_args,
    ]
    if args.print_cmd:
        print(format_cmd_for_print(cmd, injected_env))
        return 0
    print(
        f"[GoldLeaf Launcher] First run for this JAR/JVM/flag set ({cache_key}): recording AOT profile "
        "— this boot runs at normal speed and will assemble the cache on clean /stop (~5-10s).",
        file=sys.stderr,
    )
    try:
        rc = run_server_subprocess(cmd, workdir, launch_env)
        if rc == 0:
            outcome = finalize_recorded_aot_config(
                java_bin=args.java,
                jvm_args=jvm_args,
                classpath=classpath,
                cfg_path=tmp_cfg,
                tmp_aot=tmp_aot,
                timeout_sec=args.train_timeout,
                mode_label="live",
                allow_no_class_linking_fallback=True,
            )
            if outcome.ok:
                meta_payload["train_mode"] = outcome.mode
                meta_payload["aot_class_linking"] = outcome.aot_class_linking
                if promote_aot_atomically(tmp_aot, final_aot, meta_path, meta_payload):
                    size_mib = final_aot.stat().st_size / (1024 * 1024)
                    print(
                        f"[GoldLeaf Launcher] Promoted AOTCache {final_aot.name} "
                        f"({size_mib:.1f} MiB, mode={outcome.mode}, classLinking={outcome.aot_class_linking}).",
                        file=sys.stderr,
                    )
                    if not outcome.aot_class_linking:
                        print(
                            "[GoldLeaf Launcher] TIP: Run once with --train-now --retrain on your warm world "
                            "to upgrade to full AOTClassLinking (~2.6s boot).",
                            file=sys.stderr,
                        )
            else:
                detail_suffix = f": {outcome.detail}" if outcome.detail else ""
                print(
                    f"[GoldLeaf Launcher] WARN: AOT assembly failed after /stop{detail_suffix}",
                    file=sys.stderr,
                )
    finally:
        cleanup_aot_temps(tmp_aot, tmp_cfg)
    return rc


if __name__ == "__main__":
    raise SystemExit(main())
