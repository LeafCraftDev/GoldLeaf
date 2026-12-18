# GoldLeaf Portable Third-Party Verification & Benchmark Kit

Zero hardcoded paths, Python 3.10+ standard library only, runnable directly on any OpenJDK 25 host or via Podman/Docker (`benchmarks/Containerfile`).

Every run outputs a machine-readable JSON + Markdown report stamped with CPU model, core count, RAM, kernel, JDK version, and exact JAR SHA-256 digests (`schema: "goldleaf-third-party-verify-v1"`).

---

## 1. Verify an Official Release JAR (Supply Chain & Natives)

```bash
python3 benchmarks/verify_goldleaf.py verify-artifact \
  --jar ./goldleaf-26.3.jar \
  --sha256 ./goldleaf-26.3.jar.sha256 \
  --verify-attestation \
  --out-dir ./verify-out
```

This checks:
- Exact SHA-256 digest match.
- Sigstore SLSA Build Provenance + CycloneDX 1.5 SBOM attestations via `gh attestation verify`.
- Full inventory and SHA-256 hashes of every bundled native library inside `META-INF/native/`.

---

## 2. Self-Verify `.lca` Zero Lock-In & 1-Bit Hamming SEC-DED Healing

Test on a **non-destructive copy** of your own `.mca` world backup (never mutates your source folder):

```bash
python3 benchmarks/verify_goldleaf.py lca-self-test \
  --jar ./goldleaf-26.3.jar \
  --world /path/to/world-backup \
  --out-dir ./verify-out
```

Or run with an auto-generated synthetic vanilla `.mca` fixture (zero world files required):

```bash
python3 benchmarks/verify_goldleaf.py lca-self-test \
  --jar ./goldleaf-26.3.jar \
  --synthetic \
  --out-dir ./verify-out
```

This executes all three proofs:
1. `.mca -> .lca --verify` (chunk-by-chunk SHA-256/NBT parity + disk savings `%`).
2. `.lca -> .mca --verify` (lossless zero-lock-in round-trip back to vanilla `.mca`).
3. Flips 1 bit inside the `.lca` Hamming `(72,64)` SEC-DED pointer table and re-runs `.lca -> .mca --verify` to confirm 100% automatic single-bit self-healing.

---

## 3. Side-by-Side Headless Server Benchmark (GoldLeaf vs. Paper / Stock Folia)

```bash
python3 benchmarks/verify_goldleaf.py bench-server \
  --target goldleaf=./goldleaf-26.3.jar \
  --target folia=./folia-26.3.jar \
  --target paper=./paper-26.3.jar \
  --heap 4G \
  --view-distance 10 \
  --soak-seconds 20 \
  --warm-run \
  --out-dir ./verify-out
```

---

## 4. Containerized Execution (Podman / Docker)

Step 1 — Build the verification image once:

```bash
podman build -f benchmarks/Containerfile -t goldleaf-verify:26.3 .
```

Step 2 — Run any subcommand inside the container:

```bash
podman run --rm \
  -v "$(pwd)/jars:/jars:ro,Z" \
  -v "$(pwd)/verify-out:/out:Z" \
  goldleaf-verify:26.3 lca-self-test \
    --jar /jars/goldleaf-26.3.jar \
    --synthetic \
    --out-dir /out
```

---

## 5. Community Hardware Submissions (`GLF-12`)

To submit independent results on hardware we do not own (4–8 core VPS, Hetzner CAX / Ampere ARM64, Raspberry Pi 5, Windows, macOS):
1. Run `verify-artifact`, `lca-self-test`, and/or `bench-server` with `--out-dir ./submission`.
2. Open a GitHub Discussion or PR in `LeafCraftDev/GoldLeaf` attaching the raw JSON and Markdown reports (`benchmark-report.json`, `lca-self-test.json`) unmodified.
