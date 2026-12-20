# Automated Test Suites, Static Invariants & Native Fuzzing

This document catalogs every automated test suite, static invariant gate, sanitizer harness, and CI workflow inside `LeafCraftDev/GoldLeaf`.

> **Command block rule:** Each code block below is **one standalone command** unless labeled as an ordered sequence. Do not run all blocks together as one script.

---

## 1. Static Patch Hygiene & ADR-to-Requirement Invariant Locks

CI enforces architectural and safety invariants mechanically on every push and pull request.

### 1.1 Checkstyle & Patch-Hunk Static Audit (`GL-PATCH-001..007`)
Inspects every added `+` line in GoldLeaf's `.patch` files via [`scripts/patch_static_audit.py`](../../scripts/patch_static_audit.py):
- **Fail-closed errors:** bans `System.out`/`System.err`/`printStackTrace()` (`002`), un-restored `InterruptedException` (`003`), `Thread.sleep` in `minecraft-patches` (`004`), and empty `catch` blocks (`005`).
- **Boundary checks:** bans `dev.leafcraft.goldleaf` imports in upstream-candidate Layer 1 patches (`001`), flags oversized hunks (`006`), and flags synchronous `Files.*` in `minecraft-patches` (`007`).

Run checkstyle and patch static audit:
```bash
./gradlew :folia-api:checkstyleMain :folia-server:checkstyleMain patchStaticAudit --console=plain -q
```

### 1.2 Seven Fail-Closed Invariant Locks (`verifyInvariantGate`)
[`scripts/check_goldleaf_invariants.py`](../../scripts/check_goldleaf_invariants.py) enforces seven locks across all **`59` ADRs**, **`93+` requirements** (`REQ-GL-*`), and [`../INVARIANT_CONTRACTS.json`](../INVARIANT_CONTRACTS.json):
1. **100% ADR <-> `REQUIREMENTS.md` <-> `TRACEABILITY.md` completeness** and status validation.
2. **Implementing symbol and traced test-file existence** for every `ACTIVE` and `PARTIAL` requirement.
3. **Declarative static contract predicates** (`INVARIANT_CONTRACTS.json`): locked config defaults (e.g., `opencl-gpu-enabled = false`, `sharding.enabled = false`, `auto-migrate-mca = false`, `protect-mob-farms = true`), ABI constants, structural prohibitions (no reflection in worldgen, no `new ArrayList<>(seenBy)` in `network/**`, `<= 35 B` hot-path getters), coupled to governing ADR updates if any predicate changes.
4. **Protected ABI/SPI signature change coupling** (and any configured `immutable_files` locks).
5. **Anti-test-weakening (`Gate 9`):** blocks new `@Disabled`, `@Ignore`, `@unittest.skip*`, or deleted `@Test` methods on traced test files without a governing ADR update in the same diff.
6. **Fresh content-hashed JUnit test receipts:** verifies traced tests ran against the current source tree.
7. **Canonical `DEFINITIONS.md` symbol binding and link integrity (`DEF-001`..`DEF-006`):** verifies Markdown links/anchors, live code-registry completeness, and normative deep-links via [`scripts/check_goldleaf_definitions.py`](../../scripts/check_goldleaf_definitions.py).

Run the invariant gate:
```bash
./gradlew verifyInvariantGate -PverifyTestResults=true -PrequireReceipt=true --console=plain -q
```

---

## 2. JVM Unit, Parity, Canary & Python Tooling Suites

### 2.1 Java Unit & Subsystem Parity Suites (`203` Test Classes Across `24` Packages)
Covers every GoldLeaf subsystem under `folia-server/src/test/java/dev/leafcraft/goldleaf/` and `goldleaf-lod-client/src/test/`:

