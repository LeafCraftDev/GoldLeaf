# goldleaf-ADR-027 — Unified Steady-State GPU/CPU Workload Arbiter and Non-Worldgen Offload Routing

**Status:** Accepted (Implemented — Arbiter, Pacer Lending, Disjoint Explosions, Autosave Mode A & `24.40x` GPU Tracker Broad-Phase Promoted; Fused Fire-and-Forget `GpuChunkWirePipeline` `8.62x-11.40x` vs AVX2+Wire Opt-In, Superseding Standalone Sync Anti-Xray/PathType Kernels)
**Date:** 2026-11-28

## Context

GoldLeaf's native OpenCL pipeline (`goldleaf-ADR-004`, `goldleaf-ADR-017`, `goldleaf-ADR-026`) concentrates GPU execution on one-time chunk generation (`BIOMES`, `TERRAIN`, `SURFACE`, `CARVERS`, `FEATURES`, initial `GpuLightEngine`, and Mode A `pack_sections_u8`). Once a survival world is pre-generated or players settle into bases, technical farms, and hubs with minimal exploration, the GPU sits nearly idle while CPU threads continue to shoulder recurring steady-state spikes:

1. **Periodic `.lca` autosave re-encoding:** Active builders and farms dirty dozens to hundreds of sections between save intervals; CPU workers currently re-encode `4,096`-voxel sections into Mode A `BLOCK_MODE_DELTA_ROARING` frames (`LcaDirectSectionSerializer`) even though `STAGE_PACK_SECTIONS_U8` already performs `CURVE_H3`/`CURVE_YZX` selection and Delta-Roaring packing in VRAM.
2. **Steady-state chunk-send & Anti-Xray bursts:** Logins, warps, portals, respawns, and dimension transfers resend existing chunks continuously without generating new terrain. `LcaAntiXrayFastPath` currently executes scalar 6-neighbor occlusion loops on CPU workers behind `DefaultOffTickChunkPacketController` (`goldleaf-ADR-009`).
3. **Bulk dynamic re-lighting & mass explosions:** WorldEdit edits, flying-machine quarries opening sky columns, mass redstone lamp grids, and TNT dupers/world-eaters trigger large lighting cascades and multi-explosion ticks even when zero new chunks are generated. `GpuLightEngine` (`compute_chunk_light_batch`) is wired only to initial worldgen, and `MassExplosionRaycastKernel` is registered on `GoldLeafComputeServiceImpl` (`ComputeService`) but not yet hooked into live `ServerExplosion` execution.
4. **Static boot-time CPU & VRAM partitioning:** `TickThreadAutoTuner` (`goldleaf-ADR-003`) and `WorldgenWorkerPacer` statically divide cores at startup, `GoldLeafPredictPacer` paces `CHUNK_GEN_DISPATCH`, `OFF_TICK_LCA_IO`, `PACKET_FLUSH`, and `SHARD_MIGRATION` independently, and `IrOpenClTerrainAccelerator` reserves VRAM separately from `GoldLeafComputeServiceImpl`'s `256 MiB` quota. When exploration is quiet, idle worldgen GPU queues, VRAM, and CPU worker headroom are not reclaimed for steady-state server throughput.

At the same time, PCIe GPU dispatch and DMA readback incur an irreducible `~50–250 µs` latency floor on discrete GPUs (reduced on unified-memory iGPUs per `goldleaf-ADR-029`), and Folia enforces strict region-thread ownership (`F-001`..`F-003`), zero tick-thread blocking (`S-005`), and exact vanilla simulation parity (`goldleaf-ADR-008`, `goldleaf-ADR-013`). Unbatched single-block/single-entity operations and stateful game ticks therefore regress on GPU and must remain on Tier 0 Java or Tier 1 native C11/SIMD (`goldleaf-ADR-028`, `goldleaf-ADR-029`).

## Decision

GoldLeaf introduces a **Unified Steady-State GPU/CPU Workload Arbiter** (`GoldLeafWorkloadArbiter`) that dynamically rebalances idle worldgen GPU, VRAM, and CPU headroom into vanilla-exact steady-state workloads while enforcing strict batch-size thresholds and priority preemption when exploration resumes.

