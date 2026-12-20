#!/usr/bin/env python3
"""Portable multi-fork active bot-swarm benchmark runner for GoldLeaf, Paper, Folia, and CanvasMC.

Zero hardcoded user paths or fixed CPU topology masks. Uses vendored `mc_bot_swarm.c`,
`goldleaf_ram_budget.py`, `goldleaf_gc_telemetry.py`, and `bench_common.py` to execute
repeatable multi-run (`n >= 1`) comparisons under identical seed, RAM budget, view distance,
and dynamic CPU partitioning, stamping every output with SHA-256 provenance.
"""

from __future__ import annotations

import argparse
import json
import pathlib
import re
import socket
import subprocess
import sys
import tempfile
import time
from typing import Any

BENCH_DIR = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(BENCH_DIR))

import bench_common as bc  # noqa: E402
import goldleaf_gc_telemetry as gc_tel  # noqa: E402
import goldleaf_ram_budget as ram_budget  # noqa: E402
import verify_goldleaf as vg  # noqa: E402

SCHEMA_VERSION = "goldleaf-portable-multifork-v1"


def _pick_free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return int(s.getsockname()[1])


def _write_server_properties(workdir: pathlib.Path, *, port: int, seed: int, view_distance: int) -> None:
    (workdir / "eula.txt").write_text("eula=true\n", encoding="utf-8")
    (workdir / "server.properties").write_text(
        "\n".join(
            [
                f"server-port={port}",
                "server-ip=127.0.0.1",
                f"level-seed={seed}",
                f"view-distance={view_distance}",
                f"simulation-distance={min(view_distance, 10)}",
                "online-mode=false",
                "enforce-secure-profile=false",
                "max-players=1000",
                "spawn-protection=0",
                "enable-rcon=false",
                "enable-query=false",
                "sync-chunk-writes=false",
            ]
        )
        + "\n",
        encoding="utf-8",
    )


def _parse_swarm_status(output: str) -> dict[str, Any]:
    """Parses `mc_bot_swarm` `STATUS` output (21 space-separated fields)."""
    last: dict[str, Any] = {
        "alive_spawned": 0,
        "connected": 0,
        "closed": 0,
        "rtt_p50_ms": None,
        "rtt_p95_ms": None,
        "rtt_p99_ms": None,
        "rtt_samples": 0,
        "chunks_rx": 0,
    }
    for line in output.splitlines():
        if not line.startswith("STATUS "):
            continue
        parts = line.split()
        if len(parts) >= 18:
            last = {
                "alive_spawned": int(parts[1]),
                "connected": int(parts[2]),
                "closed": int(parts[3]),
                "rtt_p50_ms": float(parts[13]),
                "rtt_p95_ms": float(parts[14]),
                "rtt_p99_ms": float(parts[15]),
                "rtt_samples": int(parts[16]),
                "chunks_rx": int(parts[17]),
            }
    return last