| Subsystem Package(s) | Representative Verification Coverage |
| :--- | :--- |
| `compat/` | Engine-Managed Locality dispatch (`4` classes), `GlobalStatusPlane`, concurrent `CraftScoreboard`, `WorldLifecycleRegionSafetyTest`, `PaperCompatIntakeTransformerTest`, `CompatEscrowRollbackTest`, `CompatWaitForGraphWoundWaitTest`, `CausalTicketOrderingTest`, `DeviationBoundaryPreflightTest` |
| `storage/` | `.lca` v3 direct section serialization, Hamming `(72,64)` SEC-DED 1-bit recovery, `ActiveSlabUnifiedResidencyTest`, `ZeroCopyGpuDmaActivationTest`, `SparseLcaNativeChunkTest`, `AutosaveLcaPackTest`, `LcaMigrationAndAdvisorTest`, `StorageMemoryEnvelopeTest` |
| `worldgen/`, `light/`, `compute/` | Typed AST-to-IR lowering, datapack parity (`21/10/5`), `NativeCpuWorldgenTest`, `VulkanComputeParityTest`, `OpenClFailureCircuitBreakerTest`, `StarLightReloadVerifierTest`, `GoldLeafWorkloadArbiterTest`, `GpuTrackerBroadPhaseParityTest`, `GpuChunkWirePipelineTest` |
| `entity/`, `spawning/`, `scheduler/`, `threading/` | `TicklessEntitySchedulerParityTest`, `ConfinedMobEpochFolderParityTest`, `CpuBrainAndGoalGateParityTest`, `EntityComputeSlabParityTest`, `K4PathMlpTest`, `ParallelMobEngineParityTest`, `NaturalSpawnerLookupParityTest`, `TickThreadAutoTunerTest`, `RegionChunkPacerTest`, `QsbrReclaimerTest` |
| `network/`, `protocol/`, `lod/`, `security/` | `NativeChunkWireParityTest`, `DirectChunkWireLifecycleTest`, `ConnectionPacketRingTest`, `OffTickAntiXrayTest`, `CompressedWireSliceCacheTest`, `BroadcastPacketEncoderTest`, `TrackerChunkViewerCacheTest`, `ServerPacketHardeningAndRegionCacheTest`, `AntiExploitHardeningTest`, `GoldLeafLodWireCodecTest` |
| `sharding/`, `diagnostics/`, `config/`, `telemetry/`, `nativeaccel/`, `bot/`, `spi/` | `GoldLeafShardEngineTest`, `GoldLeafShardedStorageTest`, `ReedSolomonCodecTest`, `GoldLeafCrowdOffloadTest`, `PluginPreflightAndHazardTest`, `WatchdogAndErgonomicsTest`, `GoldLeafConfigValidationCoverageTest`, `GoldLeafNativeBridgeTest`, `NativeComputeRingParityTest`, `SyntheticPlayerServiceTest` |

Run a single targeted Java test class:
```bash
./gradlew :folia-server:test --tests "LcaMigrationAndAdvisorTest" --console=plain -q
```

Run the full JVM test suite:
```bash
./gradlew :folia-server:test --console=plain
```

### 2.2 Dedicated Stress & Fuzz Canary Suites (`canaryTest`)
Five dedicated canary tests under `folia-server/src/test/java/dev/leafcraft/goldleaf/canary/` target pathological runtime workloads:
- `AnarchyCrowdAndBackpressureCanaryTest`
- `BimodalAndGcStallCanaryTest`
- `MutationChurnAndRetentionCanaryTest`
- `PartitionAndCodecFuzzCanaryTest`
- `PatrolRefaultAndPoiCanaryTest`

Run the canary suite:
```bash
./gradlew :folia-server:canaryTest --console=plain
```

### 2.3 Python Tooling & Benchmark Kit Unit Tests
- `scripts/` unit tests (`51` tests covering `check_goldleaf_invariants.py`, `patch_static_audit.py`, `goldleaf-launch.py`, `goldleaf-wake.py`, and `generate_sbom_and_provenance.py`).
- `benchmarks/` unit tests (`4` tests covering `verify_goldleaf.py` artifact checks, hash mismatch fail-closed handling, and synthetic `.mca` fixture generation).

Run `scripts/` Python unit tests:
```bash
python3 -m unittest discover -s scripts -p "test_*.py" -v
```

Run `benchmarks/` Python unit tests:
```bash
python3 -m unittest discover -s benchmarks -p "test_*.py" -v
```

---

## 3. Native C11 Memory Safety, Static Analysis & Coverage-Guided Fuzzing

Because GoldLeaf ships handwritten C11/SIMD/OpenCL/Vulkan native libraries (`folia-server/native/`) called over JDK 25 FFM, native code is subjected to three independent automated checks:

### 3.1 Clang `ASan + UBSan` Parity & Adversarial Bounds Harnesses
Compiles and executes `folia-server/native/goldleaf_native_test.c` and `folia-server/native/goldleaf_worldgen_vanilla_test.c` under `-fsanitize=address,undefined` with `-Wall -Wextra -Werror`, checking bit-exact SIMD parity against scalar reference implementations and adversarial boundary inputs.

Run both C11 sanitizer suites:
```bash
./gradlew :folia-server:testGoldLeafNativeSanitizers :folia-server:testGoldLeafWorldgenVanillaSanitizers --console=plain
```

