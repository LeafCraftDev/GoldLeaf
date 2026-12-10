# GoldLeaf Execution Roadmap — Competing Head-to-Head with Rust Rewrites Without Sacrificing Vanilla Parity

This roadmap tracks GoldLeaf's concrete engineering milestones toward its core design goals: **lower heap & OS RSS, lower single-region and multi-region MSPT, lower hardware floor, higher player caps, and faster chunk generation/loading across CPU, iGPU, dGPU, and NPU resources — with zero default-on vanilla or technical-farm parity regressions** ([`goldleaf-ADR-001`](adr/goldleaf-ADR-001-folia-26x-thin-spi-fork-and-world-engine-plan.md), [`goldleaf-ADR-008`](adr/goldleaf-ADR-008-mob-ai-optimization-boundary-and-farm-parity-gate.md), [`goldleaf-ADR-014`](adr/goldleaf-ADR-014-zero-friction-migration-cli-honest-auto-tuner-and-technical-parity-surface.md)).

> **Evidence Rule:** No milestone or default promotion is marked complete without fresh, timestamp-verified benchmark artifacts built from the current JAR and passing unit, sanitizer (`ASan`/`UBSan`), and vanilla technical-farm parity gates.

---

## Baseline Status (`2026-12-10`, Commit `10b6fc2`)

| Goal | Verified Today | Current Structural Gap vs. Rust Rewrites |
| :--- | :--- | :--- |
| **Worldgen Throughput** | `909.6–921.5 cps` native C11/AVX2 CPU (`~3.0x` stock Folia); `1,433–1,486.8 cps` OpenCL RTX 3090 (`~4.88x`); `0.0%` 8-bot elytra walls (`ADR-017`, `ADR-026`, `ADR-029`) | CPU `FEATURES` + `hostApply` + `LIGHT` dominate wall time; no ARM64 NEON/SVE2, AVX-512, unified-memory iGPU zero-copy, or Vulkan Compute backend yet |
| **Chunk Load & Storage** | `.lca` Mode A (`-53.5%` to `-60.9%` disk vs `.mca`); `7,448.9 cps` median / `8,191.6 cps` peak NVMe reload at flat `50.0 ms` max RTT; HDD recall `-70.1%` latency, `+369%` flight chunks, `0.0%` walls (`ADR-005`, `ADR-030`, `ADR-038`) | Native C11 live section readers (`GlLiveSectionDesc`) still lack a direct zero-decode `DELTA_ROARING` reader, forcing decode/repack or fallback on sparse sections (`ADR-030`/`ADR-040`) |
| **Heap & OS RSS** | `-14.3%` allocs, `-34.3%` STW GC, `-505 MiB` idle OpenCL RSS (`ADR-037`); `-51.9%` to `-59.8%` `VmRSS` on persisted `vd=16..24` (`1.37–1.82 GiB` vs `2.85–4.53 GiB`); `-36.6%` on `night50` (`ADR-040`) | Empty-server JVM floor (`~500–900 MiB`) is structurally higher than Rust; `DirectLcaVisualStreamer`, `GhostViewRingTracker`, and `LinuxPageCacheAdvisor` are still opt-in (`false`); residual per-entity heap & glibc arena gap need tight-heap (`1–2 GiB`) tuning |
| **Single-Region Entity & Tick MSPT** | `2,375` mobs: `11.57 -> 19.54 TPS` exact GPU (`19.93–20.0 TPS` w/ `K4`); `5,700` mobs: `1.13 -> 6.50 TPS` exact GPU (`9.98–10.66 TPS` w/ `K4`); `night50` 1-region: `262.1 -> 157.6 ms` (`ADR-035`, `ADR-038`) | Pegged single-region MSPT still trails Rust ECS servers when `50` players & `8k+` mobs sit in one region; `ADR-039`/`ADR-041` (parallel `NaturalSpawner`, empty-halo region splitting, C11 parallel mob engine) need full suite verification, expansion, and default promotion |
| **Hardware Floor & Boot** | `4–8` core workstation tick-thread auto-tuner (`ADR-003`); JDK 25 Leyden `-XX:AOTCache` warm restart `6.83 s -> 2.36 s` (`2.88x`, `ADR-016`); adaptive G1/ZGC launcher (`ADR-037`) | Needs live tight-heap (`-Xmx1G/1536M/2G`), `4–8` core surplus workstation, and ARM64 (`Raspberry Pi 3B` 1 GiB) hardware scorecards |
| **Player Cap & Multi-Node** | Native `GoldLeaf` sharding (`LSHD` v1) + `Quicksilver` zero-loading-screen proxy (`startConfigCount == 0`), E-HRW placement, declustered RAID-1 `.lca`, crowd offload (`0x1E`), live lease cutover (`0x20`) (`ADR-034`, `ADR-036`, `quicksilver-ADR-001`) | Needs published live `3–4` node `GoldLeaf + Quicksilver` `250–1,000+` player scorecard and proxy-level zero-copy chunk packet fan-out dedup |

