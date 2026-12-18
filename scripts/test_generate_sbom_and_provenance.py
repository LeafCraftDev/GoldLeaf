#!/usr/bin/env python3
"""Unit tests for generate_sbom_and_provenance.py."""

from __future__ import annotations

import io
import json
import pathlib
import tempfile
import unittest
import zipfile

import generate_sbom_and_provenance as gen


class GenerateSbomAndProvenanceTest(unittest.TestCase):
    def _create_synthetic_paperclip_jar(self, target: pathlib.Path) -> None:
        nested_buf = io.BytesIO()
        with zipfile.ZipFile(nested_buf, "w", compression=zipfile.ZIP_DEFLATED) as nested:
            nested.writestr("META-INF/native/linux-x86_64/libgoldleaf_native.so", b"\x7fELFlinux-x86")
            nested.writestr("META-INF/native/linux-aarch64/libgoldleaf_native.so", b"\x7fELFlinux-arm64")
            nested.writestr("META-INF/native/windows-x86_64/goldleaf_native.dll", b"MZwin64")
            nested.writestr("META-INF/native/src/goldleaf_native/goldleaf_native.h", b"/* header */")

        lib_sha_a = "a" * 64
        lib_sha_b = "b" * 64
        libraries_list = (
            f"{lib_sha_a}\tio.github.leafcraftdev:anvil-api:1.0.6\tio/github/leafcraftdev/anvil-api/1.0.6/anvil-api-1.0.6.jar\n"
            f"{lib_sha_b}\tio.netty:netty-transport-native-io_uring:4.2.16.Final:linux-x86_64\tio/netty/netty-transport.jar\n"
        )
        with zipfile.ZipFile(target, "w", compression=zipfile.ZIP_DEFLATED) as outer:
            outer.writestr("META-INF/libraries.list", libraries_list)
            outer.writestr("META-INF/versions/26.3/goldleaf-26.3.jar", nested_buf.getvalue())

    def test_generates_valid_cyclonedx_sbom_and_native_provenance(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            jar_path = root / "goldleaf-26.3-42.jar"
            self._create_synthetic_paperclip_jar(jar_path)

            native_src = root / "native"
            (native_src / "prebuilt" / "linux-aarch64").mkdir(parents=True)
            (native_src / "goldleaf_native.h").write_text("#define TEST 1\n", encoding="utf-8")
            (native_src / "goldleaf_native_core.c").write_text("int f(void){return 0;}\n", encoding="utf-8")
            (native_src / "prebuilt" / "linux-aarch64" / "libgoldleaf_native.so").write_bytes(b"prebuilt")

            sbom_out = root / "dist" / "goldleaf.sbom.json"
            prov_out = root / "dist" / "native-provenance.json"

            rc = gen.main(
                [
                    "--jar",
                    str(jar_path),
                    "--sbom-out",
                    str(sbom_out),
                    "--provenance-out",
                    str(prov_out),
                    "--native-src-dir",
                    str(native_src),
                    "--mc-version",
                    "26.3",
                    "--build-number",
                    "42",
                    "--commit",
                    "deadbeef1234",
                    "--timestamp",
                    "2026-12-16T19:00:00Z",
                ]
            )
            self.assertEqual(rc, 0)

            sbom = json.loads(sbom_out.read_text(encoding="utf-8"))
            self.assertEqual(sbom["bomFormat"], "CycloneDX")
            self.assertEqual(sbom["specVersion"], "1.5")
            self.assertEqual(sbom["metadata"]["component"]["name"], "goldleaf")
            self.assertEqual(sbom["metadata"]["component"]["version"], "26.3-b42")
            self.assertEqual(len(sbom["components"]), 5)  # 2 maven + 3 native binaries
            purls = {c.get("purl") for c in sbom["components"] if c.get("purl")}
            self.assertIn("pkg:maven/io.github.leafcraftdev/anvil-api@1.0.6", purls)
            self.assertIn(
                "pkg:maven/io.netty/netty-transport-native-io_uring@4.2.16.Final?classifier=linux-x86_64",
                purls,
            )

            prov = json.loads(prov_out.read_text(encoding="utf-8"))
            self.assertEqual(prov["schema"], "goldleaf-native-provenance-v1")
            self.assertEqual(prov["native_source_count"], 2)
            self.assertNotIn("prebuilt/linux-aarch64/libgoldleaf_native.so", prov["native_sources_sha256"])
            self.assertEqual(prov["bundled_native_count"], 3)
            native_paths = [n["archive_path"] for n in prov["bundled_natives"]]
            self.assertEqual(
                native_paths,
                [
                    "META-INF/native/linux-aarch64/libgoldleaf_native.so",
                    "META-INF/native/linux-x86_64/libgoldleaf_native.so",
                    "META-INF/native/windows-x86_64/goldleaf_native.dll",
                ],
            )

    def test_fails_closed_on_missing_or_corrupt_jar(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            bad_jar = root / "corrupt.jar"
            bad_jar.write_bytes(b"not-a-zip")
            rc = gen.main(
                [
                    "--jar",
                    str(bad_jar),
                    "--sbom-out",
                    str(root / "sbom.json"),
                    "--provenance-out",
                    str(root / "prov.json"),
                ]
            )
            self.assertNotEqual(rc, 0)

            rc_missing = gen.main(
                [
                    "--jar",
                    str(root / "missing.jar"),
                    "--sbom-out",
                    str(root / "sbom2.json"),
                    "--provenance-out",
                    str(root / "prov2.json"),
                ]
            )
            self.assertNotEqual(rc_missing, 0)


if __name__ == "__main__":
    unittest.main()
