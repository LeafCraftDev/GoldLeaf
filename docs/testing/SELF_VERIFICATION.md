# Independent Third-Party Self-Verification Guide

Each procedure below verifies a downloaded GoldLeaf release JAR or local source checkout without relying on published reports.

> **Command block rule:** Each code block below is **one independent command** unless a section labels numbered steps to run in order. Run only the checks needed.

---

## 1. Verify an Official Release JAR (Supply Chain & Bundled Natives)

Official releases built by [`.github/workflows/release-26.3.yaml`](../../.github/workflows/release-26.3.yaml) compile bundled native libraries from C11 source on public GitHub Actions runners and publish Sigstore attestations, a CycloneDX 1.5 SBOM, a `native-provenance.json` hash manifest, and `.sha256` checksums.

### Check 1A: Verify SLSA Build Provenance (Sigstore / GitHub CLI)
Proves the JAR was built unmodified from a specific Git commit on `LeafCraftDev/GoldLeaf`'s GitHub Actions runner:
```bash
gh attestation verify goldleaf-26.3-<build>.jar -R LeafCraftDev/GoldLeaf
```

### Check 1B: Verify CycloneDX 1.5 SBOM Attestation
Proves the published Software Bill of Materials matches the exact JAR digest:
```bash
gh attestation verify goldleaf-26.3-<build>.jar -R LeafCraftDev/GoldLeaf \
  --predicate-type https://cyclonedx.org/bom
```

### Check 1C: Verify SHA-256 Checksum & Audit Every Bundled Native Library
Verifies the `.sha256` file, optionally runs `gh attestation verify`, hashes every `.so`/`.dll` inside `META-INF/native/` (including nested Paperclip/Bundler JARs), and writes a JSON + Markdown report (`verify_goldleaf.py` is attached to each GitHub Release and also lives at `benchmarks/verify_goldleaf.py`):
```bash
python3 ./verify_goldleaf.py verify-artifact \
  --jar ./goldleaf-26.3-<build>.jar \
  --sha256 ./goldleaf-26.3-<build>.jar.sha256 \
  --verify-attestation \
  --out-dir ./verify-out
```

*Expected pass condition:* Exit code `0`, `sha256_match: true`, valid Sigstore attestation verdict, and every bundled native binary's SHA-256 matches `native-provenance.json`.

---

## 2. Verify `.lca` Round-Trip and 1-Bit Hamming `(72,64)` `SEC-DED` Recovery

Verify `.lca` round-trip parity and Hamming `(72,64)` `SEC-DED` 1-bit recovery on a copy of an `.mca` world backup before migrating a live world (source files are not modified or deleted).

### Option A: Automated 3-Step Self-Test
Runs `.mca -> .lca --verify`, `.lca -> .mca --verify`, and live 1-bit pointer corruption + Hamming `(72,64)` `SEC-DED` recovery in one harness, writing `./verify-out/lca-self-test.json` and `./verify-out/lca-self-test.md`.

Run against a non-destructive copy of your own world backup:
```bash
python3 ./verify_goldleaf.py lca-self-test \
  --jar ./goldleaf-26.3-<build>.jar \
  --world /path/to/world-backup \
  --out-dir ./verify-out
```

Or run immediately with an auto-generated synthetic vanilla `.mca` world (no existing world backup required):
```bash
python3 ./verify_goldleaf.py lca-self-test \
  --jar ./goldleaf-26.3-<build>.jar \
  --synthetic \
  --out-dir ./verify-out
```

*Expected pass condition:* Exit code `0`, `100%` chunk/NBT parity in both directions, measured disk savings reported, and `100%` recovery after flipping 1 bit in an `.lca` pointer entry.

### Option B: Manual Step-by-Step CLI Verification (`LcaMigrationCli`)
If you prefer to inspect every intermediate file yourself without using the Python helper, run these three steps **in order**:

**Step 1:** Convert a copy of your `.mca` world to `.lca` and verify every chunk's NBT parity:
```bash
java -jar goldleaf-26.3-<build>.jar --goldleaf-migrate \
  --from mca --to lca --world ./world-backup --output ./world-lca --verify
```

