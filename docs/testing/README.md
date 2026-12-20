# GoldLeaf Testing and Verification Documentation

This directory documents how GoldLeaf is verified across static checks, JVM and native C11 test suites, live server benchmarks, fault injection, and third-party self-verification, along with measurement boundaries and unverified hardware targets.

---

## Documents in This Directory

| Document | Audience | Contents |
| :--- | :--- | :--- |
| **[`METHODOLOGY.md`](./METHODOLOGY.md)** | Server operators, technical SMP admins, benchmark reviewers | Measurement protocols, control variables, and pass/fail boundaries for TPS/MSPT/RTT, PSS memory, OS-RAM OOM envelopes, mixed survival, `players/core`, SSD [`WAF`](../DEFINITIONS.md#waf), worldgen, 3-dim farms, 8-plugin + `GrimAC` parity, `S1-S6` stress, falsification experiments, and [`Gate 10`](../DEFINITIONS.md#gate-10) speedups. |
| **[`TEST_PROCEDURES_CATALOG.md`](./TEST_PROCEDURES_CATALOG.md)** | Auditors, server engineers, contributors | Domain-grouped catalog of `60` scripted live test procedures across capacity/OOM/survival benchmarks, worldgen and spinning-HDD recall, controlled falsification experiments (`ADR-053`), Paper archetype/gauntlet/fuzzing suites, technical client mod protocols (`Servux`/`Jade`/`Syncmatica`/`AppleSkin`/`XaeroMap`), crash-recovery/CRIU proofs, and multi-node sharding E2E harnesses. |
| **[`BENCHMARK_PORTABILITY_AUDIT.md`](./BENCHMARK_PORTABILITY_AUDIT.md)** | Third-party benchmarkers, `GLF-12` contributors, maintainers | Portability audit of all `60` benchmark, verification, soak, and devstack scripts (`Tier 0-3`), line-level review of `benchmarks/verify_goldleaf.py`, host-coupling blocker taxonomy, and container-promotion roadmap. |
| **[`AUTOMATED_SUITES.md`](./AUTOMATED_SUITES.md)** | Contributors, security auditors, CI reviewers | Inventory of GoldLeaf's PR-level verification suites: static patch/invariant locks (`53` ADRs / `93` REQs), `203` JVM test classes, `5` stress canaries, C11 `ASan`/`UBSan` + `clang-tidy` + `libFuzzer`, cross-arch SIMD, and public CI workflows. |
| **[`SELF_VERIFICATION.md`](./SELF_VERIFICATION.md)** | Anyone evaluating a downloaded JAR or source checkout | Standalone verification commands for SLSA provenance, CycloneDX SBOM, `.mca <-> .lca` round-trip and 1-bit Hamming `(72,64)` [`SEC-DED`](../DEFINITIONS.md#hamming-sec-ded) recovery, offline `--audit-plugins`, local/containerized cross-fork benchmarks, and local C11 fuzzing. |
| **[`BETA_TEST_CHECKLIST.md`](./BETA_TEST_CHECKLIST.md)** | Release operators, red-team testers, technical SMP players | Permanent adversarial release qualification checklist (`BT-00` through `BT-25`, `HIST-01..05`, `BULK-01..02`, `SMP-01`, and `24-72 hr` endurance) driven by `<monorepo>/scripts/goldleaf_release_verify.py` and `<monorepo>/devstack/plugins/goldleaf-adversarial-probe/`. |
| **[`BETA_TEST_PROCEDURES.md`](./BETA_TEST_PROCEDURES.md)** | Release operators, QA engineers, contributors | Executable test procedures and Automation Coverage Matrix for `BT-00` through `BT-25`, History/PITR (`ADR-054`/`055`/`058`), Cross-Region Bulk Edits (`0063`), `GLF-11` SMP Commands (`0062`), and rotating multi-day endurance runs. |
| **[`PUBLIC_BETA_SCOPE_RULES.md`](./PUBLIC_BETA_SCOPE_RULES.md)** | Public beta participants, red-team testers, server operators | Phase 1 (vanilla SMP) vs. Phase 2 (protocol red-team) scope rules, explicit out-of-scope L3/L4 DDoS exclusion, `P0-P2` severity tiers, and bug report evidence format (`BT-00`). |
| **[`SCORECARD.md`](./SCORECARD.md)** | Operators, engineers, benchmark reviewers | Provenance-locked `m6-scorecard-v2` release measurements (`8/8` minimum viable dashboard metrics, `S1-S6` stress table, `9/9` Paper + `GrimAC`, `1->16` core scaling, 10-min NVMe `WAF`, `Gate 10` speedups, and Stages 1-4). |

Related canonical artifacts:
- **[`../TRACEABILITY.md`](../TRACEABILITY.md):** Mechanical mapping from `REQ-GL-*` and `goldleaf-ADR-001..053` to implementing classes and test suites.
- **[`../ROADMAP.md`](../ROADMAP.md):** Pre-beta closure checklist (`v26.3-beta.1`), community-dependent GA gates (`v26.3.0`), open performance ceilings, and unverified hardware targets.
- **[`../../benchmarks/README.md`](../../benchmarks/README.md):** Portable, path-independent third-party verification and benchmark kit.

---

## Measurement and Reproducibility Standards

Every benchmark and parity check in GoldLeaf follows these measurement and provenance rules:

| Measurement Artifact | Limitation | GoldLeaf Measurement Standard |
| :--- | :--- | :--- |
| **Rolling TPS average alone** | TPS saturates at `20.0` until tick duration exceeds `50 ms`. A server averaging `49 ms` or spiking to `120 ms` P99 still prints `20.0 TPS`. | Every live test records **P50 / P95 / P99 worst-region MSPT** directly from `TickRegionScheduler` alongside external client-wire **P99 RTT** (`0x26`/`0x3F`). |
| **Altered gameplay defaults** | Enabling DAB, shrinking entity activation ranges, skipping hopper checks, or capping spawns lowers MSPT by changing vanilla mechanics. | Upstream Paper, Spigot, and Folia gameplay configs remain unmodified by default (`INVARIANT_CONTRACTS.json`) and are A/B verified on `6` technical farms across `3` dimensions under default configs. |
| **Stationary bots in empty chunks** | Unmoving bots in preloaded flat chunks avoid terrain generation, entity physics, collision grids, broadcast fan-out, and chunk I/O. | Workloads include moving/churning crowds (`S1`), live PvP + TNT + redstone + hoppers (`S6`), `48 b/s` `vd=16` elytra flight (`S4`), `10k-225k` entity storms (`S2a-d`), and survival mobs (`8`-region ramps). |
| **Java heap (`-Xmx`) only** | Off-heap direct buffers, native C/Rust allocations, mmap slabs, and proxy processes sit outside JVM heap graphs. | Memory is measured at the Linux kernel boundary via `/proc/<pid>/smaps_rollup` process-tree `PSS` across the server and any proxy/helper processes, plus post-leave resting PSS and linear `MiB/player` slope. |
| **Uncontrolled A/B comparisons** | Different world seeds, view distances, JVM versions, GC flags, cold vs. warm OS page caches, or stale JARs invalidate cross-fork comparisons. | `goldleaf-ADR-019` requires identical seed, heap, view distance, JDK, and host, stamps every report with exact **JAR SHA-256** and hardware metadata, and fails closed ([`S-004`](../DEFINITIONS.md#s-004)) if any log timestamp predates the tested JAR. |
| **Selective kernel reporting** | Reporting only passing microbenchmarks while omitting rejected kernels or saturated workloads hides operational limits. | Every `Gate 10` kernel below the speedup threshold stays disabled and is published alongside promoted kernels (e.g., superseded sync GPU kernels at `0.55x` and `1.08x` in [`SCORECARD.md`](./SCORECARD.md)); open single-region ceilings (`S3`, `S2c 50k`) are published alongside passing runs. |
| **Conflating planned and verified status** | Treating design documents or prototypes as verified shipping code misstates system state. | Every capability is classified as **Verified in Public CI**, **Measured Locally (Host-Disclosed, Reproducible)**, **Experimental**, or **Planned**. |
| **Unverifiable prebuilt binaries** | Prebuilt `.so`/`.dll` or `.jar` uploads without source-to-binary hashes cannot be audited independently. | Release workflows compile natives from C11 source on public GitHub Actions runners and publish **Sigstore SLSA Build Provenance**, **CycloneDX 1.5 SBOMs**, and `native-provenance.json` source/binary hash manifests. |
| **Static-reading "[confirmed root cause](../DEFINITIONS.md#confirmed-root-cause)" (`"line 400 says..."`)** | Static source reading alone produces false confidence and speculative edits not backed by runtime behavior. | Per [`AGENTS.md`](../../AGENTS.md) [`Rule D-012`](../DEFINITIONS.md#rule-d-012) and [`../DEFINITIONS.md`](../DEFINITIONS.md), static inspection yields an [**unconfirmed hypothesis**](../DEFINITIONS.md#unconfirmed-hypothesis); only fresh runtime evidence (reproducing failing test, benchmark, JFR/profiler capture, stack trace, heap/NMT/`smaps_rollup` report, or sanitizer trace) establishes a **confirmed root cause**. |

---

## Verification Layers

Verification is organized into seven layers, each targeting a specific defect class:

| Layer | Mechanism | Primary Defect Classes Caught | Where It Runs |
| :--- | :--- | :--- | :--- |
| **0. Supply-Chain & Provenance** | SLSA Build Provenance, CycloneDX 1.5 SBOM, `native-provenance.json`, OpenSSF Scorecard | Tampered JARs, unverified native binaries, unpinned CI actions | Public GitHub Actions (`release-26.3.yaml`, `scorecard.yml`) |
| **1. Static Hygiene & Invariant Locks** | `patchStaticAudit` ([`GL-PATCH-001`](../DEFINITIONS.md#gl-patch-rules)`..007`), `verifyInvariantGate` (7 fail-closed locks over `53` ADRs / `93` REQs / `INVARIANT_CONTRACTS.json` / `DEFINITIONS.md` non-drift) | Silent exception swallowing (`S-004`), tick-thread sleeps/I/O ([`S-005`](../DEFINITIONS.md#s-005)), unintended default changes, deleted/`@Disabled` traced tests ([`Gate 9`](../DEFINITIONS.md#gate-9)), ABI/registry drift | Every PR & push (`build.yml`), local Gradle |
| **2. JVM Unit, Parity & Canary Suites** | `203` Java test classes across `24` packages + `5` stress/soak `canaryTest` suites + Python tooling unit tests | Logic regressions, Paper-on-Folia locality/escrow bugs, `.lca` codec/Hamming errors, packet-size edge cases, memory/lease leaks ([`S-002`](../DEFINITIONS.md#s-002)) | Every PR & push (`build.yml`), public weekly parity workflow |
| **3. Native C11 Sanitizers, Static Analysis & Fuzzing** | Clang `ASan + UBSan`, `clang-tidy --warnings-as-errors='*'`, `3` `libFuzzer` targets (`fuzz_lca_codec`, `fuzz_wire_and_antixray`, `fuzz_compute_ring`), Intel SDE `AVX-512` & QEMU `aarch64` `NEON` parity | Buffer overflows, UB, integer overflow, malformed `.lca`/wire/ring input crashes, `SIGILL` / cross-ISA divergence | Every PR & push (`build.yml`), weekly `public-parity-benchmark.yml`, release CI |
| **4. Bytecode & Differential Fuzzing** | Internal bytecode self-audit (`S-002`/`S-004`/`S-005`/[`F-001`](../DEFINITIONS.md#f-001)), `35`-JAR plugin FP/FN ratchet (`FN=0`, `FP=0`), Paper-vs-GoldLeaf S2C packet parity fuzzing, Folia-vs-GoldLeaf region chaos with `TickHazardMonitor` | Off-region NMS bugs, plugin preflight false negatives/positives, packet and protocol divergences | Alpha 4-axis qualification gate (`Axis A` & `Axis B`) |
| **5. Live Soak, Crash Recovery & Fault Injection** | Mixed-load soak with NMT/PSS/FD slope tracking, mid-autosave `SIGKILL` + reversible `.lca -> .mca --verify`, 1-bit pointer corruption [`SEC-DED`](../DEFINITIONS.md#hamming-sec-ded) recovery, `0x22` shard disk-wipe survival | Off-heap/[`QSBR`](../DEFINITIONS.md#qsbr)/ByteBuf leaks, autosave corruption on power loss, cluster state loss on node death | Alpha qualification (`Axis C`), Stage 3, self-service `lca-self-test` |
| **6. Provenance-Locked Multi-Fork & Stress Benchmarks** | `1->16` core `taskset` scaling, `vd=10/16/24` PSS slopes, 10-min NVMe `WAF`, `6/6` 3-dim farms, `9/9` Paper stack + `GrimAC`, `S1-S6` anarchy stress, `Gate 10` GPU/SIMD gates | Performance regressions, write amplification spikes, anti-cheat false flags, single-region hotspot collapse | Release qualification (`SCORECARD.md`), reproducible via `benchmarks/` |

---

## Verification Coverage and Current Limits

Status ahead of `v26.3-beta.1`:

### Verified Environments and Suites
- **Single-host Linux `x86_64` on OpenJDK 25:** All `203` Java test suites, `ASan`/`UBSan` native tests, `3` C11 `libFuzzer` smoke targets, `patchStaticAudit`, `verifyInvariantGate` (`53` ADRs / `93` REQs / `0` errors), `.mca <-> .lca --verify` round-trip + 1-bit Hamming `(72,64)` [`SEC-DED`](../DEFINITIONS.md#hamming-sec-ded) recovery, and `m6-scorecard-v2` (`8/8 PASS` on `Ryzen 9 3900X` + `RTX 3090`, plus `bamboo` `Threadripper 7970X` cross-fork runs).
- **Default-active Paper plugin stack:** `9/9` production plugins (`LuckPerms`, `WorldGuard`, `WorldEdit`, `EssentialsX`, `CoreProtect`, `Vault`, `GrimAC`, `LeafRTP` + test harness) enabled with **`0` `GrimAC` false flags** and **`0` fatal errors** under `150` live vanilla-physics bots (`20.00 TPS`), plus `0` GoldLeaf-only exceptions across Paper-vs-GoldLeaf S2C packet fuzzing.
- **Pre-Beta Hardening Axes A-C & `GLF-3` (`Done` in Linear, `2026-12-16`):**
  - **Axis A (`GLF-15`):** Internal bytecode self-audit (`S-002`/`S-004`/`S-005`/`F-001`), static invariant gate (`0` errors), and plugin FP/FN ratchet (`TP=13/FN=0/TN=17/FP=0` across `35` ground-truth + `54` retail JARs).
  - **Axis B (`GLF-16`):** Multi-seed Stock Folia vs. GoldLeaf differential chaos (`2/2` seeds `PASS` with `TickHazardMonitor` active, `syncChunkLoads=0`/`wrongRegionAccesses=0`/`compatDeadlockWounds=0`) and Paper-vs-GoldLeaf `6`-plugin S2C packet parity (`0` GoldLeaf-only exceptions) with Zeller `ddmin` archival.
  - **Axis C (`GLF-17`):** Multi-process soak with NMT/PSS/FD leak-slope oracles, mid-autosave `SIGKILL` recovery (`3,364/3,364` chunks verified via `.lca -> .mca --verify`, `0` corrupt across `18` regions), and `14`-plugin live compat soak with warm `.goldleaf/compat-cache/` boot (`0` hazards).
  - **`GLF-3` (`QsbrReclaimer` & `TicketSet`):** Resolved false-positive idle-bucket `[GoldLeaf-QSBR]` stalled-lease warnings (`firstPinNanos`/`sealedNanos`), fixed `ChunkHolderManager#hasNonVisualTickets` concurrent NPE (`0056`), and removed the temporary advisory carve-out so all stalled-lease warnings fail closed (`0` QSBR warnings on live retest).
- **Cross-architecture native parity (emulated):** Bit-exact SIMD parity verified under **Intel SDE** (`AVX-512` + `VNNI`/`VPOPCNTDQ`/`VBMI2`) and **QEMU user-mode** (`linux-aarch64` `NEON`/`SDOT`, `0` `SIGILL`).

### Unverified Targets and Open Limits
- **Remaining Pre-Beta Known Issues (Tracked for `v26.3-beta.1`):** Closing default-on vanilla deviations (`GLF-4`), re-verifying `v6` crowd ceilings on `bamboo` (`GLF-1`), closing or bounding `S3` (`400p+50k`, currently `10.01 TPS / 99.06 ms`) and `S2c 50k` initial 40-tick settle (`1.36 TPS`, `GLF-2`), finalizing pre-beta operator hygiene/Fabric mod soak/multi-OS bundles (`GLF-5`), and executing the unified single-JAR Axis D verification pass (`GLF-18`) as tracked in [`../ROADMAP.md`](../ROADMAP.md).
- **Community-Dependent GA Gates (`v26.3.0` GA):** Real-player public beta soak and community bug triage, independent technical-SMP/plugin-stack parity reports, external supply-chain/OSS-Fuzz/security verification, and upstream PR review (`GLF-6`).
- **Physical non-dev hardware (`GLF-12`, gating GA):** Physical 4-8 core low-IPC workstations, physical ARM64 servers/SBCs (Ampere, Raspberry Pi 5), physical APU/iGPU and NPU silicon, macOS, and Windows production runs are not yet covered by physical hardware runs (only `taskset` core pinning, QEMU, and cross-compiled CI artifacts exist so far). Community submissions via [`benchmarks/`](../../benchmarks/README.md) target this coverage gap.
- **Physical multi-host WAN/LAN clusters:** Multi-shard [`LSHD`](../DEFINITIONS.md#lshd-v1) v1 + `Quicksilver` tests (`256`-bot ramps, `S5b` `4`-shard `1,000-1,138`-bot splits, `SIGKILL` failover) have been verified across multi-JVM local clusters on one physical host; physical multi-machine LAN/WAN testing remains open, and single-proxy `Quicksilver` saturates near `~1,000-1,100` players.
- **Experimental / Planned subsystems:** GPU offload (`opencl-gpu-enabled: false`), multi-node sharding (`sharding.enabled: false`), elastic CRIU hibernation (`goldleaf-ADR-042`), and `:GoldLeaf:storage-daemon` (`goldleaf-ADR-043`) are either opt-in experimental or `PLANNED` (see `Status` column in [`../TRACEABILITY.md`](../TRACEABILITY.md)).
