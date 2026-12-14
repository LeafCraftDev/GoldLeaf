# goldleaf-ADR-032 — VRAM-Before-DMA Tiered Section Residency and Multi-Consumer Compute Chaining

**Status:** Partially Implemented (Stage 1 `hostApply` Heightmaps & Stage 2 Light Edge-Check Done; Worldgen Pre-DMA `PathType` Intentionally Skipped for `~16x` PCIe Inflation; Egress `PathType` + Wire + Anti-Xray Superseded by Fused Fire-and-Forget `GpuChunkWirePipeline`)
**Date:** 2026-11-28
**Applies To:** GoldLeaf `:folia-server` (`dev.leafcraft.goldleaf.compute`, `dev.leafcraft.goldleaf.worldgen`, `dev.leafcraft.goldleaf.storage`, `dev.leafcraft.goldleaf.network`, `dev.leafcraft.goldleaf.config`, `ca.spottedleaf.moonrise.patches.starlight.light`, `native/goldleaf_opencl.c`) + `:anvil-api` (`.lca` `LCA-ICD-3.0` / Mode A)
**Related ADRs:** [`goldleaf-ADR-005`](goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md), [`goldleaf-ADR-017`](goldleaf-ADR-017-typed-ast-ir-opencl-worldgen-pipeline-and-throughput-envelope.md), [`goldleaf-ADR-020`](goldleaf-ADR-020-velocity-and-direction-aware-player-chunk-prioritization.md), [`goldleaf-ADR-026`](goldleaf-ADR-026-worldgen-gpu-pipelining-priming-and-inline-continuation.md), [`goldleaf-ADR-027`](goldleaf-ADR-027-steady-state-gpu-cpu-workload-arbiter-and-non-worldgen-offload.md), [`goldleaf-ADR-029`](goldleaf-ADR-029-ir-generated-native-cpu-worldgen-and-heterogeneous-accelerator-roadmap.md), [`goldleaf-ADR-030`](goldleaf-ADR-030-true-zero-copy-gpu-dma-and-disk-to-active-memory-activation.md), [`goldleaf-ADR-031`](goldleaf-ADR-031-bidirectional-cpu-gpu-section-codec-and-unified-ram-disk-sinks.md)
**Safety / Threading Invariants:** `S-001`, `S-002`, `S-004`, `S-005`, `F-001`..`F-003`

---

## Context

`goldleaf-ADR-030` eliminated host heap staging copies by DMAing compacted `.lca` Mode A section streams directly from OpenCL VRAM into pinned `GoldLeafActivePinnedArena.ActiveSlab` buffers (`0.054 ms/chunk` PCIe DMA on RTX 3090), and [`goldleaf-ADR-031`](goldleaf-ADR-031-bidirectional-cpu-gpu-section-codec-and-unified-ram-disk-sinks.md) defines the bidirectional CPU/GPU `.lca` Mode A section codec (shared `ActiveSlab` RAM/Disk sinks + deferred off-tick wire unpacking).

Even with `goldleaf-ADR-030` and `goldleaf-ADR-031`, GoldLeaf still treats the GPU as a **DMA-eager co-processor**: every GPU stage finishes and immediately transfers its output back to host RAM so CPU stages can consume it. Live RTX 3090 telemetry on Minecraft `26.3` exposes four structural bottlenecks that DMA-eager execution leaves on the table:

1. **Worldgen Post-DMA CPU Overhead Exceeds GPU Compute + DMA:**
   - In live `goldleaf-gpu` Chunky 10k profiles (`WorldgenStageProfiler`), the entire 8-stage VRAM pipeline (`TERRAIN_FILL` -> `AQUIFER` -> `SURFACE_RULES` -> `CARVER_MASK` -> `CARVER_APPLY` -> `PACK_SECTIONS_U8`) plus compacted PCIe DMA takes **`0.312 ms/chunk`** (`0.258 ms` GPU + `0.054 ms` DMA), while host-side `hostApply` alone costs **`0.447 ms/chunk`** and CPU `FEATURES` (`FEAT_UG_ORES` `1.839 ms/chunk`, `FEAT_LOCAL_MOD` `1.233 ms/chunk`) + post-`FEATURES` `LIGHT` (`0.961 ms/chunk`) dominate end-to-end wall time.
   - Deterministic, neighbor-independent single-chunk metadata (exact heightmap / motion-blocking bitmasks and static `PathType` navigation masks) currently waits until after DMA to run on CPU, causing redundant section scanning on `hostApply`. (`FEAT_UG_ORES` executes in `GenerationStep.Decoration.UNDERGROUND_ORES` over `3×3` `WorldGenRegion` after `LAKES`/`LOCAL_MODIFICATIONS`/`STRUCTURES` and therefore remains in the `FEATURES` stage to preserve 100% vanilla parity, `S-001`.)
