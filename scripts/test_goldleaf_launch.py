#!/usr/bin/env python3
"""Unit tests for GoldLeaf/scripts/goldleaf-launch.py (goldleaf-ADR-016 Layer A)."""

from __future__ import annotations

import contextlib
import importlib.util
import io
import json
import pathlib
import sys
import tempfile
import unittest
from unittest import mock
import zipfile

MODULE_PATH = pathlib.Path(__file__).with_name("goldleaf-launch.py")
SPEC = importlib.util.spec_from_file_location("goldleaf_launch", MODULE_PATH)
assert SPEC is not None and SPEC.loader is not None
LAUNCHER = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = LAUNCHER
SPEC.loader.exec_module(LAUNCHER)


def _create_dummy_bundler(jar_path: pathlib.Path) -> None:
    with zipfile.ZipFile(jar_path, "w") as zf:
        zf.writestr("META-INF/main-class", "org.bukkit.craftbukkit.Main\n")
        zf.writestr("META-INF/versions.list", "abc\t26.3\t26.3/goldleaf-26.3.jar\n")
        zf.writestr(
            "META-INF/libraries.list",
            "h1\ta:b:1\ta/b/1/b-1.jar\nh2\tc:d:2\tc/d/2/d-2.jar\n",
        )


class GoldLeafLauncherTest(unittest.TestCase):
    def test_parse_bundler_manifest_preserves_exact_paperclip_order(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            jar = pathlib.Path(tmp) / "bundler.jar"
            _create_dummy_bundler(jar)

            manifest = LAUNCHER.parse_bundler_manifest(jar)
            self.assertEqual(manifest.main_class, "org.bukkit.craftbukkit.Main")
            self.assertEqual(manifest.version_jars, ("26.3/goldleaf-26.3.jar",))
            self.assertEqual(manifest.library_jars, ("a/b/1/b-1.jar", "c/d/2/d-2.jar"))

            cp = LAUNCHER.build_direct_classpath(pathlib.Path(tmp), manifest)
            self.assertEqual(
                [p.name for p in cp],
                ["goldleaf-26.3.jar", "b-1.jar", "d-2.jar"],
            )

    def test_parse_java_major_handles_jdk25_and_legacy_formats(self) -> None:
        self.assertEqual(LAUNCHER.parse_java_major('openjdk version "25.0.4.1" 2026-07-21'), 25)
        self.assertEqual(LAUNCHER.parse_java_major('java version "21.0.3"'), 21)
        self.assertEqual(LAUNCHER.parse_java_major('java version "1.8.0_402"'), 8)
        self.assertEqual(LAUNCHER.parse_java_major("unrecognized"), 0)

    def test_cache_key_ignores_aot_flags_and_changes_on_heap_or_digest(self) -> None:
        k1 = LAUNCHER.compute_cache_key("shaA", "openjdk 25", ["-Xms2G", "-Xmx2G"], "Main")
        k2 = LAUNCHER.compute_cache_key(
            "shaA",
            "openjdk 25",
            [
                "-Xms2G",
                "-XX:AOTCache=old.aot",
                "-XX:AOTCacheOutput=tmp.aot",
                "-XX:AOTMode=record",
                "-XX:AOTConfiguration=tmp.aotconfig",
                "-Xmx2G",
            ],
            "Main",
        )
        k3 = LAUNCHER.compute_cache_key("shaA", "openjdk 25", ["-Xms4G", "-Xmx4G"], "Main")
        k4 = LAUNCHER.compute_cache_key("shaB", "openjdk 25", ["-Xms2G", "-Xmx2G"], "Main")
        self.assertEqual(k1, k2)
        self.assertNotEqual(k1, k3)
        self.assertNotEqual(k1, k4)

    def test_atomic_aot_promotion_and_validation(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            aot_dir = pathlib.Path(tmp) / ".goldleaf-aot"
            aot_dir.mkdir()
            tmp_aot = aot_dir / ".goldleaf-abc.aot.tmp"
            final_aot = aot_dir / "goldleaf-abc.aot"
            meta_path = aot_dir / "goldleaf-abc.meta.json"

            # Empty temp file must be rejected and cleaned up
            tmp_aot.write_bytes(b"")
            self.assertFalse(
                LAUNCHER.promote_aot_atomically(tmp_aot, final_aot, meta_path, {"cache_key": "abc"})
            )
            self.assertFalse(tmp_aot.exists())
            self.assertFalse(final_aot.exists())

            # Non-empty temp file is promoted atomically alongside meta.json
            tmp_aot.write_bytes(b"LEYDEN_AOT_BYTES")
            self.assertTrue(
                LAUNCHER.promote_aot_atomically(tmp_aot, final_aot, meta_path, {"cache_key": "abc"})
            )
            self.assertFalse(tmp_aot.exists())
            self.assertTrue(final_aot.is_file())
            self.assertTrue(LAUNCHER.is_valid_aot_cache(final_aot, meta_path, "abc"))
            self.assertFalse(LAUNCHER.is_valid_aot_cache(final_aot, meta_path, "wrong-key"))
            meta = json.loads(meta_path.read_text(encoding="utf-8"))
            self.assertEqual(meta["cache_key"], "abc")

    def test_world_and_eula_detection(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            wd = pathlib.Path(tmp)
            self.assertFalse(LAUNCHER.is_eula_accepted(wd))
            self.assertFalse(LAUNCHER.has_existing_world(wd, ["--nogui"]))

            (wd / "eula.txt").write_text("# comment\neula=false\n", encoding="utf-8")
            self.assertFalse(LAUNCHER.is_eula_accepted(wd))
            (wd / "eula.txt").write_text("# comment\neula = TRUE\n", encoding="utf-8")
            self.assertTrue(LAUNCHER.is_eula_accepted(wd))

            (wd / "server.properties").write_text("level-name=myworld\n", encoding="utf-8")
            self.assertFalse(LAUNCHER.has_existing_world(wd, ["--nogui"]))
            (wd / "myworld").mkdir()
            (wd / "myworld" / "level.dat").write_bytes(b"nbt")
            self.assertTrue(LAUNCHER.has_existing_world(wd, ["--nogui"]))

            # CLI --world / --universe overrides server.properties
            self.assertFalse(LAUNCHER.has_existing_world(wd, ["--world", "other"]))
            (wd / "worlds" / "other").mkdir(parents=True)
            (wd / "worlds" / "other" / "level.dat").write_bytes(b"nbt")
            self.assertTrue(
                LAUNCHER.has_existing_world(wd, ["--universe", "worlds", "-W", "other"])
            )

    def test_is_aot_heap_limit_error(self) -> None:
        heap_err = (
            "[2.152s][error  ][aot,heap   ] Cannot archive the sub-graph referenced from "
            "[Ljava.util.concurrent.ConcurrentHashMap$Node; object (0x000000008184eb38) "
            "size 262160, skipped.\n"
        )
        self.assertTrue(LAUNCHER.is_aot_heap_limit_error(heap_err))
        self.assertFalse(LAUNCHER.is_aot_heap_limit_error("Error: Could not find main class"))

    def test_prepare_disposable_train_dir_isolates_workdir(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            wd = root / "server"
            (wd / "versions").mkdir(parents=True)
            (wd / "libraries").mkdir(parents=True)
            scratch = root / "scratch"
            scratch.mkdir()

            LAUNCHER.prepare_disposable_train_dir(scratch, wd)
            self.assertTrue(LAUNCHER.is_eula_accepted(scratch))
            props = (scratch / "server.properties").read_text(encoding="utf-8")
            self.assertIn("server-port=0", props)
            self.assertIn("online-mode=false", props)
            cfg = (scratch / "config" / "goldleaf.yml").read_text(encoding="utf-8")
            self.assertIn("opencl-gpu-enabled: false", cfg)
            self.assertFalse((wd / "eula.txt").exists())
            self.assertFalse((wd / "server.properties").exists())

    def test_two_step_train_fresh_workdir_uses_disposable_prime_and_record(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            wd = pathlib.Path(tmp) / "fresh_server"
            (wd / "versions").mkdir(parents=True)
            (wd / "libraries").mkdir(parents=True)
            aot_dir = wd / ".goldleaf-aot"
            aot_dir.mkdir()
            tmp_aot = aot_dir / ".test.aot.tmp"

            boot_calls: list[tuple[list[str], pathlib.Path, bool]] = []

            def fake_boot(
                cmd: list[str], cwd: pathlib.Path, timeout_sec: int, *, stop_on_done: bool = True
            ) -> int:
                boot_calls.append((cmd, cwd, stop_on_done))
                for arg in cmd:
                    if arg.startswith("-XX:AOTConfiguration="):
                        pathlib.Path(arg.split("=", 1)[1]).write_bytes(b"AOTCFG")
                return 0

            def fake_create(
                java_bin: str,
                jvm_args: list[str],
                classpath: str,
                cfg_path: pathlib.Path,
                out_aot: pathlib.Path,
                timeout_sec: int,
                extra_args: list[str] | None = None,
            ) -> tuple[int, str]:
                self.assertTrue(cfg_path.is_file())
                self.assertFalse(extra_args)
                out_aot.write_bytes(b"FULL_AOT")
                return 0, "AOTCache creation is complete"

            with (
                mock.patch.object(LAUNCHER, "run_headless_boot", side_effect=fake_boot),
                mock.patch.object(LAUNCHER, "run_aot_create", side_effect=fake_create),
            ):
                outcome = LAUNCHER.train_aot_cache(
                    java_bin="java",
                    jvm_args=["-Xms2G", "-Xmx2G"],
                    classpath="/cp/a.jar",
                    main_class="org.bukkit.craftbukkit.Main",
                    server_args=["--nogui"],
                    workdir=wd,
                    aot_dir=aot_dir,
                    tmp_aot=tmp_aot,
                    timeout_sec=120,
                    train_mode="auto",
                )

            self.assertTrue(outcome.ok)
            self.assertEqual(outcome.mode, "disposable-warm")
            self.assertTrue(outcome.aot_class_linking)
            self.assertEqual(len(boot_calls), 2)
            # Pass 1: prime without AOTMode=record; Pass 2: record in same disposable dir
            self.assertNotIn("-XX:AOTMode=record", boot_calls[0][0])
            self.assertIn("-XX:AOTMode=record", boot_calls[1][0])
            self.assertEqual(boot_calls[0][1], boot_calls[1][1])
            self.assertNotEqual(boot_calls[0][1], wd)
            # Fresh workdir was never polluted
            self.assertFalse((wd / "world").exists())
            self.assertFalse((wd / "eula.txt").exists())

    def test_two_step_train_existing_world_skips_prime_pass(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            wd = pathlib.Path(tmp) / "warm_server"
            (wd / "world").mkdir(parents=True)
            (wd / "world" / "level.dat").write_bytes(b"nbt")
            (wd / "eula.txt").write_text("eula=true\n", encoding="utf-8")
            aot_dir = wd / ".goldleaf-aot"
            aot_dir.mkdir()
            tmp_aot = aot_dir / ".test.aot.tmp"

            boot_calls: list[tuple[list[str], pathlib.Path]] = []

            def fake_boot(
                cmd: list[str], cwd: pathlib.Path, timeout_sec: int, *, stop_on_done: bool = True
            ) -> int:
                boot_calls.append((cmd, cwd))
                for arg in cmd:
                    if arg.startswith("-XX:AOTConfiguration="):
                        pathlib.Path(arg.split("=", 1)[1]).write_bytes(b"AOTCFG")
                return 0

            def fake_create(
                java_bin: str,
                jvm_args: list[str],
                classpath: str,
                cfg_path: pathlib.Path,
                out_aot: pathlib.Path,
                timeout_sec: int,
                extra_args: list[str] | None = None,
            ) -> tuple[int, str]:
                out_aot.write_bytes(b"WARM_AOT")
                return 0, "ok"

            with (
                mock.patch.object(LAUNCHER, "run_headless_boot", side_effect=fake_boot),
                mock.patch.object(LAUNCHER, "run_aot_create", side_effect=fake_create),
            ):
                outcome = LAUNCHER.train_aot_cache(
                    java_bin="java",
                    jvm_args=["-Xms2G"],
                    classpath="/cp/a.jar",
                    main_class="org.bukkit.craftbukkit.Main",
                    server_args=["--nogui"],
                    workdir=wd,
                    aot_dir=aot_dir,
                    tmp_aot=tmp_aot,
                    timeout_sec=120,
                    train_mode="auto",
                )

            self.assertTrue(outcome.ok)
            self.assertEqual(outcome.mode, "warm")
            self.assertTrue(outcome.aot_class_linking)
            self.assertEqual(len(boot_calls), 1)
            self.assertEqual(boot_calls[0][1], wd)
            self.assertIn("-XX:AOTMode=record", boot_calls[0][0])

    def test_auto_mode_falls_back_to_init_settings_on_heap_limit_error(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            wd = pathlib.Path(tmp) / "heavy_plugin_server"
            (wd / "world").mkdir(parents=True)
            (wd / "world" / "level.dat").write_bytes(b"nbt")
            (wd / "eula.txt").write_text("eula=true\n", encoding="utf-8")
            aot_dir = wd / ".goldleaf-aot"
            aot_dir.mkdir()
            tmp_aot = aot_dir / ".test.aot.tmp"

            boot_cmds: list[list[str]] = []

            def fake_boot(
                cmd: list[str], cwd: pathlib.Path, timeout_sec: int, *, stop_on_done: bool = True
            ) -> int:
                boot_cmds.append(cmd)
                for arg in cmd:
                    if arg.startswith("-XX:AOTConfiguration="):
                        pathlib.Path(arg.split("=", 1)[1]).write_bytes(b"AOTCFG")
                return 0

            create_attempts = 0

            def fake_create(
                java_bin: str,
                jvm_args: list[str],
                classpath: str,
                cfg_path: pathlib.Path,
                out_aot: pathlib.Path,
                timeout_sec: int,
                extra_args: list[str] | None = None,
            ) -> tuple[int, str]:
                nonlocal create_attempts
                create_attempts += 1
                if create_attempts == 1:
                    return 1, "Cannot archive the sub-graph referenced from ... size 262160, skipped."
                out_aot.write_bytes(b"INIT_AOT")
                return 0, "ok"

            with (
                mock.patch.object(LAUNCHER, "run_headless_boot", side_effect=fake_boot),
                mock.patch.object(LAUNCHER, "run_aot_create", side_effect=fake_create),
            ):
                outcome = LAUNCHER.train_aot_cache(
                    java_bin="java",
                    jvm_args=["-Xms2G"],
                    classpath="/cp/a.jar",
                    main_class="org.bukkit.craftbukkit.Main",
                    server_args=["--nogui"],
                    workdir=wd,
                    aot_dir=aot_dir,
                    tmp_aot=tmp_aot,
                    timeout_sec=120,
                    train_mode="auto",
                )

            self.assertTrue(outcome.ok)
            self.assertEqual(outcome.mode, "init-fallback")
            self.assertTrue(outcome.aot_class_linking)
            self.assertEqual(len(boot_cmds), 2)
            self.assertIn("--initSettings", boot_cmds[1])

    def test_auto_mode_falls_back_to_no_class_linking_if_init_also_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            wd = pathlib.Path(tmp) / "server"
            (wd / "world").mkdir(parents=True)
            (wd / "world" / "level.dat").write_bytes(b"nbt")
            (wd / "eula.txt").write_text("eula=true\n", encoding="utf-8")
            aot_dir = wd / ".goldleaf-aot"
            aot_dir.mkdir()
            tmp_aot = aot_dir / ".test.aot.tmp"

            def fake_boot(
                cmd: list[str], cwd: pathlib.Path, timeout_sec: int, *, stop_on_done: bool = True
            ) -> int:
                for arg in cmd:
                    if arg.startswith("-XX:AOTConfiguration="):
                        pathlib.Path(arg.split("=", 1)[1]).write_bytes(b"AOTCFG")
                return 0

            def fake_create(
                java_bin: str,
                jvm_args: list[str],
                classpath: str,
                cfg_path: pathlib.Path,
                out_aot: pathlib.Path,
                timeout_sec: int,
                extra_args: list[str] | None = None,
            ) -> tuple[int, str]:
                if extra_args and "-XX:-AOTClassLinking" in extra_args:
                    out_aot.write_bytes(b"NOLINK_AOT")
                    return 0, "ok"
                return 1, "Cannot archive the sub-graph referenced from ... size 262160, skipped."

            with (
                mock.patch.object(LAUNCHER, "run_headless_boot", side_effect=fake_boot),
                mock.patch.object(LAUNCHER, "run_aot_create", side_effect=fake_create),
            ):
                outcome = LAUNCHER.train_aot_cache(
                    java_bin="java",
                    jvm_args=["-Xms2G"],
                    classpath="/cp/a.jar",
                    main_class="org.bukkit.craftbukkit.Main",
                    server_args=["--nogui"],
                    workdir=wd,
                    aot_dir=aot_dir,
                    tmp_aot=tmp_aot,
                    timeout_sec=120,
                    train_mode="auto",
                )

            self.assertTrue(outcome.ok)
            self.assertEqual(outcome.mode, "warm-no-class-linking")
            self.assertFalse(outcome.aot_class_linking)

    def test_finalize_recorded_aot_config_falls_back_on_heap_limit(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            aot_dir = pathlib.Path(tmp)
            cfg_path = aot_dir / "live.aotconfig"
            cfg_path.write_bytes(b"CFG")
            tmp_aot = aot_dir / "live.aot.tmp"

            calls: list[list[str] | None] = []

            def fake_create(
                java_bin: str,
                jvm_args: list[str],
                classpath: str,
                cfg: pathlib.Path,
                out_aot: pathlib.Path,
                timeout_sec: int,
                extra_args: list[str] | None = None,
            ) -> tuple[int, str]:
                calls.append(extra_args)
                if not extra_args:
                    return 1, "Cannot archive the sub-graph ... size 262160, skipped."
                out_aot.write_bytes(b"LIVE_NOLINK")
                return 0, "ok"

            with mock.patch.object(LAUNCHER, "run_aot_create", side_effect=fake_create):
                outcome = LAUNCHER.finalize_recorded_aot_config(
                    java_bin="java",
                    jvm_args=["-Xms2G"],
                    classpath="/cp/a.jar",
                    cfg_path=cfg_path,
                    tmp_aot=tmp_aot,
                    timeout_sec=120,
                    mode_label="live",
                )

            self.assertTrue(outcome.ok)
            self.assertEqual(outcome.mode, "live-no-class-linking")
            self.assertFalse(outcome.aot_class_linking)
            self.assertEqual(calls, [None, ["-XX:-AOTClassLinking"]])

    def test_train_only_returns_nonzero_when_aot_creation_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            jar = root / "bundler.jar"
            _create_dummy_bundler(jar)
            wd = root / "wd"
            wd.mkdir()

            failed_outcome = LAUNCHER.TrainingOutcome(
                ok=False, mode="auto", aot_class_linking=True, detail="synthetic failure"
            )
            with (
                mock.patch.object(LAUNCHER, "detect_java_version", return_value=(25, 'openjdk version "25.0.4.1"')),
                mock.patch.object(LAUNCHER, "ensure_unpacked", return_value=[wd / "versions" / "a.jar"]),
                mock.patch.object(LAUNCHER, "train_aot_cache", return_value=failed_outcome),
            ):
                rc = LAUNCHER.main(["--jar", str(jar), "--workdir", str(wd), "--train-only"])

            self.assertNotEqual(rc, 0)

    def test_user_feedback_logged_for_cached_boot_and_assembly_phases(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            jar = root / "bundler.jar"
            _create_dummy_bundler(jar)
            wd = root / "wd"
            wd.mkdir()

            # 1) Cached launch prints confirmation banner to stderr
            sha = LAUNCHER.sha256_file(jar)
            resolved_args, _ = LAUNCHER.resolve_jvm_args([], java_major=25, gc_profile="auto")
            key = LAUNCHER.compute_cache_key(
                sha, 'openjdk version "25.0.4.1"', resolved_args, "org.bukkit.craftbukkit.Main"
            )
            aot_dir = wd / ".goldleaf-aot"
            aot_dir.mkdir()
            (aot_dir / f"goldleaf-{key}.aot").write_bytes(b"X" * 1024)
            (aot_dir / f"goldleaf-{key}.meta.json").write_text(
                json.dumps({"cache_key": key, "train_mode": "warm"}), encoding="utf-8"
            )

            stderr_buf = io.StringIO()
            with (
                mock.patch.object(LAUNCHER, "detect_java_version", return_value=(25, 'openjdk version "25.0.4.1"')),
                mock.patch.object(LAUNCHER, "ensure_unpacked", return_value=[wd / "versions" / "a.jar"]),
                mock.patch.object(LAUNCHER, "run_server_subprocess", return_value=0),
                contextlib.redirect_stderr(stderr_buf),
            ):
                rc = LAUNCHER.main(["--jar", str(jar), "--workdir", str(wd)])

            self.assertEqual(rc, 0)
            self.assertIn("Using cached Leyden AOTCache", stderr_buf.getvalue())
            self.assertIn("mode=warm", stderr_buf.getvalue())

            # 2) Live-run cold boot prints upfront explanation + post-/stop assembly banner
            (aot_dir / f"goldleaf-{key}.aot").unlink()
            (aot_dir / f"goldleaf-{key}.meta.json").unlink()

            def fake_live_run(
                cmd: list[str], cwd: pathlib.Path, env: dict[str, str] | None = None
            ) -> int:
                for arg in cmd:
                    if arg.startswith("-XX:AOTConfiguration="):
                        pathlib.Path(arg.split("=", 1)[1]).write_bytes(b"CFG")
                return 0

            def fake_create(
                java_bin: str,
                jvm_args: list[str],
                classpath: str,
                cfg: pathlib.Path,
                out_aot: pathlib.Path,
                timeout_sec: int,
                extra_args: list[str] | None = None,
            ) -> tuple[int, str]:
                out_aot.write_bytes(b"AOTDATA")
                return 0, "ok"

            stderr_live = io.StringIO()
            with (
                mock.patch.object(LAUNCHER, "detect_java_version", return_value=(25, 'openjdk version "25.0.4.1"')),
                mock.patch.object(LAUNCHER, "ensure_unpacked", return_value=[wd / "versions" / "a.jar"]),
                mock.patch.object(LAUNCHER, "run_server_subprocess", side_effect=fake_live_run),
                mock.patch.object(LAUNCHER, "run_aot_create", side_effect=fake_create),
                contextlib.redirect_stderr(stderr_live),
            ):
                rc_live = LAUNCHER.main(["--jar", str(jar), "--workdir", str(wd)])

            self.assertEqual(rc_live, 0)
            live_err = stderr_live.getvalue()
            self.assertIn("First run for this JAR/JVM/flag set", live_err)
            self.assertIn("Assembling Leyden AOTCache archive", live_err)
            self.assertIn("Promoted AOTCache", live_err)

    def test_gc_profile_auto_selects_g1_on_small_host_and_zgc_on_large_host(self) -> None:
        small_args, small_profile = LAUNCHER.resolve_jvm_args(
            [],
            java_major=25,
            gc_profile="auto",
            max_ram="2G",
            logical_cores=4,
            host_ram_bytes=8 * 1024**3,
        )
        self.assertEqual(small_profile, "g1")
        self.assertIn("-Xmx2G", small_args)
        self.assertIn("-Xms256m", small_args)
        self.assertIn("-XX:+UseCompactObjectHeaders", small_args)
        self.assertIn("-XX:+UseG1GC", small_args)
        self.assertIn("-XX:G1PeriodicGCInterval=15000", small_args)
        self.assertIn("-XX:G1PeriodicGCSystemLoadThreshold=0", small_args)
        self.assertIn("-XX:MaxHeapFreeRatio=35", small_args)
        self.assertIn("-XX:MinHeapFreeRatio=15", small_args)

        override_free_args, _ = LAUNCHER.resolve_jvm_args(
            ["-XX:MaxHeapFreeRatio=40"],
            java_major=25,
            gc_profile="g1",
            max_ram="4G",
            logical_cores=4,
            host_ram_bytes=8 * 1024**3,
        )
        self.assertIn("-XX:MaxHeapFreeRatio=40", override_free_args)
        self.assertNotIn("-XX:MaxHeapFreeRatio=50", override_free_args)
        self.assertNotIn("-XX:MaxHeapFreeRatio=35", override_free_args)
        k_default = LAUNCHER.compute_cache_key("shaA", 'openjdk version "25.0.5"', small_args, "Main")
        k_override = LAUNCHER.compute_cache_key("shaA", 'openjdk version "25.0.5"', override_free_args, "Main")
        self.assertNotEqual(k_default, k_override)
        self.assertIn("-XX:ReservedCodeCacheSize=96m", small_args)
        self.assertIn("-Dio.netty.allocator.numDirectArenas=2", small_args)
        self.assertIn("-Dio.netty.allocator.maxOrder=8", small_args)
        self.assertNotIn("-XX:+AlwaysPreTouch", small_args)
        self.assertNotIn("-Xms2G", small_args)
        self.assertFalse(any(a.startswith("-XX:ParallelGCThreads=") for a in small_args))
        self.assertFalse(any(a.startswith("-XX:CICompilerCount=") for a in small_args))

        large_args, large_profile = LAUNCHER.resolve_jvm_args(
            [],
            java_major=25,
            gc_profile="auto",
            max_ram="6G",
            soft_max_ram="4G",
            uncommit_delay=45,
            logical_cores=8,
            host_ram_bytes=16 * 1024**3,
        )
        self.assertEqual(large_profile, "zgc")
        self.assertIn("-Xmx6G", large_args)
        self.assertIn("-Xms256m", large_args)
        self.assertIn("-XX:+UseCompactObjectHeaders", large_args)
        self.assertIn("-XX:+UseZGC", large_args)
        self.assertIn("-XX:+ZUncommit", large_args)
        self.assertIn("-XX:ZUncommitDelay=45", large_args)
        self.assertIn("-XX:SoftMaxHeapSize=4G", large_args)
        self.assertIn("-XX:ReservedCodeCacheSize=128m", large_args)
        self.assertIn("-Dio.netty.allocator.numDirectArenas=4", large_args)
        self.assertIn("-Dio.netty.allocator.maxOrder=9", large_args)
        self.assertNotIn("-XX:G1PeriodicGCInterval=15000", large_args)

    def test_gc_profile_none_and_no_compact_headers_and_user_overrides(self) -> None:
        none_args, none_profile = LAUNCHER.resolve_jvm_args(
            ["-Xmx3G"],
            java_major=25,
            gc_profile="none",
            logical_cores=16,
        )
        self.assertEqual(none_profile, "none")
        self.assertEqual(none_args, ["-Xmx3G"])

        no_ch_args, no_ch_profile = LAUNCHER.resolve_jvm_args(
            [],
            java_major=25,
            gc_profile="zgc",
            max_ram="4G",
            no_compact_headers=True,
            logical_cores=4,
        )
        self.assertEqual(no_ch_profile, "zgc")
        self.assertNotIn("-XX:+UseCompactObjectHeaders", no_ch_args)
        self.assertIn("-XX:+UseZGC", no_ch_args)

        override_args, override_profile = LAUNCHER.resolve_jvm_args(
            ["-XX:+UseG1GC", "-XX:-UseCompactObjectHeaders", "-Xmx8G"],
            java_major=25,
            gc_profile="auto",
            max_ram="6G",
            logical_cores=16,
        )
        self.assertEqual(override_profile, "user-override")
        self.assertIn("-XX:+UseG1GC", override_args)
        self.assertNotIn("-XX:+UseZGC", override_args)
        self.assertIn("-XX:-UseCompactObjectHeaders", override_args)
        self.assertNotIn("-XX:+UseCompactObjectHeaders", override_args)
        self.assertEqual(sum(1 for a in override_args if a.startswith("-Xmx")), 1)
        self.assertIn("-Xmx8G", override_args)

        # Pre-JDK 25 never injects compact object headers
        jdk21_args, _ = LAUNCHER.resolve_jvm_args(
            [],
            java_major=21,
            gc_profile="g1",
            max_ram="4G",
            logical_cores=4,
        )
        self.assertNotIn("-XX:+UseCompactObjectHeaders", jdk21_args)

    def test_cache_key_changes_across_gc_profiles_and_compact_headers(self) -> None:
        zgc_args, _ = LAUNCHER.resolve_jvm_args([], java_major=25, gc_profile="zgc", max_ram="4G")
        g1_args, _ = LAUNCHER.resolve_jvm_args([], java_major=25, gc_profile="g1", max_ram="4G")
        zgc_noch, _ = LAUNCHER.resolve_jvm_args(
            [], java_major=25, gc_profile="zgc", max_ram="4G", no_compact_headers=True
        )
        k_zgc = LAUNCHER.compute_cache_key("shaA", 'openjdk version "25.0.5"', zgc_args, "Main")
        k_g1 = LAUNCHER.compute_cache_key("shaA", 'openjdk version "25.0.5"', g1_args, "Main")
        k_noch = LAUNCHER.compute_cache_key("shaA", 'openjdk version "25.0.5"', zgc_noch, "Main")
        self.assertNotEqual(k_zgc, k_g1)
        self.assertNotEqual(k_zgc, k_noch)
        self.assertNotEqual(k_g1, k_noch)

    def test_zgc_aot_archived_heap_incompat_falls_back_to_no_class_linking(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            aot_dir = pathlib.Path(tmp)
            cfg_path = aot_dir / "zgc.aotconfig"
            cfg_path.write_bytes(b"CFG")
            tmp_aot = aot_dir / "zgc.aot.tmp"

            calls: list[list[str] | None] = []

            def fake_create(
                java_bin: str,
                jvm_args: list[str],
                classpath: str,
                cfg: pathlib.Path,
                out_aot: pathlib.Path,
                timeout_sec: int,
                extra_args: list[str] | None = None,
            ) -> tuple[int, str]:
                calls.append(extra_args)
                if not extra_args:
                    return 1, "[error][aot] Archived heap objects are not supported with -XX:+UseZGC"
                out_aot.write_bytes(b"ZGC_NOLINK_AOT")
                return 0, "ok"

            stderr_buf = io.StringIO()
            with (
                mock.patch.object(LAUNCHER, "run_aot_create", side_effect=fake_create),
                contextlib.redirect_stderr(stderr_buf),
            ):
                outcome = LAUNCHER.finalize_recorded_aot_config(
                    java_bin="java",
                    jvm_args=["-XX:+UseCompactObjectHeaders", "-XX:+UseZGC", "-Xmx4G"],
                    classpath="/cp/a.jar",
                    cfg_path=cfg_path,
                    tmp_aot=tmp_aot,
                    timeout_sec=120,
                    mode_label="live",
                )

            self.assertTrue(outcome.ok)
            self.assertEqual(outcome.mode, "live-no-class-linking")
            self.assertFalse(outcome.aot_class_linking)
            self.assertEqual(calls, [None, ["-XX:-AOTClassLinking"]])
            self.assertIn("-XX:-AOTClassLinking", stderr_buf.getvalue())

    def test_invalid_max_ram_fails_closed_with_exit_code_2(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            jar = root / "bundler.jar"
            _create_dummy_bundler(jar)
            wd = root / "wd"
            wd.mkdir()

            stderr_buf = io.StringIO()
            with (
                mock.patch.object(LAUNCHER, "detect_java_version", return_value=(25, 'openjdk version "25.0.5"')),
                mock.patch.object(LAUNCHER, "ensure_unpacked", return_value=[wd / "versions" / "a.jar"]),
                contextlib.redirect_stderr(stderr_buf),
            ):
                rc = LAUNCHER.main(["--jar", str(jar), "--workdir", str(wd), "--max-ram", "bogus"])

            self.assertEqual(rc, 2)
            self.assertIn("Invalid RAM size", stderr_buf.getvalue())

    def test_high_core_native_caps_min_ram_clamping_and_user_overrides(self) -> None:
        # 64-core G1 host gets bounded GC/JIT/CodeCache/Netty caps
        g1_64, prof = LAUNCHER.resolve_jvm_args(
            [],
            java_major=25,
            gc_profile="g1",
            max_ram="2G",
            logical_cores=64,
        )
        self.assertEqual(prof, "g1")
        self.assertIn("-Xms256m", g1_64)
        self.assertIn("-XX:ParallelGCThreads=8", g1_64)
        self.assertIn("-XX:ConcGCThreads=2", g1_64)
        self.assertIn("-XX:G1ConcRefinementThreads=4", g1_64)
        self.assertIn("-XX:CICompilerCount=4", g1_64)
        self.assertIn("-XX:ReservedCodeCacheSize=96m", g1_64)
        self.assertIn("-Dio.netty.allocator.numDirectArenas=2", g1_64)
        self.assertIn("-Dio.netty.allocator.maxOrder=8", g1_64)

        # <= 1 GiB tight heap scales CodeCache and Netty arenas down further
        tight_1g, _ = LAUNCHER.resolve_jvm_args(
            [],
            java_major=25,
            gc_profile="g1",
            max_ram="1G",
            logical_cores=4,
        )
        self.assertIn("-XX:ReservedCodeCacheSize=64m", tight_1g)
        self.assertIn("-Dio.netty.allocator.numDirectArenas=1", tight_1g)
        self.assertIn("-Dio.netty.allocator.maxOrder=8", tight_1g)
        self.assertIn("-XX:MaxHeapFreeRatio=35", tight_1g)

        # > 2 GiB G1 keeps full 128m CodeCache, 4 arenas, maxOrder=9, MaxHeapFreeRatio=50
        g1_4g, _ = LAUNCHER.resolve_jvm_args(
            [],
            java_major=25,
            gc_profile="g1",
            max_ram="4G",
            logical_cores=4,
        )
        self.assertIn("-XX:ReservedCodeCacheSize=128m", g1_4g)
        self.assertIn("-Dio.netty.allocator.numDirectArenas=4", g1_4g)
        self.assertIn("-Dio.netty.allocator.maxOrder=9", g1_4g)
        self.assertIn("-XX:MaxHeapFreeRatio=50", g1_4g)

        # Tiny -Xmx128M clamps default -Xms to 128m
        tiny_args, _ = LAUNCHER.resolve_jvm_args(
            [],
            java_major=25,
            gc_profile="g1",
            max_ram="128M",
            logical_cores=4,
        )
        self.assertIn("-Xmx128M", tiny_args)
        self.assertIn("-Xms128m", tiny_args)

        # --no-native-caps suppresses Netty, CodeCache, and high-core GC/JIT caps
        nocaps, _ = LAUNCHER.resolve_jvm_args(
            [],
            java_major=25,
            gc_profile="g1",
            max_ram="2G",
            min_ram="512M",
            no_native_caps=True,
            logical_cores=64,
        )
        self.assertIn("-Xms512M", nocaps)
        self.assertFalse(any(a.startswith("-XX:ParallelGCThreads=") for a in nocaps))
        self.assertFalse(any(a.startswith("-XX:ReservedCodeCacheSize=") for a in nocaps))
        self.assertFalse(any(a.startswith("-Dio.netty.allocator.") for a in nocaps))

        # Explicit user overrides win without duplicating flags
        overrides, _ = LAUNCHER.resolve_jvm_args(
            [
                "-Xms1G",
                "-XX:G1PeriodicGCInterval=0",
                "-XX:ReservedCodeCacheSize=256m",
                "-XX:ParallelGCThreads=12",
                "-Dio.netty.allocator.numDirectArenas=8",
            ],
            java_major=25,
            gc_profile="g1",
            max_ram="2G",
            logical_cores=64,
        )
        self.assertEqual(sum(1 for a in overrides if a.startswith("-Xms")), 1)
        self.assertIn("-Xms1G", overrides)
        self.assertEqual(sum(1 for a in overrides if a.startswith("-XX:G1PeriodicGCInterval=")), 1)
        self.assertIn("-XX:G1PeriodicGCInterval=0", overrides)
        self.assertEqual(sum(1 for a in overrides if a.startswith("-XX:ReservedCodeCacheSize=")), 1)
        self.assertEqual(sum(1 for a in overrides if a.startswith("-XX:ParallelGCThreads=")), 1)
        self.assertEqual(sum(1 for a in overrides if a.startswith("-Dio.netty.allocator.numDirectArenas=")), 1)

    def test_static_shard_and_static_shard_g1_profiles_and_calibrated_ram_budget(self) -> None:
        # 1. static-shard on >= 6 cores + > 8 GiB host selects GenZGC, -Xms == -Xmx, -XX:-ZUncommit, PreTouch
        z_args, z_prof = LAUNCHER.resolve_jvm_args(
            [],
            java_major=25,
            gc_profile="static-shard",
            max_ram="5376m",
            logical_cores=16,
            host_ram_bytes=32 * 1024**3,
        )
        self.assertEqual(z_prof, "static-shard")
        self.assertIn("-Xms5376m", z_args)
        self.assertIn("-Xmx5376m", z_args)
        self.assertIn("-XX:+UseZGC", z_args)
        self.assertIn("-XX:-ZUncommit", z_args)
        self.assertIn("-XX:+DisableExplicitGC", z_args)
        self.assertIn("-XX:+PerfDisableSharedMem", z_args)
        self.assertIn("-XX:+AlwaysPreTouch", z_args)
        self.assertIn("-XX:+UseCompactObjectHeaders", z_args)

        # 2. static-shard on <= 8 GiB host omits AlwaysPreTouch; long uncommit-delay >= 300 enables ZUncommit
        z_small_host, _ = LAUNCHER.resolve_jvm_args(
            [],
            java_major=25,
            gc_profile="static-shard",
            max_ram="2G",
            uncommit_delay=300,
            logical_cores=8,
            host_ram_bytes=8 * 1024**3,
        )
        self.assertNotIn("-XX:+AlwaysPreTouch", z_small_host)
        self.assertIn("-XX:+ZUncommit", z_small_host)
        self.assertIn("-XX:ZUncommitDelay=300", z_small_host)

        # 3. static-shard falls back to static-shard-g1 on < 6 cores or < 1536 MiB heap
        fb_cores, fb_prof = LAUNCHER.resolve_jvm_args(
            [],
            java_major=25,
            gc_profile="static-shard",
            max_ram="4G",
            logical_cores=4,
            host_ram_bytes=16 * 1024**3,
        )
        self.assertEqual(fb_prof, "static-shard-g1")
        self.assertIn("-XX:+UseG1GC", fb_cores)
        self.assertIn("-Xms4G", fb_cores)
        self.assertIn("-Xmx4G", fb_cores)
        self.assertIn("-XX:MaxGCPauseMillis=25", fb_cores)
        self.assertIn("-XX:MaxTenuringThreshold=12", fb_cores)
        self.assertNotIn("-XX:MaxTenuringThreshold=1", fb_cores)
        self.assertNotIn("-XX:MaxGCPauseMillis=200", fb_cores)

        # 4. Calibrated compute_ram_limit_budget matches scripts/goldleaf_ram_budget.py 1:1
        b8_z = LAUNCHER.compute_ram_limit_budget("8G", gpu_enabled=False, gc_profile="static-shard")
        self.assertEqual(b8_z["xms_mb"], 5376)
        self.assertEqual(b8_z["xmx_mb"], 5376)
        self.assertEqual(b8_z["offheap_slab_mb"], 384)
        self.assertEqual(b8_z["jvm_overhead_mb"], 2432)

        b8_g1 = LAUNCHER.compute_ram_limit_budget("8G", gpu_enabled=False, gc_profile="static-shard-g1")
        self.assertEqual(b8_g1["xms_mb"], 5824)
        self.assertEqual(b8_g1["xmx_mb"], 5824)
        self.assertEqual(b8_g1["offheap_slab_mb"], 768)
        self.assertEqual(b8_g1["jvm_overhead_mb"], 1600)

        b4_z = LAUNCHER.compute_ram_limit_budget("4G", gpu_enabled=False, gc_profile="static-shard")
        self.assertEqual(b4_z["xms_mb"], 1920)
        self.assertEqual(b4_z["xmx_mb"], 1920)
        self.assertEqual(b4_z["offheap_slab_mb"], 256)
        self.assertEqual(b4_z["jvm_overhead_mb"], 1920)

        b12_z = LAUNCHER.compute_ram_limit_budget("12G", gpu_enabled=False, gc_profile="static-shard")
        self.assertEqual(b12_z["xms_mb"], 8960)
        self.assertEqual(b12_z["xmx_mb"], 8960)
        self.assertEqual(b12_z["offheap_slab_mb"], 512)
        self.assertEqual(b12_z["jvm_overhead_mb"], 2816)

    def test_resolve_launch_env_sets_linux_glibc_caps_respecting_user_env(self) -> None:
        env, injected = LAUNCHER.resolve_launch_env(
            {"PATH": "/usr/bin"}, gc_profile="auto", no_native_caps=False, platform_name="linux"
        )
        self.assertEqual(env["MALLOC_ARENA_MAX"], "2")
        self.assertEqual(env["MALLOC_MMAP_THRESHOLD_"], "131072")
        self.assertEqual(injected, {"MALLOC_ARENA_MAX": "2", "MALLOC_MMAP_THRESHOLD_": "131072"})

        # Existing operator env vars take precedence
        env_custom, injected_custom = LAUNCHER.resolve_launch_env(
            {"MALLOC_ARENA_MAX": "4"}, gc_profile="g1", no_native_caps=False, platform_name="linux"
        )
        self.assertEqual(env_custom["MALLOC_ARENA_MAX"], "4")
        self.assertEqual(env_custom["MALLOC_MMAP_THRESHOLD_"], "131072")
        self.assertEqual(injected_custom, {"MALLOC_MMAP_THRESHOLD_": "131072"})

        # Disabled on --no-native-caps, --gc-profile=none, and non-Linux
        _, inj_nocaps = LAUNCHER.resolve_launch_env({}, gc_profile="g1", no_native_caps=True, platform_name="linux")
        _, inj_none = LAUNCHER.resolve_launch_env({}, gc_profile="none", no_native_caps=False, platform_name="linux")
        _, inj_win = LAUNCHER.resolve_launch_env({}, gc_profile="g1", no_native_caps=False, platform_name="win32")
        self.assertEqual(inj_nocaps, {})
        self.assertEqual(inj_none, {})
        self.assertEqual(inj_win, {})

    def test_tight_heap_malloc_threshold_and_optional_allocator_preload(self) -> None:
        # <= 2 GiB lowers MALLOC_MMAP_THRESHOLD_ to 65536
        env_2g, inj_2g = LAUNCHER.resolve_launch_env(
            {},
            gc_profile="g1",
            no_native_caps=False,
            platform_name="linux",
            max_heap_bytes=2 * 1024**3,
        )
        self.assertEqual(env_2g["MALLOC_ARENA_MAX"], "2")
        self.assertEqual(env_2g["MALLOC_MMAP_THRESHOLD_"], "65536")
        self.assertEqual(inj_2g["MALLOC_MMAP_THRESHOLD_"], "65536")

        # auto falls back cleanly to glibc when neither mimalloc nor jemalloc exists
        empty_paths = {"mimalloc": ("/nonexistent/libmimalloc.so",), "jemalloc": ("/nonexistent/libjemalloc.so",)}
        env_auto_fb, _ = LAUNCHER.resolve_launch_env(
            {},
            gc_profile="g1",
            platform_name="linux",
            max_heap_bytes=1024**3,
            allocator="auto",
            allocator_search_paths=empty_paths,
        )
        self.assertNotIn("LD_PRELOAD", env_auto_fb)
        self.assertEqual(env_auto_fb["MALLOC_MMAP_THRESHOLD_"], "65536")

        # explicit jemalloc/mimalloc fails closed if missing
        with self.assertRaises(ValueError):
            LAUNCHER.resolve_launch_env(
                {},
                gc_profile="g1",
                platform_name="linux",
                allocator="jemalloc",
                allocator_search_paths=empty_paths,
            )

        # auto & explicit preload set LD_PRELOAD cleanly when shared library is present
        with tempfile.TemporaryDirectory() as tmp:
            fake_jemalloc = pathlib.Path(tmp) / "libjemalloc.so.2"
            fake_jemalloc.write_bytes(b"ELF")
            paths = {"mimalloc": (), "jemalloc": (str(fake_jemalloc),)}
            env_je, inj_je = LAUNCHER.resolve_launch_env(
                {"LD_PRELOAD": "/existing/preload.so"},
                gc_profile="g1",
                platform_name="linux",
                allocator="auto",
                allocator_search_paths=paths,
            )
            self.assertEqual(env_je["LD_PRELOAD"], f"{fake_jemalloc}:/existing/preload.so")
            self.assertEqual(inj_je, {"LD_PRELOAD": f"{fake_jemalloc}:/existing/preload.so"})

    def test_run_server_subprocess_forwards_sigterm_without_orphaning_child(self) -> None:
        if sys.platform == "win32":
            self.skipTest("POSIX SIGTERM forwarding test")
        import os
        import signal
        import subprocess
        import time

        with tempfile.TemporaryDirectory() as tmp:
            pid_file = pathlib.Path(tmp) / "child.pid"
            wrapper_code = (
                "import importlib.util, os, pathlib, sys; "
                f"spec = importlib.util.spec_from_file_location('gl', {str(MODULE_PATH)!r}); "
                "m = importlib.util.module_from_spec(spec); sys.modules[spec.name] = m; spec.loader.exec_module(m); "
                f"cmd = [sys.executable, '-c', \"import os, pathlib, time; pathlib.Path({str(pid_file)!r}).write_text(str(os.getpid())); time.sleep(60)\"]; "
                f"raise SystemExit(m.run_server_subprocess(cmd, pathlib.Path({tmp!r}), dict(os.environ)))"
            )
            parent = subprocess.Popen([sys.executable, "-c", wrapper_code])
            try:
                deadline = time.monotonic() + 10.0
                while time.monotonic() < deadline and not pid_file.is_file():
                    time.sleep(0.05)
                self.assertTrue(pid_file.is_file(), "child did not write pid file")
                child_pid = int(pid_file.read_text(encoding="utf-8").strip())
                parent.terminate()
                parent.wait(timeout=10)
                time.sleep(0.1)
                with self.assertRaises(ProcessLookupError):
                    os.kill(child_pid, 0)
            finally:
                if parent.poll() is None:
                    parent.kill()
                    parent.wait(timeout=5)


if __name__ == "__main__":
    unittest.main()
