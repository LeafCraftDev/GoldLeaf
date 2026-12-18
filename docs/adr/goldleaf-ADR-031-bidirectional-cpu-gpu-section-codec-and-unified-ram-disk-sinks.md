# goldleaf-ADR-031 — Bidirectional CPU/GPU `.lca` Mode A Section Codec and Unified RAM/Disk Sinks

**Status:** Accepted (Stages A–C Implemented — `CompressedWireSliceCache` + `2.44x` `libdeflate` Default-On)
**Date:** 2026-11-28
**Applies To:** GoldLeaf `:folia-server` (`dev.leafcraft.goldleaf.compute`, `dev.leafcraft.goldleaf.storage`, `dev.leafcraft.goldleaf.network`, `dev.leafcraft.goldleaf.nativeaccel`, `dev.leafcraft.goldleaf.config`, `net.minecraft.network.protocol.game`) + `:anvil-api` (`.lca` `LCA-ICD-3.0` / Mode A)
**Related ADRs:** [`goldleaf-ADR-005`](goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md), [`goldleaf-ADR-009`](goldleaf-ADR-009-entity-tracker-scaling-off-tick-packet-encoding-and-lca-anti-xray-spi.md), [`goldleaf-ADR-017`](goldleaf-ADR-017-typed-ast-ir-opencl-worldgen-pipeline-and-throughput-envelope.md), [`goldleaf-ADR-027`](goldleaf-ADR-027-steady-state-gpu-cpu-workload-arbiter-and-non-worldgen-offload.md), [`goldleaf-ADR-028`](goldleaf-ADR-028-native-c11-simd-accelerator-boundary-via-jdk25-ffm.md), [`goldleaf-ADR-029`](goldleaf-ADR-029-ir-generated-native-cpu-worldgen-and-heterogeneous-accelerator-roadmap.md), [`goldleaf-ADR-030`](goldleaf-ADR-030-true-zero-copy-gpu-dma-and-disk-to-active-memory-activation.md), [`goldleaf-ADR-032`](goldleaf-ADR-032-vram-before-dma-tiered-section-residency-and-compute-chaining.md)
**Safety / Threading Invariants:** `S-001`, `S-002`, `S-004`, `S-005`, `F-001`..`F-003`

---

## Context

GoldLeaf stores, compacts, persists, and streams `4,096`-voxel (`16 × 16 × 16`) chunk sections in `.lca` Mode A (`LCA-ICD-3.0`: Delta-Roaring `CURVE_H3` / `CURVE_YZX` and Flat-Bitpack, `goldleaf-ADR-005`, `goldleaf-ADR-030`). Across live hardware benchmarks on Minecraft `26.3`, two complementary findings exposed an architectural asymmetry across the two ends of the section codec lifecycle:

1. **Pack End (`Dirty / Hot Section -> Mode A`) — Proven GPU Value, Incomplete Sink Unification:**
   - Under `goldleaf-ADR-027` §3.1, `AutosaveLcaModeAPackCoordinator#packBatch` dispatches `LcaModeAPackKernel` (`goldleaf:lca_mode_a_pack_sections`) on OpenCL 1.2 under `GoldLeafWorkloadArbiter` (`P2_STEADY_STATE_IO_NET`). In the live 12-bot autosave A/B benchmark (`scripts/bench_goldleaf_smp_autosave_ab.py`), GPU Mode A packing reduced P95 MSPT by **`-9.4%`** and delivered **`8.03×`** section-packing speedup over pure Java, freeing CPU cores for region ticking and worldgen.
   - However, three asymmetries remain on the Pack end:
     - Both `GoldLeafSectionLifecycleManager` (background in-RAM compaction) and `LcaDirectSectionSerializer` (disk autosave) materialize packed `LcaModeABlockSection` objects onto the Java heap instead of writing validated Mode A frames directly into `GoldLeafActivePinnedArena.ActiveSlab` (`goldleaf-ADR-030`). Consequently, a single pack pass cannot zero-copy promote directly into both live off-heap RAM (`GoldLeafOffHeapModeABlockSectionBacking`) and vectored `.lca` disk gather-writes (`DirectFreshLcaWritePayload.offHeapModeA`).
     - `LcaDirectSectionSerializer#tryBuildDirectFreshLcaEnvelope` only batches dirty sections within a *single chunk* (`<= 24` sections, typically `1..8` dirty sections), frequently falling below the GPU micro-batch threshold (`compute.arbiter.autosave-lca-pack-min-sections = 16`), whereas `GoldLeafSectionLifecycleManager` already coalesces dirty sections across chunks.
     - On CPU, `GoldLeafLcaNativeCodecProvider` / `GoldLeafNativeBridge` (`goldleaf-ADR-028`) accelerate flat-bitpack encode/unpack, while CPU Delta-Roaring packing remains pure Java.