def run_single_trial(
    *,
    target: bc.TargetSpec,
    java_bin: str,
    swarm_bin: pathlib.Path,
    scenario: str,
    bots: int,
    steady_seconds: int,
    warmup_seconds: int,
    seed: int,
    view_distance: int,
    budget: ram_budget.RamBudget,
    gc_profile: str,
    server_cpus: str | None,
    swarm_cpus: str | None,
    boot_timeout_s: int,
    extra_jvm_args: list[str],
) -> dict[str, Any]:
    with tempfile.TemporaryDirectory(prefix=f"gl-bench-{target.name}-") as tmp:
        workdir = pathlib.Path(tmp)
        port = _pick_free_port()
        _write_server_properties(workdir, port=port, seed=seed, view_distance=view_distance)
        gc_log = workdir / "gc.log"

        gc_flags = gc_tel.build_harness_gc_flags(gc_profile)
        cmd = [
            java_bin,
            budget.xms_flag(),
            budget.xmx_flag(),
            "--enable-native-access=ALL-UNNAMED",
            *gc_flags,
            gc_tel.xlog_gc_safepoint_flag(gc_log),
            *extra_jvm_args,
            "-jar",
            str(target.path),
            "--nogui",
        ]
        server_cmd = bc.wrap_with_taskset(cmd, server_cpus)
        env = dict(**__import__("os").environ, MALLOC_ARENA_MAX=str(budget.malloc_arena_max))

        t_boot = time.monotonic()
        proc = subprocess.Popen(
            server_cmd,
            cwd=str(workdir),
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
            env=env,
        )

        done_seen = False
        boot_wall_ms = 0.0
        try:
            deadline = t_boot + boot_timeout_s
            assert proc.stdout is not None
            while time.monotonic() < deadline:
                line = proc.stdout.readline()
                if not line:
                    if proc.poll() is not None:
                        break
                    time.sleep(0.05)
                    continue
                if ")! For help, type " in line:
                    done_seen = True
                    boot_wall_ms = (time.monotonic() - t_boot) * 1000.0
                    break
            if not done_seen:
                proc.kill()
                proc.wait(timeout=10)
                return {"passed": False, "error": f"Server did not reach Done() within {boot_timeout_s}s"}

            mode_cmd = "MODE survival 25 2 0.25 16" if scenario == "survival" else "MODE walk 64 4.3"
            swarm_script = "\n".join(
                [
                    f"ADD {bots} 16 100 30000",
                    mode_cmd,
                    "STATUS",
                ]
            )
            swarm_cmd = bc.wrap_with_taskset(
                [
                    str(swarm_bin),
                    "--host",
                    "127.0.0.1",
                    "--port",
                    str(port),
                    "--protocol",
                    "777",
                    "--vd",
                    str(view_distance),
                ],
                swarm_cpus,
            )
            swarm_proc = subprocess.Popen(
                swarm_cmd,
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            assert swarm_proc.stdin is not None and swarm_proc.stdout is not None
            swarm_proc.stdin.write(swarm_script + "\n")
            swarm_proc.stdin.flush()

            time.sleep(max(1, warmup_seconds))
            swarm_proc.stdin.write("RESET_RTT\n")
            swarm_proc.stdin.flush()

            pss_samples: list[float] = []
            rss_samples: list[float] = []
            steady_end = time.monotonic() + max(5, steady_seconds)
            while time.monotonic() < steady_end:
                if proc.poll() is not None:
                    break
                pss, rss = vg.read_process_pss_rss_mib(proc.pid)
                if pss is not None:
                    pss_samples.append(pss)
                if rss is not None:
                    rss_samples.append(rss)
                time.sleep(2.0)

            swarm_proc.stdin.write("STATUS\nCLOSE\n")
            swarm_proc.stdin.flush()
            swarm_out, _ = swarm_proc.communicate(timeout=30)
            swarm_metrics = _parse_swarm_status(swarm_out)

            if proc.poll() is None and proc.stdin is not None:
                proc.stdin.write("stop\n")
                proc.stdin.flush()
            exit_code = proc.wait(timeout=60)
        finally:
            if proc.poll() is None:
                proc.kill()
                proc.wait(timeout=10)

        gc_summary = (
            gc_tel.parse_gc_and_safepoint_log(gc_log, 0, dt_s=float(steady_seconds), xmx_mb=budget.xmx_mb)
            if gc_log.is_file()
            else {}
        )
        return {
            "passed": exit_code == 0 and swarm_metrics["alive_spawned"] > 0,
            "exit_code": exit_code,
            "boot_wall_ms": round(boot_wall_ms, 2),
            "alive_spawned_bots": swarm_metrics["alive_spawned"],
            "connected_bots": swarm_metrics["connected"],
            "target_bots": bots,
            "wire_rtt_p50_ms": swarm_metrics["rtt_p50_ms"],
            "wire_rtt_p95_ms": swarm_metrics["rtt_p95_ms"],
            "wire_rtt_p99_ms": swarm_metrics["rtt_p99_ms"],
            "peak_pss_mib": round(max(pss_samples), 2) if pss_samples else None,
            "peak_rss_mib": round(max(rss_samples), 2) if rss_samples else None,
            "gc_full_count": gc_summary.get("full_gc_count", 0),
            "gc_max_pause_ms": gc_summary.get("gc_max_ms", 0.0),
        }


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="Portable multi-fork active benchmark runner (zero hardcoded paths)")
    p.add_argument("--target", action="append", required=True, help="Target engine spec NAME=/path/to/server.jar")
    p.add_argument("--scenario", choices=["walk", "survival"], default="survival")
    p.add_argument("--bots", type=int, default=100)
    p.add_argument("--warmup-seconds", type=int, default=15)
    p.add_argument("--steady-seconds", type=int, default=60)
    p.add_argument("--runs", type=int, default=3, help="Number of independent trials per target (median/min/max)")
    p.add_argument("--ram-limit", default="4G", help="Total process RAM ceiling (e.g. 4G, 8G)")
    p.add_argument("--gc-profile", default="static-shard-g1", choices=["static-shard-g1", "static-shard"])
    p.add_argument("--seed", type=int, default=42424242)
    p.add_argument("--view-distance", type=int, default=10)
    p.add_argument("--server-cpus", default="auto", help="Linux CPU mask, 'auto', or 'none'")
    p.add_argument("--swarm-cpus", default="auto", help="Linux CPU mask, 'auto', or 'none'")
    p.add_argument("--java", default=None, help="Path to OpenJDK 25 java binary")
    p.add_argument("--boot-timeout-s", type=int, default=120)
    p.add_argument("--out-dir", type=pathlib.Path, required=True)
    return p


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    targets = bc.parse_target_specs(args.target)
    java_bin = bc.resolve_java_bin(args.java)
    swarm_bin = bc.ensure_bot_swarm_binary(BENCH_DIR)
    server_cpus, swarm_cpus = bc.resolve_cpu_pinning(args.server_cpus, args.swarm_cpus)
    budget = ram_budget.compute_ram_budget(args.ram_limit, gc="zgc" if args.gc_profile == "static-shard" else "g1")

    results_by_target: dict[str, Any] = {}
    all_passed = True
    for target in targets:
        extra_args = [budget.ram_limit_property_flag()] if "goldleaf" in target.name.lower() else []
        trials: list[dict[str, Any]] = []
        for _ in range(max(1, args.runs)):
            trial = run_single_trial(
                target=target,
                java_bin=java_bin,
                swarm_bin=swarm_bin,
                scenario=args.scenario,
                bots=args.bots,
                steady_seconds=args.steady_seconds,
                warmup_seconds=args.warmup_seconds,
                seed=args.seed,
                view_distance=args.view_distance,
                budget=budget,
                gc_profile=args.gc_profile,
                server_cpus=server_cpus,
                swarm_cpus=swarm_cpus,
                boot_timeout_s=args.boot_timeout_s,
                extra_jvm_args=extra_args,
            )
            trials.append(trial)
            if not trial.get("passed"):
                all_passed = False

        results_by_target[target.name] = {
            "jar": str(target.path),
            "sha256": target.sha256,
            "trials": trials,
            "summary": {
                "wire_rtt_p99_ms": bc.aggregate_numeric_runs(
                    [t["wire_rtt_p99_ms"] for t in trials if t.get("wire_rtt_p99_ms") is not None]
                ),
                "peak_pss_mib": bc.aggregate_numeric_runs(
                    [t["peak_pss_mib"] for t in trials if t.get("peak_pss_mib") is not None]
                ),
                "peak_rss_mib": bc.aggregate_numeric_runs(
                    [t["peak_rss_mib"] for t in trials if t.get("peak_rss_mib") is not None]
                ),
                "boot_wall_ms": bc.aggregate_numeric_runs(
                    [t["boot_wall_ms"] for t in trials if t.get("boot_wall_ms") is not None]
                ),
            },
        }

    report = {
        "schema": SCHEMA_VERSION,
        "generated_at_utc": vg.utc_now_iso(),
        "hardware": vg.collect_hardware_profile(),
        "config": {
            "scenario": args.scenario,
            "bots": args.bots,
            "warmup_seconds": args.warmup_seconds,
            "steady_seconds": args.steady_seconds,
            "runs": args.runs,
            "ram_budget": budget.to_dict(),
            "gc_profile": args.gc_profile,
            "seed": args.seed,
            "view_distance": args.view_distance,
            "server_cpus": server_cpus,
            "swarm_cpus": swarm_cpus,
        },
        "status": "PASS" if all_passed else "FAIL",
        "targets": results_by_target,
    }

    args.out_dir.mkdir(parents=True, exist_ok=True)
    json_path = args.out_dir / "multifork-report.json"
    json_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")

    md_lines = [
        f"# Portable Multi-Fork Benchmark Report (`{args.scenario}`, `{args.bots}` bots, `n={args.runs}`)",
        "",
        f"- **Status:** `{report['status']}` | **RAM Limit:** `{args.ram_limit}` | **Steady Window:** `{args.steady_seconds} s`",
        f"- **Host:** `{report['hardware'].get('cpu_model')}` (`{report['hardware'].get('logical_cpus')}` CPUs, `{report['hardware'].get('memory_gib')}` GiB)",
        "",
        "| Target | SHA-256 (12) | Wire RTT P99 Median (min-max ms) | Peak PSS Median (MiB) | Peak RSS Median (MiB) |",
        "| :--- | :--- | :--- | ---: | ---: |",
    ]
    for name, entry in results_by_target.items():
        rtt = entry["summary"]["wire_rtt_p99_ms"]
        pss = entry["summary"]["peak_pss_mib"]
        rss = entry["summary"]["peak_rss_mib"]
        rtt_str = f"{rtt['median']} ({rtt['min']}-{rtt['max']})" if rtt["median"] is not None else "N/A"
        pss_str = str(pss["median"]) if pss["median"] is not None else "N/A"
        rss_str = str(rss["median"]) if rss["median"] is not None else "N/A"
        md_lines.append(f"| `{name}` | `{entry['sha256'][:12]}` | {rtt_str} | {pss_str} | {rss_str} |")
    (args.out_dir / "multifork-report.md").write_text("\n".join(md_lines) + "\n", encoding="utf-8")
    return 0 if all_passed else 1


if __name__ == "__main__":
    raise SystemExit(main())