---

## Execution Milestones

### Milestone 1 — Rebuild, Benchmark & Promote Proven `ADR-037`..`ADR-041` Wins
**Objective:** Produce a clean, timestamp-verified full scorecard on `HEAD` (`10b6fc2+`) and flip proven, `100%` vanilla-parity opt-ins to default-on.

- [ ] **1.1 Rebuild & Verify Baseline Gates:** Rebuild `folia-bundler-26.3.local-SNAPSHOT.jar` (current JAR predates 5 storage source edits), run native `ASan`/`UBSan` C11 tests (`goldleaf_native_test`, `goldleaf_worldgen_vanilla_test`) and targeted `GoldLeaf` JUnit tests (`ADR-037`..`ADR-041`).
- [ ] **1.2 Full Benchmark Suite Scorecard:** Run `scripts/bench_goldleaf_suite.py` (`boot`, `memory`, `horizon`, `night50`, `adr041`, `workloads`, `playercap`) against Stock Folia `26.3`, recording JSON + Markdown scorecards and JFR mob-AI breakdowns.
- [ ] **1.3 Default Promotion (Lossless Only):** After confirming zero regressions in parity/soak tests, promote proven zero-parity-cost engines to default-on in `GoldLeafConfig` (gated by `Rule D-005` proposal before editing config/classes):
  - `storage.direct-lca-visual-streaming: true` (`ADR-040`) — zero-hydration outer visual horizon.
  - `threading.defer-unloaded-regionizer-stubs: true` (`ADR-039`) — eliminates false region merges across unloaded `Level 34..44` halos.
  - `threading.intra-region-read-fanout-enabled: true` (`ADR-041` Track 2) — deterministic parallel read-only `NaturalSpawner` + `EntityComputeSlab` preparation.
  - `storage.ghost-view-ring-enabled: true` + `native-accel.page-cache-advisor-enabled: auto` (`ADR-038`) — bounded residency & Linux cgroup page-cache protection.

**Exit Criteria:** Fresh post-rebuild `bench_goldleaf_suite.py` JSON + summary showing measurable wins over Stock Folia `26.3` across all arms, zero unit/sanitizer/farm regressions, and updated default posture documented in `OVERVIEW.md` and `README.md`.

---

### Milestone 2 — Direct C11 `DELTA_ROARING` Readers (Zero-Decode Disk -> RAM -> Compute)
**Objective:** Close the remaining C11-vs-`.lca` format impedance mismatch (`ADR-030` / `ADR-040` Amendment 2026-12-10) so native C11 kernels read *all* live `.lca` Mode A section encodings directly in-place without 4,096-voxel expansion or shadow tiles.