2. **Unpack End (`Mode A -> Vanilla Wire [+ Anti-Xray]`) — Synchronous Tick-Thread Bottleneck:**
   - In the live 8-bot rocket-elytra reload benchmark (`scripts/bench_goldleaf_bot_chunks.py`, `32 blocks/s`, `VD=10`, cold-restart NVMe reload), GoldLeaf delivered **`9.98–10.00/10`** forward lookahead (vs. `9.25–9.35/10` on stock Paper/Folia), **`0.0%`** elytra-wall rate, and **`14.2%–23.7%` lower total CPU** (`284.4–319.6` vs. `351.6–372.5` CPU-s).
   - Despite lower total CPU, hottest-region MSPT reported by `CommandServerHealth` (`/tps`) spiked to **`53.8 ms`** (`goldleaf-gpu`) and **`68.5 ms`** (`goldleaf-cpu`) compared to **`34.6 ms`** on stock Folia `26.3`, even while global tick RTT stayed flat at `49.8–49.9 ms`.
   - Profiling and source inspection isolated the primary cause: `PlayerChunkSender#sendChunk` invokes `ClientboundLevelChunkPacketData#extractChunkData` -> `PalettedContainer#write` -> `GoldLeafOffHeapModeABlockSectionBacking#writeCleanWire` **synchronously on the owning Folia region tick thread**. For every non-uniform off-heap section, `writeCleanWire` allocates `new int[4096]` (`16 KiB`), allocates `buildChunkBase()` (`int[]`), captures a lambda per container, decodes Delta-Roaring/Flat-Bitpack voxels in pure Java, and re-packs Vanilla `SimpleBitStorage` `long[]` words. When fast `.lca` reload delivers a `~21`-chunk leading edge on one tick, the region tick thread executes `~150–250` synchronous Mode A decodes in a single `50 ms` tick.
   - `DefaultOffTickChunkPacketController` does not yet support deferred off-tick Vanilla `ClientboundLevelChunkPacketData` construction (`ready = false -> true`) or arbiter-gated GPU batch wire transcoding for login/teleport storms and Anti-Xray bursts.

3. **Measured ISA Constraint (`goldleaf-ADR-028` §5 `Gate 10`):**
   - `GoldLeafLcaNativeCodecProvider#unpackDeltaRoaringOrdinals` intentionally returns `STATUS_FALLBACK` because sparse Hilbert-curve indirect scatter measured `0.94×` vs. JDK 25 C2 on AVX2-class CPUs without AVX-512 hardware scatter. Any CPU unpack design shall keep Delta-Roaring CPU unpack on zero-allocation JDK 25 C2 while routing flat-bitpack to C11/SIMD and large waves / Anti-Xray bursts to GPU OpenCL.

Because both ends operate on the same `4,096`-voxel section layout and `.lca` Mode A binary representation, GoldLeaf requires a single, symmetric **Bidirectional CPU/GPU Section Codec** where both CPU and GPU share off-heap `ActiveSlab` sinks on the Pack end and share a deferred off-tick wire dispatcher on the Unpack end under `GoldLeafWorkloadArbiter`.

---

## Decision

GoldLeaf adopts a **Bidirectional CPU/GPU `.lca` Mode A Section Codec & Unified RAM/Disk Sink Architecture** coordinated by `GoldLeafWorkloadArbiter` (`goldleaf-ADR-027`) over `GoldLeafActivePinnedArena.ActiveSlab` (`goldleaf-ADR-030`) with zero changes to the on-disk `.lca` `LCA-ICD-3.0` binary format (`goldleaf-ADR-005`).

```mermaid
graph LR
  Dirty[Dirty Section Snapshot] --> ArbP[GoldLeafWorkloadArbiter P2]
  ArbP -->|GPU Batch| GpuP[OpenCL Mode A Pack]
  ArbP -->|CPU / Spill| CpuP[C11 or Java Pack]
  GpuP --> Slab[ActiveSlab Off-Heap]
  CpuP --> Slab
  Slab -->|ATTACH_RAM| Ram[OffHeap Section Backing]
  Slab -->|FLUSH_DISK| Disk[LCA Gather-Write]
  Ram -->|Snapshot + FIFO| Pool[Off-Tick Wire Workers]
  Pool --> ArbU[GoldLeafWorkloadArbiter P2]
  ArbU -->|Small| CpuU[Zero-Alloc CPU Wire]
  ArbU -->|Large / AntiXray| GpuU[OpenCL Wire + AntiXray]
  CpuU --> Net[Deferred Packet + Netty Flush]
  GpuU --> Net
```

### 1. Unified Bidirectional Codec Model

Both directions of the `4,096`-voxel section transform shall obey a single execution-tier and safety contract:

1. **Symmetric Transform Pair:**
   - **Pack End (`Hot / Dirty Section -> Mode A`):** Transforms an immutable `4,096`-voxel section snapshot (`byte[4096]` local ordinals + `int[]` runtime palette IDs) into a validated `.lca` Mode A payload written directly into a shared `GoldLeafActivePinnedArena.ActiveSlab` slice.
   - **Unpack End (`Mode A -> Vanilla Wire [+ Anti-Xray]`):** Transforms an immutable `GoldLeafOffHeapModeABlockSectionBacking` slice (or hot `PalettedContainer` snapshot) into a Vanilla `PalettedContainer` wire byte sequence (optionally applying Anti-Xray obfuscation) off the region tick thread.
2. **Unified 3-Tier Execution Precedence:**
   - **Tier 2 (GPU OpenCL 1.2, `P2_STEADY_STATE_IO_NET`):** Selected when `GoldLeafWorkloadArbiter` grants a bounded micro-batch lease (`<= compute.arbiter.p2-max-dispatch-ms`, default `2 ms`), batch size meets the direction's minimum threshold, no `P0_CRITICAL_BURST` / `P1_WORLDGEN` preemption is active, and `OpenClFailureCircuitBreaker` is closed. All GPU kernels shall remain strictly zero-FP64 OpenCL 1.2 (`goldleaf-ADR-017`).
   - **Tier 1 (Native C11/SIMD, `libgoldleaf_native` via JDK 25 FFM):** Selected on CPU-only hosts, sub-threshold batches, or GPU preemption/spill for transforms that pass the `goldleaf-ADR-028` `>= 1.15×` vs. JDK 25 C2 `Gate 10` bar (flat-bitpack encode/unpack and future C11 Mode A packer; Delta-Roaring CPU unpack remains Tier 0 Java per `goldleaf-ADR-028` §5).
   - **Tier 0 (Zero-Allocation Java):** Always-available portable fallback guaranteeing identical bit-exact output (`S-001`) and fail-closed continuity (`S-004`).
