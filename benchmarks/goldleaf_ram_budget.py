#!/usr/bin/env python3
"""
Shared deterministic total-process RAM budgeter for GoldLeaf launchers and benchmarks
(goldleaf-ADR-037 Amendment 2026-12-13, S-004).

Given a desired total OS process RAM limit (`--ram-limit`, e.g. `4G`, `6G`, `8G`),
derives dynamic `-Xms`, budgeted `-Xmx`, `storage.max-offheap-slab-mb`, and
`MALLOC_ARENA_MAX=4` so JVM heap + non-heap + off-heap slabs + optional OpenCL GPU
driver/context memory stay within the target container/process RSS ceiling (`VmHWM`).
"""

from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
import json
import re
import sys
from typing import Any

_SIZE_RE = re.compile(r"^\s*(\d+(?:\.\d+)?)\s*([kKmMgGtT]?[iI]?[bB]?)\s*$")


@dataclass(frozen=True)
class RamBudget:
    total_mb: int
    xms_mb: int
    xmx_mb: int
    offheap_slab_mb: int
    jvm_overhead_mb: int
    gpu_driver_mb: int
    malloc_arena_max: int
    recommend_dynamic_sim: bool

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)

    def xms_flag(self) -> str:
        return f"-Xms{self.xms_mb}m"

    def xmx_flag(self) -> str:
        return f"-Xmx{self.xmx_mb}m"

    def ram_limit_property_flag(self) -> str:
        return f"-Dgoldleaf.ramLimitMb={self.total_mb}"

    def summary_line(self) -> str:
        return (
            f"ram_limit={self.total_mb}MiB -> "
            f"-Xms{self.xms_mb}m -Xmx{self.xmx_mb}m "
            f"offheap={self.offheap_slab_mb}MiB "
            f"jvm_overhead={self.jvm_overhead_mb}MiB "
            f"gpu_driver={self.gpu_driver_mb}MiB "
            f"MALLOC_ARENA_MAX={self.malloc_arena_max} "
            f"dynamic_sim={self.recommend_dynamic_sim}"
        )


def parse_ram_limit_mb(spec: str) -> int:
    """Parses a human-readable RAM size (e.g. '4G', '4096M', '4.5GiB', '6144') into MiB."""
    if not isinstance(spec, str) or not spec.strip():
        raise ValueError(f"Empty RAM limit spec: {spec!r}")
    m = _SIZE_RE.match(spec)
    if not m:
        raise ValueError(f"Invalid RAM limit spec: {spec!r} (expected e.g. 4G, 4096M, 8GiB)")
    val = float(m.group(1))
    unit = m.group(2).lower()
    if val <= 0.0:
        raise ValueError(f"RAM limit must be > 0, got {spec!r}")
    if unit in ("", "m", "mb", "mib"):
        mb = int(round(val))
    elif unit in ("g", "gb", "gib"):
        mb = int(round(val * 1024.0))
    elif unit in ("t", "tb", "tib"):
        mb = int(round(val * 1024.0 * 1024.0))
    elif unit in ("k", "kb", "kib"):
        mb = int(round(val / 1024.0))
    elif unit == "b":
        mb = int(round(val / (1024.0 * 1024.0)))
    else:
        raise ValueError(f"Unsupported RAM unit in {spec!r}")
    if mb < 1024:
        raise ValueError(f"RAM limit too small ({mb} MiB from {spec!r}); minimum is 1024 MiB (1G)")
    return mb