- [ ] **2.1 ABI & Direct C11 Sampler (`GL_TILE_MODE_LIVE_DELTA_ROARING`):** Add a zero-decode `DELTA_ROARING` block-state lookup in `folia-server/native/goldleaf_native.h` and `goldleaf_native_core.c` (binary search over sorted Roaring containers/runs + default fallback state) wired into `GlLiveSectionDesc` and `gl_sparse_voxel_sample`.
- [ ] **2.2 Java Pinning & Parity Binding:** Expose pinned `DELTA_ROARING` slice pointers in `GoldLeafOffHeapModeABlockSectionBacking` / `LiveSlabVoxelGridBridge` so `gl_voxel_astar_walk`, fused `K5`, and `gl_parallel_mob_step_range` read live sections directly without decoding to `FLAT_BITPACK`.
- [ ] **2.3 Mechanical & Sanitizer Proof:** Add exhaustive differential tests (Java `LcaActiveSlab` vs C11 `GL_TILE_MODE_LIVE_DELTA_ROARING` across empty, sparse, dense, run-encoded, and boundary sections) under `gcc -fsanitize=address,undefined` and JUnit.

**Exit Criteria:** `0` decode/repack stalls on `DELTA_ROARING` hot reads, `100%` exact block-state parity vs Java, `ASan`/`UBSan` clean, and reduced native RSS/CPU on `night50` / `walk50`.

---

### Milestone 3 — Single-Region MSPT Breakthrough (Competing with Rust ECS)
**Objective:** Drive heavy single-region mob/player workloads (`night50`, `5,700` mobs, `pvp30`) sharply below the `50 ms` tick cliff while keeping `100%` vanilla farm parity (`ADR-008`, `ADR-035`, `ADR-041`).

- [ ] **3.1 Expand C11 Parallel Mob Engine (`ADR-041` Track 3):** Extend `gl_parallel_mob_step_range` over `GlSparseVoxelGrid` beyond simple wander/gravity to batched grounded `Entity.move` + AABB collision + fluid checks, plus batched item / XP-orb / projectile kinematics with serial `TickThread` delta commit.
- [ ] **3.2 Primitive `PoiManager` Spatial Index:** Replace stream/`Long2Object` villager POI radius scans (`~7.9%` of 5,700-mob Spark) with a per-region primitive spatial index fenced by `poiEpoch`, preserving exact vanilla villager claim/workstation/bed selection.
- [ ] **3.3 Read-Only Fan-Out for `EntityTracker` & Chunk Packet Encoding:** Extend `RegionReadOnlyFanOut` (`ADR-039`) to run `RegionEntityTrackerSlab` visibility/delta prep and chunk packet / Anti-Xray encoding across idle tick threads when a hotspot region crosses `enter-mspt`.
- [ ] **3.4 Soak & Promote `GoldLeafContextualRegionSplitPolicy` (`ADR-041` Track 1):** Verify empty-halo overloaded region breaking across multi-player movement & farm edge cases and promote once soak-clean.

**Exit Criteria:** Reproducible before/after `night50` + `adr041` + `5,700`-mob Spark/JFR + `P1..P4` 3-dimension technical farm parity proof showing zero farm regressions and substantial P50/P95 MSPT reduction.

---

### Milestone 4 — Tight-Heap & Hardware-Floor Optimization (`1–2 GiB` VPS & `Raspberry Pi 3B`)
**Objective:** Minimize non-JVM-floor native and heap memory overhead so GoldLeaf runs smoothly on 1–2 GiB containers, 4-core ex-office PCs, and ARM64 SBCs.

- [ ] **4.1 Tight-Heap NMT & Histogram Audit (`-Xmx1G`, `-Xmx1536M`, `-Xmx2G`):** Use `bench_goldleaf_suite.py --parts memory,rss_recheck` to quantify `VmRSS - NMT`, `GC.class_histogram`, and post-disconnect reclaim; trim residual per-chunk (`Heightmap`, `PoiSection`, empty `BlockEntity` maps) and per-entity (`Brain`, `GoalSelector`, `PathNavigation`, `SynchedEntityData`) allocations.
- [ ] **4.2 Allocator & CodeCache Envelope (`goldleaf-launch.py`):** Evaluate optional `jemalloc` / `mimalloc` preload and tuned glibc `MALLOC_ARENA_MAX` + `malloc_trim` cadence to close the glibc native RSS gap, plus proportional `-XX:ReservedCodeCacheSize` and Netty direct-arena scaling on `<= 2 GiB` hosts.
- [ ] **4.3 Soak & Promote `ConfinedMobEpochFolder` (`ADR-038`):** Verify `1x1` cramming / farm-safe confined-mob folding under technical-farm tests before widening adoption.