3. **Strict Folia & Tick-Thread Boundaries:**
   - Neither Pack nor Unpack codec execution shall block any Folia region tick thread or main thread (`S-005`).
   - All reads of mutable `LevelChunk`, `LevelChunkSection`, `BlockEntity`, and `LevelLightEngine` state shall occur synchronously on the owning region tick thread (`F-001`..`F-003`) to produce lightweight immutable snapshots before handoff to background codec workers.

### 2. Shared `ActiveSlab` Pack-End Sink (`Save-to-RAM`, `Save-to-Disk`, or Both)

To make switching between in-RAM compaction, disk autosave, and simultaneous RAM+Disk persistence a single sink choice with zero Java heap materialization, both GPU and CPU packers shall emit validated `.lca` Mode A frames directly into an exclusively checked-out `GoldLeafActivePinnedArena.ActiveSlab` (`checkoutWriterSlab` / `returnWriterSlab` in `finally`).

#### 2.1 Pluggable Sink Contract

```java
public enum SectionPackSink {
    ATTACH_RAM,                // Bind ActiveSlab slice to GoldLeafOffHeapModeABlockSectionBacking (epoch-fenced)
    FLUSH_DISK,                // Hand ActiveSlab slice with gather-write pin to LcaDirectSectionSerializer
    ATTACH_RAM_AND_FLUSH_DISK  // Single pack -> bind to live section AND gather-write to .lca with 0 copies
}
```

- **Backend Interchangeability:** `LcaModeAPackKernel` (OpenCL GPU), Tier 1 C11/SIMD (`GoldLeafNativeBridge` / `GoldLeafLcaNativeCodecProvider`), and Tier 0 Java (`LcaModeABlockSection`) shall write byte-for-byte identical Mode A headers and payloads into the checked-out `ActiveSlab` direct `ByteBuffer` (`CL_MEM_ALLOC_HOST_PTR` pinned slab on OpenCL GPU hosts; unpinned direct `ByteBuffer` slab on CPU-only hosts).
- **Zero Heap Materialization:** Callers requesting `ATTACH_RAM`, `FLUSH_DISK`, or `ATTACH_RAM_AND_FLUSH_DISK` shall receive an `ActiveSlab` slice handle `(ActiveSlab slab, ByteBuffer slice, int payloadOffset, int payloadLength, int[] paletteRuntimeIds, int outMode, int uniformStateId)` without allocating a heap `LcaModeABlockSection` `byte[]` copy.
- **Single-Pass RAM + Disk Promotion (`ATTACH_RAM_AND_FLUSH_DISK`):** During autosave of a dirty section, one pack execution (on GPU or CPU) writes the Mode A frame into `ActiveSlab` once, retains a gather-write I/O pin (`acquireGatherWritePin()`) for `LcaDirectSectionSerializer` (`DirectModeASectionRef` -> `FileChannel.write(ByteBuffer[])`), and schedules an epoch-fenced region-thread swap to attach the exact same slice as `GoldLeafOffHeapModeABlockSectionBacking` (clearing the dirty overlay so subsequent saves and reads are zero-copy).

#### 2.2 `ActiveSlab` SMR, Gather-Write Pins, and Epoch Fencing (`S-002`, `F-001`)

- **Dual-Consumer Lease Reclamation (`S-002`):**
  - Every `ATTACH_RAM` binding shall retain a `Cleaner`-managed SMR lease on the backing `ActiveSlab` (`liveRefCount`), identical to `goldleaf-ADR-030` §1.
  - Every `FLUSH_DISK` handoff shall acquire an explicit gather-write pin (`acquireGatherWritePin()`) before returning the writer slab and release it in a `finally` block (`releaseGatherWritePin()`) upon `FileChannel.write(ByteBuffer[])` completion or I/O failure.
  - An `ActiveSlab` shall not transition to `STATE_POOLED` or `STATE_FREED` while either `liveRefCount > 0` or `gatherWritePinCount > 0`.
- **Region-Thread Epoch Fencing (`F-001`):**
  - Before capturing a dirty section snapshot, the owning region thread records `observedEpoch = section.paper$getSectionEpoch()`.
  - When `ATTACH_RAM` or `ATTACH_RAM_AND_FLUSH_DISK` completes off-thread, the backing swap runs on the owning region thread and verifies `section.paper$getSectionEpoch() == observedEpoch`.
  - If the section was mutated while packing was in flight (`sectionEpoch != observedEpoch`), RAM attachment shall abort cleanly and release the RAM lease without corrupting newer edits. Under `ATTACH_RAM_AND_FLUSH_DISK`, the consistent snapshot slice may still complete `FLUSH_DISK` and release its gather-write pin in `finally`.
- **Unsaved-Dirty vs. RAM-Overlay-Dirty Isolation (`S-004`):**
  - Under `ATTACH_RAM_AND_FLUSH_DISK`, clearing the in-RAM dirty overlay upon `ATTACH_RAM` swap is strictly separate from clearing the chunk's on-disk unsaved flag. If `FLUSH_DISK` fails with an `IOException` or I/O fault, the chunk shall remain marked unsaved on disk (`markUnsaved()`) and log `WARN` with exception so no edits are silently lost even though the off-heap RAM slice was attached.

#### 2.3 Cross-Chunk Disk-Save Coalescing

