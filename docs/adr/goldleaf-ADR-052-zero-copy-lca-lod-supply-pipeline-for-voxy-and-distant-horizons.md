# goldleaf-ADR-052: Zero-Copy `.lca` LOD Supply Pipeline (`goldleaf:lod_v1`) for Voxy & Distant Horizons

- **Status:** Accepted (Implemented — Server Zero-Copy `.lca` LOD Pipeline, Bounded Distant Generation, Real-Time Invalidation & Thin Fabric `26.3` Companion Mod)
- **Date:** 2026-12-15
- **Deciders:** LeafCraft Engineering (`GoldLeaf`)
- **Related ADRs:** `goldleaf-ADR-001`, `goldleaf-ADR-004`, `goldleaf-ADR-005`, `goldleaf-ADR-010`, `goldleaf-ADR-038`, `goldleaf-ADR-040`, `goldleaf-ADR-045`, `goldleaf-ADR-047`, `leafanvil-ADR-003`, `anvil-api-ADR-003`, `anvil-api-ADR-007`

---

## 1. Context & Architectural Study

GoldLeaf's transient ghost-chunk and outer visual-horizon infrastructure (`goldleaf-ADR-038`, `goldleaf-ADR-040`, `goldleaf-ADR-047`) already decouples client-rendered outer chunks from server `LevelChunk` residency:

- `LcaRegionStorageProvider#readDirectOffHeapForVisualStream` serves clean persisted chunks straight from discrete-GPU VRAM (`VramChunkTierCache` -> `RawChunkFrameSnapshot`) or off-heap `.lca` storage (`LcaRegionReader.DirectOffHeapChunkView` + `LcaDecodedChunkMeta`) with zero `LevelChunk` hydration and zero tick-thread disk I/O (`S-005`).
- `LcaRegionStorageProvider#tryCheckPresenceNonBlocking` resolves chunk presence in O(1) from lock-free per-region bitsets without touching disk on tick threads.
- `GhostChunkInvalidationRegistry` / `GoldLeafWorkingSetPager#onChunkMutated` propagates cross-region chunk edits lock-free (`F-001..F-003`).
- `TechnicalProtocolRegistry` (`goldleaf-ADR-010`) provides fail-closed, rate-limited, permission-gated custom payload dispatch hooked into `PaperNetworkSpi`.

### Why a Unified Zero-Copy `.lca` Supply Pipeline Beats Server-Side Mod Transcoding

A direct technical study of both **Voxy** (`MCRcortex/voxy`) and **Distant Horizons** (`distant-horizons-core`) revealed:

1. **Server-side Distant Horizons transcoding (`FullDataSourceV2DTO`) is structurally expensive for high-player Folia servers:** Encoding DH's `64×64` column-RLE `FullDataSourceV2DTO` on the server requires unpacking `16..256` `.lca` chunks (`4,096` voxels/section), stringifying `(biome, blockState)` pairs into `FullDataPointIdMap`, running vertical RLE collapse, re-compressing with LZ4/Zstd, and fragmenting across `FullDataSplitMessage` packets.
2. **Voxy has no official server networking protocol (`MCRcortex/voxy#188`),** yet unmodified Voxy exposes a direct, clean per-section ingestion entry point:
   `VoxelIngestService.rawIngest(WorldEngine engine, LevelChunkSection section, int x, int y, int z, DataLayer blockLight, DataLayer skyLight)`.
3. **Unmodified Distant Horizons exposes client-side chunk ingestion** (`ClientApi.INSTANCE.chunkLoadEvent(IChunkWrapper, IClientLevelWrapper)` / `DhClientLevel#updateChunkAsync`), which works on any multiplayer server without a DH server mod or DH fork, offloading 100% of column-RLE collapse, occlusion culling, quadtree mipmap propagation, and SQLite persistence to the client CPU.

Therefore, rather than duplicating transcoding work on the server or maintaining invasive forks of Voxy and Distant Horizons, GoldLeaf establishes **one unified zero-copy `.lca` LOD supply pipeline (`goldleaf:lod_v1`)** paired with a **thin Fabric `26.3` companion client mod (`goldleaf-lod-client`)** that decodes incoming frames off the render thread and feeds unmodified Voxy and/or Distant Horizons directly.

---

## 2. Decision

### 2.1 Unified Zero-Copy Wire Protocol (`goldleaf:lod_v1`)

Implemented in `dev.leafcraft.goldleaf.lod.GoldLeafLodWireCodec` and dispatched through `TechnicalProtocolRegistry` (`ClientProtocolHandler`):