### 1. Unified GPU Priority Lanes & Shared VRAM Arbitration

`GoldLeafWorkloadArbiter` **shall** coordinate `IrOpenClTerrainAccelerator`, `GpuLightEngine`, `GoldLeafComputeServiceImpl`, and steady-state wave coalescers across four explicit priority lanes:

| Lane | Priority | Target Workloads | Preemption / Contention Behavior |
|---|---|---|---|
| `P0_CRITICAL_BURST` | Highest | Coalesced same-tick disjoint mass explosions (`>= N_exp`), bulk dynamic sky-relight cascades (`>= N_chunks`) | Admission-preempts queued `P2`/`P3` work immediately; bounded per-dispatch deadline with automatic Tier 1/Tier 0 CPU fallback (`S-004`). |
| `P1_WORLDGEN` | High | Active exploration and pre-generation waves (`BIOMES`, `TERRAIN`, `SURFACE`, `CARVERS`, initial `LIGHT`, `pack_sections_u8`) | Marks GPU generation lane active; triggers `P3` cadence step-down and throttles `P2` waves to preserve chunk-gen latency. |
| `P2_STEADY_STATE_IO_NET` | Medium | Batched `.lca` Mode A autosave section packing, batched off-tick Anti-Xray Mode 1/2 chunk sends, `sectionEpoch` static `PathType` section pre-baking | Claims idle GPU throughput when `P1_WORLDGEN` is quiescent (`>= quietWindowMs`, default `250 ms`) in bounded micro-batches (`<= p2MaxDispatchMs`, default `2 ms`); spills to Tier 1/Tier 0 CPU when GPU queue depth exceeds cap. |
| `P3_PACED_ECOSYSTEM` | Low (Best-Effort) | `1..20 Hz` `ComputeService.PacedSession` consumers (`LeafMap` tile shading/dithering, `LeafSleuth` lag attribution/heatmaps, crowded-hub tracker broad-phase) | Reuses `PacedSession` latest-frame-wins mailbox, caps individual kernel dispatches (`<= 2 ms`), and steps down Hz whenever `P0`/`P1` active utilization consumes per-tick GPU budget. |

All GPU steady-state dispatches **shall** enforce:
- **Admission-level preemption & bounded micro-batches:** OpenCL 1.2 command queues (`goldleaf_opencl.c`, governed by its 3-level mutex hierarchy `g_compile_mutex` → `slot_mutex`/`compute_mutex` → `kernel_arg_mutex`) do not support mid-kernel hardware preemption. Preemption is therefore enforced at Java-side queue admission, and `P2`/`P3` dispatches **shall** slice work into bounded micro-batches (`<= p2MaxDispatchMs`, default `2 ms` GPU time) so `P0_CRITICAL_BURST` and `P1_WORLDGEN` never wait behind a monolithic low-priority kernel.
- **Canonical three-tier routing & fallback precedence (`goldleaf-ADR-028`, `goldleaf-ADR-029`):**
  1. If `OpenClFailureCircuitBreaker` is open or no GPU device is available, all GPU lanes fail open directly to Tier 1 native C11/SIMD (`goldleaf-ADR-028` / `goldleaf-ADR-029`) → Tier 0 Java with a single `WARNING` and zero silent data loss (`S-004`).
  2. When `P1_WORLDGEN` is active and `P2` steady-state GPU queues exceed cap or miss their coalescer deadline, `P2` work spills immediately to Tier 1/Tier 0 CPU rather than stalling on GPU queue drain.
  3. When a unified-memory iGPU is detected (`goldleaf-ADR-029`), PCIe-driven batch thresholds (`autosave-lca-pack-min-sections`, `anti-xray-min-sections`, `dynamic-light-min-chunks`, `worldgen.gpu-min-wave-size`) scale down to configured unified-memory thresholds.
- **Zero-`FP64` production kernel invariant** (`goldleaf-ADR-017`, `-cl-std=CL1.2`).
- **Shared global VRAM budget accounting** across worldgen and `ComputeService`, with idempotent `cl_mem`/`cl_event` release on every normal and error path (`S-002`).