**Exit Criteria:** Verified `-Xmx1G` / `-Xmx1536M` stability under `10` players at `vd=16` (`DirectLcaVisualStreamer`) with tight `VmRSS - NMT` delta and clean post-disconnect RSS reclaim.

---

### Milestone 5 — Heterogeneous Hardware Breadth: ARM64 (`NEON` + Pi 3B), `AVX-512`, Unified iGPU, Vulkan Compute & NPU
**Objective:** Remove the `x86_64` + discrete-OpenCL limitation so GoldLeaf accelerates cleanly across ARM64 servers/SBCs, Zen 4/5/6 CPUs, Ryzen/Intel APUs, Apple Silicon / Vulkan Linux containers, and NPU-equipped hosts (`ADR-028`, `ADR-029`, `ADR-032`, `ADR-035`).

- [ ] **5.1 ARM64 (`linux-aarch64`) `NEON` Native Backend & Verification:**
  - Build `goldleaf_native_neon.c` (128-bit `arm_neon.h` equivalents for `goldleaf_native_avx2.c` hot kernels: `.lca` bitpack/unpack, Starlight stencil, tracker broad-phase, voxel collision/raycast, and worldgen noise/density SIMD loops).
  - Add runtime `getauxval(AT_HWCAP)` / `AT_HWCAP2` dispatch (`scalar` -> `NEON` -> optional `SVE`/`SVE2` + `I8MM`/`DOTPROD`) and wire `linux-aarch64` `.so` packaging in Gradle (`ADR-028`, `ADR-029`).
  - **Verification Strategy (Two-Tier — No Unverified Cross-Builds):**
    1. **Local Cross-Compile + QEMU Gate (Fast CI Loop):** Cross-compile with `aarch64-linux-gnu-gcc` (or `clang --target=aarch64-linux-gnu`) and execute `goldleaf_native_test` and `goldleaf_worldgen_vanilla_test` under `qemu-aarch64` (`-cpu max` and `-cpu cortex-a53`) to assert bit-exact parity against `x86_64` scalar/AVX2 reference outputs.
    2. **Real Hardware Verification on Raspberry Pi 3B (`BCM2837`, 4× Cortex-A53 ARMv8-A, NEON, 1 GiB RAM):** Run native compilation/execution of C11 unit + parity + microbenchmark harnesses directly on the Pi 3B (64-bit `aarch64` OS), plus JDK 25 FFM load verification (`NativeAcceleratorBridge` -> `linux-aarch64` NEON active) and a real 1 GiB hardware-floor smoke/RSS measurement (`-Xmx512M`..`768M`).