- `LcaDirectSectionSerializer` shall submit eligible dirty sections (`2..16` local palette states) into a bounded cross-chunk coalescing micro-batch queue inside `AutosaveLcaPackCoordinator` when `AutosaveLcaPackCoordinator#isGpuPackingActive()` is `true` and `compute.arbiter.autosave-lca-pack-coalesce-disk-saves` is enabled.
- Moonrise's off-tick I/O save worker submits dirty sections and awaits the coalesced `CompletableFuture` on the I/O worker thread (never on any Folia region tick thread, `S-005`). A fixed bounded coalescing window (`<= 64` sections or `<= 2 ms` flush deadline, with immediate flush on `save-all flush` or shutdown) aggregates dirty sections across concurrent Moonrise I/O saves so disk autosaves reliably satisfy `compute.arbiter.autosave-lca-pack-min-sections` (`>= 16`) instead of falling back to CPU on single-chunk saves.
- On CPU-only hosts (`!isGpuPackingActive()`), the coalescer shall short-circuit immediately via a cached volatile read with zero queuing delay and zero allocation (`S-005`), packing directly into an unpinned direct `ActiveSlab` via Tier 1 C11 or Tier 0 Java.


### 3. Symmetric CPU+GPU Unpack-End Wire Pipeline (Deferred Off-Tick Packets)

To eliminate synchronous `Mode A -> Vanilla Wire` stalls on Folia region tick threads while enabling GPU offload for large chunk-send waves and Anti-Xray bursts, chunk packet wire encoding shall move behind a deferred off-tick packet contract coordinated by `DefaultOffTickChunkPacketController` (`goldleaf-ADR-009`).

#### 3.1 Deferred Packet Lifecycle & Strict FIFO Publication (`F-001`, `S-004`, `S-005`)

- **`ClientboundLevelChunkPacketData` Deferred Contract:**
  - `buffer` shall be `private volatile byte[] buffer`.
  - A deferred constructor initializes the packet with `ready = false` and synchronously captures `heightmaps`, `blockEntitiesData`, and `extraPackets` on the owning Folia region tick thread (`F-001`), skipping synchronous `extractChunkData()`.
  - `completeDeferredBuffer(byte[] encoded)` shall publish a freshly allocated, fully populated immutable `byte[]` to `this.buffer` *before* calling `setReady(true)`. Because both `buffer` and `ready` are `volatile`, Netty's `isReady()` read establishes a JMM happens-before edge guaranteeing visibility of all encoded wire bytes without locks.
- **`ClientboundLevelChunkWithLightPacket` & Region-Thread Snapshot:**
  - `ClientboundLevelChunkWithLightPacket.createDeferred(LevelChunk, LevelLightEngine)` captures light data, heightmaps, and block entities on the owning region tick thread, together with an immutable `SectionEncodeSnapshot[]`:
    - Clean/dirty off-heap sections call `ColdSectionBackingSpi#snapshotCopy()`, retaining an `ActiveSlab` lease with zero voxel copy and cloning `dirtyTable` if dirty (`S-002`). Workers shall deterministically release every snapshot lease in a `finally` block upon encode completion, failure, or cancellation; `Cleaner` acts strictly as a leak-prevention backstop.
    - Hot `PalettedContainer` sections call `PalettedContainer#copy()`.
  - `DefaultOffTickChunkPacketController#trySendOffTick` enqueues the deferred packet via `connection.send(packet)` **synchronously on the region tick thread**, preserving strict FIFO ordering in `Connection.pendingActions` (`ready = false` gates downstream packets until ready).
- **Worker Completion & Fail-Closed Recovery (`S-001`, `S-004`):**
  - Off-tick workers (`GoldLeaf-ChunkEncode-*`, daemon pool sized `Math.max(2, Math.min(6, cores / 2))`) execute the section codec, call `completeDeferredBuffer(encoded)` (which writes `this.buffer` *before* setting `ready = true`), and immediately wake Netty via `connection.getConnection().flushChannel()`.
  - A worker shall **never** flip `ready = true` while `this.buffer == null` or uninitialized (which would trigger a Netty NPE or transmit corrupt chunk bytes, violating `S-001`). On any `Throwable`, the worker shall log `WARN` with exception (`S-004`) and attempt a synchronous Tier 0 Java re-encode from the immutable `SectionEncodeSnapshot[]` into `completeDeferredBuffer(...)`. If that fallback also fails, the worker shall disconnect the affected connection cleanly rather than publishing an uninitialized buffer, and always release snapshot leases and invoke `connection.getConnection().flushChannel()` in `finally` so `Connection.pendingActions` can never suffer a head-of-line deadlock.
- **Anti-Xray Coexistence (`shouldModifyAntiXray == true`):**
  - When Paper's `ChunkPacketBlockControllerAntiXray` is active on the packet (`shouldModifyAntiXray == true`), Paper's existing `ChunkPacketInfo` / `setReady()` lifecycle shall remain intact and shall not be double-completed by the clean deferred path; GPU Anti-Xray offload integrates strictly inside the Anti-Xray encode stage rather than racing `setReady()`.

#### 3.2 Off-Tick CPU Execution Path (Zero-Allocation Java + C11 Flat-Bitpack)

For small or sparse chunk sends (`< compute.arbiter.wire-unpack-min-sections`), CPU-only hosts, or GPU spillovers, off-tick workers shall encode directly on CPU with zero per-section heap churn:

- **`ThreadLocal<WireScratch>` in `GoldLeafOffHeapModeABlockSectionBacking`:**
  - Each worker/tick thread reuses a `WireScratch` holding `int[4096] ordinals`, `int[64] chunkBase`, `int[256] distinctIds`, and a `512`-slot open-addressing `stateId -> paletteOrdinal` hash table (`O(1)` lookup replacing the `O(4096 × P)` linear scan).
  - `writeCleanWire` shall check `READ_CACHE` (`byte[4096]`) before decoding clean off-heap sections and use allocation-free `emitContainerToInts` / `emitContainerToBytes` loops (zero capturing lambdas, zero `new int[4096]`, zero `buildChunkBase()` allocations).
  - Dirty-section materialization shall be cached per-thread in `WireScratch` keyed by `(ownerRef, dirtyTableRef, dirtyCount)` so `getSerializedSize()` followed by `writeVanilla()` on the same worker avoids double materialization while safely missing and recomputing across threads.
- **ISA-Informed Tier 1 vs. Tier 0 Split (`goldleaf-ADR-028` §5):**
  - `BLOCK_MODE_FLAT_BITPACK` sections shall stream directly into Vanilla `SimpleBitStorage` `long` words (via direct bit-streaming or Tier 1 C11/SIMD in `GoldLeafLcaNativeCodecProvider`).
  - `BLOCK_MODE_DELTA_ROARING` CPU unpack shall remain on zero-allocation Tier 0 JDK 25 C2, respecting the measured `0.94×` Hilbert-scatter finding in `goldleaf-ADR-028` §5 until AVX-512 scatter hardware is targeted.

#### 3.3 Arbiter-Gated GPU Batch Wire Unpack (+ Anti-Xray)

When a large burst of chunk sends accumulates (login storms, mass teleports, crowded hubs) or when Anti-Xray Mode 1/2 obfuscation is enabled across a wave:

- **Kernel Contract (`goldleaf:lca_mode_a_unpack_wire_batch`):**
  - Zero-FP64 OpenCL 1.2 kernel (`goldleaf-ADR-017`) that reads batched Mode A section payloads (`ActiveSlab` slices) and writes Vanilla `SimpleBitStorage` `long[]` wire blocks (plus optional Anti-Xray Mode 1/2 obfuscation in the same pass, avoiding an intermediate `int[4096]` round-trip).
  - Scheduled exclusively under `GoldLeafWorkloadArbiter` `PriorityLane.P2_STEADY_STATE_IO_NET` with bounded micro-batch leases (`<= compute.arbiter.p2-max-dispatch-ms`, default `2 ms`).
- **Batch Threshold & Immediate Spill:**
  - Discrete GPUs shall only dispatch to GPU when queued sections reach `compute.arbiter.wire-unpack-min-sections` (default `32` for clean wire unpack; `compute.arbiter.anti-xray-min-sections` default `16` when Anti-Xray is active) so PCIe round-trip latency (`~50–250 µs`) is amortized.
  - Unified-memory iGPUs/APUs (`goldleaf-ADR-029` §3) may apply a lower threshold (`wire-unpack-igpu-min-sections`, default `8`) because host/device memory is shared.
  - If `P0_CRITICAL_BURST` or `P1_WORLDGEN` preempts `P2`, or `OpenClFailureCircuitBreaker` is open, the batch shall spill immediately to off-tick CPU workers with zero blocking (`S-004`, `S-005`).

#### 3.4 Companion Seam: Direct VRAM-to-Wire & VRAM-Before-DMA Residency ([`goldleaf-ADR-032`](goldleaf-ADR-032-vram-before-dma-tiered-section-residency-and-compute-chaining.md))

The deferred `ClientboundLevelChunkPacketData` contract (§3.1) and `goldleaf:lca_mode_a_unpack_wire_batch` kernel (§3.3) serve as the network consumer seam for [`goldleaf-ADR-032`](goldleaf-ADR-032-vram-before-dma-tiered-section-residency-and-compute-chaining.md) (**VRAM-Before-DMA Tiered Section Residency and Multi-Consumer Compute Chaining**):

- Clean `ChunkStatus.FULL` Mode A sections held in `goldleaf-ADR-032`'s bounded `VramSectionTier` read-through cache (`compute.vram-tier.max-mb`) may be packetized directly in VRAM by `goldleaf:lca_mode_a_unpack_wire_batch` and DMAed straight into a pinned Netty-wrappable host buffer without CPU voxel decode or host-to-GPU re-upload.
- Broader VRAM-before-DMA policies—including pre-DMA worldgen metadata chaining (heightmaps and static `PathType` masks), moving-frontier `lightEdgeCheck` pre-filtering, pack-once fan-out, OS-style VRAM kernel loading for appendable plugin programs (`ComputeService`), deferred outer-ring residency policies, and unified-memory iGPU zero-DMA collapse—are specified canonically in [`goldleaf-ADR-032`](goldleaf-ADR-032-vram-before-dma-tiered-section-residency-and-compute-chaining.md).
- `goldleaf-ADR-031` remains strictly focused on the hardware-agnostic bidirectional codec and host `ActiveSlab` RAM/Disk sink contract so CPU-only and GPU hosts share identical semantics (`S-001`, `S-004`, `S-005`).

---

### 4. Configuration Surface & Arbiter Spill Rules

All knobs live under `config/goldleaf.yml` with fail-closed validation bounds (`S-004`):