**Step 2:** Convert that `.lca` output back to vanilla `.mca` and verify lossless chunk-by-chunk round-trip parity:
```bash
java -jar goldleaf-26.3-<build>.jar --goldleaf-migrate \
  --from lca --to mca --world ./world-lca --output ./world-restored-mca --verify
```

**Step 3 (Optional fault injection):** Flip 1 bit inside an `.lca` region pointer entry:
```bash
python3 -c '
import pathlib, struct
p = sorted(pathlib.Path("./world-lca/region").glob("*.lca"))[0]
b = bytearray(p.read_bytes())
slot = next(i for i in range(1024) if struct.unpack_from(">Q", b, 64 + i * 8)[0] != 0)
b[64 + slot * 8 + 3] ^= 0x01
p.write_bytes(bytes(b))
print(f"Flipped 1 bit in {p.name} slot {slot}")
'
```

Then run `.lca -> .mca --verify` again to confirm Hamming `(72,64)` `SEC-DED` corrects the flipped bit on read:
```bash
java -jar goldleaf-26.3-<build>.jar --goldleaf-migrate \
  --from lca --to mca --world ./world-lca --output ./world-recovered-mca --verify
```

---

## 3. Offline Plugin Compatibility Audit

To scan a `plugins/` directory without booting the server or writing world files (compatibility-only by default; pass `--security` to include CWE/backdoor checks), run:
```bash
java -jar goldleaf-26.3-<build>.jar --audit-plugins ./plugins
```

This runs `:bytecode-api` static reachability analysis over every plugin JAR and reports per-plugin verdicts (`SAFE`, `WARN`, `HAZARD`, `UNREADABLE_ARCHIVE`) plus fail-closed `DEVIATION_*` diagnostics for plugins that bypass Bukkit/Paper APIs via `sun.misc.Unsafe`, `ByteBuddy` connection internals, private NMS reflection, or raw `.mca` disk scrapers.

---

## 4. Local and Containerized Cross-Fork Benchmarks

Compare GoldLeaf against official Paper, CanvasMC, and/or Stock Folia JARs on the same host using identical `-Xmx`, view distance, and soak parameters (`schema: "goldleaf-third-party-verify-v1"`):

```bash
python3 ./verify_goldleaf.py bench-server \
  --target goldleaf=./goldleaf-26.3-<build>.jar \
  --target folia=./folia-26.3.jar \
  --target paper=./paper-26.3.jar \
  --heap 4G \
  --view-distance 10 \
  --soak-seconds 20 \
  --warm-run \
  --out-dir ./verify-out
```

For containerized runs (`Podman` or `Docker`) and instructions for submitting unmodified JSON reports to the community hardware matrix (`GLF-12`: 4-8 core VPS, Hetzner CAX / Ampere ARM64, Raspberry Pi 5, Windows, macOS), see [`../../benchmarks/README.md`](../../benchmarks/README.md).

---

## 5. Native C11 Sanitizers and Fuzzing from Source

On a Linux host with OpenJDK 25, `clang`, and `libvulkan-dev` installed (after `./gradlew applyAllPatches`):

Run the C11 `ASan + UBSan` parity and bounds harness:
```bash
./gradlew :folia-server:testGoldLeafNativeSanitizers :folia-server:testGoldLeafWorldgenVanillaSanitizers --console=plain
```

Run coverage-guided `libFuzzer` + `ASan + UBSan` across all 3 native fuzz targets:
```bash
./gradlew fuzzGoldLeafNativeSmoke -PgoldleafFuzzMaxTimeSec=15 -PgoldleafFuzzRuns=100000 --console=plain
```

Run the same non-GPU parity suite that executes weekly on GitHub Actions:
```bash
python3 benchmarks/verify_goldleaf.py parity-suite \
  --repo-root . \
  --fuzz-seconds 10 \
  --fuzz-runs 50000 \
  --out-dir ./verify-out
```