2. **Moving-Frontier Reload Misses CPU `lightEdgeSkip` (`98.1%–98.8%` Miss Rate):**
   - In stationary `forceload` reload (`scripts/bench_goldleaf_empty_to_full.py`), `StarLightInterface#goldleaf$canSkipReloadEdgeCheck` skipped `92.6%` of edge checks because all 8 neighbors were already loaded at `ChunkStatus.FULL`.
   - During the live 8-bot elytra reload flight (`scripts/bench_goldleaf_bot_chunks.py`), the moving leading edge (`cz + 10`) always has unloaded neighbors ahead (`cz + 11`), collapsing `lightEdgeSkip` to **`1.2%–1.9%`** (`lightEdgeSkip=201` vs. `lightEdgeExec=17,168` on `goldleaf-gpu`) and burning **`14.6–20.0 s`** of CPU Starlight time on reloaded chunks. This is an immediate P1 bottleneck that should be attacked CPU-first (partial-neighbor loaded-skirt verification) before escalating to a GPU kernel if needed.
3. **Duplicate Pack / Fan-Out Round-Trips Across Storage and Network:**
   - When `LcaModeAPackKernel` (`goldleaf-ADR-031` §2) packs dirty sections in VRAM during heavy edits or autosave bursts, immediately DMAing to host RAM and later re-uploading the same sections for GPU wire unpack / Anti-Xray (`goldleaf-ADR-031` §3.3) wastes PCIe bandwidth and CPU coordination.
4. **Outer-Ring View-Only Chunks & Host-RAM Sizing Reality:**
   - On typical GPU hosts (`4–8 GiB` JVM heap, `12–24 GiB` VRAM) running `view-distance = 12..24` and `simulation-distance = 6..10`, `60%–85%` of loaded chunks sit outside `simulation-distance` and are not ticked.
   - With `goldleaf-ADR-030` off-heap Mode A compaction (`~1–4 KiB/section`, `~24–64 KiB/chunk`), `2,400` outer-ring chunks at `VD=24` occupy `~60–150 MiB` of off-heap `ActiveSlab` RAM—far smaller than unpacked JVM `PalettedContainer` heaps. Consequently, `VramSectionTier` is designed primarily as a **bounded read-through compute cache** (retaining compact host `ActiveSlab` slices so synchronous `getBlockState()` never violates `S-005`), rather than assuming outer-ring chunks must drop host backing on day one.

GoldLeaf therefore requires a companion **VRAM-Before-DMA** architecture that chains deterministic pre-DMA worldgen metadata, resolves the moving-frontier `lightEdgeCheck` burn, and introduces a **bounded, read-through `VramSectionTier`** for multi-consumer GPU chaining—while strictly preserving Folia tick-thread invariants (`S-005`, `F-001`..`F-003`) and vanilla parity (`S-001`).

---

## Decision

GoldLeaf adopts a **VRAM-Before-DMA Tiered Section Residency and Multi-Consumer Compute Chaining** architecture layered directly on top of [`goldleaf-ADR-030`](goldleaf-ADR-030-true-zero-copy-gpu-dma-and-disk-to-active-memory-activation.md) (`GoldLeafActivePinnedArena.ActiveSlab`) and [`goldleaf-ADR-031`](goldleaf-ADR-031-bidirectional-cpu-gpu-section-codec-and-unified-ram-disk-sinks.md) (Bidirectional CPU/GPU `.lca` Mode A Section Codec).

```mermaid
graph LR
  Gen[VRAM Terrain Pipeline] --> Chain[Pre-DMA Metadata Chaining]
  Chain -->|Heightmaps + PathType| Host[Host ActiveSlab DMA]
  Pack[ADR-031 Mode A Pack] -->|Pack-Once Frame| Vram[Bounded VRAM Read-Through Tier]
  Host -->|Read-Through Cache| Vram
  Vram -->|ADR-031 Wire + AntiXray| Net[Pinned Netty Wire DMA]
  Vram -->|Optional Border Skirt| Light[StarLight Edge Pre-Filter]
  Vram -->|Gather-Write| DiskOut[LCA Disk Gather-Write]
  Vram -->|Read-Only P3 Kernel Loader| Plugins[Appendable Plugin Programs]
```

### 1. Relationship and Division of Responsibility with `goldleaf-ADR-031`

`goldleaf-ADR-031` and `goldleaf-ADR-032` are complementary and shall maintain a strict separation of concerns:

- **`goldleaf-ADR-031` (Codec & Sink Layer):** Owns the symmetric `Hot/Dirty <-> Mode A <-> Vanilla Wire` transforms, `SectionPackSink` (`ATTACH_RAM`, `FLUSH_DISK`, `ATTACH_RAM_AND_FLUSH_DISK`) over host `ActiveSlab`, cross-chunk disk-save coalescing, deferred off-tick `ClientboundLevelChunkPacketData`, and `goldleaf:lca_mode_a_unpack_wire_batch`.
- **`goldleaf-ADR-032` (Residency & Chaining Layer):** Owns *where* section buffers live before DMA and *which* multi-stage producers/consumers chain directly in VRAM (`VramSectionTier`) before or instead of host-RAM materialization, plugging directly into `goldleaf-ADR-031`'s Pack and Unpack seams.
- **CPU-Only Hosts:** On hosts without an active OpenCL device, `goldleaf-ADR-032` is a zero-overhead compile/runtime no-op; all execution routes transparently through `goldleaf-ADR-031`'s Tier 1 C11 / Tier 0 Java paths over unpinned `ActiveSlab` buffers (`S-004`, `S-005`).

### 2. Bounded `VramSectionTier` Contract (`S-002`, `F-001`)

VRAM-before-DMA residency shall be governed by a single bounded, epoch-fenced device allocator (`VramSectionTier`) managed under `GoldLeafWorkloadArbiter` (`goldleaf-ADR-027`):

- **Canonical Keying & Epoch Invalidation:**
  - Every resident VRAM entry is keyed by `(worldId, chunkKey, sectionY, sectionEpoch)` and stores immutable `.lca` Mode A payloads (`~1–4 KiB/section`) or transient pre-DMA generation scratch buffers.
  - Any block edit on the owning region thread increments `sectionEpoch` (`F-001`), immediately invalidating any matching VRAM cache entry so stale data can never be served (`S-001`).
- **Hard Byte Cap & `P1_WORLDGEN` Preemption Eviction (`S-002`):**
  - Resident VRAM cache allocations shall never exceed `compute.vram-tier.max-mb` (default `0` = disabled; opt-in per host).
  - Cached outer-ring/post-`FULL` entries reside in an LRU pool that evicts synchronously and instantaneously whenever `P0_CRITICAL_BURST` or `P1_WORLDGEN` requires VRAM headroom, returning zero-leak `cl_mem` handles to the pool (`S-002`).
- **Hard Gameplay Safety Boundary & Read-Through Cache Guarantee (`S-001`, `S-005`):**
  - `VramSectionTier` operates as a **read-through device cache** over compact host `ActiveSlab` Mode A slices (`~1–4 KiB/section`). Actively ticking chunks (`distance <= simulation-distance`), chunks undergoing CPU `FEATURES` or `BlockEntity` ticking, and any loaded chunk reachable by synchronous plugin `getBlockState()` queries **shall always retain host-RAM-accessible backing** (`ActiveSlab` or `PalettedContainer`).
  - A Folia region tick thread **shall never** trigger a synchronous single-chunk PCIe readback from VRAM or synchronous `.lca` disk I/O to satisfy `getBlockState()`, collision, entity physics, or redstone (`S-005`).

### 3. Generation Use Cases (Pre-DMA VRAM Metadata Chaining)

Before executing `PACK_SECTIONS_U8` and DMAing generated chunks to host RAM (`IrOpenClTerrainAccelerator` / `native/goldleaf_opencl.c`), the VRAM pipeline may chain deterministic, neighbor-independent single-chunk passes directly on the hot device-resident voxel buffer:

1. **Pre-DMA Single-Chunk Metadata Chaining:**
   - Deterministic, neighbor-independent single-chunk passes—exact heightmap / motion-blocking bitmask extraction and `512`-byte/section static `PathType` navigation masks (`goldleaf-ADR-027`)—shall execute directly in VRAM while the `4,096`-voxel section buffer is already hot, shipping the resulting Mode A stream plus compact auxiliary metadata in a single pinned DMA burst.
   - Multi-chunk `3×3` `WorldGenRegion` features—including `FEAT_UG_ORES` (`GpuOrePlacementEngine`, which runs in `GenerationStep.Decoration.UNDERGROUND_ORES` *after* `LAKES`, `LOCAL_MODIFICATIONS`, and `STRUCTURES`), trees, Jigsaw structures, and cross-border caves/geodes—shall remain in the `FEATURES` stage to preserve 100% vanilla parity (`S-001`, `goldleaf-ADR-004`, `goldleaf-ADR-017`).
2. **Post-`FULL` Read-Through Retention:**
   - Freshly generated terrain is not player-visible until CPU `FEATURES` and `LIGHT` complete `ChunkStatus.FULL` (`S-001`).
   - Once `ChunkStatus.FULL` completes (or during headless Chunky pregeneration), finalized Mode A sections packed on GPU may be retained in `VramSectionTier` for direct wire fan-out (`goldleaf-ADR-031` §3.3) or `.lca` gather-write (`goldleaf-ADR-031` §2) alongside their compact host `ActiveSlab` slice.