| Config Key | Default | Bounds / Fail-Closed Rule | Behavior |
|---|---:|---|---|
| `network.off-tick-chunk-packet-encoding` | `true` | `boolean` | Enables deferred off-tick `ClientboundLevelChunkPacketData` encoding (`ready = false -> true`) on `GoldLeaf-ChunkEncode-*` workers for clean (non-Anti-Xray) chunk sends. Coexists cleanly with the existing `network.anti-xray-off-tick-encoding` (`GoldLeafConfig.network.antiXrayOffTickEncoding`) toggle, which continues to govern Paper Anti-Xray off-tick encoding. |
| `compute.arbiter.autosave-lca-pack-direct-slab` | `true` | `boolean` | Routes both GPU and CPU Mode A packers directly into `GoldLeafActivePinnedArena.ActiveSlab` (`SectionPackSink`) with zero heap `LcaModeABlockSection` copy. |
| `compute.arbiter.autosave-lca-pack-coalesce-disk-saves` | `true` | `boolean` (auto-bypassed on CPU-only hosts) | Enables cross-chunk disk-save coalescing (`<= 64` sections / `<= 2 ms` deadline) in `AutosaveLcaPackCoordinator`. |
| `compute.arbiter.wire-unpack-gpu-enabled` | `false` | `boolean` (opt-in until `Gate 10` passes) | Enables `goldleaf:lca_mode_a_unpack_wire_batch` under `P2_STEADY_STATE_IO_NET`. |
| `compute.arbiter.wire-unpack-min-sections` | `32` | `>= 1` (clamped if `< 1`) | Minimum queued sections to dispatch clean wire unpack onto a discrete GPU. |
| `compute.arbiter.anti-xray-min-sections` | `16` | `>= 1` (clamped if `< 1`) | Minimum queued sections to dispatch Anti-Xray Mode 1/2 wire unpack onto a discrete GPU. |
| `compute.arbiter.wire-unpack-igpu-min-sections` | `8` | `>= 1` (clamped if `< 1`) | Minimum queued sections for host-staged wire unpack on unified-memory iGPUs/APUs (`goldleaf-ADR-029`). |

*(VRAM residency budget and VRAM-chained consumer knobs live under `compute.vram-tier.*` in [`goldleaf-ADR-032`](goldleaf-ADR-032-vram-before-dma-tiered-section-residency-and-compute-chaining.md).)*

**Arbiter & Circuit-Breaker Contract (`goldleaf-ADR-027`, `S-004`):**
- Both Pack (`goldleaf:lca_mode_a_pack_sections`) and Unpack (`goldleaf:lca_mode_a_unpack_wire_batch`) GPU dispatches share `PriorityLane.P2_STEADY_STATE_IO_NET` and never starve `P0_CRITICAL_BURST` or `P1_WORLDGEN`.
- On any OpenCL dispatch error, timeout, invalid payload header, or open `OpenClFailureCircuitBreaker`, execution fails closed to Tier 1 C11 / Tier 0 Java, logs `WARN`, and preserves bit-exact vanilla parity (`S-001`, `S-004`).
- On CPU-only hosts (`!isGpuPackingActive()`), GPU coalescers and arbiter locks short-circuit via cached volatile flags with zero OpenCL dependency, zero coalescing delay, and unpinned direct `ByteBuffer` `ActiveSlab` allocations.

---

### 5. Phased Implementation Roadmap

Implementation shall proceed in four priority-ordered rollout stages, each independently shippable and verified against `Gate 10` before enabling defaults. Stage D is decoupled from Stage C so speculative CPU SIMD work never blocks the GPU wire-unpack seam:

1. **Stage A (P0 — Immediate) — Off-Tick Deferred Packet Encoding + Zero-Allocation CPU Mode A Wire Encoder — *Implemented*:**
   - Implemented deferred `ClientboundLevelChunkPacketData` / `ClientboundLevelChunkWithLightPacket` (`ready = false -> true`), `DefaultOffTickChunkPacketController` clean-send off-tick dispatch, and `ThreadLocal<WireScratch>` zero-alloc `writeCleanWire` + direct flat-bitpack streaming in `GoldLeafOffHeapModeABlockSectionBacking`, followed by a 4,096-slot 4-way `ReadCache` with admission filter and bulk off-heap payload copy to eliminate Delta-Roaring random-read thrashing on region tick threads.
   - Live 8-bot `32 b/s` `VD=10` cold-reload JFR verification reduced `goldleaf-gpu` hottest-region `msptMed` from `49.4 ms` to `35.1 ms` and `msptMax` from `52.7 ms` to `35.9 ms` (below stock Folia `37.6 ms`) with `0.0%` elytra-wall rate, `0` kicks/errors, and all 6 `GoldLeaf-ChunkEncode-*` workers combined consuming `1.2%` of total JVM CPU (`0.7%` on region tick threads).
2. **Stage B (P1 — Immediate) — Shared `ActiveSlab` Pack-End Sink (`SectionPackSink`) + Cross-Chunk Disk Coalescing — *Implemented*:**
   - Implemented `SectionPackSink` (`ATTACH_RAM`, `FLUSH_DISK`, `ATTACH_RAM_AND_FLUSH_DISK`), dual-counter `gatherWritePinCount` reclamation in `GoldLeafActivePinnedArena.ActiveSlab`, zero-heap-copy `AutosaveLcaPackCoordinator#packBatchToSlab`, bounded cross-chunk disk-save coalescing (`<= 64` sections / `<= 2 ms`), and `GoldLeafSectionLifecycleManager` / `LcaDirectSectionSerializer` wiring.
   - Verified with `AutosaveLcaModeAPackTest`, `ZeroCopyGpuDmaActivationTest`, and the live 12-bot autosave A/B benchmark (`scripts/bench_goldleaf_smp_autosave_ab.py`, `109,156` coordinator GPU-packed sections, `0` errors).
