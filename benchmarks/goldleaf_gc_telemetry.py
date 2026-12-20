#!/usr/bin/env python3
"""
Shared OpenJDK 25 GC/safepoint log parser, pure-vs-GC MSPT attribution helper,
and canonical low-jitter JVM GC flag profiles for GoldLeaf benchmark harnesses
(`goldleaf-ADR-053` `STATICMEM-01`, `STATICMEM-02`; `goldleaf-ADR-019`).
"""

from __future__ import annotations

import pathlib
import re
import sys
import tempfile
from typing import Any

G1_TUNED_FLAGS: tuple[str, ...] = (
    "-XX:+UseG1GC",
    "-XX:+ParallelRefProcEnabled",
    "-XX:+DisableExplicitGC",
    "-XX:+UseCompactObjectHeaders",
    "-XX:+PerfDisableSharedMem",
    "-XX:+UnlockExperimentalVMOptions",
    "-XX:MaxGCPauseMillis=25",
    "-XX:MaxTenuringThreshold=12",
    "-XX:G1HeapRegionSize=8M",
    "-XX:G1NewSizePercent=30",
    "-XX:G1MaxNewSizePercent=45",
    "-XX:G1ReservePercent=20",
    "-XX:G1HeapWastePercent=5",
    "-XX:G1MixedGCCountTarget=4",
    "-XX:InitiatingHeapOccupancyPercent=30",
    "-XX:G1MixedGCLiveThresholdPercent=90",
    "-XX:G1RSetUpdatingPauseTimePercent=5",
)

ZGC_STATIC_FLAGS: tuple[str, ...] = (
    "-XX:+UseZGC",
    "-XX:-ZUncommit",
    "-XX:+UseCompactObjectHeaders",
    "-XX:+DisableExplicitGC",
    "-XX:+PerfDisableSharedMem",
)

G1_PAUSE_RE = re.compile(
    r"\[gc\s*\]\s+GC\((\d+)\)\s+Pause\s+(Young|Full|Remark|Cleanup)[^\n]*?\s([0-9]+(?:\.[0-9]+)?)ms"
)
G1_HEAP_RE = re.compile(
    r"GC\(\d+\)\s+Pause\s+(?:Young|Full)[^\n]*?\s(\d+)M->(\d+)M\((\d+)M\)\s+([0-9]+(?:\.[0-9]+)?)ms"
)
G1_REGION_SIZE_RE = re.compile(r"Heap Region Size:\s*(\d+)M")
G1_OLD_REGIONS_RE = re.compile(r"GC\(\d+\)\s+Old regions:\s*(\d+)->(\d+)")

ZGC_PAUSE_RE = re.compile(
    r"\[gc,phases\s*\]\s+GC\(\d+\)\s+[YO]:\s+Pause\s+(?:Mark Start|Mark End|Relocate Start)[^\n]*?\s([0-9]+(?:\.[0-9]+)?)ms"
)
ZGC_CYCLE_RE = re.compile(
    r"\[gc\s*\]\s+GC\(\d+\)\s+(Major|Minor)\s+Collection\s+\([^)]*\)\s+(\d+)M\((\d+)%\)->(\d+)M\((\d+)%\)"
)
ZGC_OLD_RE = re.compile(
    r"\[gc,phases\s*\]\s+GC\(\d+\)\s+O:\s+Old Generation\s+(\d+)M\((\d+)%\)->(\d+)M\((\d+)%\)"
)
ZGC_STALL_LINE_RE = re.compile(r"Allocation Stall\s+\([^)]+\)\s+([0-9]+(?:\.[0-9]+)?)ms")
ZGC_ALLOC_RATE_RE = re.compile(
    r"Memory:\s+Allocation Rate\s+([0-9]+(?:\.[0-9]+)?)\s*/\s*([0-9]+(?:\.[0-9]+)?)\s+.*?MB/s"
)
SAFEPOINT_RE = re.compile(
    r'Safepoint\s+"([^"]+)",.*?Reaching safepoint:\s*(\d+)\s*ns,\s*At safepoint:\s*(\d+)\s*ns,'
    r'\s*Leaving safepoint:\s*(\d+)\s*ns,\s*Total:\s*(\d+)\s*ns'
)


