#!/usr/bin/env python3
"""Unit tests for benchmarks/verify_goldleaf.py."""

from __future__ import annotations

import io
import json
import pathlib
import struct
import subprocess
import sys
import tempfile
import time
import unittest
from unittest import mock
import zipfile
import zlib

import verify_goldleaf as vg


class VerifyGoldLeafTest(unittest.TestCase):
    def test_synthetic_mca_world_is_valid_anvil_region(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            world = pathlib.Path(tmp) / "world"
            mca = vg.write_synthetic_mca_world(world, chunk_count=4)
            self.assertTrue(mca.is_file())
            raw = mca.read_bytes()
            self.assertGreaterEqual(len(raw), 8192 + 4 * 4096)

            for slot in range(4):
                loc = struct.unpack_from(">I", raw, slot * 4)[0]
                sector_offset = (loc >> 8) & 0xFFFFFF
                sector_count = loc & 0xFF
                self.assertGreaterEqual(sector_offset, 2)
                self.assertGreaterEqual(sector_count, 1)
                byte_off = sector_offset * 4096
                length = struct.unpack_from(">I", raw, byte_off)[0]
                comp_type = raw[byte_off + 4]
                self.assertEqual(comp_type, 2)
                uncompressed = zlib.decompress(raw[byte_off + 5 : byte_off + 4 + length])
                self.assertEqual(uncompressed[0], 10)  # TAG_Compound root
                self.assertIn(b"minecraft:stone", uncompressed)
                self.assertIn(b"minecraft:plains", uncompressed)

    def test_inject_single_bit_flip_in_lca_pointer(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            lca = pathlib.Path(tmp) / "r.0.0.lca"
            buf = bytearray(64 + 8192 + 64)
            # Populate slot 3 pointer with a non-zero 64-bit value
            struct.pack_into(">Q", buf, 64 + 3 * 8, 0x0000_0001_0000_1200)
            lca.write_bytes(bytes(buf))

            info = vg.inject_single_bit_flip_in_lca_pointer(lca)
            self.assertEqual(info["slot"], 3)
            self.assertEqual(info["byte_offset"], 64 + 3 * 8 + 3)

            mutated = lca.read_bytes()
            # Exactly 1 bit differs across the entire file
            xor_bits = sum(bin(a ^ b).count("1") for a, b in zip(buf, mutated))
            self.assertEqual(xor_bits, 1)

    def test_verify_artifact_checks_sha256_and_natives(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            jar_path = root / "goldleaf-26.3-1.jar"
            nested = io.BytesIO()
            with zipfile.ZipFile(nested, "w", compression=zipfile.ZIP_DEFLATED) as nz:
                nz.writestr("META-INF/native/linux-x86_64/libgoldleaf_native.so", b"ELF-x64")
                nz.writestr("META-INF/native/linux-aarch64/libgoldleaf_native.so", b"ELF-arm64")
            with zipfile.ZipFile(jar_path, "w", compression=zipfile.ZIP_DEFLATED) as oz:
                oz.writestr("META-INF/versions/26.3/goldleaf-26.3.jar", nested.getvalue())

            actual_sha = vg.sha256_file(jar_path)
            sha_file = root / "goldleaf-26.3-1.jar.sha256"
            sha_file.write_text(f"{actual_sha}  {jar_path.name}\n", encoding="utf-8")
            out_dir = root / "out"

            rc = vg.main(
                [
                    "verify-artifact",
                    "--jar",
                    str(jar_path),
                    "--sha256",
                    str(sha_file),
                    "--out-dir",
                    str(out_dir),
                ]
            )
            self.assertEqual(rc, 0)
            report = json.loads((out_dir / "artifact-verification.json").read_text(encoding="utf-8"))
            self.assertEqual(report["status"], "PASS")
            self.assertTrue(report["artifact"]["sha256_match"])
            self.assertEqual(len(report["bundled_natives"]), 2)

            # Wrong checksum must fail closed (S-004)
            rc_bad = vg.main(
                [
                    "verify-artifact",
                    "--jar",
                    str(jar_path),
                    "--sha256",
                    "0" * 64,
                ]
            )
            self.assertEqual(rc_bad, 1)

    def test_hardware_profile_schema(self) -> None:
        hw = vg.collect_hardware_profile()
        for key in ("os", "os_release", "arch", "cpu_model", "logical_cpus", "python_version", "captured_at_utc"):
            self.assertIn(key, hw)

    def test_hardware_profile_linux_arm64_fallbacks(self) -> None:
        """ARM64 Linux /proc/cpuinfo omits 'model name'; must fall back to Model/lscpu/device-tree."""
        orig_is_file = pathlib.Path.is_file
        orig_read_text = pathlib.Path.read_text
        fake_files = {
            "/proc/cpuinfo": "processor\t: 0\nBogoMIPS\t: 108.00\nFeatures\t: fp asimd\n",
            "/proc/device-tree/model": "Raspberry Pi 5 Model B Rev 1.0\x00",
            "/proc/meminfo": "MemTotal:       8388608 kB\n",
        }

        def fake_is_file(p: pathlib.Path) -> bool:
            s = str(p)
            if s.startswith(("/proc/", "/sys/")):
                return s in fake_files
            return orig_is_file(p)

        def fake_read_text(p: pathlib.Path, *args, **kwargs) -> str:
            s = str(p)
            if s in fake_files:
                return fake_files[s]
            if s.startswith(("/proc/", "/sys/")):
                raise FileNotFoundError(s)
            return orig_read_text(p, *args, **kwargs)

        def fake_run(cmd, *args, **kwargs):
            if cmd and cmd[0] == "lscpu":
                return subprocess.CompletedProcess(cmd, 0, "Architecture: aarch64\nModel name: -\n", "")
            return subprocess.CompletedProcess(cmd, 0, "", 'openjdk version "25.0.1"')

        with (
            mock.patch("platform.system", return_value="Linux"),
            mock.patch("platform.machine", return_value="aarch64"),
            mock.patch("platform.processor", return_value=""),
            mock.patch("shutil.which", side_effect=lambda name: name if name in ("lscpu", "java") else None),
            mock.patch("subprocess.run", side_effect=fake_run),
            mock.patch.object(pathlib.Path, "is_file", fake_is_file),
            mock.patch.object(pathlib.Path, "read_text", fake_read_text),
        ):
            hw = vg.collect_hardware_profile()
            self.assertEqual(hw["cpu_model"], "Raspberry Pi 5 Model B Rev 1.0")
            self.assertEqual(hw["memory_gib"], 8.0)

    def test_hardware_profile_macos_sysctl(self) -> None:
        """macOS lacks /proc; must detect CPU model and RAM via sysctl."""
        orig_is_file = pathlib.Path.is_file

        def fake_is_file(p: pathlib.Path) -> bool:
            if str(p).startswith(("/proc/", "/sys/")):
                return False
            return orig_is_file(p)

        def fake_run(cmd, *args, **kwargs):
            if cmd == ["sysctl", "-n", "machdep.cpu.brand_string"]:
                return subprocess.CompletedProcess(cmd, 0, "Apple M3 Max\n", "")
            if cmd == ["sysctl", "-n", "hw.memsize"]:
                return subprocess.CompletedProcess(cmd, 0, str(32 * 1024**3) + "\n", "")
            return subprocess.CompletedProcess(cmd, 0, "", 'openjdk version "25.0.1"')

        with (
            mock.patch("platform.system", return_value="Darwin"),
            mock.patch("platform.machine", return_value="arm64"),
            mock.patch("platform.processor", return_value="arm"),
            mock.patch("shutil.which", side_effect=lambda name: name if name in ("sysctl", "java") else None),
            mock.patch("subprocess.run", side_effect=fake_run),
            mock.patch.object(pathlib.Path, "is_file", fake_is_file),
        ):
            hw = vg.collect_hardware_profile()
            self.assertEqual(hw["cpu_model"], "Apple M3 Max")
            self.assertEqual(hw["memory_gib"], 32.0)

    def test_read_process_pss_rss_linux_status_fallback(self) -> None:
        """When /proc/<pid>/smaps_rollup is missing, fall back to /proc/<pid>/status VmRSS."""
        orig_is_file = pathlib.Path.is_file
        orig_read_text = pathlib.Path.read_text
        fake_files = {
            "/proc/4242/status": "Name:\tjava\nVmPeak:\t1048576 kB\nVmRSS:\t 262144 kB\n",
        }

        def fake_is_file(p: pathlib.Path) -> bool:
            s = str(p)
            if s.startswith("/proc/"):
                return s in fake_files
            return orig_is_file(p)

        def fake_read_text(p: pathlib.Path, *args, **kwargs) -> str:
            s = str(p)
            if s in fake_files:
                return fake_files[s]
            return orig_read_text(p, *args, **kwargs)

        with (
            mock.patch("platform.system", return_value="Linux"),
            mock.patch.object(pathlib.Path, "is_file", fake_is_file),
            mock.patch.object(pathlib.Path, "read_text", fake_read_text),
        ):
            pss, rss = vg.read_process_pss_rss_mib(4242)
            self.assertIsNone(pss)
            self.assertEqual(rss, 256.0)

    def test_read_process_pss_rss_macos_ps_fallback(self) -> None:
        """On macOS without /proc, fall back to `ps -o rss= -p <pid>` keeping PSS None."""
        orig_is_file = pathlib.Path.is_file

        def fake_is_file(p: pathlib.Path) -> bool:
            if str(p).startswith("/proc/"):
                return False
            return orig_is_file(p)

        def fake_run(cmd, *args, **kwargs):
            if cmd[:3] == ["ps", "-o", "rss="]:
                return subprocess.CompletedProcess(cmd, 0, "  524288\n", "")
            return subprocess.CompletedProcess(cmd, 1, "", "")

        with (
            mock.patch("platform.system", return_value="Darwin"),
            mock.patch("shutil.which", side_effect=lambda name: "ps" if name == "ps" else None),
            mock.patch("subprocess.run", side_effect=fake_run),
            mock.patch.object(pathlib.Path, "is_file", fake_is_file),
        ):
            pss, rss = vg.read_process_pss_rss_mib(9999)
            self.assertIsNone(pss)
            self.assertEqual(rss, 512.0)

    def test_boot_server_enforces_timeout_on_silent_hang(self) -> None:
        """A hung server that writes nothing to stdout must be killed right at boot_timeout_s."""
        real_popen = subprocess.Popen
        silent_script = "import time; time.sleep(5)"

        def spawn_silent(_cmd, **kwargs):
            return real_popen([sys.executable, "-c", silent_script], **kwargs)

        with tempfile.TemporaryDirectory() as tmp:
            t0 = time.monotonic()
            with mock.patch("subprocess.Popen", side_effect=spawn_silent):
                res = vg._boot_server_once(
                    java_bin=sys.executable,
                    jar_path=pathlib.Path(tmp) / "fake.jar",
                    workdir=pathlib.Path(tmp) / "run",
                    heap="256M",
                    seed=1,
                    view_distance=4,
                    soak_seconds=0,
                    boot_timeout_s=1,
                )
            elapsed = time.monotonic() - t0
            self.assertFalse(res["passed"])
            self.assertIn("Done()", res["error"])
            self.assertLess(elapsed, 3.0, f"Silent hang was not killed promptly at boot_timeout_s (elapsed={elapsed:.2f}s)")

    def test_boot_server_drains_chatty_stdout_without_pipe_deadlock(self) -> None:
        """A chatty server emitting >256 KiB during soak & shutdown must never deadlock the OS pipe."""
        real_popen = subprocess.Popen
        chatty_script = (
            "import sys, time\n"
            "print('Done (0.123s)! For help, type \"help\"', flush=True)\n"
            "line = 'X' * 1024\n"
            "for _ in range(300):\n"
            "    print(line, flush=True)\n"
            "cmd = sys.stdin.readline().strip()\n"
            "for _ in range(300):\n"
            "    print(line, flush=True)\n"
            "sys.exit(0 if cmd == 'stop' else 2)\n"
        )

        def spawn_chatty(_cmd, **kwargs):
            return real_popen([sys.executable, "-c", chatty_script], **kwargs)

        with tempfile.TemporaryDirectory() as tmp:
            t0 = time.monotonic()
            with mock.patch("subprocess.Popen", side_effect=spawn_chatty):
                res = vg._boot_server_once(
                    java_bin=sys.executable,
                    jar_path=pathlib.Path(tmp) / "fake.jar",
                    workdir=pathlib.Path(tmp) / "run",
                    heap="256M",
                    seed=1,
                    view_distance=4,
                    soak_seconds=1,
                    boot_timeout_s=5,
                )
            elapsed = time.monotonic() - t0
            self.assertTrue(res["passed"], f"Chatty server failed: {res}")
            self.assertEqual(res["exit_code"], 0)
            self.assertAlmostEqual(res["reported_done_s"], 0.123, places=3)
            self.assertLess(elapsed, 5.0)

    def test_parity_suite_skip_native_sanitizers_and_fail_closed_default(self) -> None:
        """parity-suite fails closed on non-Linux by default, and records SKIPPED when --skip-native-sanitizers is passed."""
        with tempfile.TemporaryDirectory() as tmp:
            repo = pathlib.Path(tmp)
            (repo / "gradlew").write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
            (repo / "gradlew.bat").write_text("@echo off\r\nexit /b 0\r\n", encoding="utf-8")
            out_fail = repo / "out-fail"
            out_skip = repo / "out-skip"

            invoked_cmds: list[list[str]] = []

            def fake_run(cmd, *args, **kwargs):
                invoked_cmds.append(list(cmd))
                return subprocess.CompletedProcess(cmd, 0, "OK\n", "")

            with (
                mock.patch("platform.system", return_value="Darwin"),
                mock.patch("shutil.which", return_value=None),
                mock.patch("subprocess.run", side_effect=fake_run),
            ):
                rc_default = vg.main(
                    [
                        "parity-suite",
                        "--repo-root",
                        str(repo),
                        "--out-dir",
                        str(out_fail),
                    ]
                )
                self.assertEqual(rc_default, 1)
                rep_fail = json.loads((out_fail / "parity-report.json").read_text(encoding="utf-8"))
                self.assertEqual(rep_fail["status"], "FAIL")
                native_gates = {g["gate"]: g for g in rep_fail["gates"]}
                self.assertFalse(native_gates["native_asan_ubsan"]["passed"])
                self.assertFalse(native_gates["native_libfuzzer_smoke"]["passed"])

                invoked_cmds.clear()
                rc_skip = vg.main(
                    [
                        "parity-suite",
                        "--repo-root",
                        str(repo),
                        "--skip-native-sanitizers",
                        "--out-dir",
                        str(out_skip),
                    ]
                )
                self.assertEqual(rc_skip, 0)
                rep_skip = json.loads((out_skip / "parity-report.json").read_text(encoding="utf-8"))
                self.assertEqual(rep_skip["status"], "PASS")
                gates_by_name = {g["gate"]: g for g in rep_skip["gates"]}
                self.assertEqual(gates_by_name["native_asan_ubsan"]["status"], "SKIPPED")
                self.assertTrue(gates_by_name["native_asan_ubsan"]["skipped"])
                self.assertEqual(gates_by_name["native_libfuzzer_smoke"]["status"], "SKIPPED")
                self.assertTrue(gates_by_name["native_libfuzzer_smoke"]["skipped"])
                self.assertEqual(gates_by_name["java_lca_migration_and_preflight"]["status"], "PASS")
                # Native Gradle tasks must not be invoked when skipped
                self.assertFalse(any("NativeSanitizers" in " ".join(c) or "fuzzGoldLeafNativeSmoke" in " ".join(c) for c in invoked_cmds))
                md_text = (out_skip / "parity-report.md").read_text(encoding="utf-8")
                self.assertIn("SKIPPED", md_text)

    def test_hardware_profile_linux_arm64_lscpu_and_windows_fallbacks(self) -> None:
        """Verify ARM64 lscpu model detection (Ampere/Graviton) and Windows CPU/RAM/tasklist fallbacks."""
        orig_is_file = pathlib.Path.is_file

        def no_proc(p: pathlib.Path) -> bool:
            if str(p).startswith(("/proc/", "/sys/")):
                return False
            return orig_is_file(p)

        def fake_lscpu(cmd, *args, **kwargs):
            if cmd == ["lscpu"]:
                return subprocess.CompletedProcess(cmd, 0, "Architecture: aarch64\nModel name: Neoverse-N1\n", "")
            return subprocess.CompletedProcess(cmd, 0, "", 'openjdk version "25.0.1"')

        with (
            mock.patch("platform.system", return_value="Linux"),
            mock.patch("platform.machine", return_value="aarch64"),
            mock.patch("platform.processor", return_value=""),
            mock.patch("shutil.which", side_effect=lambda name: name if name in ("lscpu", "java") else None),
            mock.patch("subprocess.run", side_effect=fake_lscpu),
            mock.patch.object(pathlib.Path, "is_file", no_proc),
        ):
            hw_arm = vg.collect_hardware_profile()
            self.assertEqual(hw_arm["cpu_model"], "Neoverse-N1")

        def fake_win_run(cmd, *args, **kwargs):
            if cmd[:2] == ["wmic", "cpu"]:
                return subprocess.CompletedProcess(cmd, 0, "\nName=AMD Ryzen 7 7800X3D 8-Core Processor\n", "")
            if cmd[:2] == ["wmic", "computersystem"]:
                return subprocess.CompletedProcess(cmd, 0, f"\nTotalPhysicalMemory={64 * 1024**3}\n", "")
            if cmd and cmd[0] == "tasklist":
                return subprocess.CompletedProcess(cmd, 0, '"java.exe","7777","Console","1","1.048.576 Ko"\r\n', "")
            return subprocess.CompletedProcess(cmd, 0, "", 'openjdk version "25.0.1"')

        with (
            mock.patch("platform.system", return_value="Windows"),
            mock.patch("platform.machine", return_value="AMD64"),
            mock.patch("platform.processor", return_value=""),
            mock.patch("shutil.which", side_effect=lambda name: name if name in ("wmic", "tasklist", "java") else None),
            mock.patch("subprocess.run", side_effect=fake_win_run),
        ):
            hw_win = vg.collect_hardware_profile()
            self.assertEqual(hw_win["cpu_model"], "AMD Ryzen 7 7800X3D 8-Core Processor")
            self.assertEqual(hw_win["memory_gib"], 64.0)
            pss, rss = vg.read_process_pss_rss_mib(7777)
            self.assertIsNone(pss)
            self.assertEqual(rss, 1024.0)

    def test_boot_server_handles_early_crash_and_shutdown_timeout(self) -> None:
        """Premature crash during soak and hung shutdown must fail cleanly without unhandled exceptions."""
        real_popen = subprocess.Popen

        crash_during_soak = (
            "import sys\n"
            "print('Done (0.050s)! For help, type \"help\"', flush=True)\n"
            "sys.exit(42)\n"
        )
        hung_shutdown = (
            "import sys, time\n"
            "print('Done (0.050s)! For help, type \"help\"', flush=True)\n"
            "sys.stdin.readline()\n"
            "time.sleep(10)\n"
        )

        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch("subprocess.Popen", side_effect=lambda _c, **kw: real_popen([sys.executable, "-c", crash_during_soak], **kw)):
                res_crash = vg._boot_server_once(
                    java_bin=sys.executable,
                    jar_path=pathlib.Path(tmp) / "fake.jar",
                    workdir=pathlib.Path(tmp) / "crash",
                    heap="256M",
                    seed=1,
                    view_distance=4,
                    soak_seconds=2,
                    boot_timeout_s=5,
                )
            self.assertFalse(res_crash["passed"])
            self.assertEqual(res_crash["exit_code"], 42)
            self.assertIn("prematurely during soak", res_crash["error"])

            with mock.patch("subprocess.Popen", side_effect=lambda _c, **kw: real_popen([sys.executable, "-c", hung_shutdown], **kw)):
                res_hang = vg._boot_server_once(
                    java_bin=sys.executable,
                    jar_path=pathlib.Path(tmp) / "fake.jar",
                    workdir=pathlib.Path(tmp) / "hang",
                    heap="256M",
                    seed=1,
                    view_distance=4,
                    soak_seconds=0,
                    boot_timeout_s=5,
                    shutdown_timeout_s=1,
                )
            self.assertFalse(res_hang["passed"])
            self.assertIn("did not exit cleanly", res_hang["error"])

    def test_lca_self_test_no_lca_files_fails_closed_without_keyerror(self) -> None:
        """If step1 exits 0 without producing .lca files, bit-flip check must fail closed cleanly."""
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            jar = root / "fake.jar"
            jar.write_bytes(b"PK\x05\x06" + b"\x00" * 18)
            out_dir = root / "out"
            ok_step = {"command": [], "exit_code": 0, "elapsed_ms": 1.0, "stdout": "", "stderr": ""}
            with mock.patch.object(vg, "_run_migrate", return_value=ok_step):
                rc = vg.main(
                    [
                        "lca-self-test",
                        "--jar",
                        str(jar),
                        "--synthetic",
                        "--java",
                        sys.executable,
                        "--out-dir",
                        str(out_dir),
                    ]
                )
            self.assertEqual(rc, 1)
            report = json.loads((out_dir / "lca-self-test.json").read_text(encoding="utf-8"))
            self.assertEqual(report["status"], "FAIL")
            self.assertEqual(report["step3_hamming_secded_1bit_flip"]["result"]["exit_code"], 1)

    def test_bench_server_markdown_shows_rss_and_na_when_pss_unavailable(self) -> None:
        """bench-server Markdown report renders N/A (never None) for unavailable PSS and includes Resting RSS."""
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            jar = root / "goldleaf.jar"
            jar.write_bytes(b"PK\x05\x06" + b"\x00" * 18)
            out_dir = root / "out"
            fake_boot = {
                "passed": True,
                "exit_code": 0,
                "boot_wall_ms": 1234.5,
                "reported_done_s": 1.2,
                "resting_pss_mib": None,
                "resting_rss_mib": 412.25,
                "shutdown_ms": 321.0,
            }
            with mock.patch.object(vg, "_boot_server_once", return_value=fake_boot):
                rc = vg.main(
                    [
                        "bench-server",
                        "--target",
                        f"gl={jar}",
                        "--java",
                        sys.executable,
                        "--out-dir",
                        str(out_dir),
                    ]
                )
            self.assertEqual(rc, 0)
            md = (out_dir / "benchmark-report.md").read_text(encoding="utf-8")
            self.assertIn("Resting RSS (MiB)", md)
            self.assertIn("| N/A | 412.25 |", md)
            self.assertNotIn("| None |", md)


if __name__ == "__main__":
    unittest.main()