3. **Stage C (P2 — Conditional on Post-Stage-A Profiling) — GPU Batch Wire Unpack (+ Anti-Xray) — *Deferred (Not Implemented)*:**
   - Post-Stage-A JFR profiling confirmed off-tick CPU wire workers are not saturated (`1.2%` total JVM CPU across 6 workers), so GPU batch wire unpack (`goldleaf:lca_mode_a_unpack_wire_batch`) remains deferred unless future Anti-Xray Mode 2 or multi-bot login/teleport storm profiling demonstrates CPU worker saturation.
   - Config keys (`compute.arbiter.wire-unpack-gpu-enabled`, `wire-unpack-min-sections`, `anti-xray-min-sections`, `wire-unpack-igpu-min-sections`) are present in `GoldLeafConfig` with `wire-unpack-gpu-enabled: false` by default; the OpenCL wire-unpack kernel and [`goldleaf-ADR-032`](goldleaf-ADR-032-vram-before-dma-tiered-section-residency-and-compute-chaining.md) Stage 3 VRAM wire seam are not implemented.
4. **Stage D (P3 — Opportunistic, Independent) — Tier 1 C11/SIMD Mode A Packer (`libgoldleaf_native`) — *Deferred (Not Implemented)*:**
   - Independent of Stage C and `goldleaf-ADR-032`. Remains deferred pending CPU-only autosave profiling demonstrating a bottleneck that clears the `>= 1.15×` speedup vs. JDK 25 C2 (`goldleaf-ADR-028` `Gate 10`) and ASan/UBSan bar (given the `0.94×` AVX2 Hilbert-scatter precedent in `goldleaf-ADR-028` §5).

---

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Separate heap `LcaModeABlockSection` buffers for RAM compaction and disk autosave** | Forces duplicate heap allocations and copies when a dirty section is both compacted for RAM and persisted to `.lca`, forfeiting `goldleaf-ADR-030` zero-copy gather-writes and increasing GC pressure during autosaves. |
| **CPU-only clean wire unpack (GPU reserved solely for Anti-Xray)** | Handles steady elytra flights well, but leaves login storms, mass teleports, and high-player-count hubs CPU-bound even when a dGPU sits idle under `P2_STEADY_STATE_IO_NET`. |
| **Keep synchronous tick-thread encoding and throttle `PlayerChunkSender` burst rate** | Artificial send-rate throttling degrades player-perceived chunk pop-in and elytra lookahead without removing `new int[4096]` allocations or Mode A decode CPU cost from region tick threads (`S-005`). |
| **Always store active chunks exclusively in VRAM (no host-RAM backing)** | Breaks Folia tick-thread `getBlockState()`, `StarLightEngine`, physics, and `FEATURES` (`3×3` `WorldGenRegion`), where synchronous PCIe readbacks on CPU reads would catastrophically violate `S-005`. |

---

## Consequences

- **Positive:**
  - **Unified RAM/Disk Sink:** Switching between Save-to-RAM, Save-to-Disk, and Save-to-Both becomes a single `SectionPackSink` flag over `ActiveSlab` with zero Java heap materialization for both CPU and GPU backends.
  - **Higher GPU Autosave Utilization:** Cross-chunk disk-save coalescing lets `LcaDirectSectionSerializer` consistently hit GPU micro-batch thresholds (`>= 16` sections) instead of spilling single-chunk saves to CPU.
  - **Smooth Region MSPT on Elytra & Reload Flights:** Moving `Mode A -> Vanilla Wire` off the region tick thread onto zero-alloc off-tick workers removes the `~19–34 ms` hottest-region MSPT spike observed in the 8-bot reload benchmark on both CPU-only and GPU servers.
  - **Elastic CPU/GPU Load Balancing:** Large chunk-send storms, Anti-Xray bursts, and autosave flushes dynamically rebalance across CPU and GPU under `GoldLeafWorkloadArbiter` without starving `P1_WORLDGEN` or breaking CPU-only hosts.
- **Negative / Trade-offs:**
  - **Memory Overhead:** `ThreadLocal<WireScratch>` adds `~22 KiB` per worker/tick thread (`~132 KiB` across 6 workers), and deferred packets hold lightweight `SectionEncodeSnapshot` references (`ActiveSlab` leases + cloned dirty overlays) until off-tick encoding finishes.
  - **Lifecycle Complexity:** `ActiveSlab` must enforce dual-consumer reclamation (`liveRefCount` SMR + `gatherWritePinCount` I/O pins) and strict region-thread `sectionEpoch` fencing on `ATTACH_RAM_AND_FLUSH_DISK`.
  - **Opt-In GPU Unpack Discipline:** GPU wire unpack (`wire-unpack-gpu-enabled`) remains off by default until Stage C proves net latency and throughput gains over zero-alloc off-tick CPU workers on real multi-bot benchmarks (with VRAM residency governed separately by [`goldleaf-ADR-032`](goldleaf-ADR-032-vram-before-dma-tiered-section-residency-and-compute-chaining.md)).

---

## Verification Gates (Mandatory `Gate 10` & Anti-Regression Contract)

Every implementation stage of `goldleaf-ADR-031` shall satisfy these mechanical verification gates before promotion:

1. **Bit-Exact Wire & Disk Parity (`S-001`):**
   - Deferred off-tick `ClientboundLevelChunkWithLightPacket` bytes shall match synchronous `ClientboundLevelChunkWithLightPacket` bytes bit-for-bit across clean Delta-Roaring, clean Flat-Bitpack, uniform, dirty-overlay, and hot `PalettedContainer` sections (`OffTickAntiXrayTest`, `ZeroCopyGpuDmaActivationTest`).
   - GPU (`LcaModeAPackKernel`), Tier 1 C11, and Tier 0 Java `ActiveSlab` Mode A frames shall round-trip identically to vanilla `BlockState` palettes across all `4,096` voxels.
