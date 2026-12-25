# goldleaf-ADR-030: True Zero-Copy GPU DMA and Symmetric Disk-to-Active-Memory `.lca` Activation

- **Status:** Accepted (Implemented: Strict Mode A & Direct C11 `DELTA_ROARING` Verified)
- **Date:** 2026-11-27
- **Applies To:** GoldLeaf `:folia-server` (`dev.leafcraft.goldleaf.worldgen`, `dev.leafcraft.goldleaf.storage`, `dev.leafcraft.goldleaf.network`, `net.minecraft.world.level.chunk.LevelChunkSection`) + `:anvil-api` `1.0.1`+ (ICD `0x0003` / v3)
- **Related ADRs:** [`goldleaf-ADR-005`](goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md), [`goldleaf-ADR-017`](goldleaf-ADR-017-typed-ast-ir-opencl-worldgen-pipeline-and-throughput-envelope.md), [`goldleaf-ADR-019`](goldleaf-ADR-019-reproducible-multi-fork-benchmark-harness-and-vanilla-parity-gate.md), `anvil-api-ADR-007`
- **Safety / Threading Invariants:** `S-002`, `S-004`, `S-005`, `F-001`..`F-003`

---

## Context

GoldLeaf's unified format thesis (`goldleaf-ADR-005`, `goldleaf-ADR-017`) is that **GPU VRAM output, active server chunk memory, `.lca` Mode A disk storage, and `LCA_NET_V1` wire frames share one compact binary representation** (LCA Mode A Delta-Roaring / FlatBitPack).

Earlier implementations regressed away from true zero-copy in six places:
1. **GPU → Host PCIe Staging & Fixed Stride:** `pack_sections_u8` wrote into a fixed `4096 B/section` VRAM buffer (`542.5 MiB` per 4,096-chunk run), read into a pinned staging buffer, `memcpy`'d to a wave buffer, and `DirectByteBuffer.get(byte[])` copied each section onto the Java heap.
2. **Surface Section Rejection:** `LevelChunkSection#paper$installBulkColdBacking` rejected sections containing randomly-ticking (`GRASS_BLOCK`, `LAVA`, `ICE`) or special-colliding blocks, forcing surface sections back to legacy unpacked `PalettedContainer`s.
3. **0-Client Save Read-Back Amplification:** `LcaRegionStorageProvider` re-read every newly written chunk from disk into `LcaResidencyManager` even when zero `LCA_NET_V1` clients were connected.
4. **Disk `.lca` → Memory Multi-Copy Reload:** `LcaRegionFileStorage` loaded `.lca` files into heap `byte[]`, copied each chunk out via `Arrays.copyOfRange`, and copied each section out into another `byte[]` before re-scanning section offsets.
5. **Memory → Disk `.lca` Materialization & Lock Contention:** Clean off-heap sections materialized back into heap `byte[]` (`toMaterializedModeASection()`), resolved palettes via `String[]` lookups, and assembled entire chunk frames inside `synchronized (regionLock(key))`.
6. **Silent Regression Across Sessions:** Without a dedicated ADR and mechanical tests asserting PCIe byte compaction ratios, zero-copy activation counts, and zero slab leaks, later refactors silently re-introduced intermediate copies.

---

## Decision

GoldLeaf adopts a **Symmetric Direct-to-Active-Memory Architecture** across GPU worldgen, `.lca` NVMe reload, and `.lca` NVMe persistence, staying 100% compatible with `.lca` ICD v3 (`0x0003`):

```
[GPU OpenCL VRAM] ──(1 compacted DMA, 63x smaller)──► [ActiveSlab DirectByteBuffer] ──(0 copies)──► [GoldLeafOffHeapModeABlockSectionBacking]
                                                                                                                  │  ▲
[NVMe .lca Mode A] ──(1 FileChannel.read)───────────► [ReadSlab DirectByteBuffer]   ──(0 copies)──────────────────┘  │
                                                                                                                     │
[Active Memory] ──(clean: 0-copy ByteBuffer slice + dirty: 1 off-lock compaction + prioritized int[] dict)──► [Ordered writev FileChannel.write(ByteBuffer[])] ──► [NVMe .lca Mode A]
```

