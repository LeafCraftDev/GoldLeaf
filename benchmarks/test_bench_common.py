#!/usr/bin/env python3
"""Unit tests for benchmarks/bench_common.py."""

from __future__ import annotations

import pathlib
import tempfile
import unittest
from unittest import mock

import bench_common as bc


class BenchCommonTest(unittest.TestCase):
    def test_parse_and_format_cpu_lists(self) -> None:
        cpus = bc.parse_cpu_range_list("0-3,8,10-12")
        self.assertEqual(cpus, [0, 1, 2, 3, 8, 10, 11, 12])
        self.assertEqual(bc.format_cpu_list(cpus), "0-3,8,10-12")
        with self.assertRaises(ValueError):
            bc.parse_cpu_range_list("5-2")

    def test_resolve_cpu_pinning_auto_and_validation(self) -> None:
        with (
            mock.patch("platform.system", return_value="Linux"),
            mock.patch("shutil.which", return_value="/usr/bin/taskset"),
        ):
            srv, swm = bc.resolve_cpu_pinning("auto", "auto", online_cpus=list(range(8)))
            self.assertEqual(srv, "0-5")
            self.assertEqual(swm, "6-7")

            srv_small, swm_small = bc.resolve_cpu_pinning("auto", "auto", online_cpus=[0, 1])
            self.assertIsNone(srv_small)
            self.assertIsNone(swm_small)

            # Rejects fixed Threadripper mask on an 8-core host cleanly
            with self.assertRaises(ValueError):
                bc.resolve_cpu_pinning("0-7,32-39", "auto", online_cpus=list(range(8)))

    def test_parse_target_specs_and_aggregate(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            p1 = pathlib.Path(tmp) / "goldleaf-26.3-1.jar"
            p2 = pathlib.Path(tmp) / "canvas-26.3.jar"
            p1.write_bytes(b"goldleaf-bytes")
            p2.write_bytes(b"canvas-bytes")
            specs = bc.parse_target_specs([f"goldleaf={p1}", f"canvas={p2}"])
            self.assertEqual([s.name for s in specs], ["goldleaf", "canvas"])
            self.assertEqual(len(specs[0].sha256), 64)

        agg = bc.aggregate_numeric_runs([12.5, 10.0, 18.0])
        self.assertEqual(agg, {"n": 3, "median": 12.5, "min": 10.0, "max": 18.0})

    def test_parse_swarm_status_21_fields(self) -> None:
        import bench_multi_fork as bmf

        sample = (
            "READY\n"
            "STATUS 100 100 0 12000 8000 0 0 0 0 1048576 524288 0 1.50 6.00 12.50 400 2500 300 45 12 0\n"
        )
        parsed = bmf._parse_swarm_status(sample)
        self.assertEqual(parsed["alive_spawned"], 100)
        self.assertEqual(parsed["connected"], 100)
        self.assertEqual(parsed["rtt_p50_ms"], 1.50)
        self.assertEqual(parsed["rtt_p95_ms"], 6.00)
        self.assertEqual(parsed["rtt_p99_ms"], 12.50)
        self.assertEqual(parsed["chunks_rx"], 2500)


if __name__ == "__main__":
    unittest.main()