### 4. Loading & Steady-State Use Cases

For pre-generated `.lca` worlds and steady-state SMP operation, `goldleaf-ADR-032` covers five scoped areas:

1. **Moving-Frontier `lightEdgeCheck` Optimization (CPU-First, Optional VRAM Pre-Filter):**
   - **Step 1 (CPU-First, Immediate):** Extend `StarLightInterface#goldleaf$canSkipReloadEdgeCheck` to verify loaded neighbor border skirts on moving frontiers without requiring all 8 surrounding neighbors to already be at `ChunkStatus.FULL` (skipping redundant edge checks on reloaded chunks whose loaded borders match, with zero GPU dependency and immediate benefit on both `goldleaf-cpu` and `goldleaf-gpu`).
   - **Step 2 (Optional GPU Kernel):** Only if post-Step-1 profiling still shows significant Starlight CPU burn on moving frontiers, enable a batched zero-FP64 OpenCL 1.2 kernel (`goldleaf:light_edge_prefilter_batch`, `P2_STEADY_STATE_IO_NET`) that verifies `16×16` section border opacity and light-nibble continuity in VRAM against loaded neighbor skirts, kicking only genuinely inconsistent chunks to CPU Starlight (`S-001`).
2. **Direct VRAM-to-Wire Packetization (+ Anti-Xray) via `goldleaf-ADR-031`:**
   - When a player requests a chunk whose clean `ChunkStatus.FULL` sections reside in `VramSectionTier`, `goldleaf:lca_mode_a_unpack_wire_batch` (`goldleaf-ADR-031` §3.3) unpacks Mode A -> Vanilla `SimpleBitStorage` wire bytes (and applies Anti-Xray Mode 1/2 obfuscation when enabled) directly in VRAM and DMAs *only* the finished wire bytes into a pinned host `ByteBuffer` for `ClientboundLevelChunkPacketData#completeDeferredBuffer` (`goldleaf-ADR-031` §3.1).
   - **VRAM-to-WAN Latency Path Comparison (Minecraft Chunks vs. Framebuffer Streaming):**

     | Egress Path | Data Crossed Over PCIe | Typical Host Hop Overhead | Where It Applies & Trade-Offs |
     |---|---|---|---|
     | **`VRAM -> Host RAM -> CPU Transform -> Netty -> WAN`** | Unpacked / intermediate state + Java heap `byte[]` staging | High under load: extra copies, CPU cache thrash, and CPU unpack / Anti-Xray tail jitter (`ms`-scale under bursts) | Current fallback when `VramSectionTier` / `ADR-031` Stage C is disabled. |
     | **`VRAM -> GPU Transform -> Pinned Netty ByteBuf -> TCP/WAN`** | Final wire-ready / obfuscated chunk bytes (`~10–40 KiB` uncompressed wire) | `~1–5 µs` PCIe transfer + `~20–50 µs` OpenCL queue/fence sync (single pinned DMA; zero intermediate heap copies) | **GoldLeaf target seam** (analogous to `VRAM -> NVENC/AMF/VAAPI -> pinned socket buffer -> WAN` in low-latency desktop streaming such as Parsec / LeafDesk). Eliminates CPU unpack/Anti-Xray saturation and tail-latency jitter during heavy multi-player fan-out or Anti-Xray Mode 2 bursts. |
     | **`VRAM -> NIC -> WAN` (GPUDirect RDMA / PCIe P2P)** | None to host RAM (GPU-to-NIC peer DMA) | Sub-microsecond host bypass (enterprise RDMA NIC + kernel bypass required) | **Not applicable to vanilla Minecraft servers:** vanilla clients require standard TCP + Zlib + AES-CFB8 encryption via Netty, and `~2–15 KiB` compressed chunk packets are `~1,000×` smaller than `8–33 MiB` 1080p–4K video framebuffers, making the `~1–5 µs` pinned host-buffer hop negligible relative to `10–100 ms` WAN RTT. |
3. **Pack-Once Fan-Out:**
   - During heavy edit or autosave bursts (`LcaModeAPackKernel`, `goldleaf-ADR-031` §2), a newly packed Mode A frame may briefly remain resident in `VramSectionTier` to serve both `.lca` disk gather-write (`FLUSH_DISK`) and pending wire/Anti-Xray fan-out to nearby players from a single GPU pass.