def compute_ram_budget(
    ram_limit_spec: str,
    *,
    gpu_enabled: bool = False,
    gc: str = "g1",
    offheap_mb_override: int | None = None,
) -> RamBudget:
    """Computes deterministic JVM + off-heap + GPU RAM budget from a total-process ceiling."""
    total_mb = parse_ram_limit_mb(ram_limit_spec)
    gc_norm = (gc or "g1").strip().lower()
    if gc_norm not in ("g1", "zgc", "auto", "static-shard", "static-shard-g1"):
        raise ValueError(
            f"Unsupported gc profile {gc!r} (expected g1, zgc, auto, static-shard, or static-shard-g1)"
        )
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
        default_offheap_mb = 96
    elif total_mb <= 4096:
        jvm_overhead_mb = 1920 if is_zgc else 1280
        default_offheap_mb = 256 if is_zgc else 384
    elif total_mb <= 6144:
        jvm_overhead_mb = 2176 if is_zgc else 1408
        default_offheap_mb = 384 if is_zgc else 512
    elif total_mb <= 8192:
        jvm_overhead_mb = 2432 if is_zgc else 1600
        default_offheap_mb = 384 if is_zgc else 768
    else:
        jvm_overhead_mb = 2816 if is_zgc else 1920
        default_offheap_mb = 512 if is_zgc else 1024

    if offheap_mb_override is not None:
        if offheap_mb_override < 0 or (offheap_mb_override != 0 and offheap_mb_override < 16):
            raise ValueError(
                f"offheap_mb_override must be 0 or >= 16, got {offheap_mb_override}"
            )
        offheap_slab_mb = offheap_mb_override
    else:
        offheap_slab_mb = default_offheap_mb

    gpu_driver_mb = 384 if gpu_enabled else 0
    raw_xmx = total_mb - jvm_overhead_mb - gpu_driver_mb - offheap_slab_mb
    if raw_xmx < 512:
        raise ValueError(
            f"Total RAM limit {total_mb} MiB is too tight after reserving "
            f"jvm={jvm_overhead_mb} MiB + gpu={gpu_driver_mb} MiB + offheap={offheap_slab_mb} MiB "
            f"(leaves {raw_xmx} MiB < 512 MiB minimum heap)"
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

    return RamBudget(
        total_mb=total_mb,
        xms_mb=xms_mb,
        xmx_mb=xmx_mb,
        offheap_slab_mb=offheap_slab_mb,
        jvm_overhead_mb=jvm_overhead_mb,
        gpu_driver_mb=gpu_driver_mb,
        malloc_arena_max=4,
        recommend_dynamic_sim=(total_mb <= 4096),
    )


def check_vm_hwm_budget(
    vm_hwm_mib: float,
    limit_mb: int,
    *,
    tolerance_pct: float = 5.0,
) -> dict[str, Any]:
    """Evaluates observed OS VmHWM (MiB) against a target total-RAM limit + tolerance."""
    if limit_mb <= 0:
        raise ValueError(f"limit_mb must be > 0, got {limit_mb}")
    if tolerance_pct < 0.0:
        raise ValueError(f"tolerance_pct must be >= 0, got {tolerance_pct}")
    allowed_max_mib = float(limit_mb) * (1.0 + tolerance_pct / 100.0)
    delta_mib = round(vm_hwm_mib - float(limit_mb), 1)
    return {
        "vm_hwm_mib": round(vm_hwm_mib, 1),
        "limit_mb": limit_mb,
        "tolerance_pct": tolerance_pct,
        "allowed_max_mib": round(allowed_max_mib, 1),
        "delta_mib": delta_mib,
        "within_limit": vm_hwm_mib <= allowed_max_mib,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Compute deterministic GoldLeaf total-RAM budgets.")
    parser.add_argument("--ram-limit", required=True, help="Total process RAM ceiling, e.g. 4G, 8G, 6144M.")
    parser.add_argument("--gpu", action="store_true", help="Reserve OpenCL discrete-GPU driver headroom.")
    parser.add_argument(
        "--gc",
        choices=("g1", "zgc", "auto", "static-shard", "static-shard-g1"),
        default="g1",
        help="Target GC profile.",
    )
    parser.add_argument("--offheap-mb", type=int, default=None, help="Explicit off-heap slab cap override (MiB).")
    args = parser.parse_args(argv)
    budget = compute_ram_budget(
        args.ram_limit,
        gpu_enabled=args.gpu,
        gc=args.gc,
        offheap_mb_override=args.offheap_mb,
    )
    print(json.dumps(budget.to_dict(), indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