def xlog_gc_safepoint_flag(gc_log_path: pathlib.Path | str) -> str:
    return f"-Xlog:gc*,safepoint:file={gc_log_path}:time,uptime,level,tags"


def build_harness_gc_flags(gc_profile: str = "static-shard-g1", *, pre_touch: bool = False) -> list[str]:
    prof = (gc_profile or "static-shard-g1").strip().lower()
    if prof in ("static-shard", "zgc", "zgc-static"):
        flags = list(ZGC_STATIC_FLAGS)
    elif prof in ("static-shard-g1", "g1", "g1-tuned"):
        flags = list(G1_TUNED_FLAGS)
    else:
        raise ValueError(
            f"Unsupported gc_profile {gc_profile!r} (expected static-shard, static-shard-g1, zgc, or g1)"
        )
    if pre_touch:
        flags.append("-XX:+AlwaysPreTouch")
    return flags


def empty_gc_summary(offset: int = 0) -> dict[str, Any]:
    return {
        "offset": offset,
        "collector": "unknown",
        "gc_count": 0,
        "full_gc_count": 0,
        "to_space_exhausted": 0,
        "zgc_major_count": 0,
        "zgc_minor_count": 0,
        "zgc_allocation_stalls": 0,
        "zgc_stall_sum_ms": 0.0,
        "zgc_stall_max_ms": 0.0,
        "gc_sum_ms": 0.0,
        "gc_max_ms": 0.0,
        "safepoint_count": 0,
        "safepoint_sum_ms": 0.0,
        "safepoint_max_ms": 0.0,
        "ttsp_max_ms": 0.0,
        "last_heap_after_mib": 0,
        "peak_heap_after_mib": 0,
        "post_gc_old_gen_mib": 0.0,
        "post_gc_old_gen_pct": 0.0,
        "post_gc_heap_pct": 0.0,
        "alloc_mib_per_sec": 0.0,
    }