4. **Outer-Ring View-Only Residency & Velocity-Prefetched Promotion (Deferred / Gated):**
   - By default, outer-ring chunks (`simulation-distance < d <= view-distance`) retain their compact host `ActiveSlab` Mode A backing (`~24–64 KiB/chunk`) while optionally mirroring hot wire/Anti-Xray targets in `VramSectionTier` (read-through cache).
   - Dropping host `ActiveSlab` backing for outer-ring chunks (with `goldleaf-ADR-020` velocity-cone async promotion ahead of `simulation-distance + prefetch-margin`) is **deferred** until live high-`VD` (`VD=24..32`) profiling proves off-heap host RAM pressure *and* an `S-005`-safe contract is specified for synchronous out-of-band plugin `getBlockState()` queries (never blocking a tick thread on PCIe readback or `.lca` disk I/O).
5. **OS-Style VRAM Kernel Loader & Appendable Plugin Programs (`ComputeService`, `P3_PACED_ECOSYSTEM`):**
   - Rather than hardcoding third-party consumers inside the server core, `VramSectionTier` + `GoldLeafComputeServiceImpl` (`ComputeService`, `goldleaf-ADR-027`) expose a **VRAM kernel loader** that lets plugins and GoldLeaf addons dynamically compile, register, and append additional zero-FP64 OpenCL 1.2 programs at runtime—analogous to an OS loading user-space programs against kernel-managed read-only memory pages.
   - **Read-Only Memory Isolation (`S-001`, `F-001`):** Appended programs bind strictly **read-only** views of resident `(worldId, chunkKey, sectionY, sectionEpoch)` Mode A slices in `VramSectionTier` (e.g., `LeafMap`/Bluemap/Dynmap/Squaremap tile shading, `.lca` CRC/histogram inspection, or custom analytics). Appended kernels shall never mutate authoritative world section buffers in VRAM; any world mutation remains confined to owning Folia region tick threads.
   - **Preemptive `P3` Scheduling & Clean Lifecycle Unload (`S-002`, `S-004`):** Appended plugin programs execute exclusively under `GoldLeafWorkloadArbiter` `PriorityLane.P3_PACED_ECOSYSTEM` (`PacedSession`, bounded `<= 2 ms` per dispatch, automatic Hz step-down and instant preemption on `P0`/`P1`/`P2` pressure), require a mandatory `ComputeService.CpuFallback` for CPU-only hosts or VRAM eviction misses, and deterministically release all `cl_program`, `cl_kernel`, and scratch `cl_mem` handles on plugin disable/reload or server shutdown (`S-002`).

### 5. Unified-Memory iGPU / APU Collapse (`goldleaf-ADR-029` §3 — Follow-Up)

On unified-memory GPUs (AMD/Intel APUs, Apple Silicon via future Vulkan/Metal backends, `goldleaf-ADR-029` §3), VRAM and host RAM share physical memory:

- Because `CL_DEVICE_HOST_UNIFIED_MEMORY` is deprecated in OpenCL 2.0+ and driver-inconsistent across vendors, unified-memory zero-DMA collapse (`clEnqueueMapBuffer` / `clEnqueueUnmapMemObject` over `ActiveSlab`) shall be gated behind explicit device capability probing, vendor/driver validation, and `Gate 10` parity/latency proof as an independent follow-up aligned with `goldleaf-ADR-029` §3.
- Where verified, unified-memory hardware collapses `VramSectionTier` transfers into shared-memory bindings and may apply the lower `compute.vram-tier.igpu-min-sections` batch threshold (default `8`).

---

### 6. Configuration Surface & Arbiter Governance

All knobs live under `config/goldleaf.yml` with fail-closed validation bounds (`S-004`):