| Opcode | Direction | Message | Purpose |
|---:|:---:|---|---|
| `0x01` | C2S | `HELLO` | Negotiates protocol version (`1`), capability flags (`CAP_LCA_V3_RAW`, `CAP_VANILLA_SECTIONS`, `CAP_REALTIME_DELTA`, `CAP_DISTANT_GEN`, `CAP_CLIENT_VOXY`, `CAP_CLIENT_DH`), requested LOD radius, max in-flight window, and client `blockStateRegistryHash64`. |
| `0x02` | S2C | `SESSION_CONFIG` | Confirms negotiated capabilities, payload format (`FORMAT_LCA_V3_RAW` when registry hashes match or `FORMAT_VANILLA_SECTIONS` fallback), `worldId`, `minSectionY`, `sectionCount`, `hasSkyLight`, effective `maxRadiusChunks`, rate/in-flight ceilings, `distantGenAllowed`, `realtimeUpdatesEnabled`, and `surfaceOnly`. |
| `0x03` | C2S | `CHUNK_REQUEST_BATCH` | Requests up to `maxBatchSize` `(chunkX, chunkZ, detailHint, clientEpoch)` entries in spiral order. `clientEpoch > 0` enables `sync-on-load` skip (`STATUS_UNCHANGED`). |
| `0x04` | S2C | `CHUNK_DATA` | Carries `(chunkX, chunkZ, epoch, flags, format, minSectionY, sectionCount)` plus compact block sections (`FORMAT_LCA_V3_RAW` direct `.lca` v3 `SectionFrame` slices or `FORMAT_VANILLA_SECTIONS`), compact `4×4×4` biome palettes, and compact sky/block light sections (`EMPTY_0` / `FULL_15` / `RAW_2048`). |
| `0x05` | S2C | `CHUNK_STATUS_BATCH` | Compact batch statuses: `UNCHANGED`, `MISSING`, `QUEUED_GEN`, `OUT_OF_BOUNDS`, `RATE_LIMITED`, `UNLIT_SKIPPED`. |
| `0x06` | S2C | `CHUNK_INVALIDATE` | Coalesced real-time mutation notification `(chunkX, chunkZ, newEpoch)` emitted on player region tick when chunks inside the viewer's LOD radius mutate. |
| `0x07` | C2S | `CANCEL_REQUESTS` | Bumps player `sessionGen` and drops stale queued/in-flight LOD reads on teleport or dimension switch. |

### 2.2 Zero-Copy `.lca` / VRAM Server Encoder (`LcaLodChunkEncoder`) & Native `.lca` Skip-Hint Reuse

- **Why `.lca` v3 itself is the LOD wire format (zero extra octree format bloat):** Earlier `.lca` experiments showed that adding standalone octree summary formats increases memory and wire footprint. Instead, `goldleaf:lod_v1` streams unmodified `.lca` v3 `SectionFrame`s (`BLOCK_KIND_LCA_V3_FRAME`), which already embed compact post-load shortcuts directly in the frame header (`UNIFORM`, `palette[0]` majority, `octreeOccupancyMask64` skip bits, and `DELTA_ROARING` / `FLAT_BITPACK` containers):
  - **Server:** Slices non-uniform sections straight from `OffHeapSectionSlice` (`slabBuf.slice(payloadOffset, payloadLength)`) or `LcaBlockSection#toWireSectionFrameBytes()` with **zero 4,096-voxel decompression and zero extra wire format**.
  - **Client:** Near-horizon decoders short-circuit all `0`-bit sub-octants to `palette[0]` without touching minority containers, and future direct Voxy/DH `.lca` readers can sample `.lca` headers & minority spans directly without full section unpacking.
  - **Hilbert Coordinate-Segmentation Study Note (Zero-Bloat Implicit Octree Guidance):** In `.lca` v3's 3D Hilbert curve (`H_3`, `12`-bit index `h ∈ [0, 4095]`), every contiguous power-of-8 interval `[k · 8^m, (k+1) · 8^m)` maps bijectively onto an aligned `2^m × 2^m × 2^m` octree cell (`h >>> 3` = `2×2×2` Detail 1, `h >>> 6` = `4×4×4` Detail 2, `h >>> 9` = `8×8×8` Detail 3, `m=4` = `16×16×16` Detail 4). Because `DELTA_ROARING` runs are already sorted in Hilbert order, future direct-sampling LOD decoders can jump across whole `8^m` runs and majority gaps in `O(1)` without adding a single byte of explicit octree metadata to `.lca` disk or wire frames (requires empirical profiling against `FLAT_BITPACK` and `YZX` sections to evaluate whether optional coarse skip-pointers save more decode CPU than any wire overhead).