def parse_gc_and_safepoint_log(
    gc_log_path: pathlib.Path | str,
    start_offset: int = 0,
    *,
    dt_s: float = 20.0,
    xmx_mb: int = 0,
) -> dict[str, Any]:
    path = pathlib.Path(gc_log_path)
    if not path.is_file():
        return empty_gc_summary(offset=start_offset)

    raw = path.read_text(encoding="utf-8", errors="replace")
    header = raw[:8192]
    m_reg = G1_REGION_SIZE_RE.search(header)
    region_size_mb = int(m_reg.group(1)) if m_reg else 8

    chunk = raw[start_offset:]
    is_zgc = "Using The Z Garbage Collector" in raw[:4096]
    collector = "zgc" if is_zgc else "g1"

    gc_count = 0
    full_gc_count = 0
    to_space_exhausted = chunk.count("To-space exhausted") + chunk.count("Evacuation Failure")
    zgc_major_count = 0
    zgc_minor_count = 0
    zgc_stalls = 0
    zgc_stall_sum = 0.0
    zgc_stall_max = 0.0
    gc_sum = 0.0
    gc_max = 0.0
    last_heap = 0
    peak_heap = 0
    old_gen_mib = 0.0
    old_gen_pct = 0.0
    alloc_mib_total = 0.0
    prev_after: int | None = None

    if not is_zgc:
        for m in G1_PAUSE_RE.finditer(chunk):
            kind = m.group(2)
            ms = float(m.group(3))
            gc_count += 1
            if kind == "Full":
                full_gc_count += 1
            gc_sum += ms
            if ms > gc_max:
                gc_max = ms

        for m in G1_HEAP_RE.finditer(chunk):
            before_m = int(m.group(1))
            after_m = int(m.group(2))
            if prev_after is not None and before_m > prev_after:
                alloc_mib_total += float(before_m - prev_after)
            prev_after = after_m
            last_heap = after_m
            if after_m > peak_heap:
                peak_heap = after_m

        old_regs = list(G1_OLD_REGIONS_RE.finditer(chunk))
        if old_regs:
            last_old_reg = int(old_regs[-1].group(2))
            old_gen_mib = float(last_old_reg * region_size_mb)
            if xmx_mb > 0:
                old_gen_pct = round(100.0 * old_gen_mib / float(xmx_mb), 2)
        alloc_rate = round(alloc_mib_total / max(dt_s, 1.0), 2)
    else:
        for m in ZGC_PAUSE_RE.finditer(chunk):
            ms = float(m.group(1))
            gc_count += 1
            gc_sum += ms
            if ms > gc_max:
                gc_max = ms

        for m in ZGC_CYCLE_RE.finditer(chunk):
            kind = m.group(1)
            before_m = int(m.group(2))
            after_m = int(m.group(4))
            if kind == "Major":
                zgc_major_count += 1
            else:
                zgc_minor_count += 1
            if prev_after is not None and before_m > prev_after:
                alloc_mib_total += float(before_m - prev_after)
            prev_after = after_m
            last_heap = after_m
            if after_m > peak_heap:
                peak_heap = after_m

        old_matches = list(ZGC_OLD_RE.finditer(chunk))
        if old_matches:
            last_old = old_matches[-1]
            old_gen_mib = float(int(last_old.group(3)))
            old_gen_pct = float(int(last_old.group(4)))

        for m in ZGC_STALL_LINE_RE.finditer(chunk):
            ms = float(m.group(1))
            zgc_stalls += 1
            zgc_stall_sum += ms
            if ms > zgc_stall_max:
                zgc_stall_max = ms

        rate_matches = list(ZGC_ALLOC_RATE_RE.finditer(chunk))
        if rate_matches:
            alloc_rate = round(float(rate_matches[-1].group(1)), 2)
        else:
            alloc_rate = round(alloc_mib_total / max(dt_s, 1.0), 2)

    sp_count = 0
    sp_sum_ms = 0.0
    sp_max_ms = 0.0
    ttsp_max_ms = 0.0
    for m in SAFEPOINT_RE.finditer(chunk):
        reach_ms = int(m.group(2)) / 1e6
        total_ms = int(m.group(5)) / 1e6
        sp_count += 1
        sp_sum_ms += total_ms
        if total_ms > sp_max_ms:
            sp_max_ms = total_ms
        if reach_ms > ttsp_max_ms:
            ttsp_max_ms = reach_ms

    heap_pct = round(100.0 * last_heap / float(xmx_mb), 2) if xmx_mb > 0 and last_heap > 0 else 0.0
    return {
        "offset": len(raw),
        "collector": collector,
        "gc_count": gc_count,
        "full_gc_count": full_gc_count,
        "to_space_exhausted": to_space_exhausted,
        "zgc_major_count": zgc_major_count,
        "zgc_minor_count": zgc_minor_count,
        "zgc_allocation_stalls": zgc_stalls,
        "zgc_stall_sum_ms": round(zgc_stall_sum, 2),
        "zgc_stall_max_ms": round(zgc_stall_max, 2),
        "gc_sum_ms": round(gc_sum, 2),
        "gc_max_ms": round(gc_max, 2),
        "safepoint_count": sp_count,
        "safepoint_sum_ms": round(sp_sum_ms, 2),
        "safepoint_max_ms": round(sp_max_ms, 2),
        "ttsp_max_ms": round(ttsp_max_ms, 2),
        "last_heap_after_mib": last_heap,
        "peak_heap_after_mib": peak_heap,
        "post_gc_old_gen_mib": round(old_gen_mib, 1),
        "post_gc_old_gen_pct": round(old_gen_pct, 2),
        "post_gc_heap_pct": heap_pct,
        "alloc_mib_per_sec": alloc_rate,
    }


def compute_pure_vs_gc_mspt(
    mspt: float,
    tps: float,
    dt_s: float,
    gc_info: dict[str, Any],
) -> tuple[float, float]:
    ticks = max(1.0, max(tps, 1.0) * max(dt_s, 1.0))
    stw_ms = max(float(gc_info.get("safepoint_sum_ms", 0.0)), float(gc_info.get("gc_sum_ms", 0.0))) + float(
        gc_info.get("zgc_stall_sum_ms", 0.0)
    )
    tax_per_tick = stw_ms / ticks
    pure = max(0.0, mspt - tax_per_tick)
    return round(pure, 2), round(tax_per_tick, 2)
