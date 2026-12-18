# Independent Third-Party Self-Verification Guide

You do not need to trust any published GoldLeaf chart, binary, or claim. Every procedure below can be executed independently on your own machine against either a downloaded release JAR or a fresh source checkout.

> **Command block rule:** Each code block below is **one independent command** unless a section explicitly labels numbered steps to run in order. Pick only the check(s) you want to run.

---

## 1. Verify an Official Release JAR (Supply Chain & Bundled Natives)

Official releases built by [`.github/workflows/release-26.3.yaml`](../../.github/workflows/release-26.3.yaml) compile bundled native libraries from C11 source on public GitHub Actions runners and publish Sigstore attestations, a CycloneDX 1.5 SBOM, a `native-provenance.json` hash manifest, and `.sha256` checksums.

### Check 1A — Verify SLSA Build Provenance (Sigstore / GitHub CLI)
Proves the JAR was built unmodified from a specific Git commit on `LeafCraftDev/GoldLeaf`'s GitHub Actions runner:
```bash
gh attestation verify goldleaf-26.3-paperclip.jar -R LeafCraftDev/GoldLeaf
```

### Check 1B — Verify CycloneDX 1.5 SBOM Attestation
Proves the published Software Bill of Materials matches the exact JAR digest:
```bash
gh attestation verify goldleaf-26.3-paperclip.jar -R LeafCraftDev/GoldLeaf \
  --predicate-type https://cyclonedx.org/bom
```

### Check 1C — Verify SHA-256 Checksum & Audit Every Bundled Native Library
Verifies the `.sha256` file, optionally runs `gh attestation verify`, hashes every `.so`/`.dll` inside `META-INF/native/` (including nested Paperclip/Bundler JARs), and writes a JSON + Markdown report:
```bash
python3 benchmarks/verify_goldleaf.py verify-artifact \
  --jar ./goldleaf-26.3-paperclip.jar \
  --sha256 ./goldleaf-26.3-paperclip.jar.sha256 \
  --verify-attestation \
  --out-dir ./verify-out
```

*Expected pass condition:* Exit code `0`, `sha256_match: true`, valid Sigstore attestation verdict, and every bundled native binary's SHA-256 matches `native-provenance.json`.

---

## 2. Verify `.lca` Zero Lock-In & 1-Bit Bit-Rot Self-Healing

Before ever pointing GoldLeaf at a live world, you can verify `.lca` round-trip fidelity and Hamming `(72,64)` `SEC-DED` bit-rot recovery on a **non-destructive copy** of your own `.mca` world backup (source files are never mutated or deleted).

### Option A — Automated 3-Step Self-Test (Recommended)
Runs `.mca -> .lca --verify`, `.lca -> .mca --verify`, and live 1-bit pointer corruption + automatic Hamming `(72,64)` `SEC-DED` self-healing in one harness, writing `./verify-out/lca-self-test.json` and `./verify-out/lca-self-test.md`.

Run against a non-destructive copy of your own world backup:
```bash
python3 benchmarks/verify_goldleaf.py lca-self-test \
  --jar ./goldleaf-26.3-paperclip.jar \
  --world /path/to/world-backup \
  --out-dir ./verify-out
```

Or run immediately with an auto-generated synthetic vanilla `.mca` world (no existing world backup required):
```bash
python3 benchmarks/verify_goldleaf.py lca-self-test \
  --jar ./goldleaf-26.3-paperclip.jar \
  --synthetic \
  --out-dir ./verify-out
```

*Expected pass condition:* Exit code `0`, `100%` chunk/NBT parity in both directions, measured disk savings reported, and `100%` recovery after flipping 1 bit in an `.lca` pointer entry.

### Option B — Manual Step-by-Step CLI Verification (`LcaMigrationCli`)
If you prefer to inspect every intermediate file yourself without using the Python helper, run these three steps **in order**:

**Step 1:** Convert a copy of your `.mca` world to `.lca` and verify every chunk's NBT parity:
```bash
java -jar goldleaf-26.3-paperclip.jar --goldleaf-migrate \
  --from mca --to lca --world ./world-backup --output ./world-lca --verify
```

**Step 2:** Convert that `.lca` output straight back to vanilla `.mca` and verify 100% lossless zero-lock-in round-trip:
```bash
java -jar goldleaf-26.3-paperclip.jar --goldleaf-migrate \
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

Then run `.lca -> .mca --verify` again to confirm Hamming `(72,64)` `SEC-DED` heals the flipped bit automatically:
```bash
java -jar goldleaf-26.3-paperclip.jar --goldleaf-migrate \
  --from lca --to mca --world ./world-lca --output ./world-healed-mca --verify
```

---

## 3. Audit Your Plugin Stack Offline (Zero Server Boot, Zero World Writes)

Before migrating a Paper or Folia server, scan your `plugins/` directory offline:
```bash
java -jar goldleaf-26.3-paperclip.jar --audit-plugins ./plugins
```

This runs `:bytecode-api` static reachability analysis over every plugin JAR and reports per-plugin verdicts (`SAFE`, `WARN`, `HAZARD`, `UNREADABLE_ARCHIVE`) plus explicit fail-closed `DEVIATION_*` diagnostics for plugins that bypass Bukkit/Paper APIs via `sun.misc.Unsafe`, `ByteBuddy` connection internals, private NMS reflection, or raw `.mca` disk scrapers.

---

## 4. Run Side-by-Side Local or Containerized Cross-Fork Benchmarks

Compare GoldLeaf against official Paper and/or Stock Folia JARs on your own hardware using identical `-Xmx`, view distance, and soak parameters (`schema: "goldleaf-third-party-verify-v1"`):

```bash
python3 benchmarks/verify_goldleaf.py bench-server \
  --target goldleaf=./goldleaf-26.3-paperclip.jar \
  --target folia=./folia-26.3.jar \
  --target paper=./paper-26.3.jar \
  --heap 4G \
  --view-distance 10 \
  --soak-seconds 20 \
  --warm-run \
  --out-dir ./verify-out
```

For clean containerized runs (`Podman` or `Docker`) and instructions for submitting unmodified JSON reports to the community hardware matrix (`GLF-12` — 4–8 core VPS, Hetzner CAX / Ampere ARM64, Raspberry Pi 5, Windows, macOS), see [`../../benchmarks/README.md`](../../benchmarks/README.md).

---

## 5. Reproduce Native C11 Sanitizers & Fuzzing Locally from Source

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
