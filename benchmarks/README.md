# GoldLeaf Portable Third-Party Verification and Benchmark Kit

Uses no hardcoded paths and requires only the Python 3.10+ standard library; runs directly on any OpenJDK 25 host or via Podman/Docker (`benchmarks/Containerfile`). Active multi-bot runs compile vendored `mc_bot_swarm.c` with `gcc` and `zlib` headers (precompiled inside `benchmarks/Containerfile`).

Every run outputs a machine-readable JSON and Markdown report stamped with CPU model, core count, RAM, kernel, JDK version, and exact JAR SHA-256 digests (`schema: "goldleaf-third-party-verify-v1"` / `"goldleaf-portable-multifork-v1"`).

---

## 1. Verify an Official Release JAR (Supply Chain and Natives)

```bash
python3 benchmarks/verify_goldleaf.py verify-artifact \
  --jar ./goldleaf-26.3-<build>.jar \
  --sha256 ./goldleaf-26.3-<build>.jar.sha256 \
  --verify-attestation \
  --out-dir ./verify-out
```

Checks SHA-256 digest parity, Sigstore SLSA Build Provenance and CycloneDX 1.5 SBOM attestations via `gh attestation verify`, and SHA-256 hashes of every bundled native library inside `META-INF/native/`.

---

## 2. Verify `.lca` Round-Trip and 1-Bit Hamming `(72,64)` SEC-DED Recovery

Run on a non-destructive copy of an existing `.mca` world backup:

```bash
python3 benchmarks/verify_goldleaf.py lca-self-test \
  --jar ./goldleaf-26.3-<build>.jar \
  --world /path/to/world-backup \
  --out-dir ./verify-out
```

Or run with an auto-generated synthetic vanilla `.mca` fixture:

```bash
python3 benchmarks/verify_goldleaf.py lca-self-test \
  --jar ./goldleaf-26.3-<build>.jar \
  --synthetic \
  --out-dir ./verify-out
```

---

## 3. Side-by-Side Headless Boot and Resting Memory Benchmark

```bash
python3 benchmarks/verify_goldleaf.py bench-server \
  --target goldleaf=./goldleaf-26.3-<build>.jar \
  --target canvas=./canvas-26.3.jar \
  --target folia=./folia-26.3.jar \
  --target paper=./paper-26.3.jar \
  --heap 4G \
  --view-distance 10 \
  --soak-seconds 20 \
  --warm-run \
  --out-dir ./verify-out
```

---

## 4. Portable Multi-Fork Active Bot-Swarm Benchmark (`bench_multi_fork.py`)

Runs repeatable multi-trial (`--runs 3`, median/min/max) Protocol `777` bot-swarm comparisons across any set of server JARs (`GoldLeaf`, `CanvasMC`, `Paper`, `Purpur`, `Leaf`, `Folia`) with dynamic Linux CPU partitioning (`--server-cpus auto`):

```bash
python3 benchmarks/bench_multi_fork.py \
  --target goldleaf=./goldleaf-26.3-<build>.jar \
  --target canvas=./canvas-26.3.jar \
  --target paper=./paper-26.3.jar \
  --scenario survival \
  --bots 100 \
  --steady-seconds 60 \
  --runs 3 \
  --ram-limit 4G \
  --out-dir ./verify-out
```

---

## 5. Containerized Execution (Podman / Docker)

Step 1: Build the verification image once:

```bash
podman build -f benchmarks/Containerfile -t goldleaf-verify:26.3 .
```

Step 2: Run verification or multi-fork benchmarks inside the container:

```bash
podman run --rm \
  -v "$(pwd)/jars:/jars:ro,Z" \
  -v "$(pwd)/verify-out:/out:Z" \
  goldleaf-verify:26.3 lca-self-test \
    --jar /jars/goldleaf-26.3-<build>.jar \
    --synthetic \
    --out-dir /out
```

---

## 6. Community Hardware Submissions (`GLF-12`)

To submit independent results on hardware outside the dev lab (4-8 core VPS, Hetzner CAX / Ampere ARM64, Raspberry Pi 5, Windows, macOS):
1. Run `verify-artifact`, `lca-self-test`, `bench-server`, and/or `bench_multi_fork.py` with `--out-dir ./submission`.
2. Open a GitHub Discussion or PR in `LeafCraftDev/GoldLeaf` attaching the raw JSON and Markdown reports unmodified.