### 1. GPU Direct DMA to OpenCL-Pinned Active Slabs
- **GPU Stage 8 Stream Compaction (`GpuVanillaSurfaceCompiler`):** `pack_sections_u8` (`PACK_U8_V6_COMPACT_STREAM_DR`) compacts non-uniform sections via `atomic_add` into a contiguous variable-length VRAM stream (`0 B` for air/uniform, `32 B + dr_len` for Delta-Roaring, `flat_bytes + 88 B` for Packed-4bit, `4096 B` for Raw-u8).
- **Direct DMA into Active Memory (`goldleaf_opencl.c` + `GoldLeafActivePinnedArena`):** `nativeAllocPinnedSlab` allocates `16 MiB` OpenCL-pinned active slabs (`CL_MEM_ALLOC_HOST_PTR` + `clEnqueueMapBuffer` → `NewDirectByteBuffer`, bounded by `256 MiB` pinned budget with unpinned direct fallback). `nativeExecuteVramPipeline` reads `actual_stream_bytes` in a **single `clEnqueueReadBuffer` directly into the active slab offset** with zero staging buffer and zero host `memcpy`.
- **Zero-Copy Activation (`CompactVanillaSurfaceWritebackApplier` + `GoldLeafOffHeapModeABlockSectionBacking`):** Sections activate directly over `(ActiveSlab, ByteBuffer, payloadOffset, payloadLength)` with **0 `byte[]` copy**. Slabs use `Cleaner`-backed SMR lease reclamation (`STATE_ACTIVE -> STATE_RETIRED -> STATE_RECLAIMING -> STATE_POOLED / STATE_FREED`), keeping zero thread-local full-section `byte[4096]` grids pinned against retired slabs (`S-002`).

### 2. Cold Backing for Ticking/Special Blocks & O(1) Uniform Reload
- `LevelChunkSection#paper$installBulkColdBacking` accepts randomly-ticking (`GRASS_BLOCK`, `LAVA`, `ICE`) and special-colliding blocks by populating `tickingBlocks`, `tickingBlockCount`, and `specialCollidingBlocks` directly from `coldBacking.count(...)` and `coldBacking.forEachMatchingCoordinate(...)`.
- Uniform sections loaded from `.lca` construct via O(1) `LevelChunkSection.paper$createUniform(...)` without scanning 4,096 voxels.

### 3. Straight-to-Memory `.lca` Bind (`Disk -> Active Off-Heap Memory`, Zero Decode)
- **Native Format Contract:** `.lca` Mode A (Delta-Roaring and FlatBitPack) is the native active in-memory, GPU PCIe, and disk format. Clean Mode A block sections are **never decoded or unpacked** to vanilla `PalettedContainer` arrays on reload, and clean sections are **never re-encoded** on save.
- `LcaRegionStorageProvider` opens uncompressed Mode A chunks via `LcaRegionFileStorage#readDirectOffHeapChunkView(...)` (`anvil-api-ADR-007`), backed by a direct off-heap region `ByteBuffer` loaded in one `FileChannel.read` syscall, and binds them via `LcaRegionReader.DirectOffHeapChunkView#bind()` in one L1-cache-resident pass (`CachedFileHeader` 9 KiB SEC-DED + inline `CBIT T5/T6/T6b` + single-pass `paletteVoxelCounts`, **0 full-chunk heap staging copies**).
- `LcaDirectSectionSerializer#tryActivateDirectProtoChunk` (invoked directly by `ChunkLoadTask.ChunkDataLoadTask#runOffMain` before `upgradeChunkTag` / `SerializableChunkData.parse` / `SerializableChunkData.read`) resolves both inline and non-inline uniform sections via `LcaRegionReader.DirectOffHeapChunkView#resolveUniformRuntimeStateId(...)` -> `LevelChunkSection.paper$createUniform(...)`, activates non-uniform Mode A sections directly into `GoldLeafOffHeapModeABlockSectionBacking.fromDiskOffHeapSlice(...)` -> `LevelChunkSection.paper$createColdBacked(...)` (**0 `recalcBlockCounts()` scans**), and constructs `LevelChunk` + Starlight `SWMRNibbleArray[]` (`SWMRNibbleArray.createSharedFull` for full-15 sky layers and zero-clone ownership transfer for `LIGHT_ARRAY`) directly with **0 `SerializableChunkData`, 0 `DataLayer` wrappers, 0 dead `queueSectionData` calls, and 0 duplicate light-array clones**.
- `GoldLeafOffHeapModeABlockSectionBacking` builds a lazy immutable per-word `LcaDeltaRoaringReadIndex` (`R5b`, `anvil-api-ADR-007`) over off-heap `DELTA_ROARING` payloads (superseding the removed `ThreadLocal<ReadCache>` that had expanded to `4,096` full `byte[4096]` decoded grids per thread in `b74c3f4`) and exposes a 2-bit `lightOpacityHint()` cached on `LevelChunkSection#goldleaf$lightOpacityHint()` (invalidated to `0` on any `setBlockState` / `recalcBlockCounts` / `read`), allowing `StarLightEngine#getBlockState` to return canonical `STONE` or `AIR` in O(1) without touching off-heap Delta-Roaring payloads on all-opaque or all-transparent non-emitting sections. `ChunkLightTask` + `StarLightInterface#goldleaf$canSkipReloadEdgeCheck` skips redundant `checkChunkEdges` strictly when a clean `FULL` chunk and all 8 surrounding neighbors are loaded, clean, and `isLightCorrect()`.
- Mode B / legacy / corrupt entries fail closed cleanly (`S-004`) to the standard recovery path.