- **Persisted & VRAM chunks:** Reads `LcaRegionStorageProvider#readDirectOffHeapForVisualStream(cx, cz)` on bounded off-tick daemon workers (`GoldLeaf-LodStream-N`, cleanly shut down in `GoldLeafBootstrap#shutdown`, `S-002`).
  - Under `FORMAT_VANILLA_SECTIONS`, sections encode directly from `DirectOffHeapChunkView` / `RawChunkFrameSnapshot` via `GoldLeafOffHeapBlockSectionBacking#writeVanilla` with **zero `LevelChunk` hydration**.
  - Unlit (`!isLightOn`) or non-`FULL` chunks fail closed cleanly (`STATUS_UNLIT_SKIPPED` / `STATUS_MISSING`).
- **Anti-Xray surface guard (`lod.surface-only-when-antixray`):** When an active `ChunkPacketBlockController` (`!= NO_OPERATION_INSTANCE`) is present on the world, underground non-exposed sections below the surface heightmap are masked to stone/deepslate or omitted so LOD streaming cannot bypass Anti-Xray.
- **Live / freshly generated chunks:** Encodes directly from `LevelChunk` / `LcaNativeChunkDescriptor` (`SparseLcaChunkDescriptorSpi`) on the chunk's owning Folia region thread (`F-001..F-003`) via `LcaBlockSection.encodeFlatBitpackFromSimpleBitStorage` (zero 4,096-voxel unpack) or vanilla section write, never holding a permanent `PLAYER_TICKET` (`S-002`).

### 2.3 Bounded Distant Generation & Lock-Free Invalidation (`GoldLeafLodService`)

- **Bounded Distant Gen (`lod.distant-gen-enabled`):** When a requested chunk within `maxRadiusChunks` and the world border is `ABSENT` on disk, `GoldLeafLodService` checks:
  1. Per-player distant-gen token bucket (`lod.distant-gen-max-per-second-per-player`),
  2. Global distant-gen in-flight cap (`lod.distant-gen-max-inflight-global`),
  3. Heap occupancy guard (`< antiExploit.chunkGenHeapSoftRatio`).
  Accepted coordinates emit `STATUS_QUEUED_GEN` and dispatch `PlatformHooks.get().scheduleChunkLoad(level, cx, cz, true, ChunkStatus.FULL, true, Priority.LOW, callback)` (exercising GoldLeaf's GPU/native `TerrainGenerationAccelerator` and releasing Moonrise's transient ticket automatically upon callback completion, `S-002`).
- **Real-Time Invalidation:** `GoldLeafWorkingSetPager#onChunkMutated(level, chunkKey)` forwards to `GoldLeafLodService.global().onChunkMutated(dimKey, chunkKey)`. When zero LOD sessions are active, this is a single `volatile boolean` check (zero allocations). Active viewers receive coalesced, rate-capped `CHUNK_INVALIDATE` notices during `onPlayerTick`.

### 2.4 Thin Fabric `26.3` Companion Client Mod (`GoldLeaf/goldleaf-lod-client`)

- Standalone Fabric `26.3` client mod with zero hard dependency on Voxy or Distant Horizons and zero mod forks.
- Decodes both `FORMAT_LCA_V3_RAW` (`UNIFORM`, `FLAT_BITPACK`, `DELTA_ROARING` with `YZX` / `3D Hilbert` / `Morton` curves) and `FORMAT_VANILLA_SECTIONS` on client off-thread workers into `LevelChunkSection[]` + `DataLayer[]`.
- Soft-binds at runtime to:
  - **Voxy (`VoxyLodSink`):** `VoxelIngestService.rawIngest(worldEngine, section, cx, sy, cz, blockLight, skyLight)`.
  - **Distant Horizons (`DistantHorizonsLodSink`):** synthetic off-cache `LevelChunk` + `ChunkWrapper` -> `ClientApi.INSTANCE.chunkLoadEvent(chunkWrapper, clientLevelWrapper)`.

---

## 3. Configuration Bounds (Fail-Closed)

| Key (`config/goldleaf.yml`) | Type | Default | Valid Range |
|---|---|---:|---|
| `lod.enabled` | `boolean` | `false` | `true` / `false` |
| `lod.max-radius-chunks` | `int` | `256` | `[16, 1024]` |
| `lod.workers` | `int` | `2` | `[1, 16]` |
| `lod.max-inflight-per-player` | `int` | `128` | `[4, 1024]` |
| `lod.max-inflight-global` | `int` | `512` | `[16, 8192]` |
| `lod.max-batch-size` | `int` | `64` | `[1, 128]` |
| `lod.max-requests-per-second-per-player` | `int` | `512` | `[8, 8192]` |
| `lod.max-bytes-per-second-per-player` | `int` | `4194304` | `[65536, 134217728]` |
| `lod.realtime-updates-enabled` | `boolean` | `true` | `true` / `false` |
| `lod.sync-on-load-enabled` | `boolean` | `true` | `true` / `false` |
| `lod.surface-only-when-antixray` | `boolean` | `true` | `true` / `false` |
| `lod.distant-gen-enabled` | `boolean` | `false` | `true` / `false` |
| `lod.distant-gen-max-per-second-per-player` | `int` | `16` | `[1, 1024]` |
| `lod.distant-gen-max-inflight-global` | `int` | `64` | `[1, 1024]` |

