# goldleaf-ADR-040: Full `.lca`-Native Chunk Residency (`Sparse LcaNativeChunk`), Zero-Hydration Outer Visual-Horizon Streaming, and Direct Live Slab C11 Compute

- **Status:** Accepted (Implemented — Strict Mode A, Direct C11 `DELTA_ROARING` & Zero-Hydration Visual Streaming Default-On)
- **Date:** 2026-12-09
- **Deciders:** LeafCraft Engineering (`GoldLeaf`)
- **Related ADRs:** `goldleaf-ADR-001`, `goldleaf-ADR-005`, `goldleaf-ADR-008`, `goldleaf-ADR-009`, `goldleaf-ADR-013`, `goldleaf-ADR-014`, `goldleaf-ADR-028`, `goldleaf-ADR-030`, `goldleaf-ADR-031`, `goldleaf-ADR-035`, `goldleaf-ADR-037`, `goldleaf-ADR-038`, `goldleaf-ADR-039`, `leafanvil-ADR-002`, `anvil-api-ADR-001`

---

## 1. Context & Architectural Motivation

Despite `goldleaf-ADR-005` and `goldleaf-ADR-030` establishing `.lca` Mode A as GoldLeaf's native disk and active-memory representation, live `bamboo` profiling (`jcmd GC.class_histogram`, JFR, and `@source` audits) showed that three structural hydration leaks remained in the runtime:

1. **Eager per-chunk Mojang wrapper hydration (`~290+` heap objects/chunk):** Even on the zero-copy `.lca` disk-load path (`LcaDirectSectionSerializer#activateDirectOffHeapChunk`), GoldLeaf eagerly constructed `24 × LevelChunkSection`, `24 × ShortList`, `24 × PalettedContainer<BlockState>`, `24 × PalettedContainer<Holder<Biome>>`, and `52 × SWMRNibbleArray` per chunk.
2. **Active-zone Java-heap `SimpleBitStorage` & on-heap `byte[]` compaction bailouts:** Crossing `lca-hot-promote-read-threshold` (`2,048` reads) on a `Delta-Roaring` section or `lca-hot-promote-dirty-threshold` (`64` unique edits) permanently unpacked `.lca` sections back to Java-heap `SimpleBitStorage` `long[]` arrays (`PalettedContainer#paper$promoteColdBackingToMutable()`), while `GoldLeafOffHeapModeABlockSectionBacking#compactDirtyOffThread()` emitted on-heap `GoldLeafModeABlockSectionBacking` `byte[]` frames and `GoldLeafSectionLifecycleManager` only compacted dirty overlays on chunk downgrade.
3. **Outer visual-horizon chunk hydration & duplicate C11 shadow tiles:** `RegionizedPlayerChunkLoader` issued `PLAYER_TICKET` and hydrated full `NewChunkHolder`, `LevelChunk`, and `ThreadedRegionizer` entries for visual-only outer-ring chunks (`> simulation-distance`), and `SectionVoxelTileArena` allocated duplicate `2 KiB` off-heap shadow tiles over `PalettedContainer`s instead of reading live pinned `.lca` Mode A `FLAT_BITPACK` slabs directly.

Bukkit/Paper plugin API compatibility (`CraftChunk`, `CraftBlock`, `CraftChunkSnapshot`, `ChunkData`) depends on method contracts rather than keeping Mojang's eager internal heap object graphs materialized for untouched sections.

---

## 2. Decision

Under GoldLeaf's **effortful, test-backed Hybrid Engine Fork** charter (`goldleaf-ADR-001` Amendment 2026-12-09), we intentionally own and replace Mojang's chunk residency and visual-horizon streaming internals where they impose structural JVM ceilings, unifying disk, active memory, network wire streaming, and C11 native compute around `.lca` Mode A across three interlocking pillars. Clean Layer 1/Layer 2 SPI modularity (`GL-PATCH-001`), vanilla technical parity (`goldleaf-ADR-008`, `ADR-013`, `ADR-014`), and deterministic resource teardown (`S-002`, `S-004`, `S-005`) are preserved and verified mechanically across every pillar:

### Pillar 1 — `Sparse LcaNativeChunk` & Off-Heap `FLAT_BITPACK` Active Residency (Default-On)
- **Layer 1 SPI & Layer 2 Descriptor:** Introduce `ca.spottedleaf.moonrise.spi.SparseLcaChunkDescriptorSpi` (exposing only Layer 1 types: `ColdSectionBackingSpi<BlockState>`, `BlockState`, `FluidState`, `Holder<Biome>`, `ShortList`, `SWMRNibbleArray`, `LevelChunkSection`) implemented by `dev.leafcraft.goldleaf.storage.LcaNativeChunkDescriptor` and attached as `ChunkAccess#paper$sparseDescriptor`.
- **Zero eager section/container/nibble allocation:** `.lca`-loaded (`LcaDirectSectionSerializer#activateDirectOffHeapChunk`) and GPU-generated (`CompactVanillaSurfaceWritebackApplier`) chunks leave `ChunkAccess#sections[i]`, `blockNibbles`, and `skyNibbles` unmaterialized (`null`) until explicitly demanded. `LcaNativeChunkDescriptor` holds compact section arrays (`directBackings`, `uniformStates`, `nonEmpty`/`fluid`/`ticking`/`specialColliding` bitmasks, counts, `sectionEpochs`, lazy `ShortList[]` only where `tickingCount > 0`), compact biomes (single `Holder<Biome>` ref for uniform sections; `64 B` palette-indexed array + palette for mixed sections), and a single contiguous off-heap `NativeOffHeapAllocator.NativeBlock` (`GlobalSession`) for raw `2 KiB` Starlight light sections (`byte[lightSectionCount]` state/uniform codes, deterministically freed on chunk unload via `SectionLifecycleSpi#onChunkUnloaded(...)` or upon Starlight materialization, with `Cleaner` backstop per `S-002`).
- **Zero-materialization hot paths & HotSpot C2 `<= 35 B` inline gate:** Route `LevelChunk#getBlockStateFinal`, `LevelChunk#getFluidState`, `ChunkAccess#getNoiseBiome` / `setNoiseBiome` / `getHighestFilledSectionIndex`, `CollisionUtil#getCollisionsForBlocksOrWorldBorder`, `ServerLevel#optimiseRandomTick` (iterating only set bits of `tickingSectionBitmask`), `StarLightInterface#getSkyLightValue` / `getBlockLightValue`, `ClientboundLevelChunkPacketData`, `DeferredChunkSectionCodec`, and `LcaDirectSectionSerializer` directly through `paper$sparseDescriptor`. Keep `LevelChunk#getBlockStateFinal`, `LevelChunkSection#getBlockState`, and `PalettedContainer#get(int)` strictly `<= 35` bytecode bytes (enforced mechanically via JDK 25 `java.lang.classfile.ClassFile`).
- **Lazy NMS/Bukkit/Starlight materialization:** `ChunkAccess#getSection(int)` materializes only the requested `LevelChunkSection` bound to `paper$directBacking` / `paper$uniformState` (`states == null` until `section.getStates()` is invoked); `ChunkAccess#getSections()` materializes any remaining `null` slots; `ChunkAccess#starlight$getBlockNibbles()` / `starlight$getSkyNibbles()` lazily materialize `SWMRNibbleArray[26]` and release the consumed off-heap light slice cleanly.
- **Strict off-heap `BLOCK_MODE_FLAT_BITPACK` active residency (`storage.lca-active-strict: true` default; renamed from `lca-active-mode-a-strict` under `goldleaf-ADR-045`):** Add C11 `gl_lca_pack_ordinals_flat_bitpack` (with Java fallback) and `GoldLeafOffHeapBlockSectionBacking#encodeFlatBitPackToActiveSlab(...)` into `GoldLeafActivePinnedArena.ActiveSlab`. Fix `compactDirtyOffThread()` to emit off-heap `ActiveSlab` slices instead of on-heap `byte[]`. When strict mode is active, crossing hot-read or active-dirty thresholds enqueues non-blocking off-tick `ActiveSlab` `FLAT_BITPACK` compaction via `SectionLifecycleSpi#enqueueActiveOffHeapRepack(...)`, publishing swaps via `VarHandle` release/acquire under `sectionEpoch` fencing (updating both `paper$sparseDescriptor` and any lazily materialized `LevelChunkSection`/`PalettedContainer`, and releasing aborted leases cleanly per `S-002`).