| Config Key | Default | Bounds / Fail-Closed Rule | Behavior |
|---|---:|---|---|
| `compute.vram-tier.max-mb` | `0` | `>= 0` (`0` = disabled) | Hard VRAM byte cap for `VramSectionTier` read-through LRU residency (`S-002`). |
| `compute.vram-tier.pre-dma-chain-masks` | `false` | `boolean` (opt-in until `Gate 10` passes) | Enables pre-DMA heightmap and static `PathType` mask VRAM chaining during `P1_WORLDGEN` (excludes `3×3` `FEAT_UG_ORES`). |
| `compute.vram-tier.light-edge-prefilter` | `false` | `boolean` (opt-in until `Gate 10` passes) | Enables batched VRAM `lightEdgeCheck` pre-filtering on moving reload frontiers (`P2_STEADY_STATE_IO_NET`) if CPU partial-neighbor skirt checks remain a bottleneck. |
| `compute.vram-tier.outer-ring-residency` | `false` | `boolean` (requires `max-mb > 0`) | Mirrors view-only (`> simulation-distance`) `.lca` Mode A sections in `VramSectionTier` as a read-through cache (host `ActiveSlab` retained unless an `S-005`-safe eviction mode is approved in Stage 5). |
| `compute.vram-tier.prefetch-margin-chunks` | `2` | `>= 1` (clamped if `< 1`) | Chunk lead distance ahead of `simulation-distance` at which async VRAM -> host `ActiveSlab` promotion triggers (Stage 5). |
| `compute.vram-tier.igpu-min-sections` | `8` | `>= 1` (clamped if `< 1`) | Minimum batch size for VRAM-chained `P2` consumers on verified unified-memory iGPUs/APUs (distinct from `ADR-031`'s `compute.arbiter.wire-unpack-igpu-min-sections` for host-staged wire unpack). |

**Arbiter & Fail-Closed Contract (`goldleaf-ADR-027`, `S-004`):**
- Pre-DMA metadata chaining executes inside the existing `P1_WORLDGEN` wave lease with zero extra DMA round-trips.
- VRAM-to-Wire packetization, optional `lightEdgeCheck` pre-filtering, and pack-once fan-out execute exclusively under `PriorityLane.P2_STEADY_STATE_IO_NET` (`<= compute.arbiter.p2-max-dispatch-ms`).
- Appended plugin programs loaded via the VRAM kernel loader (`ComputeService`) execute exclusively under `PriorityLane.P3_PACED_ECOSYSTEM` (`PacedSession`, `<= 2 ms` per dispatch) with read-only `VramSectionTier` views and instant preemption on `P0`/`P1`/`P2` pressure.
- On any OpenCL error, VRAM eviction miss, or open `OpenClFailureCircuitBreaker`, all consumers fail closed to host `ActiveSlab` / CPU execution (`goldleaf-ADR-031` Tier 1/0 or `ComputeService.CpuFallback`), log `WARN`, and never drop chunks or stall region tick threads (`S-004`, `S-005`).

---

### 7. Phased Implementation Roadmap & Cross-ADR Dependencies

Stages are ordered by ROI and explicit dependency edges (Stages 1 and 2 have **zero dependency** on `goldleaf-ADR-031` and may execute in parallel with `goldleaf-ADR-031` Stages A–B):

| Stage | Priority | Dependencies | Scope |
|---|---|---|---|
| **Stage 1** | **P1 (Immediate)** | `goldleaf-ADR-030` only (independent of `ADR-031`) | **Pre-DMA Worldgen Metadata Chaining:** Chain heightmap / motion-blocking bitmasks and static `PathType` masks in `native/goldleaf_opencl.c` before `PACK_SECTIONS_U8` + DMA, shrinking `hostApply` (`0.447 ms/ch`) with zero cross-chunk parity risk (`FEAT_UG_ORES` stays in `FEATURES`). |
| **Stage 2** | **P1 (Immediate)** | None (independent of `ADR-031` & `VramSectionTier`) | **Moving-Frontier `lightEdgeCheck` Optimization:** Implement CPU partial-neighbor loaded-skirt verification in `StarLightInterface#goldleaf$canSkipReloadEdgeCheck` first to recover the `14.6–20.0 s` Starlight burn; add OpenCL `goldleaf:light_edge_prefilter_batch` only if CPU profiling still shows bottleneck. |
| **Stage 3** | **P2 (Conditional)** | `goldleaf-ADR-031` Stage B + Stage C | **Bounded `VramSectionTier` + Direct VRAM-to-Wire (+ Anti-Xray) + Pack-Once Fan-Out:** Implement the epoch-fenced, `P1_WORLDGEN`-evictable read-through `VramSectionTier` LRU pool and wire it into `goldleaf-ADR-031` Stage C (`goldleaf:lca_mode_a_unpack_wire_batch` -> deferred `ClientboundLevelChunkPacketData`) and pack-once autosave fan-out. |
| **Stage 4** | **P2 (Plugin Ecosystem)** | Stage 3 + `goldleaf-ADR-027` (`ComputeService`) | **VRAM Kernel Loader & Appendable Plugin Program SPI:** Expose runtime registration/appending of zero-FP64 OpenCL 1.2 programs over read-only `VramSectionTier` section views under `P3_PACED_ECOSYSTEM`, with mandatory `CpuFallback` and clean unload on plugin disable (`S-002`). |
| **Stage 5** | **P3 (Deferred)** | Stage 3 + post-`ADR-030` high-`VD` RAM audit | **Outer-Ring Residency Expansion & Velocity-Prefetched Promotion:** Re-validate off-heap RAM pressure at `VD=24..32` and prove an `S-005`-safe contract for synchronous out-of-band `getBlockState()` before enabling host-slab eviction with `goldleaf-ADR-020` velocity-cone prefetch. |
| **Stage 6** | **P3 (Follow-Up)** | `goldleaf-ADR-029` §3 + Stage 3 | **Unified-Memory iGPU/APU Zero-DMA Binding:** Probe-verified `clEnqueueMapBuffer` / `clEnqueueUnmapMemObject` shared-memory collapse on supported APUs/iGPUs. |

---

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Keep GPU strictly DMA-eager (immediate host readback after every kernel)** | Leaves `hostApply` (`0.447 ms/ch`) metadata recomputation and pack-to-wire re-upload overhead unaddressed despite idle VRAM. |
| **Move `FEAT_UG_ORES` into pre-DMA single-chunk chaining** | `FEAT_UG_ORES` runs in `GenerationStep.Decoration.UNDERGROUND_ORES` over `3×3` `WorldGenRegion` after `LAKES`, `LOCAL_MODIFICATIONS`, and `STRUCTURES`; running it pre-DMA breaks vanilla parity (`S-001`). |
| **Fold all VRAM-before-DMA policies directly into `goldleaf-ADR-031`** | Conflates two distinct architectural layers: `goldleaf-ADR-031` is a hardware-agnostic bidirectional codec + `ActiveSlab` sink contract (benefiting CPU-only and GPU hosts alike), whereas `goldleaf-ADR-032` is a GPU VRAM residency and multi-consumer compute-chaining tier. |
| **Drop host-RAM backing without an `S-005`-safe `getBlockState()` contract** | Synchronous PCIe readback (`~50–250 µs` per access) or synchronous `.lca` disk I/O on a Folia region tick thread violates `S-005`; async promotion cannot satisfy synchronous `getBlockState()` without returning wrong data (`S-001`). |
| **Serve freshly GPU-generated terrain directly from VRAM to players before CPU `FEATURES` + `LIGHT`** | Violates `S-001` vanilla parity because trees, structures, caves, block entities, and final lighting are not present until `ChunkStatus.FULL`. |

---

## Consequences

- **Positive:**
  - **Higher Worldgen Throughput Without Parity Risk:** Chaining heightmaps and static `PathType` masks in VRAM before DMA directly attacks `hostApply` (`0.447 ms/ch`) with zero extra PCIe round-trips and zero `3×3` feature parity risk.
  - **Immediate Moving-Frontier Reload Relief:** Attacking the `98%+` `lightEdgeCheck` miss rate CPU-first recovers the `14.6–20.0 s` Starlight CPU burn on both CPU-only and GPU hosts without waiting on `VramSectionTier`.
  - **Zero-Reupload Multi-Consumer Chaining:** Bounded read-through `VramSectionTier` eliminates host-to-GPU re-uploads across pack-once autosaves, wire packetization, and Anti-Xray while preserving `S-005`-safe host `ActiveSlab` reads.
  - **Zero-Copy Synergy on Verified iGPUs/APUs:** Unified-memory follow-up (Stage 6) collapses explicit transfers into shared-memory bindings where hardware and drivers support it.
  - **Extensible OS-Style Plugin Compute:** Plugins can append custom zero-FP64 OpenCL 1.2 programs against read-only `VramSectionTier` slices via `ComputeService` without core server forks or host-to-GPU re-uploads.
- **Negative / Trade-offs:**
  - **VRAM Pool & Eviction Complexity:** Requires deterministic `cl_mem` sub-allocation, epoch-keyed invalidation, and instantaneous `P1_WORLDGEN` eviction to prevent OOM or leaks (`S-002`).
  - **Read-Through Memory Overhead:** Retaining compact host `ActiveSlab` slices (`~24–64 KiB/chunk`) alongside `VramSectionTier` trades a small off-heap RAM footprint for strict `S-005` immunity on synchronous `getBlockState()`.
  - **Opt-In Rollout:** All `compute.vram-tier.*` features remain disabled by default (`max-mb: 0`) until each stage passes `Gate 10` parity, leak, and live multi-bot benchmark verification.

---

## Verification Gates (Mandatory `Gate 10` & Anti-Regression Contract)

Every implementation stage of `goldleaf-ADR-032` shall satisfy these mechanical verification gates before promotion:

1. **Bit-Exact Vanilla Parity (`S-001`):**
   - Pre-DMA chained heightmaps and static `PathType` masks shall match CPU reference outputs bit-for-bit across Overworld, Nether, and End seeds (`NativeCpuWorldgenTest`, `ZeroCopyGpuDmaActivationTest`).
   - Moving-frontier `lightEdgeCheck` optimization (CPU skirt check and optional VRAM `lightEdgeCheck` pre-filter) shall exhibit `0` false skips relative to stock `StarLightInterface#checkChunkEdges` across moving-frontier reload tests.
   - Direct VRAM-to-Wire packets shall match synchronous `ClientboundLevelChunkWithLightPacket` bytes bit-for-bit (`OffTickAntiXrayTest`).
2. **Zero VRAM Leaks & Bounded Memory (`S-002`):**
   - Allocated device bytes in `VramSectionTier` shall never exceed `compute.vram-tier.max-mb` under churn, rapid block edits (epoch invalidations), and forced `P1_WORLDGEN` preemption storms; all `cl_mem`, `cl_program`, and `cl_kernel` handles (including appended plugin programs on plugin disable/reload) shall return cleanly to `0` on unload and shutdown.
3. **Zero Tick-Thread PCIe Stalls (`S-005`, `F-001`):**
   - Instrumentation shall verify `0` synchronous VRAM-to-host PCIe readbacks and `0` synchronous `.lca` disk reads on any Folia region tick thread during 8-bot elytra flights (`32 b/s`, `VD=16`) and random teleports.
4. **Fail-Closed Fault & Circuit-Breaker Continuity (`S-004`):**
   - Injected OpenCL errors, eviction misses, invalid appended plugin program builds, and open `OpenClFailureCircuitBreaker` states shall fall back cleanly to `goldleaf-ADR-031` host `ActiveSlab` / CPU paths (or `ComputeService.CpuFallback`) with `WARN` logging and `0` dropped or corrupt chunks.
5. **Live Hardware Benchmark Acceptance (`goldleaf-ADR-019`, `Gate 10`):**
   - **Stage 1:** `scripts/bench_goldleaf_chunky_10k.py` (`goldleaf-gpu`) shall demonstrate measurable `cps` gain and reduced `hostApply` time with `0` parity diffs.
   - **Stage 2:** `scripts/bench_goldleaf_bot_chunks.py` (`8` bots, `VD=10`) shall demonstrate a measurable drop in `lightEdgeExec` and Starlight CPU-s on moving frontiers with `0` lighting diffs.
   - **Stage 3–6:** `scripts/bench_goldleaf_bot_chunks.py` (`8` bots, `VD=10..16`) and `ComputeService` plugin-loader contention tests shall demonstrate reduced wire-encode CPU-s (and RSS where applicable in Stage 5), zero `P1_WORLDGEN` regression under `P3` appended-program load, `0.0%` elytra-wall rate, and `0` kicks/errors.

---

## References

- **Companion Bidirectional Codec ADR:**
  - [`goldleaf-ADR-031`](goldleaf-ADR-031-bidirectional-cpu-gpu-section-codec-and-unified-ram-disk-sinks.md)
- **Worldgen, OpenCL & Arbiter:**
  - `GoldLeaf/folia-server/native/goldleaf_opencl.c`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/IrOpenClTerrainAccelerator.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/GpuOrePlacementEngine.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/WorldgenStageProfiler.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/OpenClFailureCircuitBreaker.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/GoldLeafWorkloadArbiter.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/LcaModeAPackKernel.java`
- **Storage, Lighting & Network Seams:**
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafActivePinnedArena.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafOffHeapModeABlockSectionBacking.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/DefaultOffTickChunkPacketController.java`
  - `GoldLeaf/folia-server/src/minecraft/java/net/minecraft/network/protocol/game/ClientboundLevelChunkPacketData.java`
  - `GoldLeaf/folia-server/src/minecraft/java/ca/spottedleaf/moonrise/patches/starlight/light/StarLightInterface.java`
- **Benchmarks & Tests:**
  - `scripts/bench_goldleaf_chunky_10k.py`
  - `scripts/bench_goldleaf_empty_to_full.py`
  - `scripts/bench_goldleaf_bot_chunks.py`
  - `GoldLeaf/folia-server/src/test/java/dev/leafcraft/goldleaf/network/OffTickAntiXrayTest.java`
  - `GoldLeaf/folia-server/src/test/java/dev/leafcraft/goldleaf/worldgen/ZeroCopyGpuDmaActivationTest.java`
  - `GoldLeaf/folia-server/src/test/java/dev/leafcraft/goldleaf/worldgen/NativeCpuWorldgenTest.java`
- **Related ADRs:**
  - [`goldleaf-ADR-005`](goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md)
  - [`goldleaf-ADR-017`](goldleaf-ADR-017-typed-ast-ir-opencl-worldgen-pipeline-and-throughput-envelope.md)
  - [`goldleaf-ADR-020`](goldleaf-ADR-020-velocity-and-direction-aware-player-chunk-prioritization.md)
  - [`goldleaf-ADR-026`](goldleaf-ADR-026-worldgen-gpu-pipelining-priming-and-inline-continuation.md)
  - [`goldleaf-ADR-027`](goldleaf-ADR-027-steady-state-gpu-cpu-workload-arbiter-and-non-worldgen-offload.md)
  - [`goldleaf-ADR-029`](goldleaf-ADR-029-ir-generated-native-cpu-worldgen-and-heterogeneous-accelerator-roadmap.md)
  - [`goldleaf-ADR-030`](goldleaf-ADR-030-true-zero-copy-gpu-dma-and-disk-to-active-memory-activation.md)
  - [`goldleaf-ADR-031`](goldleaf-ADR-031-bidirectional-cpu-gpu-section-codec-and-unified-ram-disk-sinks.md)