### 2. Elastic Idle-Worldgen CPU Rebalancing (Floor & Ceiling Benefit)

To improve steady-state server responsiveness on **both** GPU workstations and CPU-only VPS hosts (`goldleaf-ADR-001` barbell model):

1. **Cross-Lane `GoldLeafPredictPacer` Headroom Sharing:** When `WorkLane.CHUNK_GEN_DISPATCH` reports zero queued/dispatched work over the configured quiet window, `GoldLeafPredictPacer` **shall** lend unused background nanosecond budget into `OFF_TICK_LCA_IO` and `PACKET_FLUSH` up to a hard lending cap (`pacer-max-lend-pct`, default `50%`). Reclamation **shall** be immediate with zero debt carryover when chunk generation resumes, and AIMD `breached` MSPT feedback **shall** be attributed to the *borrowing* lane rather than permanently shrinking `CHUNK_GEN_DISPATCH`'s ceiling.
2. **Bounded Idle Worker Lending:** Steady-state off-tick work (`.lca` async save encoding, off-tick Anti-Xray chunk prep, `ComputeService` CPU fallback) **shall** share bounded background worker capacity with idle Moonrise generation workers sized by `WorldgenWorkerPacer` rather than spawning redundant competing worker pools, while strictly preserving `TickThreadAutoTuner` region tick-thread isolation (`goldleaf-ADR-003`).
3. **Benchmark-Gated Tick-Thread Resizing:** Dynamic runtime changes to Folia's active tick-thread count (`TickRegionScheduler#setThreads`) **shall** remain disabled by default unless differential `bench_paper_vs_folia.py` benchmarks prove net p99 MSPT gains without CPU cache-affinity thrashing.

### 3. Batch-Threshold-Gated Steady-State Offload Catalog (Vanilla-Exact)

Every steady-state offload **shall** enforce a configurable minimum batch threshold so sub-threshold operations execute directly on Tier 1 native C11/SIMD (`goldleaf-ADR-028`) or Tier 0 Java without paying PCIe overhead:

| Workload | Minimum GPU Batch Gate (Default) | Snapshot & Threading Contract (`F-001..F-003`, `S-005`) | Kernel Source | Sub-Threshold Path |
|---|---|---|---|---|
| **1. Batched `.lca` Mode A Autosave Packing** | `>= 16` dirty sections per save/cooldown flush | Immutable section voxel/palette snapshot captured at `sectionEpoch`; off-tick async writeback (`LcaDirectSectionSerializer`, `ColdChunkSavePolicy`). | Reuse existing `STAGE_PACK_SECTIONS_U8` (`CURVE_H3`/`CURVE_YZX` + `BLOCK_MODE_DELTA_ROARING`). | Tier 1 C11/SIMD Mode A encoder (`goldleaf-ADR-028`) or Java `LcaModeABlockSection`. |
| **2. Batched Off-Tick Anti-Xray (Mode 1 & 2)** | `>= 16` non-uniform, non-bypassed sections (`1–2 ms` coalescer deadline) | `sectionEpoch`-guarded immutable section snapshot **plus a 6-neighbor border-face opacity halo** (or conservative exposed-boundary fallback for uncaptured neighbor faces) behind `DefaultOffTickChunkPacketController` (`goldleaf-ADR-009`); stale epoch falls back synchronously. | New zero-FP64 3D 6-neighbor occlusion + deterministic hash kernel (`obfuscate_sections_batch`). | Tier 1 C11/SIMD or Java `LcaAntiXrayFastPath`; block-break ore reveals stay synchronous on CPU. |
| **3. Bulk Dynamic Re-Lighting Waves** | `>= 4` dirty chunks or full-column sky invalidation wave | Immutable block-opacity/emission snapshot **plus neighbor-chunk border light nibbles** captured after block edits settle; off-tick full-chunk recomputation returning packed Starlight `byte[2048]` nibble arrays (correctly handling light decrease/removal), followed by CPU Starlight `checkChunkEdges` stitching. | Reuse existing `GpuLightEngine` (`compute_chunk_light_batch`) extended with border-nibble import. | CPU Starlight (single-block/small edits and all cross-chunk edge stitching). |
| **4. Coalesced Mass Explosion Raycasts** | `>= 4` same-tick **spatially disjoint** explosions within a bounded region grid | Conservative blast-AABB disjointness guard: only explosions whose conservative bounding boxes do not intersect are coalesced against a single resistance snapshot (overlapping same-tick TNT dupers/world-eaters/cannons stay sequential or split into disjoint waves); owning region thread applies destroyed-voxel bitsets and fires `EntityExplodeEvent`/`BlockExplodeEvent` in exact vanilla order. | Wire existing `MassExplosionRaycastKernel` (`1,352` rays/explosion) into `ServerExplosion`. | Bit-exact CPU/Tier 1 `MassExplosionRaycastKernel#executeCpu` or stock `ServerExplosion`. |
| **5. Static `PathType` Section Pre-Baking** | `>= 8` dirtied sections on `sectionEpoch` bump | Off-tick read-only snapshot keyed by `(sectionKey, sectionEpoch)` feeding `goldleaf-ADR-008` / `ADR-131` `ChunkEpochPathTypeCache`; dynamic doors/fluids/entities remain on CPU. | New static `byte[4096]` `PathType` nibble kernel (`bake_static_pathtype_batch`). | Tier 1 C11/SIMD or lazy CPU `WalkNodeEvaluator`. |
| **6. Crowded-Hub Entity-Tracker Broad-Phase** | `>= 10,000` entity × player pairs per region/hub | Immutable `float4` position/range snapshot dispatched off-tick; owning region thread applies only enter/leave visibility deltas (`goldleaf-ADR-009`). | New `ComputeService` built-in broad-phase pair-bitset kernel. | Tier 1 C11/SIMD SoA sweep (`100..10k` pairs) or CPU `EntityTrackerScaling`. |
| **7. Ecosystem `ComputeService` Consumers** | Per-session `1..20 Hz` `PacedSession` | Read-only chunk/telemetry snapshots; zero live `Level` or `Entity` references off-tick (`S-005`). | `LeafMap` tile shading/dithering and `LeafSleuth` causal attribution/heatmaps via `ComputeService`. | Mandatory per-kernel CPU fallback (`ComputeService.CpuKernelExecutor`). |

### 4. Explicit Non-Goals (Permanent Vanilla-Fidelity & Latency Guardrails)

GoldLeaf **shall not** offload the following workloads to GPU:
- Per-tick redstone wire/component propagation, hoppers, pistons, fluid ticks, stateful mob `Brain<E>` / `GoalSelector` side effects, or sequential entity physics/cramming-boundary damage (tight sequential causal chains, branchy state, strict RNG order, and region-thread confinement per `goldleaf-ADR-008`, `goldleaf-ADR-013`). *Amendment (`goldleaf-ADR-035`):* stateless, exact algebraic entity pre-filtering and broad-phase push repulsion (`K1+K2+K3a`) over a persistent write-through 4096B DMA `EntityComputeSlab` with non-blocking same-tick overlap and cramming/vehicle fallbacks are explicitly admitted opt-in under `goldleaf-ADR-035`.
- Single-block edits, single-torch light updates, single-creeper explosions, or tiny per-entity Netty packet compression (PCIe round-trip exceeds total CPU execution time; CPU shared-buffer broadcast `SharedBroadcastPacketEncoder` and native `io_uring` remain canonical).

### 5. Configuration Surface (`config/goldleaf.yml`) & Mandatory Verification Gates

All new knobs under `compute.arbiter.*` **shall** validate bounds fail-closed at startup (`S-004`):
- `compute.arbiter.enabled` (default `true` when `compute.enabled` is `true`), `worldgen-quiet-window-ms` (`>= 50`, default `250`), `steady-state-max-vram-share-pct` (`[10, 90]`, default `60`), `p2-max-dispatch-ms` (`[1, 10]`, default `2`), `pacer-max-lend-pct` (`[0, 80]`, default `50`).
- Per-workload enable flags and minimum batch thresholds (`autosave-lca-pack-min-sections`, `anti-xray-min-sections`, `dynamic-light-min-chunks`, `mass-explosion-min-batch`, `tracker-broadphase-min-pairs`), each validated `>= 1`, with optional unified-memory iGPU threshold overrides (`goldleaf-ADR-029`).