### Pillar 2 — Zero-Hydration Outer Visual-Horizon `.lca` -> Wire Streamer (Default-On / Opt-Out)
- **Non-blocking presence bitsets (`:anvil-api`, `S-005`):** Add `LcaRegionFileStorage.PresenceState` (`PRESENT`, `ABSENT`, `UNKNOWN_COLD_REGION`) and lock-free `ConcurrentHashMap<Long, long[]>` (`16 longs = 1,024 bits` per `32×32` region) queried via `tryCheckPresenceNonBlocking(int chunkX, int chunkZ)` with zero tick-thread disk I/O, updated on archive open, chunk write/delete, and region close.
- **Layer 1 `DirectVisualStreamSpi` & Layer 2 `DirectLcaVisualStreamer`:** Bounded daemon worker pool (`GoldLeaf-DirectLcaStream-N`, shut down cleanly in `GoldLeafBootstrap`, `S-002`) with per-worker `ThreadLocal` encode scratch (`DSN-1`). Reads `DirectOffHeapChunkView` + `LcaDecodedChunkMeta` off-tick, verifies `status == FULL && isLightOn`, applies a strict Vanilla `BlockEntity#getUpdateTag()` allowlist (stripping container/command/book/bee/PDC NBT and falling back to Moonrise for complex stateful block entities such as `vault`, `trial_spawner`, `brushable_block`, `shelf`, or unknown IDs, `S-004`), encodes directly into vanilla `ClientboundLevelChunkWithLightPacket` (via `ClientboundLevelChunkPacketData#createFromDirectEncoded(...)` + `ClientboundLightUpdatePacketData`), releases off-heap leases in `try/finally`, and dispatches both Netty send and ghost registration on the player's owning region thread after re-verifying `sessionGeneration` (`F-001..F-003`, zero dimension-switch packet race).
- **`RegionizedPlayerChunkLoader` integration:** Add `CHUNK_TICKET_STAGE_DIRECT_LCA_PENDING = 7` (mapped to `MAX_TICKET_LEVEL + 1`, zero `PLAYER_TICKET`, zero `NewChunkHolder`, zero `LevelChunk`, zero `ThreadedRegionizer`). Automatically bypasses direct streaming whenever `chunkPacketBlockController != NO_OPERATION_INSTANCE` or any `PlayerChunkLoadEvent` listener is registered, preserves `ABSENT` fresh-worldgen outer load halos, deduplicates `preservedClientChunks` across silent Folia/Quicksilver halo transfers, emits section-epoch-aligned recall digests, and wakes stationary viewers in O(1) (`GhostViewRingTracker#hasAnyInvalidated()`) to recall mutated outer chunks live (`S-004`, `S-005`).