### 3.2 Coverage-Guided `libFuzzer` + `ASan + UBSan` (`3` Native Targets)
Three `LLVMFuzzerTestOneInput` targets live under `folia-server/native/fuzz/` (with Google OSS-Fuzz build templates under `packaging/oss-fuzz/`):
- `fuzz_lca_codec.c`: `.lca` section encoding, decoding, and malformed header/palette/roaring bounds.
- `fuzz_wire_and_antixray.c`: direct chunk wire encoding and Anti-Xray section obfuscation bounds.
- `fuzz_compute_ring.c`: `GlComputeRing` `64 B` SQE / `16 B` CQE off-heap submission/completion ring validation.

Run the CI smoke-fuzz target (configurable time and iteration budgets):
```bash
./gradlew fuzzGoldLeafNativeSmoke -PgoldleafFuzzMaxTimeSec=15 -PgoldleafFuzzRuns=100000 --console=plain
```

### 3.3 `clang-tidy` Static Analysis
Generate the C11 compilation database first:
```bash
./gradlew generateGoldLeafNativeCompileCommands --console=plain
```

Then run `clang-tidy` with warnings treated as errors across all native C11 sources (exact check set mirrored in `.github/workflows/build.yml` and [`../BUILDING.md`](../BUILDING.md)):
```bash
clang-tidy -p folia-server/build/native \
  -checks='-*,bugprone-*,cert-*,clang-analyzer-*,-bugprone-casting-through-void,-bugprone-easily-swappable-parameters,-bugprone-multi-level-implicit-pointer-conversion,-bugprone-reserved-identifier,-cert-dcl37-c,-cert-dcl51-cpp,-cert-err33-c,-clang-analyzer-security.insecureAPI.DeprecatedOrUnsafeBufferHandling,-clang-analyzer-optin.performance.Padding' \
  --warnings-as-errors='*' \
  folia-server/native/goldleaf_opencl.c \
  folia-server/native/goldleaf_vulkan.c \
  folia-server/native/goldleaf_native_core.c \
  folia-server/native/goldleaf_compute_ring.c \
  folia-server/native/goldleaf_native_avx2.c \
  folia-server/native/goldleaf_native_avx512.c \
  folia-server/native/goldleaf_worldgen_vanilla.c
```

### 3.4 Cross-Architecture ISA Parity
- `x86_64` `AVX-512` + `VNNI`/`VPOPCNTDQ`/`VBMI2` paths are validated bit-exact under **Intel SDE**.
- `linux-aarch64` `NEON`/`SDOT` native libraries are cross-compiled in CI (`aarch64-linux-gnu-gcc`) and validated bit-exact under **QEMU `aarch64`** (`0` `SIGILL`).
- Never compiled with `-march=native`; runtime CPUID/auxval dispatch selects the highest safe ISA and falls back to Java Tier-0 if native loading is disabled or unsupported.

---

## 4. Public GitHub Actions Workflows

Build, sanitizer, fuzzing, and supply-chain workflow definitions and logs are published under `.github/workflows/`:

| Workflow | Trigger | Checks Run |
| :--- | :--- | :--- |
| **[`build.yml`](../../.github/workflows/build.yml)** | Every push & PR | Patch application, full Java build & tests, Checkstyle, `patchStaticAudit`, `verifyInvariantGate`, C11 `ASan`/`UBSan`, `clang-tidy`, and `fuzzGoldLeafNativeSmoke` |
| **[`public-parity-benchmark.yml`](../../.github/workflows/public-parity-benchmark.yml)** | Weekly (`cron`) & manual `workflow_dispatch` | Independent non-GPU verification suite (`benchmarks/verify_goldleaf.py parity-suite`) on public `ubuntu-latest` runners publishing JSON/Markdown artifacts and Step Summaries |
| **[`release-26.3.yaml`](../../.github/workflows/release-26.3.yaml)** | Release tags / manual dispatch | All `build.yml` gates + cross-arch C11 native builds (`linux-x86_64`, `linux-aarch64`, `windows-x86_64`) + `generate_sbom_and_provenance.py` + Sigstore SLSA Build Provenance + CycloneDX 1.5 SBOM attestations |
| **[`scorecard.yml`](../../.github/workflows/scorecard.yml)** | Default branch push, weekly, branch protection | SHA-pinned OpenSSF Scorecard supply-chain audit uploaded to GitHub Code Scanning (SARIF) and `api.scorecard.dev` |