No steady-state GPU offload shall be enabled by default until it passes:
1. **Bit-Exact / Vanilla-Parity Differential Gate:** Identical `.lca` round-trip bytes (`goldleaf-ADR-005`), zero Anti-Xray ore-exposure leaks (`goldleaf-ADR-009`), exact Starlight light levels, and bit-exact explosion raycast bitsets vs. CPU reference.
2. **Preemption & Contention Gate:** Simultaneous `P1_WORLDGEN` + `P2`/`P3` stress test verifying `P3` cadence step-down, bounded `P1` latency regression (`<= 5%`), zero deadlocks, and zero `cl_mem`/VRAM quota leaks (`S-002`).
3. **Circuit-Breaker Fail-Open Gate:** Simulated OpenCL error mid-wave verifying clean `WARNING` log and uninterrupted Tier 1/Tier 0 CPU completion (`S-004`).
4. **Differential Steady-State Benchmark (`Gate 10`):** Same-machine, same-seed non-exploration stress suites (autosave burst, 100-player login/teleport Anti-Xray storm, flying-machine sky-relight, TNT quarry) proving measurable p95/p99 MSPT or CPU-utilization reduction.

### 6. Rollout & Cross-ADR Dependency Order

Across the three-tier execution roadmap (`goldleaf-ADR-027`, `goldleaf-ADR-028`, `goldleaf-ADR-029`), delivery **shall** follow this dependency order so each milestone ships independently behind verification gates:
1. **Tier 1 FFM boundary & P1 codecs (`goldleaf-ADR-028`):** ABI/ISA dispatch, bounded off-heap slabs, ASan/UBSan CI, and P1 `.lca` / Anti-Xray micro-kernels.
2. **Arbiter wiring for already-built GPU kernels (`goldleaf-ADR-027`):** `GoldLeafWorkloadArbiter` lane admission, `GoldLeafPredictPacer` lending, and wiring existing `STAGE_PACK_SECTIONS_U8`, `GpuLightEngine`, and disjoint `MassExplosionRaycastKernel` paths.
3. **Precompiled Vanilla native CPU worldgen (`goldleaf-ADR-029`):** `CpuSimdCBackendEmitter` for Vanilla Overworld/Nether/End + hybrid sparse-exploration dispatch.
4. **Post-`v0.1` extensions:** New steady-state GPU kernels (`obfuscate_sections_batch`, `bake_static_pathtype_batch`, crowded-hub broad-phase), opt-in datapack AOT compilation, unified-memory iGPU zero-copy path, and secondary backends.

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Keep GPU exclusively assigned to worldgen** | Leaves discrete workstation/server GPUs idle (`~0%` utilization) after pre-generation or during settled SMP gameplay while autosaves, Anti-Xray storms, bulk relighting, and mass explosions still spike CPU. |
| **Offload mob AI, redstone, or entity physics onto GPU** | Violates Folia region ownership (`F-001`..`F-003`), breaks exact vanilla tick/RNG ordering (`goldleaf-ADR-008`, `goldleaf-ADR-013`), and loses to PCIe latency on branchy per-entity graphs. |
| **Route every section/explosion unconditionally to GPU without batch thresholds** | Adds `50–250 µs` PCIe round-trip latency to single-block edits and lone creepers, regressing quiet-server responsiveness; pairing with Tier 1 native C11/SIMD (`goldleaf-ADR-028`) cleanly covers sub-threshold work. |
| **Spin up independent dedicated thread pools for each steady-state subsystem** | Oversubscribes 4–8 core floor machines (`goldleaf-ADR-003`) and fights Folia tick threads during exploration bursts; sharing idle generation headroom via `GoldLeafPredictPacer` and bounded worker lending scales cleanly across the full hardware barbell. |