---

## 4. Invariants & Prohibitions

- **GOAL-GL-052-1 (Zero-Hydration `.lca` LOD Supply):** `GoldLeafLodService` and `LcaLodChunkEncoder` serve persisted/VRAM chunks strictly off-tick without `LevelChunk` hydration or `PLAYER_TICKET` allocation (`S-002`, `S-005`).
- **GOAL-GL-052-2 (Fail-Closed Wire & Resource Bounds):** `GoldLeafLodWireCodec` and `GoldLeafLodProtocolHandler` reject malformed, oversized, out-of-radius, or rate-exceeded requests fail-closed (`S-004`), evict all per-player state on disconnect, and shut down `GoldLeaf-LodStream-N` workers cleanly in `GoldLeafBootstrap#shutdown()` (`S-002`).
- **GOAL-GL-052-3 (Zero-Overhead Default-Off & Layer 1 Purity):** When `lod.enabled = false` or zero LOD clients are connected, `onChunkMutated` is a single `volatile` read with zero allocations, and zero `dev.leafcraft.goldleaf.*` imports enter Layer 1 SPIs (`GL-PATCH-001`).

```adr-contract
contract_version: 1
scope:
  - "GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/lod/**"
  - "GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/protocol/**"
  - "GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/config/**"
require:
  - symbol: "GoldLeafLodWireCodec"
  - symbol: "LcaLodChunkEncoder"
  - symbol: "GoldLeafLodService"
  - symbol: "GoldLeafLodProtocolHandler"
  - test_binding:
      goal: "GOAL-GL-052-1"
      tests: ["GoldLeafLodWireCodecTest", "LcaLodChunkEncoderTest", "GoldLeafLodServiceTest"]
forbid:
  - import:
      from: "GoldLeaf/folia-server/src/main/java/ca/spottedleaf/moonrise/spi/**"
      to: ["dev.leafcraft.goldleaf.*"]
```


---

## References

- Related ADRs: [`goldleaf-ADR-005`](goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md), [`goldleaf-ADR-038`](goldleaf-ADR-038-tiered-ghost-residency-and-cpu-entity-collapse.md), [`goldleaf-ADR-040`](goldleaf-ADR-040-full-lca-native-chunk-residency-and-zero-hydration-streaming.md), [`goldleaf-ADR-045`](goldleaf-ADR-045-unified-zero-copy-chunk-residency-and-single-pass-native-wire-pipeline.md)
- External Literature, Standards & Client LOD Interoperability:
  - **Voxy:** [`MCRcortex/voxy`](https://github.com/MCRcortex/voxy) (MCRcortex; unmodified client `VoxelIngestService.rawIngest` integration; see issue `#188`).
  - **Distant Horizons:** [`Distant-Horizons-Team/distant-horizons`](https://gitlab.com/distant-horizons-team/distant-horizons) (unmodified client `ClientApi.INSTANCE.chunkLoadEvent` integration).
  - S. Chambi, D. Lemire, O. Kaser, & R. Godin, *"Better bitmap performance with Roaring bitmaps,"* *Software: Practice and Experience*, 46(5):709–719, 2016, [DOI: 10.1002/spe.2325](https://doi.org/10.1002/spe.2325) / [arXiv:1402.6407](https://arxiv.org/abs/1402.6407).
  - J. Skilling, *"Programming the Hilbert curve,"* *AIP Conference Proceedings*, 707(1):381–387, 2004, [DOI: 10.1063/1.1751381](https://doi.org/10.1063/1.1751381) (3D Hilbert curve order); G. M. Morton, *"A Computer Oriented Geodetic Data Base and a New Technique in File Sequencing,"* IBM Ltd., Ottawa, 1966 (Morton / Z-order curve).
  - Y. Collet & M. Kucherawy (Ed.), [RFC 8878: Zstandard Compression and the `application/zstd` Media Type](https://www.rfc-editor.org/info/rfc8878), Feb. 2021; [`lz4/lz4`](https://github.com/lz4/lz4).