### Pillar 3 — Direct Live Slab Reads for C11 Native Compute
- **RAII-pinned live slab descriptors (`DSN-2`, `S-002`):** Lazily allocate a `256`-byte off-heap `paletteFlagLut` (`NativeBlock`) and unified 8-byte `OffHeapDirtyOverlay` (`goldleaf-ADR-045`) on `GoldLeafOffHeapBlockSectionBacking`, freed deterministically via `QsbrReclaimer` / lease release / `Cleaner`. Expose `tryPinForNativeRead(...)` reusing `tryPinForGatherWrite()` / `releaseGatherWritePin()` (`ActiveSlab#tryPinForIo()` / `releaseIoPin()` under `gatherPinEvacLock`).
- **C11 `GlLiveSectionDesc` ABI (`goldleaf_native.h`, `goldleaf_native_core.c`):** Extend `GlVoxelGridView` with optional `const GlLiveSectionDesc* live_descs` (`GL_TILE_MODE_EMPTY`, `GL_TILE_MODE_NIBBLE_2KIB`, `GL_TILE_MODE_LIVE_FLAT_BITPACK`, `GL_TILE_MODE_UNIFORM`, `GL_TILE_MODE_LIVE_DELTA_ROARING`) and inline `gl_sample_voxel_flags(...)` used by both `gl_voxel_astar_walk` and fused `K5` (`gl_entity_slab_eval_k1k2k3_range`).
- **Zero-materialization `SectionVoxelTileArena`:** Inspect `ChunkAccess#paper$getDirectBacking(sectionIdx)` and `paper$getUniformState(sectionIdx)` directly (zero `LevelChunkSection` materialization and zero duplicate `2 KiB` shadow tiles for live `FLAT_BITPACK` and uniform sections), unconditionally releasing all acquired `ActiveSlab` pins in `finally`.

---

## 3. Configuration Bounds (Fail-Closed)

| Key (`config/goldleaf.yml`) | Type | Default | Valid Range |
|---|---|---:|---|
| `storage.lca-active-strict` | `boolean` | `true` | `true` / `false` |
| `storage.direct-lca-visual-streaming` | `boolean` | `true` | `true` / `false` |
| `storage.direct-lca-stream-workers` | `int` | `2` | `[1, 16]` |
| `storage.direct-lca-stream-max-inflight-per-player` | `int` | `32` | `[2, 64]` |
| `storage.direct-lca-stream-max-inflight-global` | `int` | `256` | `[16, 2048]` |

---

## 4. Parity, Concurrency & Safety Invariants

- **Vanilla & Bukkit/Paper Parity (`ADR-008`, `ADR-013`, `ADR-014`):** `CraftChunk`, `CraftBlock`, `CraftChunkSnapshot`, `/fillbiome`, Starlight lighting, Anti-Xray, random ticks, collisions, heightmaps, block entities, and mob pathfinding match vanilla identically.
- **HotSpot C2 Inline Gate:** `LevelChunk#getBlockStateFinal`, `LevelChunkSection#getBlockState`, and `PalettedContainer#get(int)` shall remain `<= 35` bytecode bytes.
- **Memory & Threading Safety (`F-001..F-003`, `S-002`, `S-004`, `S-005`):** Zero blocking disk I/O on tick threads; release/acquire publication on backing swaps with safe lease retirement; RAII `ActiveSlab` pinning for native C11 reads; idempotent `releaseOffHeapResources()` on chunk unload + `Cleaner` safety net; zero cross-thread mutation of `PlayerChunkLoaderData` or `LcaNativeChunkDescriptor`.
- **Layer 1 Boundary (`ADR-001`, `GL-PATCH-001`):** Zero `dev.leafcraft.goldleaf.*` imports inside Layer 1 Minecraft/Moonrise/Paper patches; all bridges pass exclusively through `ca.spottedleaf.moonrise.spi.*` / `io.papermc.paper.*`.
- **Anti-Regression — No Full 4,096-Voxel Decode on Hot Reads (Amendment 2026-12-10, `goldleaf-ADR-030`, `anvil-api-ADR-007`):** Active `.lca` Mode A `DELTA_ROARING` sections shall **not** expand read-triggered full-section `promoteToOffHeapFlatBitPack` (`materializeRuntimeVoxels` 4,096-voxel decode + repack) across hydrated simulation sections to hide read latency. Full-section decode shifts CPU/memory pressure into repack workers and slab churn; read latency shall instead be addressed structurally at the container/word index layer (accumulated counts for selective caching, binary-search / packed word lookup, zero per-byte FFM session overhead, and native C11 `DELTA_ROARING` sampling).
- **Fresh Outer-Ring Parity & Default Tuning (Amendment 2026-12-11):** Raised `storage.direct-lca-stream-max-inflight-per-player` from `16 -> 32` (covering a full `vd=16` `33`-chunk leading edge in one tick) and paired `direct-lca-visual-streaming: true` with `storage.ghost-view-ring-enabled: true` (`max-evictions-per-tick: 32`) plus untouched fresh outer-ring post-send eviction into off-tick zero-copy `.lca` unload (`goldleaf-ADR-038`). Verified live on 4-bot `48 b/s` `vd=16` `sim=10` ZGC flight (`409.0–416.6 ch/s` cold reload, `16.00/16` lookahead, `0` heap staging copies, `-31.8%` to `-32.2%` live heap vs. Stock Folia, `0` errors) and `vd=16` Paperclip soak + `SIGKILL` recovery + `--verify` (`3,385/3,385` chunks, `0` corrupt, `78.02%` disk savings).