## Consequences

- **Positive:**
  - Turns an already-present GPU from a one-time pre-generation accelerator into a continuous steady-state server co-processor across autosaves, login/teleport storms, bulk edits, quarries, and crowded hubs.
  - Reuses three already-implemented GoldLeaf GPU engines (`STAGE_PACK_SECTIONS_U8`, `GpuLightEngine`, `MassExplosionRaycastKernel`) and `GoldLeafComputeServiceImpl`'s existing `PacedSession` + circuit-breaker machinery.
  - Elastic `GoldLeafPredictPacer` / worker lending delivers steady-state gains on CPU-only servers as well.
- **Negative / Trade-offs:**
  - Adds cross-subsystem coordination between worldgen, storage, networking, and `ComputeService`, requiring strict contention tests so steady-state waves never starve live exploration.
  - Requires maintaining bit-exact parity across GPU, Tier 1 native C11 (`goldleaf-ADR-028`), and Tier 0 Java paths for each offloaded kernel.

## Implementation & Empirical Verification Status (2026-11-28)

- **Implemented & Verified (`GoldLeafTestSuite`, 0 failures):**
  - `GoldLeafWorkloadArbiter` (lock-free `AtomicLong`/`AtomicInteger` CAS across `P0_CRITICAL_BURST`..`P3_PACED_ECOSYSTEM`, `worldgen-quiet-window-ms` gating, shared VRAM accounting, idempotent `Lease#close()`, `P3` step-down, circuit-breaker fail-open).
  - `GoldLeafPredictPacer` idle `CHUNK_GEN_DISPATCH` headroom lending into `OFF_TICK_LCA_IO` and `PACKET_FLUSH` with immediate zero-debt reclaim and borrowing-lane-only AIMD breach attribution.
  - `DisjointMassExplosionCoordinator` + live region-tick wiring (`GoldLeafExplosionTickBatcher`, `ServerLevel`, `ServerExplosion#explodeWithPrecomputedPositions`), guarded by `compute.arbiter.mass-explosion-enabled` (default `false`) and Folia chunk-ownership checks (`F-001`).
  - `LcaSectionPackKernel` (`goldleaf:lca_mode_a_pack_sections`, zero-FP64 OpenCL 1.2 256-thread-per-section `.lca` Delta-Roaring packer) + `AutosaveLcaPackCoordinator` (`P2_STEADY_STATE_IO_NET`, 64-section micro-batches, single-lease pre-admitted dispatch via `GoldLeafComputeServiceImpl#dispatchPreAdmittedSync`, CPU fallback, runtime GPU-capability gate `isGpuPackingActive()`) + live `LcaDirectSectionSerializer#tryBuildDirectFreshLcaEnvelope` and `GoldLeafSectionLifecycleManager` cross-chunk background compaction coalescing (including dirty `GoldLeafOffHeapBlockSectionBacking`, `GoldLeafDirectBlockSectionBacking`, `GoldLeafFlatBlockSectionBacking`, `HOT_MUTABLE`, and generated-chunk sections, **enabled by default on GPU-capable hosts** via `compute.arbiter.autosave-lca-pack-enabled: true` with zero-overhead no-op on CPU-only hosts), verified by `AutosaveLcaPackTest`.
  - `GoldLeafComputeServiceImpl` and `WorldgenWaveCoalescer` arbiter integration, plus fail-closed `compute.arbiter.*` config validation in `GoldLeafConfig`.
- **Empirical `Gate 10` Microbenchmark (`NativeAccelSteadyStateBenchmarkTest`, RTX 3090, JDK 25):**
  - Disjoint mass explosion wave `×4`: `0.785 ms` CPU vs `0.757 ms` GPU (`1.04×`, PCIe break-even).
  - Disjoint mass explosion wave `×16`: `1.827 ms` CPU vs `0.555 ms` GPU (**`3.29×`**).
  - Disjoint mass explosion wave `×64`: `7.392 ms` CPU vs `2.454 ms` GPU (**`3.01×`**).
  - Autosave `.lca` Mode A pack `×16` sections: `0.588 ms` CPU vs `0.246 ms` GPU (**`2.39×`**).
  - Autosave `.lca` Mode A pack `×32` sections: `1.226 ms` CPU vs `0.244 ms` GPU (**`5.02×`**).
  - Autosave `.lca` Mode A pack `×64` sections: `2.319 ms` CPU vs `0.289 ms` GPU (**`8.03×`**).