- [ ] **5.2 `AVX-512` Backend (`VPOPCNTDQ` / `VNNI` / `VBMI2`):** Add `goldleaf_native_avx512.c` behind runtime `CPUID` + `XGETBV` gating for Zen 4/5/6 and modern Xeon hosts (verified via Intel SDE or `qemu-x86_64 -cpu max` when host CPU lacks AVX-512).
- [ ] **5.3 Worldgen Amdahl Wall (`ADR-032` Pre-DMA Metadata Chaining & Native Features):** Compute exact heightmaps and static `PathType` masks in VRAM before DMA to shrink `hostApply` (`0.447 ms`), and move deterministic `TERRAIN_CARVERS` / `Beardifier` / bounded feature sub-passes into native C11/SIMD.
- [ ] **5.4 Unified-Memory iGPU Zero-Copy (`ADR-029` §3):** Wire `CL_MEM_ALLOC_HOST_PTR` + `clEnqueueMapBuffer` detection (`CL_DEVICE_HOST_UNIFIED_MEMORY`) with low `igpu-min-wave-size` (`1..2` chunks) so Ryzen APUs and Intel Arc/Iris Xe eliminate PCIe staging copies.
- [ ] **5.5 Vulkan Compute (`SPIR-V`) Backend for `:bytecode-api` (`ADR-029` §3):** Emit SPIR-V compute shaders from `ConceptModule` IR (`glslc` + `vulkaninfo` available on dev host) to eliminate OpenCL 1.2 deprecation/portability constraints across Linux, Windows, and macOS (MoltenVK).
- [ ] **5.6 Targeted `INT8` NPU / `VNNI` Dispatch (`ADR-035` §2.4):** Route strictly dense `INT8` workloads fitting the 4096B `EntityComputeSlab` ABI — starting with batched `K4` `INT8` MLP path-steering (`AVX-512 VNNI` / `ARMv8.2-A SDOT` / `AMD XDNA XRT` / `Intel NPU` / `CoreML`) — never branchy terrain/redstone loops.

**Exit Criteria:** Bit-exact differential parity tests passing on `x86_64` AVX2, `aarch64` NEON (QEMU + Raspberry Pi 3B hardware), and Vulkan Compute (RTX 3090), plus measured throughput gains on worldgen and entity `K4` workloads.

---

### Milestone 6 — Network Fan-Out Deduplication & Published Multi-Node Player-Cap Proof
**Objective:** Prove GoldLeaf's decisive architectural advantage over single-node Rust servers: `250–1,000+` concurrent survival players with full Paper/Folia plugins across multiple machines with zero loading screens.

- [ ] **6.1 Zero-Copy Wire-Slice Caching & Native `libdeflate` Compression (`ADR-031` Stages C/D):** Cache compressed/encoded chunk packets off-tick and pair with `QuicksilverChunkFanOutStore` viewer-refcounted deduplication (`quicksilver-ADR-001`) so `N` players in a shared hub encode and compress each chunk once.
- [ ] **6.2 Unwired Steady-State GPU Kernels (`ADR-027`):** Complete GPU Anti-Xray (`obfuscate_sections_batch`), `bake_static_pathtype_batch`, and crowded-hub GPU tracker broad-phase where profiling proves net win over C11 SIMD.
- [ ] **6.3 Barbell Scorecard Publication:** Run and publish reproducible live scorecards for:
  - **Floor:** 4–8 core surplus workstation (and Raspberry Pi 3B 1 GiB ARM64 smoke envelope).
  - **Ceiling:** `3–4` node `GoldLeaf + Quicksilver` cluster scaling `250–1,000+` bots across seamless region borders + shared crowd-offload hotspot (`ADR-036`), paired with a transparent Vanilla Parity Matrix vs. Rust rewrites.

**Exit Criteria:** Reproducible devstack scripts and committed benchmark summaries covering both Barbell endpoints with full vanilla parity verification.

---

## Hard Guardrails (Non-Negotiable Across All Milestones)

1. **Vanilla & Technical Farm Parity (`ADR-008`, `ADR-014`):** Zero gameplay-breaking defaults added on top of Paper/Folia. Every entity/region/chunk optimization must pass the 3-dimension technical farm A/B suite before default promotion.
2. **Thread & Resource Safety (`S-001`..`S-007`, `F-001`..`F-003`):** Zero synchronous chunk/disk/DB I/O on tick/region threads; zero leaked off-heap arenas, chunk tickets, or file descriptors on error paths; zero silent exception swallowing.
3. **Architecture Proposal Gate (`Rule D-005`):** Before any multi-class production edit, cross-module change, or signature/bound change, run design critique and obtain explicit approval on a 4-part proposal before editing production code.
4. **Honest Telemetry:** Always verify JAR/native `.so` timestamps are newer than source edits before running benchmarks, and publish both wins and remaining gaps.