## Invariants & Prohibitions

- **GOAL-GL-040-1 (Zero-Hydration Visual Streaming & Sparse `.lca` Residency):** `LcaNativeChunkDescriptor` (`SparseLcaChunkDescriptorSpi`) and `DirectLcaVisualStreamer` (`DirectVisualStreamSpi`) remain default-on (`storage.lca-active-strict = true`, `storage.direct-lca-visual-streaming = true`) with zero Layer 2 imports inside `ca.spottedleaf.moonrise.spi`.
- **PROHIBIT-GL-040-1 (No Layer 2 Leak Into Moonrise SPIs):** `ca.spottedleaf.moonrise.spi` interfaces shall never import `dev.leafcraft.goldleaf.*` (`GL-PATCH-001`). [forbid-pattern: import dev.leafcraft.goldleaf in GoldLeaf/folia-server/src/main/java/ca/spottedleaf/moonrise/spi/**]

```adr-contract
contract_version: 1
scope:
  - "GoldLeaf/folia-server/src/main/java/ca/spottedleaf/moonrise/spi/**"
  - "GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/**"
  - "GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/**"
require:
  - symbol: "LcaNativeChunkDescriptor"
  - symbol: "DirectLcaVisualStreamer"
  - symbol: "SparseLcaChunkDescriptorSpi#sectionCount() -> int"
  - symbol: "DirectVisualStreamSpi#isEnabled() -> boolean"
  - test_binding:
      goal: "GOAL-GL-040-1"
      tests: ["SparseLcaNativeChunkTest", "DirectLcaVisualStreamerTest"]
forbid:
  - import:
      from: "GoldLeaf/folia-server/src/main/java/ca/spottedleaf/moonrise/spi/**"
      to: ["dev.leafcraft.goldleaf.*"]
```


---

## References

- Related ADRs: [`goldleaf-ADR-005`](goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md), [`goldleaf-ADR-028`](goldleaf-ADR-028-native-c11-simd-accelerator-boundary-via-jdk25-ffm.md), [`goldleaf-ADR-030`](goldleaf-ADR-030-true-zero-copy-gpu-dma-and-disk-to-active-memory-activation.md), [`goldleaf-ADR-038`](goldleaf-ADR-038-tiered-ghost-residency-and-cpu-entity-collapse.md), [`goldleaf-ADR-045`](goldleaf-ADR-045-unified-zero-copy-chunk-residency-and-single-pass-native-wire-pipeline.md)
- External Literature & Platform Specifications:
  - S. Chambi, D. Lemire, O. Kaser, & R. Godin, *"Better bitmap performance with Roaring bitmaps,"* *Software: Practice and Experience*, 46(5):709–719, 2016, [DOI: 10.1002/spe.2325](https://doi.org/10.1002/spe.2325) / [arXiv:1402.6407](https://arxiv.org/abs/1402.6407).
  - OpenJDK [JEP 454: Foreign Function & Memory API](https://openjdk.org/jeps/454).
  - [`PaperMC/Folia`](https://github.com/PaperMC/Folia) & [`Tuinity/Moonrise`](https://github.com/Tuinity/Moonrise) (`RegionizedPlayerChunkLoader`).