- **Live 12-Bot SMP Differential Benchmark (`scripts/bench_goldleaf_smp_autosave_ab.py`, `folia-bundler-26.3.local-SNAPSHOT.jar` SHA-256 `7192c49afad1`, 12 autonomous Mineflayer bots with `explorer,house,mineshaft,caving` + active patrol/dirtying + 5 `save-all flush` waves, RTX 3090, JDK 25, `0` errors):**
  - **MSPT P50:** `39.525 ms` (CPU) vs **`35.970 ms`** (GPU) (**`-3.555 ms` / `-9.0%`**).
  - **MSPT P95 / Max:** `54.870 ms` (CPU) vs **`49.730 ms`** (GPU) (**`-5.140 ms` / `-9.4%`**, brought under the `50 ms` tick budget).
  - **MSPT Mean:** `39.106 ms` (CPU) vs **`36.904 ms`** (GPU) (**`-2.202 ms` / `-5.6%`**); **TPS Avg / Min:** `19.424` / `15.97` (CPU) vs **`19.598` / `16.41`** (GPU).
  - **Process CPU Time:** `640.61 s` (CPU) vs **`621.54 s`** (GPU) (**`-19.07 s` / `-3.0%`**); **`save-all flush` P50:** `48.835 ms` vs `48.801 ms` (parity).
  - **Compaction Telemetry (GPU run):** `51,708` sections packed on GPU across `1,656` micro-batches (~`31.2` sections/batch, **`97.8%` GPU hit rate**; `1,183` sections = `2.2%` cleanly spilled to CPU during active worldgen preemption with zero worldgen regression: `234.27` vs `216.47 chunks/s`).
- **Remaining / Deferred Post-`v0.1`:**
  - Live wiring of `dynamic-light-enabled` (Starlight dirty waves) and `emitPathType` -> `ChunkEpochPathTypeCache` on `GpuChunkWirePipeline` (`goldleaf:obfuscate_pack_wire_batch`, `8.62x-11.40x` vs C11 AVX2+wire / `25.59x-26.68x` vs Java, opt-in `network.gpu-chunk-wire-pipeline-enabled: false`) remain gated on live SMP differential soak; standalone synchronous `int[4096]` round-trip `obfuscate_sections_batch` (`0.55x-0.79x`) and `bake_static_pathtype_batch` (`1.08x-1.96x`) are superseded by `GpuChunkWirePipeline`.

## References

- Existing GoldLeaf GPU, compute, network, storage, and pacing infrastructure:
  - `GoldLeaf/folia-api/src/main/java/io/papermc/paper/compute/ComputeService.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/GoldLeafComputeServiceImpl.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/MassExplosionRaycastKernel.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/IrOpenClTerrainAccelerator.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/GpuLightEngine.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/GoldLeafOpenClBridge.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/WorldgenWorkerPacer.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/LcaAntiXrayFastPath.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/DefaultOffTickChunkPacketController.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/EntityTrackerScaling.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/LcaDirectSectionSerializer.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/scheduler/GoldLeafPredictPacer.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/threading/TickThreadAutoTuner.java`
- Related ADRs:
  - `goldleaf-ADR-001`, `goldleaf-ADR-003`, `goldleaf-ADR-004`, `goldleaf-ADR-005`, `goldleaf-ADR-008`, `goldleaf-ADR-009`, `goldleaf-ADR-013`, `goldleaf-ADR-017`, `goldleaf-ADR-026`, `goldleaf-ADR-028`, `goldleaf-ADR-029`
  - `docs/adr/ADR-131-three-regime-mob-ai-encoding-and-technical-farm-parity-proofs.md`