2. **Zero Lease, Pin, or VRAM Leaks (`S-002`):**
   - `GoldLeafActivePinnedArena.ActiveSlab` `liveRefCount` and `gatherWritePinCount` shall return to `0` after `ATTACH_RAM`, `FLUSH_DISK`, `ATTACH_RAM_AND_FLUSH_DISK`, stale-epoch aborts, and injected I/O or worker exceptions.
3. **Fail-Closed Netty FIFO & Fault Continuity (`S-001`, `S-004`):**
   - Injected worker `RuntimeException` / `Error` during deferred packet encoding shall log `WARN`, never publish a `null` or truncated `buffer` (`ready = true` only after valid Tier 0 Java fallback `completeDeferredBuffer(...)`, or clean connection disconnect if fallback also fails), release all `ActiveSlab` snapshot leases, and invoke `flushChannel()` in `finally` with zero head-of-line stalls.
   - Injected `IOException` on `FLUSH_DISK` during `ATTACH_RAM_AND_FLUSH_DISK` shall keep the chunk marked unsaved on disk (`S-004`) while releasing `gatherWritePinCount` to `0`.
   - Injected OpenCL dispatch failure or open `OpenClFailureCircuitBreaker` shall spill cleanly to CPU with zero dropped chunks or corrupt packets.
4. **Live Hardware Benchmark Acceptance (`goldleaf-ADR-019`, `Gate 10`):**
   - **Stage A:** Re-running `scripts/bench_goldleaf_bot_chunks.py` (8 flying bots, `32 b/s`, `VD=10`, Phase 2 cold-restart reload) shall reduce hottest-region MSPT on both `goldleaf-cpu` and `goldleaf-gpu` below stock `folia-26.3` (`34.6 ms`) while maintaining `>= 9.95/10` lookahead, `0.0%` elytra-wall rate, and `0` kicks/errors.
   - **Stage B:** Live 12-bot autosave (`scripts/bench_goldleaf_smp_autosave_ab.py`) shall verify `0` heap `LcaModeABlockSection` staging copies on `ATTACH_RAM_AND_FLUSH_DISK` and increased GPU disk-save batch hit rate.
   - **Stage C:** GPU batch wire unpack shall demonstrate measurable P95 send-latency or CPU-core savings under multi-bot login/teleport storm or Anti-Xray Mode 2 load with zero `P1_WORLDGEN` regression.
   - **Stage D:** C11/AVX2 Mode A packer shall pass clang ASan + UBSan and measure `>= 1.15×` speedup vs. JDK 25 C2 before default enablement.

---

## References

- **Pack-End Storage & Compute:**
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/GoldLeafWorkloadArbiter.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/LcaModeAPackKernel.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/AutosaveLcaPackCoordinator.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafActivePinnedArena.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafSectionLifecycleManager.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/LcaDirectSectionSerializer.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/nativeaccel/GoldLeafLcaNativeCodecProvider.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/nativeaccel/GoldLeafNativeBridge.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/worldgen/OpenClFailureCircuitBreaker.java`
- **Unpack-End Wire & Network:**
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafOffHeapModeABlockSectionBacking.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/DefaultOffTickChunkPacketController.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/OffTickChunkPacketController.java`
  - `GoldLeaf/folia-server/src/minecraft/java/net/minecraft/network/protocol/game/ClientboundLevelChunkPacketData.java`
  - `GoldLeaf/folia-server/src/minecraft/java/net/minecraft/network/protocol/game/ClientboundLevelChunkWithLightPacket.java`
  - `GoldLeaf/folia-server/src/minecraft/java/net/minecraft/server/network/PlayerChunkSender.java`
- **Benchmarks & Tests:**
  - `scripts/bench_goldleaf_bot_chunks.py`
  - `scripts/bench_goldleaf_smp_autosave_ab.py`
  - `GoldLeaf/folia-server/src/test/java/dev/leafcraft/goldleaf/network/OffTickAntiXrayTest.java`
  - `GoldLeaf/folia-server/src/test/java/dev/leafcraft/goldleaf/worldgen/ZeroCopyGpuDmaActivationTest.java`
- **Related ADRs:**
  - [`goldleaf-ADR-005`](goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md)
  - [`goldleaf-ADR-009`](goldleaf-ADR-009-entity-tracker-scaling-off-tick-packet-encoding-and-lca-anti-xray-spi.md)
  - [`goldleaf-ADR-017`](goldleaf-ADR-017-typed-ast-ir-opencl-worldgen-pipeline-and-throughput-envelope.md)
  - [`goldleaf-ADR-027`](goldleaf-ADR-027-steady-state-gpu-cpu-workload-arbiter-and-non-worldgen-offload.md)
  - [`goldleaf-ADR-028`](goldleaf-ADR-028-native-c11-simd-accelerator-boundary-via-jdk25-ffm.md)
  - [`goldleaf-ADR-029`](goldleaf-ADR-029-ir-generated-native-cpu-worldgen-and-heterogeneous-accelerator-roadmap.md)
  - [`goldleaf-ADR-030`](goldleaf-ADR-030-true-zero-copy-gpu-dma-and-disk-to-active-memory-activation.md)
  - [`goldleaf-ADR-032`](goldleaf-ADR-032-vram-before-dma-tiered-section-residency-and-compute-chaining.md)

- **External Libraries & Specifications:**
  - E. Biggers, [`ebiggers/libdeflate`](https://github.com/ebiggers/libdeflate) (MIT; runtime-loaded native whole-buffer DEFLATE/zlib acceleration).
  - OpenJDK [JEP 454: Foreign Function & Memory API](https://openjdk.org/jeps/454).
  - Khronos Group, [The OpenCL Specification](https://registry.khronos.org/OpenCL/specs/unified/html/OpenCL_API.html).