### 4. Zero-Copy Ordered Gather Write, Dirty-Cache Compaction & Prioritized Dynamic Dictionaries
- **Clean vs. Dirty Boundary (`LcaDirectSectionSerializer` off-lock on Moonrise I/O workers):**
  - Clean off-heap sections (`dirtyCount == 0`) emit `LcaBlockSection.DirectSectionRef` directly over their active off-heap `ByteBuffer` slice (**0 `toMaterializedModeASection()`, 0 `byte[]` copy**), holding an explicit slab I/O pin released in `finally` (`S-002`).
  - Dirty sections (`dirtyCount > 0`) run the single required dirty-overlay compaction pass off-lock right as the write payload is built.
- **Prioritized In-Memory Dictionary (`GoldLeafPrioritizedLcaDictionary`):** Dynamic, declarative, observation-driven table (zero hardcoded vanilla block or biome catalogs; seeds only `.lca` v3's slot-0 sentinels `minecraft:air` / `minecraft:plains` and learns observed vanilla/modded/datapack block states and biomes on demand) mapping runtime IDs to dense integer IDs (`int[]` lookup, zero `String[]` allocation or `LinkedHashMap` churn), incrementally synced to `LcaRegionFileStorage` via a version counter while allowing dynamic on-disk `dictSegments` extension for novel states.
- **Ordered Vectored Write:** `LcaRegionStorageProvider#startWrite` dispatches `storage.writeFreshChunkDirectOffHeapModeA(...)`, streaming framing headers + clean off-heap section slices via `FileChannel.write(ByteBuffer[])` (`writev`) while maintaining strict crash-safe ordering (`dictSegments` -> data slabs + footer canary -> pointer directory + SEC-DED syndromes).
- **0-Client Residency Gate:** `LcaRegionStorageProvider` skips post-write disk read-back and read-time `LcaResidencyManager` frame caching whenever zero `LCA_NET_V1` sessions are active.

---

## Anti-Regression Contract (Mandatory Verification Gates)

No refactor of GoldLeaf worldgen or `.lca` storage may break these mechanically tested invariants ([`ZeroCopyGpuDmaActivationTest`](../../folia-server/src/test/java/dev/leafcraft/goldleaf/worldgen/ZeroCopyGpuDmaActivationTest.java)):
1. **PCIe Compaction Ratio:** Compacted GPU voxel stream DMA bytes shall remain `< 25%` of raw `4096 B/section` on standard terrain (measured `63.59x` / `1.57%`: `8.51 MiB` vs `541.00 MiB` raw, `41,855` zero-copy sections activated across `2` slabs on live RTX 3090).
2. **Zero-Copy Activation & Zero `recalcBlockCounts()` on Reload:** Both GPU-produced and `.lca`-reloaded Mode A sections shall attach as `GoldLeafOffHeapModeABlockSectionBacking` directly over direct `ByteBuffer` slices with `DirectOffHeapChunkView.totalHeapChunkStagingCopies() == 0`, `LevelChunkSection.paper$recalcBlockCountsCalls()` delta `== 0` on direct `.lca` reload (`paper$createColdBacked`), inline L1-cache `CBIT T5/T6/T6b` verification, and `GRASS_BLOCK`/`LAVA`/`ICE` acceptance.
3. **Zero-Copy Clean Write & Dirty Compaction:** Clean off-heap sections shall write via `LcaBlockSection.DirectSectionRef` without calling `toMaterializedModeASection()`; dirty overlays shall compact losslessly before write.
4. **Zero Slab Lease Leaks (`S-002`):** Pinned slab `liveRefCount` and gather-write I/O pins shall return to `0` after GC / flush / I/O error.
5. **Zero 0-Client Post-Write Read-Backs:** `LcaRegionStorageProvider#postWriteResidencyReadBacks()` shall remain `0` when no `LCA_NET_V1` client is connected.
6. **Fail-Closed Starlight Edge-Skip & Opacity-Hint Parity:** `StarLightInterface#goldleaf$canSkipReloadEdgeCheck` shall return `false` whenever the chunk or any of its 8 neighbors is missing, `< FULL`, `!isLightCorrect()`, or `isUnsaved()`; `LevelChunkSection#goldleaf$lightOpacityHint()` shall immediately reset to `0` (`LIGHT_OPACITY_HINT_MIXED`) on any `setBlockState`, `recalcBlockCounts`, or `read`.
7. **Zero `SerializableChunkData` / Duplicate-Clone Glue on Direct `.lca` Reload:** Clean current-version `.lca` reloads shall activate `100%` via `LcaDirectSectionSerializer#tryActivateDirectProtoChunk` (`directProtoActivated == directOffHeapChunks`) without allocating `SerializableChunkData`, `DataLayer`, or duplicate `MixinWorkarounds.clone` light arrays.
8. **No Full 4,096-Voxel Decode for Hot-Read Promotion (Amendment 2026-12-10):** Read-driven acceleration of active `.lca` Mode A `DELTA_ROARING` sections shall **not** perform full 4,096-voxel decode/repack (`SimpleBitStorage` unpacking, `ThreadLocal<byte[4096]>` grids, or read-triggered `promoteToOffHeapFlatBitPack`). Hot-read throughput shall instead be improved structurally over the compressed container/word layer (accumulated container counts / cache-admission hints, binary-search or bitmask-indexed container lookup, zero per-byte FFM session overhead, and direct C11 `DELTA_ROARING` readers).

---

## Live Hardware Benchmark Evidence (`2026-11-27`, RTX 3090, `4,096` chunks, `ADR-019`)

| Fork | Sustained `EMPTY->FULL` (ch/s) | Wall (s) | Cold / Warm NVMe Reload (ch/s) | Reload Tick RTT Max (ms) | Region Disk (MiB) | Reload Telemetry (`4,624` chunks, final JAR) |
|---|---:|---:|---:|---:|---:|---|
| `goldleaf-cpu` | **505.7** | 8.10 | **1,580.2** (`2.59 s`) / - | **134.0** (cold) · **85.0** (AOT) | **28.48** (`-53.3%`) | `directProto=4,624/4,624`, `heapCopies=0`, `recalcCalls=0`, `fastNbtBypass=4,256/4,624` (`92.0%`), `lightSkip=4,356/4,624` |
| `goldleaf-gpu` | **862.4** (`+10.5%` vs `.mca`) | **4.75** | **1,707.4** (`2.40 s`) / **7,448.9** (`0.55 s`, peak **8,191.6**) | **141.0** (cold) · **50.0** (warm) | **28.36** (`-53.5%` vs `.mca`) | `directProto=4,624/4,624`, `heapCopies=0`, `recalcCalls=0`, `fastNbtBypass=4,256/4,624` (`92.0%`), `lightSkip=4,356/4,624` |
| `goldleaf-gpu-mca` | **871.6** | **4.70** | **1,744.5** (`2.35 s`) / **5,854.8** (`0.70 s`) | 168.9 (cold) · 57.4–88.3 (warm) | 61.02 | `recalcCalls=110,976` (cold) / `443,904` (4-pass), `lightSkip=4,356/4,624` |

- **Isolated `:anvil-api` 12-thread `.lca` read + zero-copy bind + inline ECC (`8,222` real chunks, `29.86 MiB`):** **`63,023 ch/s`** (`130.5 ms` wall, `0.055 ms/ch` bind warmed; `12,705 ch/s` cold 12-thread) after splitting `bindChunkMetadataDirectFromBuffer` into small C2-inlinable helpers and exposing `LcaDecodedChunkMeta.DirectNbtBuilder` for native `EXT_FLAG_DICT_STRUCTURES` / `EXT_FLAG_COLUMNAR_BLOCK_ENTITIES` materialization.
- **Native Residual Elimination (`92.0%–93.9%` `FastNBTParser` Bypass):** Binding v3 columnar ticks, sparse `PostProcessing`, `EXT_FLAG_DICT_STRUCTURES`, and `EXT_FLAG_COLUMNAR_BLOCK_ENTITIES` natively without synthesizing residual NBT eliminated `FastNBTParser` on **`4,256 / 4,624` (`92.0%`)** of cold reloaded chunks and **`17,376 / 18,496` (`93.9%`)** across multi-pass runs (up from `0%` -> `56.6%` -> `89.9%` -> `92.0%–93.9%`); the remaining chunks contain block entities/entities serialized in raw residual NBT.
- **Final-JAR JDK 25 AOT Cache & Clean Batched Reload Verification (`4,096` chunks, live RTX 3090):**
  - **JDK 25 AOT Cache Cold-Start (`-XX:AOTCache`, JEP 483/514/515, `-Xms8G -Xmx8G`, single-tick batched):**
    - `goldleaf-cpu` (`.lca`): **`2,938.8 ch/s`** (`1.394 s`, boot **`5.02 s`**, `bindMs = 1,616.1 ms`, `LIGHT = 1,361.8 ms`, **`tickRTT max = 85.0 ms`**, `directProtoActivated = 4,624/4,624`, `recalcCalls = 0`).
    - `goldleaf-gpu` (`.lca`): **`2,568.4 ch/s`** (`1.595 s`, boot `5.37 s`, `bindMs = 2,978.4 ms`, `LIGHT = 1,544.2 ms`, **`tickRTT max = 85.6 ms`**, `directProtoActivated = 4,624/4,624`, `recalcCalls = 0`).
    - `goldleaf-gpu-mca` (`.mca`): `3,046.3 ch/s` (`1.345 s`, boot `5.32 s`, `LIGHT = 804.3 ms`, `tickRTT max = 125.2 ms`, `recalcCalls = 110,976`).
    - `.lca` achieves **`-31.6%` to `-32.1%` lower max tick RTT**, faster boot (`5.02 s` vs `5.32 s`), `0` `recalcBlockCounts()` calls, and `-53.5%` disk while staying within `3.5%` of `.mca` on cold-JVM AOT burst.
  - **Clean Jitter-Free Single-Tick Batched Reload (6-Pass, No AOT, Direct `ProtoChunk` Activation + O(1) Starlight Opacity Hint):** `goldleaf-gpu` (`.lca`) verified **`directProtoActivated = 18,496 / 18,496` (`100%`)**, `recalcCalls = 0` (vs `443,904` on `.mca`), `heapStagingCopies = 0`, `fastNbtBypass = 17,376 / 18,496` (`93.9%`), beating `.mca` on every warm pass: `WARM#1` **`0.600 s` (`6,826.8 ch/s`)** vs `0.900 s` (`4,549.8 ch/s`, **`+50.0%` / `1.50×`**), peak `WARM#4` **`0.500 s` (`8,191.6 ch/s`)**, steady-state median (`WARM#3..5`) **`0.550 s` (`7,448.9 ch/s`)** vs `0.700 s` (`5,854.8 ch/s`, **`+27.2%`**), with flat **`50.0 ms` max tick RTT** across all 5 warm passes (vs `57.4–88.3 ms` on `.mca`) and cold pass **`2.399 s` (`1,707.4 ch/s`, `141.0 ms` max RTT)** matching `.mca` (`2.348 s`, `1,744.5 ch/s`, `168.9 ms` max RTT).


---

## References

- Related ADRs: [`goldleaf-ADR-005`](goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md), [`goldleaf-ADR-016`](goldleaf-ADR-016-boot-shutdown-telemetry-leyden-aot-and-plugin-warmup.md), [`goldleaf-ADR-028`](goldleaf-ADR-028-native-c11-simd-accelerator-boundary-via-jdk25-ffm.md), [`goldleaf-ADR-031`](goldleaf-ADR-031-bidirectional-cpu-gpu-section-codec-and-unified-ram-disk-sinks.md)
- External Literature & Platform Specifications:
  - S. Chambi, D. Lemire, O. Kaser, & R. Godin, *"Better bitmap performance with Roaring bitmaps,"* *Software: Practice and Experience*, 46(5):709–719, 2016, [DOI: 10.1002/spe.2325](https://doi.org/10.1002/spe.2325) / [arXiv:1402.6407](https://arxiv.org/abs/1402.6407).
  - R. W. Hamming, *"Error Detecting and Error Correcting Codes,"* *Bell System Technical Journal*, 29(2):147–160, 1950, [DOI: 10.1002/j.1538-7305.1950.tb00463.x](https://doi.org/10.1002/j.1538-7305.1950.tb00463.x) (SEC-DED `(72,64)` lineage).
  - OpenJDK [JEP 454: Foreign Function & Memory API](https://openjdk.org/jeps/454), [JEP 483](https://openjdk.org/jeps/483), [JEP 514](https://openjdk.org/jeps/514), and [JEP 515](https://openjdk.org/jeps/515).
  - Khronos Group, [The OpenCL Specification](https://registry.khronos.org/OpenCL/specs/unified/html/OpenCL_API.html).
