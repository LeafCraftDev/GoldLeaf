# goldleaf-ADR-054: Lossless 4D Spatiotemporal Point-in-Time Recovery (`.lcp`), Fault-Isolated Native Codecs, and Live Surgical Restore

- **Status:** Accepted (Implemented)
- **Date:** 2026-12-18
- **Governing Context:** `GoldLeaf` (`:GoldLeaf:folia-api`, `:GoldLeaf:folia-server`, `:GoldLeaf:storage-daemon`, `:GoldLeaf:sharding-common`), `api/anvil-api` (`LCA-ICD-3.0`, `SUBSTRATE-ICD-1.0`, `anvil-api-ADR-009`, Java 17), `goldleaf-ADR-005`, `goldleaf-ADR-006`, `goldleaf-ADR-011`, `goldleaf-ADR-030`, `goldleaf-ADR-034`, `goldleaf-ADR-036`, `goldleaf-ADR-042`, `goldleaf-ADR-043`, `goldleaf-ADR-044`, `goldleaf-ADR-050`, `goldleaf-ADR-055`, `goldleaf-ADR-056`, `goldleaf-ADR-057`, `goldleaf-ADR-058`, `leaf-video-ADR-003`, `corpus-atlas-ADR-009`, `corpus-atlas-ADR-010`, `GL-PATCH-001`, `REQ-GL-ARCH-002`, `S-001`, `S-002`, `S-003`, `S-004`, `S-005`, `S-007`, `F-001..F-003`.

---

## Context

### 1. Empirical Storage Baseline and Periodic Full-Copy Write Amplification

GoldLeaf operators currently rely on two coarse disaster-recovery mechanisms: periodic full world copies (region `.lca` snapshots and playerdata archives) or third-party SQL logging plugins (such as CoreProtect). Both impose severe disk, write-endurance, and recovery-time penalties relative to the actual entropy of Minecraft world state changes:

1. **Full-Region Copy Write Amplification (`goldleaf-ADR-043` `E3-C`):** Hardware measurements on a Samsung SSD 9100 PRO 2TB NVMe (`btrfs`) across `100` active survival regions (`4.89 MiB` `.lca` mean per region, `290,998` dirty chunk events/day = `1.83 GB/day` raw chunk deltas) demonstrated that periodic full-`.lca` copies every `30 s` write **`609.13 GB/day`** (`1,085.6 TB` over 5 years, equal to `361.9%` of a `300 TBW` QLC drive and `180.9%` of a `600 TBW` TLC drive). By contrast, `goldleaf-ADR-043`'s single-segment sequential chunk-delta WAL (`GWAL`) with `1 MiB` coalesced `fdatasync` and deduplicated `4.0 MiB` compaction writes **`2.69 GB/day`** (`226.7x` lower) at **`1.07x`** OS-layer write amplification (`211.0 MB/s`, `3.99 ms` p99 `fdatasync`).
2. **Discarded Superseded History in Current `STORAGE-05`:** In `goldleaf-ADR-043`, `RegionWalCompactor` deduplicates `GWAL` entries by `(worldId, storageCategory, rx, rz, chunkIndex)` keeping only the highest `walSeq` when compacting into `replicas/`. All prior historical states are discarded, and `0x22` playerdata mirrors overwrite a single latest `<playerUuid>.dat.zst` file.
3. **Row-Oriented SQL Rollback Overhead:** External SQL rollback databases (`co_block`, `co_container` in SQLite/MySQL) record every intermediate tick mutation (water flows, piston cycles, hopper ticks, TNT chains) as individual rows with 2-3 secondary B-tree indexes (`80..200+ B` per block event with `30..50%` B-tree page slack). By contrast, `LCA-ICD-3.0` (`api/anvil-api/docs/ICD.md`) encodes an entire `16x384x16` chunk in `4..6 KiB` with zero outer LZ compression, and `ChunkPatchTail` (`ICD.md` section 8.3) encodes a sparse block mutation in `3..5 B` before any cross-epoch deduplication.
4. **Offline Downtime on Full-World Restores:** Restoring a griefed base or corrupted chunk from periodic backups requires halting the server, replacing entire `512x512`-block region files, and reverting every unaffected player inside the same region.

### 2. Fault-Isolation Analysis: Zstd Solid Streams vs. Structured Lossless Slabs

A common design shortcut for history archives is batching historical deltas into `64 KiB..1 MiB` Zstandard (`RFC 8878`) or Zlib solid blocks, optionally backed by an external trained dictionary. GoldLeaf rejects Zstd and general-purpose LZ77 sliding-window streams inside the Point-in-Time Recovery (PITR) archive for three mechanical fault-isolation reasons:

| Failure Mode | Zstd / Zlib Solid Stream + External Dictionary | Native Structured Lossless Slabs (`LCA-ICD-3.0` + `LCP-ICD-1.0`) |
|---|---|---|
| **Single-bit flip in frame header or entropy table** | Invalidates FSE/Huffman decoding state for the entire `64 KiB..1 MiB` block; dozens of chunks across multiple epochs become unreadable at once. | Header/pointer single-bit flips repair via Extended Hamming `(72, 64)` `SEC-DED`; payload corruption fails `CRC-32C` on that single slab alone. |
| **Single-bit flip in LZ77 back-reference** | Propagates silent or fatal desynchronization across all subsequent literals/matches in the solid window; no section-level quarantine boundary exists. | Zero cross-slab compression state and zero LZ77 sliding window; each `256 B`-aligned slab (`"LCPB"`) is independently framed and verified by hardware `CRC-32C`. |
| **Loss or corruption of an external trained dictionary** | Single-point total-loss hazard: every slab referencing that dictionary ID becomes permanently undecodable across the entire archive. | Self-contained local dictionaries or immutable, independently `CRC-32C`-verified and duplicated shared dictionary segments (`dictEpochId`); voxel/light/palette encodings derive directly from static `STATIC_CORE_*` tables + inline micro-palettes. |
| **Structural data density** | Treats 3D voxels, 4D temporal sparsity, and typed NBT compounds as opaque byte streams. | Encodes 4D Minecraft semantics natively: `0 B` for unchanged sections via content-addressed indirection, star-anchored sparse voxel deltas (`VoxelDelta4D`), Hilbert-mapped bitplanes (`SEC_EXT_RANK_EXCLUDED` / `SEC_EXT_GRAY_BITPLANES`), `LCA_LIGHT_TABLE_V1` Eikonal residuals, and columnar dictionary-coded NBT (`ColumnarBlockEntityStream` / `DictStructuresStream`). |

### 3. Architectural Synthesis from `LCA-ICD-3.0`, `leaf-video-ADR-003`, and Causal AST Structural Sharing

Three existing monorepo specifications and empirical prototypes provide the exact primitives required for a zero-Zstd, fault-isolated 4D spatiotemporal archive:
- **`api/anvil-api` (`LCA-ICD-3.0`, `api/anvil-api/docs/ICD.md`):** Provides lossless (`L_inf = 0`) `0-LZ` codecs for every Minecraft chunk plane (`SEC_EXT_RANK_EXCLUDED`, `SEC_EXT_GRAY_BITPLANES`, `LCA_LIGHT_TABLE_V1`, `ChunkPatchTail`, `ColumnarTickStream`, `ColumnarBlockEntityStream`, `SparsePostProcessingStream`, `DictStructuresStream`) alongside 4-tier bit-rot recovery (`SEC-DED` pointers, `256 B`-aligned self-describing slab reverse-scan, `octreeOccupancyMask64` quarantine, and CoW rollback).
- **`leaf-video-ADR-003` (`leaf-video/docs/adr/leaf-video-ADR-003-spatiotemporal-database-decode-map-and-causal-compaction.md`):** Establishes the 4D content-addressed spatiotemporal database model: decoupling an immutable content-addressed `sourceBlockId` data pool from a duplicated `SEC-DED`-protected indirection control plane (`DecodeMapPacket`, magic `LCV_MAP1`), flattening temporal dependencies into `Anchor -> Epoch t` star links for `O(1)` random-access extraction, storing unflattened semantic layers independently, and performing causal look-back deduplication.
- **Persistent CoW Merkle Octant Trees (`GoldLeafCausalAstStorageBenchmarkTest`, inspired by `corpus-atlas-ADR-009` / `010`):** Upgrading `layer 0` from flat `16x16x16` (`4,096`-voxel) section slabs to a 3-level content-addressed Copy-on-Write (CoW) Merkle Octant Tree (`ChunkMerkleRoot(24 sections) -> SectionMerkleNode(64 octants, star-anchored <= 2 hops) -> OctantSlab(4x4x4 = 64 voxels)`) simultaneously improves storage density, accelerates surgical state diffing via `O(1)` pointer-equality subtree skipping (`0 B` injected Bloom/hash structures), and shrinks single-bit corruption blast radius by `64x` (`64` voxels vs `4,096` voxels).

Empirical verification on `64` real Minecraft `26_3_R1` chunks (`r.0.0.mca`) across `24` epochs (`api/anvil-api/src/test/java/io/github/dailystruggle/anvil/GoldLeafCausalAstStorageBenchmarkTest.java`, `L_inf = 0` parity verified across all profiles):

| Workload Profile | Periodic Full `.lca` | Flat `LCP-ICD-1.0` | CoW Merkle Octant (`4x4x4`) | `8x8x8` Box Diff p50 (12-ep) | `1`-Chunk `1`-ep Diff p50 (`O(1)` Octant Skip) | Zero-Injection 24-ep Voxel History p50 (Hit / Miss) | 1-Bit Blast Radius |
|---|---:|---:|---:|---:|---:|---:|---:|
| **`REALISTIC_SMP`** | `11.94 MiB` | `0.88 MiB` (`493 ms`) | **`0.70 MiB`** (`269 ms`, `1.26x` smaller, `60.2%` inline uniform) | **`7.9 us`** vs `64.8 us` (`8.2x`) | **`14.4 us`** vs `72.5 us` (`5.0x`, `88.6%` skip) | **`10.1 us` / `3.4 us`** | **`64` voxels** (`64x` finer) |
| **`ADVERSARIAL_HIGH_ENTROPY`** | `11.94 MiB` | `4.27 MiB` (`977 ms`) | **`4.13 MiB`** (`810 ms`, `1.03x` smaller, `25.0%` inline uniform) | **`29.5 us`** vs `81.6 us` (`2.8x`) | **`184.0 us`** vs `398.6 us` (`2.2x`, `78.3%` skip) | **`9.1 us` / `6.6 us`** | **`64` voxels** (`64x` finer) |
| **`GRIEF_AND_FARM_STORM`** | `11.94 MiB` | `0.95 MiB` (`356 ms`) | **`0.51 MiB`** (`222 ms`, `1.86x` smaller, `63.0%` inline uniform) | **`14.0 us`** vs `60.2 us` (`4.3x`) | **`23.8 us`** vs `346.0 us` (`14.5x`, `91.5%` skip) | **`5.1 us` / `1.5 us`** | **`64` voxels** (`64x` finer) |

### 4. Positive Scope Boundaries

This ADR specifies continuous lossless 4D state PITR across four world layers (`region/` voxels/biomes/light backed by a persistent CoW `4x4x4` Merkle octant tree, `block_entities` + scheduled ticks, `entities/` + `poi/`, and `playerdata`), zero-injection `O(1)` subtree diffing, immutable `worldUuid <-> u16` world-ID registration with ephemeral-world exclusion, tiered retention compaction, offline checkout/verify/heal CLI tooling (`--goldleaf-history`), live region-safe surgical rewind and undo under the unified `/goldleaf history` command surface (via two-pass `GoldLeafBulkBlockEditService`), multi-node sharding integration across `S_storage` and active compute shards (`goldleaf-ADR-036`, `042`, `043`), and the shared Layer 1 `WorldHistoryService` SPI (`:GoldLeaf:folia-api`, free of GoldLeaf branding) so external moderation and spatial-index plugins build their own UX directly over GoldLeaf's storage and execution primitives. Opt-in per-player forensic action attribution (`u:<player>` selective rollback, Causal Action DAG lifting, and split-plane rebuildable sidecar indexes) is specified in companion [`goldleaf-ADR-055`](goldleaf-ADR-055-causal-ast-attributed-audit-and-split-plane-sidecar-index.md), which shares the `/goldleaf history` surface, `WorldHistoryService` SPI, `config/goldleaf.yml` `history:` namespace, and `--goldleaf-history` CLI while optionally linking directly to this ADR's Merkle octant roots for state elision and `0 B` Merkle-guided epoch skipping. Moderation UX, chat menus, and staff workflows remain out of scope for core ADRs and belong in external plugins consuming `WorldHistoryService`.

---

## Decision

GoldLeaf standardizes a **Lossless 4D Spatiotemporal Point-in-Time Recovery Archive (`.lcp`, format `LCP-ICD-1.0`)**, a **Unified Dual-Host Archival Engine** hosted in `api/anvil-api`, a **Live Region-Safe Surgical Rewind Coordinator** exposed under the unified `/goldleaf history` surface, and a **Layer 1 `WorldHistoryService` Public SPI** in `:GoldLeaf:folia-api` (all shared with `goldleaf-ADR-055`) governed by invariants **`PITR-01` through `PITR-09`**.

### 1. Normative Specifications and Invariants (`PITR-01..09`)

1. **`PITR-01` (Zero-Zstd Native 4D Encoding and `L_inf = 0` Fidelity):**
   - The `.lcp` archive shall prohibit Zstd, Zlib/Deflate solid streams, LZ4 solid blocks, and external trained compression dictionaries across both its data pool and its control plane.
   - All four unflattened layers (`0`: voxel sections/biomes/light, `1`: block entities and scheduled ticks, `2`: entities and POI, `3`: playerdata) shall be encoded losslessly (`L_inf = 0`, exact NBT/block-state/light round-trip parity) using self-contained structured codecs derived from `LCA-ICD-3.0` (`SEC_EXT_RANK_EXCLUDED`, `SEC_EXT_GRAY_BITPLANES`, `LCA_LIGHT_TABLE_V1`, `VoxelDelta4D`, `ColumnarBlockEntityStream`, `ColumnarTickStream`, `DictStructuresStream`, and dictionary-coded NBT for playerdata).
2. **`PITR-02` (Content-Addressed Slab Pool, Persistent CoW `4x4x4` Merkle Octants, and `PitrEpochMap` Indirection):**
   - Data and control planes shall be decoupled: immutable, self-contained `CRC-32C`-framed slabs (`"LCPB"`) reside in append-only data pool segments (`history/snapshots/pool/seg-*.lcpb`) keyed by monotonic `sourceBlockId` and 64-bit `contentHash64`, while duplicated Extended Hamming `(72, 64)` `SEC-DED`-protected `PitrEpochMap` (`"LCP_MAP1"`) checkpoints map `(layerId, worldId, rx, rz, cx, cz, sectionY, epochId) -> (anchorBlockId, optionalDeltaBlockId)`.
   - `layer 0` voxel sections shall use a 3-level persistent CoW Merkle Octant Tree (`ChunkMerkleRoot -> SectionMerkleNode(64 octants) -> OctantSlab(4x4x4 = 64 voxels)`), encoding uniform sections and uniform `4x4x4` octants inline as negative tagged state IDs (`-(globalStateId + 1)`) at `0 B` pool cost and content-addressing non-uniform `4x4x4` Morton-ordered octants with per-octant `CRC-32C`.
   - Causal deduplication shall verify exact byte equality on `contentHash64` match before reusing an existing `sourceBlockId` (zero silent hash-collision aliasing, `S-004`). Unchanged chunks, sections, octants, and layers across consecutive epochs shall consume `0` new payload bytes and enable `O(1)` pointer-equality subtree skipping during state diffing without injecting query filters into `.lcp` slabs.
   - Every `worldId: u16` inside `CoordKey`, `PitrEpochMap`, and companion `ADR-055` structures (`RegionAuditRing` headers, `RegionEpochHeader`, `ZoneMapEntry`) shall resolve through one shared, immutable, append-only persisted `worldUuid <-> u16` registry (`history/world-registry.meta`, duplicated head/tail + `CRC-32C`, atomic `tmp + force(true) + ATOMIC_MOVE + parent-dir fsync`, owned by `S_storage` in clustered mode). Assigned `u16` IDs (`1..65534`; `0` and `65535` reserved fail-closed) shall never be recycled when a world is deleted or recreated; exhausting `65,534` entries shall fail closed with a `WARNING` rather than aliasing an existing world (`S-004`). Worlds matching `history.exclude-worlds` glob patterns shall bypass snapshot/audit capture and registry allocation completely.
3. **`PITR-03` (Flattened Star Dependencies for `O(1)` Random-Access Time Travel):**
   - Sparse temporal edits shall encode star-anchored `Anchor -> Epoch t` delta slabs (`SectionMerkleNode` CoW star deltas with `dirtyOctantMask64` when `<= 16` octants differ, `VoxelDelta4D` for sparse biome/light patches, or `DictNbtDiffSlab` for layers `1..3`) referencing an immutable self-contained anchor `sourceBlockId` rather than recursive `t-1 -> t-2 -> ... -> 0` chains.
   - Reconstructing any section node, chunk root, or player state at any retained epoch `T` shall require at most `2` node reads (`1` anchor + `0` or `1` star delta), and decoding a single voxel `(x, y, z)` at epoch `T` shall decode at most `1` `4x4x4` octant (`64` voxels, `0` octant reads if uniform). Whenever a `SectionMerkleNode` differs from its star anchor in `> 16` octants (`> 25%`) or a candidate `VoxelDelta4D`/`DictNbtDiffSlab` exceeds `65%` of a fresh anchor slab's encoded byte length, the writer shall emit a new self-contained content-addressed anchor slab.
4. **`PITR-04` (4-Tier Bit-Rot Recovery and `64`-Voxel / Single-Slab Fault Isolation):**
   - Every `PitrEpochMap` header and `BlockDir` / `MapEntry` pointer shall carry Extended Hamming `(72, 64)` `SEC-DED` parity and be written as duplicated head and tail checkpoints.
   - Every data pool slab (`OctantSlab`, `SectionMerkleNode`, `ChunkMerkleRoot`, or Layer `1..3` slab) shall be aligned to a `256 B` boundary (or packed inside a `256 B`-aligned octant bundle with per-octant `CRC-32C` framing) with a self-describing `"LCPB"` header and hardware `CRC-32C` over header and payload.
   - A single-bit corruption inside a non-uniform `layer 0` `OctantSlab` shall quarantine at most `64` voxels (`4x4x4`, `64x` finer than a full `4,096`-voxel section), a damaged `4 KiB` NVMe sector shall quarantine at most the slabs physically intersecting that sector without corrupting neighboring octants, sections, chunks, layers, or epochs, and every uncorrectable fault shall be surfaced explicitly with exact `(layerId, worldId, rx, rz, cx, cz, sectionY, octantIdx, epochId)` coordinates (`S-004`).
5. **`PITR-05` (Unified Dual-Host Ownership and Zero Tick-Thread I/O):**
   - The `.lcp` codec, content-addressed pool, `PitrEpochMap` index, and compactor shall live in `api/anvil-api` (pure Java 17, zero Folia/Paper/NMS imports).
   - In **standalone mode** (`storage-daemon.enabled = false`), `GoldLeafPitrService` inside `:GoldLeaf:folia-server` shall ingest post-flush chunk and playerdata snapshots on a dedicated off-tick virtual/IO executor (`S-005`) without touching live `r.<rx>.<rz>.lca` files.
   - In **clustered host-daemon mode** (`goldleaf-ADR-043`, `storage-daemon.enabled = true`), `:GoldLeaf:storage-daemon` (`S_storage`) shall be the sole `.lcp` writer and compactor, ingesting directly from the single-segment `GWAL` (`0x1A`) and `0x22` playerdata stream under `.goldleaf-storage.lock` fencing (`STORAGE-03`) with `0` duplicate PITR disk writes on `:GoldLeaf:folia-server`. In multi-node sharded deployments (`goldleaf-ADR-036`, `042`), each `PitrEpochMap` region watermark shall record `(originNodeId, leaseEpoch)`, source compute shards shall flush final `0x1A` state before `0x20` `EPOCH_CUTOVER` and `ELASTIC-06` hibernation (`beforeHibernate()`), and read-only snapshot queries against regions whose compute shard is `HIBERNATED` shall resolve directly from `S_storage` with `0` compute wakes.
6. **`PITR-06` (Tiered Rolling Compaction and Bounded NVMe TBW):**
   - Retention shall follow a configurable three-tier schedule (`Hot`: `1..5 min` epochs coalescing intra-window transient churn, `Warm`: hourly/multi-hour coalesced epochs, `Cold`: daily archival checkpoints compatible with `0x21` `ErasureCodedPeerBlobStore`).
   - All pool and epoch-map flushes shall coalesce `FileChannel#force(false)` (`fdatasync`) to `>= 1 MiB` or the epoch commit boundary (no per-chunk or per-region `fsync()`), enforce a hard `max-archive-gb` disk cap, and pace compaction I/O through a configurable `max-write-mbps` token bucket (`STORAGE-04`, `STORAGE-06`).
   - Mark-and-sweep segment compaction shall write surviving referenced slabs to a new sibling segment, call `FileChannel#force(true)`, commit the updated `PitrEpochMap` and `pitr-head.meta` via atomic rename (`ATOMIC_MOVE` + parent-dir `fsync`), and only then unlink obsolete segments (never mutating or truncating live segments in place).
7. **`PITR-07` (Unified `/goldleaf history` Live Rewind, Optional Preview Gate, Multi-Shard Dispatch, and Anti-Dupe Guard):**
   - `/goldleaf history rewind|snapshots|undo|confirm|cancel|status` (`GoldLeafCommands`, `goldleaf-ADR-011`, shorthand `/goldleaf h`, opt-in top-level aliases via `history.commands.aliases`) shall share one uniform `key:value` parameter grammar (`t:`, `snapshot:`, `r:`, `box:`, `region:`, `w:`, `layers:`, `containers:`, `players:`, `preview`) and fine-grained `goldleaf.history.*` permissions with companion `goldleaf-ADR-055`. Root `/goldleaf` visibility shall admit any sender holding at least one child `goldleaf.*` permission rather than gating solely on `goldleaf.hud`.
   - Historical slab decode and diff planning shall execute strictly off-tick (`S-005`). Spatial scope (`r:`, `box:`, or `region:`) shall be required on `rewind` (omitting scope fails closed unless `r:global` is passed with `goldleaf.history.override`).
   - Preview is **optional** for small bounded rewinds: passing `preview` (or exceeding `history.commands.require-preview-above-blocks`, default `4096`, or using `r:global`, `containers:force-with-audit`, or `purge`) computes the diff dry-run and mints a sender-bound `<token>` (TTL `history.commands.preview-ttl-seconds`, default `60`) locking all scope and policy parameters so `/goldleaf history confirm <token>` accepts zero policy overrides. Below the threshold without `preview`, `rewind` and `undo` execute directly after diff planning.
   - Before mutating live world state, every `rewind` shall automatically commit a **pre-operation undo checkpoint** (`tierFlags` bit `8`) tagged with a monotonic/UUIDv7 `undoId` (cluster-wide in sharded mode) so any rewind is reversible via `/goldleaf history undo <undoId>`.
   - Live block and block-entity writes shall dispatch exclusively through `GoldLeafBulkBlockEditService` (`goldleaf-ADR-044` section 8.3), partitioning by Folia region section, enforcing `RegionShardFence` and context-aware `ClaimVerifier` (`S-003`, passing `(opKind: REWIND|ROLLBACK|UNDO, actorUuid, actorName, claimOverrideGranted)` where `claimOverrideGranted` requires `goldleaf.history.override`), executing on owning region threads (`F-001..F-003`) in deterministic **two-pass apply order** (Pass 1 solid/support blocks, Pass 2 attached/fluid/multi-block blocks with `box:`/`r:` boundary half-block validation to prevent self-inflicted pops, fluid leaks, and orphaned half-blocks, `S-001`), incrementing `LevelChunkSection#sectionEpoch`, scheduling Starlight relights, and emitting read-only post-batch world-mutation notifications (`WorldHistoryService.PostBatchMutationListener`). In multi-node sharded clusters, remote-leased region partitions shall route via authenticated `LSHD` history-apply RPC (`0x28`) fenced by `expectedLeaseEpoch` to the owning primary shard (with `offline-region-policy` failing closed on unleased/hibernated regions by default).
   - Container (`layer 1`) and player inventory (`layer 3`) duplication hazards shall be controlled by an explicit policy (`containers:`: `quarantine-diff` default | `skip-containers` | `paired-playerdata` | `force-with-audit`, with `players:<name|uuid|in-scope>` permitted only under `paired-playerdata`, routing online targets to their hosting shard and offline targets to `S_storage` under a bounded per-UUID login fence during the 2-phase commit so offline players cannot race-login and duplicate items), emitting configurable operator feedback (`S-007`).
8. **`PITR-08` (Unified Offline History CLI):**
   - `LcaHistoryCli` (`--goldleaf-history`, shared with `goldleaf-ADR-055` and matching `LcaMigrationCli`'s `--output` convention) in `api/anvil-api` shall run offline without booting a Minecraft server and support `snapshots --archive <history-dir> [--format text|json]`, `checkout --archive <history-dir> --time <T> --scope <world|region:rx,rz|box:...> --output <dir> [--layers 0,1,2,3]` (emitting valid `LCA-ICD-3.0` `.lca` files and standard `.dat` playerdata files), `verify --archive <history-dir> [--deep-decode]` (full `SEC-DED`, `CRC-32C`, world-registry, reference-integrity, and `L_inf = 0` decode audit exiting nonzero on any fault, `S-004`), and `heal --archive <history-dir> --output <dir>` (4-tier recovery writing repaired output without mutating source segments in place).
9. **`PITR-09` (Layer 1 `WorldHistoryService` Public SPI Boundary):**
   - `:GoldLeaf:folia-api` shall expose an upstream-candidate `io.papermc.paper.history.WorldHistoryService` interface free of GoldLeaf branding and `dev.leafcraft.goldleaf.*` imports (`GL-PATCH-001`, `REQ-GL-ARCH-002`), matching `ChunkTelemetryService` (`goldleaf-ADR-006`) and `KinematicTelemetryService` (`goldleaf-ADR-056`) `get()`/`register()` discovery.
   - `WorldHistoryService` shall provide non-blocking `CompletableFuture`-based snapshot, diff, action-query (full `0x27` filter parity), and historical actor-UUID lookup seams (`S-005`), a zero-allocation scoped write-side attribution context + explicit `logBlockMutation`/`logContainerDelta` ring writers (`AUDIT-04`), and a read-only `PostBatchMutationListener` hook emitted after `GoldLeafBulkBlockEditService` commits each `rewind`, `rollback`, or `undo` partition (`S-004`).
10. **Storage-Native Always-On Lifecycle & Fidelity Refinements (2026-12-21 Amendment):**
   - **Always-on storage snapshots:** 4D `.lcp` snapshots are part of GoldLeaf's core storage layer rather than a user-facing toggle in `config/goldleaf.yml` (`history.snapshots.enabled` removed from curated keys; legacy `false` logs a warning and is ignored). Setting `history.storage-daemon.enabled: true` cleanly delegates snapshot ownership from standalone `GoldLeafPitrService` to `:GoldLeaf:storage-daemon` without dual-writer contention.
   - **Layer 2 merge preservation:** `GoldLeafPitrService#stageLayerNbtOffTick` and `flushStagedEpochCoCompressedNow` merge `LAYER_ENTITY_POI` (`entities` and `poi`) and `LAYER_PLAYERDATA` entries across both intra-epoch staging and consecutive epoch commits so staging `poi` never overwrites `entities`.
   - **Layer 3 unified `paired-playerdata` 2PC & auxiliary player/world state:** `GoldLeafWorldHistoryService` shares one canonical Layer 3 addressing scheme (`worldId = "global"`, `rx = (hash >>> 10) & 255`, `rz = (hash >>> 18) & 255`, `localIdx = hash & 1023`, key `uuid + ".dat"`) across `onPlayerDataSaved`, `onPlayerAuxDataSaved` (`PlayerAdvancements#save` -> `advancements/<uuid>.json`, `ServerStatsCounter#save` -> `stats/<uuid>.json`), and `dispatchPlayerDataSync`, backed by a bounded-TTL per-UUID fence (`30 s`, fail-closed on concurrent transactions), real Phase 1 pre-op undo epoch capture, atomic `.dat`/`.json` write + `force(true)`, and entity-scheduler live `Inventory`/`EnderItems` reload for online players (`F-001`). Off-tick `GoldLeafPitrService#captureWorldMetaOffTick` stages `level.dat` and `data/*.dat` under Layer 3 `LcaPitrCli.WORLD_META_WORLD_ID` (`"__world_meta__"`) with CRC-32C + length deduplication (`0 B` when unchanged).
   - **Live Layer 2 entity rewind & bootable offline `checkout`:** `GoldLeafPitrRestoreCoordinator` dispatches Layer 2 `entities` restoration (`GoldLeafWorldHistoryService#applyLiveChunkEntitiesOnRegionThread`) on owning Folia region threads (`F-001`) with live UUID collision guards when rewinding chunks (recognizing global consistent 4-layer + `paired-playerdata` unwinds via `isGlobalConsistentScope`). `LcaRegionStorageProvider` and `onMcaChunkWritten` stage compact per-section biome palettes under `LcaPitrCli.BIOMES_METADATA_KEY` (`"__biomes__"`), ignored by container diff/restore paths; `LcaHistoryCli`/`LcaPitrCli checkout` filters `--scope box:`, merges Layer 1 `block_entities`, staged biomes, and computed 9-bit packed `Heightmaps` (`WORLD_SURFACE`, `MOTION_BLOCKING`, `OCEAN_FLOOR`, `MOTION_BLOCKING_NO_LEAVES`) into exported `region/r.<rx>.<rz>.lca`, exports Layer 2 `entities/r.<rx>.<rz>.lca` and `poi/r.<rx>.<rz>.lca`, and writes Layer 3 `playerdata/<uuid>.dat`, `advancements/<uuid>.json`, `stats/<uuid>.json`, `level.dat`, and `data/*.dat`.

---

### 2. Unified Dual-Host Engine Architecture

Both deployment topologies execute the same `LcpArchiveEngine` implementation in `api/anvil-api` so binary format behavior, compaction semantics, and offline CLI verification never diverge.

```text
+-------------------------------------------------------------------------------+
|  Topology A: Standalone GoldLeaf Server (storage-daemon.enabled = false)      |
|  LcaRegionStorageProvider (off-tick flush hook) --+                           |
|  PlayerDataSaveHook (off-tick dict-NBT hook) -----+--> GoldLeafPitrService    |
|                                                         | (off-tick queue)    |
|                                                         v                     |
|                                                api/anvil-api LcpArchiveEngine |
|                                                         |                     |
|                                                         v                     |
|                                                <world-root>/history/snapshots/|
+-------------------------------------------------------------------------------+

+-------------------------------------------------------------------------------+
|  Topology B: Clustered Host with :GoldLeaf:storage-daemon (goldleaf-ADR-043)  |
|  Folia Compute JVM (S_compute):                                               |
|    LcaRegionStorageProvider ---> 0x1A + 0x22 ---> :GoldLeaf:storage-daemon    |
|    (0 local snapshot writes)                        | (S_storage, always-on)  |
|                                                     v                         |
|                                             Single-Segment GWAL               |
|                                               |           |                   |
|                                  replicas/ <--+           +--> Daemon PITR    |
|                                  (latest .lca)                 Archiver       |
|                                                                  |            |
|                                                                  v            |
|                                                api/anvil-api LcpArchiveEngine |
|                                                                  |            |
|                                                                  v            |
|                                           <storage-root>/history/snapshots/   |
+-------------------------------------------------------------------------------+

+-------------------------------------------------------------------------------+
|  Live Surgical Rewind & Multi-Shard Routing (Both Topologies)                 |
|  /goldleaf history rewind|undo|confirm -> GoldLeafPitrRestoreCoordinator      |
|    -> reads PitrEpochMap + Pool (local, loopback IPC, or 0x27 S_storage RPC)  |
|    -> computes exact diff + optional preview token (locks policies)           |
|    -> commits pre-operation undo checkpoint (cluster-wide undoId)             |
|    -> local regions  -> GoldLeafBulkBlockEditService (RegionShardFence, S-003)|
|    -> remote regions -> 0x28 LSHD apply RPC (expectedLeaseEpoch) -> owner JVM |
+-------------------------------------------------------------------------------+
```

#### Single-Writer Ownership, Consistency, and Multi-Node Sharding Integration
- **Fencing (`STORAGE-03`):** Standalone mode acquires `<snapshots-root>/.goldleaf-snapshots.lock`; clustered mode acquires `<storage-root>/.goldleaf-storage.lock` inside `:GoldLeaf:storage-daemon` and disables local snapshot writing inside `:GoldLeaf:folia-server` on startup (`S-004`). Concurrent writers targeting the same `<snapshots-root>` fail closed immediately.
- **Per-Region Epoch Consistency on Folia:** Because Folia regions tick independently (`F-001..F-003`), a wall-clock PITR epoch `T` records a **per-region watermark table** (`(worldId, rx, rz, originNodeId, leaseEpoch) -> regionTickWatermark`) inside `PitrEpochMap`. Within any single region `(rx, rz)`, `layer 0` (`region/`), `layer 1` (`block_entities` + scheduled ticks), and `layer 2` (`entities/` + `poi/`) are captured from the same region flush generation, preventing split-brain chunks where a block entity exists without its host block or an entity duplicates across a chunk border. Across distant non-interacting regions, epoch `T` is fuzzy within one epoch window (`1..5 min`).
- **Multi-Node Sharding & Elastic Hibernation (`goldleaf-ADR-036`, `042`, `043`):**
  1. **Lease-Cutover and Hibernation Continuity:** Before committing `leaseEpoch + 1` on `0x20` `QUIESCE -> EPOCH_CUTOVER` or writing `.goldleaf-quiesce-ack.json` during `ELASTIC-06` `beforeHibernate()`, the source shard flushes its final `0x1A` region deltas and `0x22` playerdata frames to `S_storage`. Recording `(originNodeId, leaseEpoch)` in every `PitrEpochMap` region watermark ensures that when a region migrates across shards (`Shard A -> Shard B -> Shard C`), cross-shard readers reconstruct one linear timeline ordered by `(wallTimeMillis, leaseEpoch)` and reject stale pre-cutover frames from fenced shards (`S-004`).
  2. **Replication and Cold Continuity Across Migrations:** Because `STORAGE-01` already mirrors `0x1A` and `0x22` across `RF >= 2` always-on `S_storage` daemons (`ShardPlacementPolicy`), Hot/Warm snapshots survive single-host loss without extra compute-plane copies, and Cold checkpoints optionally replicate via `ColdRegionBlobStore` or `0x21` `ErasureCodedPeerBlobStore` so regions that migrated out of an earlier host remain queryable cluster-wide.
  3. **Zero-Wake Queries Over `S_storage` (`0x27`):** Read-only `snapshots`, `status`, and `rewind preview` queries scatter authenticated `LSHD` history-query RPCs (`0x27` proposed extension in `:GoldLeaf:sharding-common`) strictly to `S_storage` daemons (`STORAGE_ONLINE`) holding segments for the target `(worldId, rx, rz)` set (identified via `0x26` `FRAME_STORAGE_HEARTBEAT` summaries + Cold archive index), completing with **`0` compute wakes** even when the region's compute shard is `HIBERNATED`. If any `S_storage` peer owning a requested time window is `STORAGE_OFFLINE` with no reachable replica, the response surfaces an explicit partial-coverage warning (`S-004`).
  4. **Owner-Shard Partitioned Execution (`0x28`) and Offline Regions:** The initiating shard acts as History Coordinator (reachable from any shard behind `Quicksilver`), partitions planned diffs by `(worldId, rx, rz)` using `GoldLeafShardLeaseTable` (`0x13`), and dispatches remote-leased partitions via authenticated `LSHD` history-apply RPC (`0x28`) tagged with `(txId, undoId, expectedLeaseEpoch, containerPolicy)`. Each owning primary shard validates `expectedLeaseEpoch` against `RegionShardFence` (aborting fail-closed if a `0x20` cutover raced mid-apply), commits its local pre-operation undo checkpoint under the shared cluster-wide `undoId`, applies diffs through local `GoldLeafBulkBlockEditService` (which automatically propagates `0x10` dirty voxels to border/offload subscribers), and returns per-region stats. Regions with `owner == NONE` (unleased wilderness or `HIBERNATED` shard) honor `history.commands.offline-region-policy` (`reject` default fail-closed | `acquire-temp-lease` | `storage-daemon-offline-patch` under `.goldleaf-storage.lock`).
  5. **Cross-Shard and Offline `paired-playerdata` Anti-Dupe Routing:** When `containers:paired-playerdata` targets an online player currently hosted on another shard, the coordinator routes the player fence and `layer 3` inventory resync to the player's current hosting shard (or fails closed if the player is mid-`0x14` handoff). When a target player is offline (`playerState == 2`, `OFFLINE_NOT_HOSTED`), the coordinator routes `HA_OP_PLAYERDATA_SYNC` to `S_storage` (or the standalone off-tick playerdata store), which holds a short-lived per-UUID login fence (`playerdata-login-fence-ttl-seconds`) across the 2-phase commit, captures the pre-op undo snapshot, atomically patches `layer 3` playerdata (`tmp + force(true) + ATOMIC_MOVE + parent-dir fsync`), and rejects/defers concurrent logins until commit or abort completes (`S-002`, `S-004`).

---

### 3. Lossless 4D Spatiotemporal Binary Format (`LCP-ICD-1.0`)

#### 3.1 On-Disk Directory Layout (`<snapshots-root>/`, default `history/snapshots/`)

```text
<history-root>/
  world-registry.meta              # Immutable append-only duplicated head+tail CRC-32C worldUuid <-> u16 registry (never recycles IDs)
  world-registry.meta.bak          # Previous committed world registry (4-tier rollback anchor)
  snapshots/
    .goldleaf-snapshots.lock       # Single-writer advisory lock (fail-closed)
    pitr-head.meta                 # Atomic tmp+fsync+rename head descriptor {activeEpochId, activeSegId, dictEpochId, headCrc32c}
    pitr-head.meta.bak             # Previous committed head descriptor (4-tier rollback anchor)
    pool/
      seg-00000001.lcpb            # Append-only 256 B-aligned content-addressed slab segment (rotated at 128 MiB, unpreallocated)
      seg-00000002.lcpb
    maps/
      epoch-00000001.lcpm          # Duplicated head+tail SEC-DED PitrEpochMap checkpoint (Hot/Warm/Cold)
      epoch-00000002.lcpm
    dict/
      shared-00000001.lcpd         # Immutable append-only shared block-state/NBT string dictionary (duplicated + CRC-32C)
```

- **Immutable `worldUuid <-> u16` Registry and Ephemeral-World Exclusion:** `history/world-registry.meta` (shared by `ADR-054` snapshots and `ADR-055` actions; authoritative on `S_storage` in clustered mode under `.goldleaf-storage.lock`) assigns monotonic `worldId: u16` values in `[1, 65534]` (`0` and `65535` reserved fail-closed) keyed by `(worldUuid: UUID, canonicalWorldKey: UTF)`. Deleted worlds are tombstoned and their `u16` IDs are never reused, preventing dynamic world aliasing across rollbacks or rewinds. Reaching `65,534` entries fails closed for new world allocations with a `WARNING` (`S-004`). Worlds whose name or canonical dimension key matches any glob pattern in `history.exclude-worlds` (for example temporary dungeon or minigame worlds) are never enrolled in `world-registry.meta` and incur `0 B` archive overhead.
- Pool segments (`seg-*.lcpb`) are **never preallocated** (`preallocate = false`) so CoW filesystems (`btrfs`, `zfs`) preserve `~1.07x` OS write amplification (`goldleaf-ADR-043` `E3-A`).
- Live `r.<rx>.<rz>.lca` region files are never modified by PITR recording, preventing fragmentation interference with `LcaLiveArchive#compactIfFragmented` (`goldleaf-ADR-050`).

#### 3.2 Four Unflattened Spatiotemporal Layers

Logical 4D coordinate key (`128-bit` canonical lookup key, sorted lexicographically in `PitrEpochMap`):

```text
CoordKey = (worldId: u16, rx: i32, rz: i32, layerId: u8, localChunkIdx: u10, sectionYOrSubId: i8)
```

| `layerId` | Domain | Granularity | Anchor Codec (Zero-Zstd, `L_inf = 0`) | Sparse Temporal Delta Codec (`Anchor -> Epoch t`) |
|---:|---|---|---|---|
| **`0`** | Voxel Sections, Biomes, Sky & Block Light (`region/`) | `ChunkMerkleRoot` -> `SectionMerkleNode` (`16x16x16`) -> `OctantSlab` (`4x4x4` = `64` voxels) | Persistent CoW Merkle Octant Tree: inline tagged uniform sections/octants (`-(globalStateId + 1)`, `0 B` pool cost), Morton-ordered RLE/bit-packed `MerkleOctant4x4x4` (`codecKind = 7`, per-octant `CRC-32C`), `MerkleSectionNode` (`codecKind = 8`), `ChunkMerkleRoot` (`codecKind = 9`), plus `LCA_LIGHT_TABLE_V1` Eikonal `B1` residuals and heightmap cross-delta (`LCA-ICD-3.0` `SectionFrame` codecs `0..2` retained for flat export) | Star-anchored `MerkleSectionNode` CoW delta (`dirtyOctantMask64` + `<= 16` changed octant refs, `<= 2` hops) + `VoxelDelta4D` (`codecKind = 3`) for sparse biome and light octant residuals |
| **`1`** | Block Entities, Scheduled Ticks, Post-Processing & Structures (`region/` tail) | Chunk (`0..1023`) | `LCA-ICD-3.0` `ColumnarBlockEntityStream` (`0x04`), `ColumnarTickStream` (`0x01`/`0x02`), `SparsePostProcessingStream` (`0x08`), `DictStructuresStream` (`0x10`) | `DictNbtDiffSlab` (`codecKind = 6`): `(yzx12, op: PUT|DEL)` delta over template-deduplicated BE records + columnar tick diff |
| **`2`** | Entities and Points of Interest (`entities/`, `poi/`) | Chunk (`0..1023`) | UUID-sorted columnar `DictStructuresStream`-style lossless NBT (string/tag dictionary + `ZigZagVarInt` quantized deltas for identical entity templates) | `DictNbtDiffSlab` (`codecKind = 6`): UUID-keyed `(ADD | UPDATE_FIELDS | REMOVE)` records referencing anchor entity UUIDs |
| **`3`** | PlayerData (`playerdata/<uuid>.dat` & `0x22` stream) | Player (`UUID` hash bucket -> `rx, rz, localChunkIdx`) | `PlayerStateDictionaryCodec`-aligned lossless dictionary-coded NBT slab (`DictNbtSnapshot`, `codecKind = 5`), replacing `<uuid>.dat.zst` inside PITR | `DictNbtDiffSlab` (`codecKind = 6`): slot-indexed inventory/ender-chest/attribute/position field diffs (`0 B` for unchanged slots and stats) |

All multi-byte fixed-width integers in `LCP-ICD-1.0` use Little-Endian (`LE`) byte order per `SUBSTRATE-ICD-1.0` section 2.2 (see [external monorepo provenance](../DEFINITIONS.md#external-monorepo-provenance); `.lca` `LCA-ICD-3.0` retains Big-Endian). Shared Tier 0 container magic constants (`"LCPB"`, `"LCP_MAP1"`, `"LCPH"`), Extended Hamming `(72, 64)` `SEC-DED` parity, `LeafVoxelGeometry` (`YZX`/`H_3`/Morton bijections), `LeafWorldRegistry` (`"LCWR"`), `LeafBlobPool` (`"LCBP"`), and Tier 5 combinatorial cross-plane octant recovery are governed by `SUBSTRATE-ICD-1.0` and [`goldleaf-ADR-058`](goldleaf-ADR-058-consolidated-tier0-storage-substrate-and-combinatorial-fault-recovery.md).

#### 3.3 Immutable Content-Addressed Data Slab Format (`"LCPB"`, `256 B`-Aligned)

Every slab in `pool/seg-*.lcpb` starts on a `256 B` file offset boundary:

| Offset | Size | Field | Semantics |
|---|---:|---|---|
| `0x00` | `4 B` | `slabMagic` | Fixed `0x4C435042` (`"LCPB"`) for self-describing reverse-scan recovery (`PITR-04`) |
| `0x04` | `2 B` | `formatVersion` | `0x0001` (`LCP-ICD-1.0`); unknown versions fail closed (`S-004`) |
| `0x06` | `1 B` | `layerId` | `0`=Voxel, `1`=BlockEntity/Tick, `2`=Entity/POI, `3`=PlayerData |
| `0x07` | `1 B` | `codecKind` | `0`=UniformInline, `1`=LcaV3RankExcluded, `2`=LcaV3GrayBitplanes, `3`=VoxelDelta4D, `4`=ColumnarBeTick, `5`=DictNbtSnapshot, `6`=DictNbtDiff, `7`=MerkleOctant4x4x4, `8`=MerkleSectionNode, `9`=ChunkMerkleRoot |
| `0x08` | `8 B` | `sourceBlockId` | Monotonic pool-unique 64-bit ID (`> 0`) referenced by `PitrEpochMap` |
| `0x10` | `8 B` | `contentHash64` | 64-bit SplitMix/XXH-mixed payload hash for causal deduplication (exact-byte verified on match) |
| `0x18` | `8 B` | `anchorBlockId` | `0` for self-contained anchors; parent anchor `sourceBlockId` for star deltas (`PITR-03`) |
| `0x20` | `4 B` | `dictEpochId` | Immutable shared dictionary ID in `dict/shared-<id>.lcpd` (`0` = fully self-contained slab) |
| `0x24` | `4 B` | `payloadLen` | Exact payload length in bytes (`1..MAX_LCP_SLAB_BYTES`, cap `4 MiB`) |
| `0x28` | `4 B` | `crc32c` | Hardware `CRC-32C` (Castagnoli polynomial `0x1EDC6F41`) covering `[0x00..0x27]` + `payload[0..payloadLen-1]` |
| `0x2C` | `4 B` | `reserved0` | Must be `0` (fail-closed) |
| `0x30` | `N B` | `payload` | Structured zero-Zstd payload followed by `0x00` padding to the next `256 B` boundary |

#### 3.4 Persistent CoW `4x4x4` Merkle Octant Tree (`codecKind = 7..9`) and `VoxelDelta4D` (`codecKind = 3`)

`layer 0` stores voxel state as a 3-level persistent CoW Merkle tree with structural sharing across epochs and space:

```text
Level 2: ChunkMerkleRoot (codecKind = 9)
  RLE-coded array of sectionCount (e.g. 24) signed int32 refs:
    ref < 0  => uniform section of globalStateId = -(ref + 1)  (0 B pool cost)
    ref >= 0 => sourceBlockId of SectionMerkleNode in pool

Level 1: SectionMerkleNode (codecKind = 8, 64 octants covering 16x16x16)
  mode == 0 (Full RLE Node):
    RLE-coded 64 signed int32 octRefs + 64-bit merkleHash64
      octRef < 0  => uniform 4x4x4 octant of globalStateId = -(octRef + 1) (0 B pool cost)
      octRef >= 0 => sourceBlockId of OctantSlab in pool
  mode == 1 (Star-Anchored CoW Delta, <= 16 dirty octants vs starBaseId):
    VarInt starBaseId + uint64 dirtyOctantMask64 + ZigZagVarInt octRefs[popcount(dirtyOctantMask64)]

Level 0: OctantSlab (codecKind = 7, 4x4x4 = 64 voxels, independent hardware CRC-32C)
  VarInt paletteSize (2..64) + VarInt globalStateIds[paletteSize]
  3D Morton (Z-order) traversal over 64 voxels:
    Golomb-Rice RLE (runLength, localPaletteIdx) with bit-width ceil(log2(paletteSize))
    (or raw bit-packed 64 * bitsPerEntry when RLE exceeds raw length)
```

Direct benefits verified in `GoldLeafCausalAstStorageBenchmarkTest`:
- **Zero-Injection `O(1)` Surgical Bounding-Box Diffing:** Given `(box, epochA, epochB)`, the diff engine compares `chunkRootA == chunkRootB`, then `secRefA == secRefB`, then `octRefA == octRefB` (skipping `78.3%..91.5%` of octants in `O(1)` without decoding any voxels). Only octants whose content-addressed IDs differ inside the bounding box are decoded (`7.9..29.5 us` p50 for `8x8x8` 12-epoch diffs, `2.8x..8.2x` faster than flat section diffing).
- **Zero-Injection Single-Voxel Net History & Layer 4 Acceleration:** Walking `epoch = 0..E-1` for a single coordinate `(x, y, z)` resolves `chunkRoot -> secRef -> octRef` in 3 array lookups; consecutive epochs with equal `octRef` skip decoding completely (`1.5..10.1 us` p50 across 24 epochs with `0 B` injected Bloom/hash metadata). Companion [`goldleaf-ADR-055`](goldleaf-ADR-055-causal-ast-attributed-audit-and-split-plane-sidecar-index.md) reuses the exact same `octRef` inequality test to skip `95.1%` of epochs on net-state audit queries at `0.00 B/ev` index cost.
- **`64x` Finer Blast Radius:** Corrupting an `OctantSlab` affects at most `64` voxels (`4x4x4`) rather than a full `4,096`-voxel section (`16x16x16`).

For sparse biome and light residuals (or flat section delta export), `VoxelDelta4D` (`codecKind = 3`) encodes the direct net difference from `Anchor -> Epoch t`:

```text
VarInt  appendedStateCount (M >= 0)
VarInt  appendedGlobalStateIds[M]    # Extends anchor section micro-palette (dictEpochId table)
uint8   deltaFlags                   # bit0=voxelPatch, bit1=biomePatch, bit2=skyLightPatch, bit3=blkLightPatch
[bit0]  uint64 dirtyOctantMask64     # 64 4x4x4 octants containing >= 1 modified voxel
        VarInt deltaCount            # 1..1024 total modified voxels
        For each set bit o in dirtyOctantMask64 (ascending Hilbert/octant order):
          VarInt octantDeltaCount (1..64)
          For each modified cell in octant o (sorted local yzx6 0..63):
            VarInt deltaYzx          # Differential offset from prior modified cell
            VarInt localStateIdx     # Index into [anchorPalette || appendedGlobalStateIds]
[bit1]  uint8  biomeDeltaMode        # 0=4x4x4 cell sparse patch, 1=16x16x16 BIOME_4096_MARKER (65) sparse patch
        VarInt biomeDeltaCount + sorted (deltaIdx, biomeId) pairs
[bit2]  LCA_LIGHT_TABLE_V1 Eikonal B1 octant residual (only octants touched by dirtySkyOctantMask64)
[bit3]  LCA_LIGHT_TABLE_V1 Eikonal B1 octant residual (only octants touched by dirtyBlkOctantMask64)
```

Because both `SectionMerkleNode` star deltas (`mode == 1`) and `VoxelDelta4D` reference their immutable `anchorBlockId` directly (star topology, never a chain of deltas):
- Modifying the same 20 blocks across 50 consecutive epochs writes only small star deltas and always decodes any epoch `t` in `<= 2` node reads (`1` anchor + `1` star delta).
- Reverting a griefed edit back to the anchor state produces `merkleHash64 == anchorHash` (`dirtyOctantMask64 == 0`), so `PitrEpochMap` pins the original `anchorBlockId` directly at `0 B` payload cost.

#### 3.5 `PitrEpochMap` Control Plane (`"LCP_MAP1"`, Duplicated Head + Tail)

Each committed epoch checkpoint writes a self-contained `maps/epoch-<id>.lcpm` packet containing two identical copies of the control header and directory (`Primary` at byte `0`, `Mirror` appended immediately after) so a `4 KiB` disk sector fault cannot destroy epoch routing:

```text
EpochMapHeader (64 B, SEC-DED protected + CRC-32C):
  0x00  8 B   mapMagic                "LCP_MAP1"
  0x08  2 B   formatVersion           0x0001
  0x0A  2 B   tierFlags               0=Hot, 1=Warm, 2=Cold, bit8=PreRestoreUndoEpoch
  0x0C  4 B   dictEpochId             Active immutable shared dictionary epoch ID
  0x10  8 B   epochId                 Monotonic epoch ID (> 0)
  0x18  8 B   wallTimeMillis          UTC epoch commit timestamp
  0x20  8 B   baseEpochId             Prior full-index base epoch (0 if self-contained full map)
  0x28  4 B   blockDirCount           Number of newly introduced sourceBlockId directory entries
  0x2C  4 B   mapEntryCount           Number of modified/present CoordKey entries in this epoch
  0x30  4 B   regionWatermarkCount    Number of (worldId, rx, rz, tickWatermark) entries
  0x34  4 B   headerCrc32c            Hardware CRC-32C over [0x00..0x33]
  0x38  8 B   headerSecDed64          Extended Hamming (72, 64) parity bytes over header 64-bit words

BlockDirEntry[blockDirCount] (16 B + 1 B SEC-DED each):
  sourceBlockId: u64
  packedLoc64:   (segmentId: u24 << 40) | (slabOffset256Units: u24 << 16) | (slabLength256Units: u16)
  locSecDed8:    Extended Hamming (72, 64) syndrome byte for packedLoc64

MapEntry[mapEntryCount] (sorted by CoordKey; unchanged keys inherited from baseEpochId at 0 B):
  coordKeyHigh64, coordKeyLow64
  anchorBlockId: u64 (0 = deleted/absent chunk or player)
  deltaBlockId:  u64 (0 = anchor exact match, >0 = star-anchored delta slab)
  entryFlags8:   layer/deletion flags
  entrySecDed8:  SEC-DED syndrome over (anchorBlockId ^ deltaBlockId)
```

Every `N = 16` Hot epochs (and every Warm/Cold boundary), the writer emits a self-contained full `PitrEpochMap` (`baseEpochId == 0`) so resolving any `(CoordKey, T)` scans at most `1` base map plus `<= 15` tiny incremental delta maps (typically kept in an off-heap memory-mapped index).

#### 3.6 4-Tier Bit-Rot Recovery (`PITR-04`)

Mirroring `LCA-ICD-3.0` (`api/anvil-api/docs/ICD.md` section 10.2), `.lcp` enforces four deterministic recovery tiers with fail-closed reporting (`S-004`):

1. **Tier 1 (In-Place Single-Bit Repair via `SEC-DED`):** Every 64-bit pointer in `EpochMapHeader`, `BlockDirEntry`, and `MapEntry` passes through Extended Hamming `(72, 64)` `SEC-DED` verification. Any single-bit flip (`1-bit` syndrome) repairs in memory on read and increments `pitrSecDedRepairsTotal` telemetry.
2. **Tier 2 (Head/Tail Mirror Failover):** On a multi-bit (`DED`) error or `CRC-32C` failure in the `Primary` copy of `epoch-<id>.lcpm` or `pitr-head.meta`, the reader fails over atomically to the `Mirror` copy (or `pitr-head.meta.bak`).
3. **Tier 3 (Self-Describing `256 B`-Aligned Pool Reverse-Scan):** If both copies of a `BlockDir` entry are lost or truncated, `--heal` scans `pool/seg-*.lcpb` at `256 B` stride for valid `"LCPB"` magic + passing `CRC-32C` slabs, reconstructing the complete `sourceBlockId -> (segmentId, offset, length)` directory without needing any external index.
4. **Tier 4 (`64`-Voxel / Single-Slab Quarantine and Adjacent-Epoch Fallback):** If a data pool slab fails `CRC-32C`, the reader quarantines only that `sourceBlockId` and returns a structured fault report naming `(layerId, worldId, rx, rz, cx, cz, sectionY, octantIdx, epochId)`. For `layer 0` `OctantSlab` faults, only the `64` voxels inside that `4x4x4` octant are quarantined while the other `63` octants in the same section, all other sections in the chunk, and all other layers remain 100% readable; if a star delta slab is corrupted while its `anchorBlockId` is intact, `--heal` exposes the intact anchor alongside an explicit loss notice rather than failing the entire archive (`S-004`).

---

### 4. Tiered Rolling Compaction and Retention Lifecycle (`PITR-06`)

To retain high-resolution recent recovery points without accumulating unbounded NVMe writes or runaway archive growth, `LcpCompactor` executes a three-tier rolling retention schedule aligned with `goldleaf-ADR-043`'s `STORAGE-04` and `STORAGE-06` TBW controls:

| Tier | Default Retention | Default Epoch Granularity | Coalescing and Storage Behavior |
|---|---|---|---|
| **Hot Ring** | `24 h` | `5 min` (`1..15 min` configurable) | Buffers dirty `(CoordKey)` changes in memory over one epoch window so intra-window transient churn (water/lava flows, piston cycles, hopper ticks, TNT chains) collapses to a single net diff before touching the slab pool. Emits star deltas (`VoxelDelta4D` / `DictNbtDiffSlab`) or content-addressed anchors into `seg-*.lcpb`. |
| **Warm Ring** | `14 d` | `1 h` (`1..6 h` configurable) | Retains only epoch boundaries matching the Warm cadence; unreferenced intermediate Hot `PitrEpochMap` files expire. Surviving Warm deltas re-anchor if their original anchor was pinned only by an expired Hot epoch. |
| **Cold Tier** | `30 d` (opt-in `0..365 d`) | `24 h` (daily full-map checkpoint) | Self-contained full `PitrEpochMap` (`baseEpochId == 0`) with consolidated pool segments eligible for asynchronous replication to `ColdRegionBlobStore` or `0x21` `ErasureCodedPeerBlobStore` (`goldleaf-ADR-036` / `043`). |

#### Atomic Mark-and-Sweep Segment Compaction
1. **Reachability Mark:** Scan retained `maps/epoch-*.lcpm` files and mark every referenced `anchorBlockId` and `deltaBlockId` inside a Roaring bitmap (`sourceBlockId` live set).
2. **Dead-Ratio Threshold:** Only pool segments whose dead-byte ratio exceeds `compact-dead-ratio` (default `0.40`) or whose expiration is required to stay below `max-archive-gb` enter compaction.
3. **Token-Bucket Paced Copy-Forward:** Read surviving slabs from victim segments (`CRC-32C` verified on read, `S-004`), write them sequentially into a new sibling segment `seg-<next>.lcpb.tmp` paced by `max-write-mbps` (default `16 MiB/s`), call `FileChannel#force(true)`, and atomically move into `seg-<next>.lcpb`.
4. **Control-Plane Cutover:** Write updated `BlockDir` pointers into a new compacted `PitrEpochMap` checkpoint and atomically commit `pitr-head.meta` (`tmp` + `force(true)` + `ATOMIC_MOVE` + parent-dir `fsync`, preserving `pitr-head.meta.bak`), then unlink retired segments. Live segments are never truncated or rewritten in place.
5. **Disk Cap Enforcement (`max-archive-gb`):** If total bytes under `<snapshots-root>/` exceed `max-archive-gb`, `LcpCompactor` expires oldest Warm/Hot epochs first (never dropping the latest committed anchor) and logs a rate-limited `WARNING` if the active working set alone exceeds `90%` of `max-archive-gb` (`S-004`).

---

### 5. Live Surgical Rewind, Unified Command Surface, and Anti-Dupe Workflow (`/goldleaf history`, `PITR-07`)

GoldLeaf exposes state snapshots (`goldleaf-ADR-054`) and action history (`goldleaf-ADR-055`) under one unified command tree in `GoldLeafCommands` (`goldleaf-ADR-011`) so operators think in terms of inspecting, rolling back, and rewinding world state rather than internal archive acronyms. Built-in shorthand `/goldleaf h ...` is always available; top-level aliases (for example `/glh`) remain opt-in via `history.commands.aliases` so GoldLeaf never collides with CoreProtect or third-party plugins.

#### 5.1 Unified Command Surface (Snapshot Verbs Governed by This ADR)
- `/goldleaf history snapshots [t:<duration>] [tier:<hot|warm|cold|undo>]` : Lists retained state snapshots and auto-committed pre-operation undo checkpoints with timestamps, tiers, and region coverage.
- `/goldleaf history status` : Unified health report covering both engines (`snapshots` and `actions`): active mode (`standalone` | `storage-daemon` | `disabled`), storage bytes vs `max-archive-gb`, retention span, `pitrSecDedRepairsTotal` / quarantine counters, ring drops, and sidecar fallbacks.
- `/goldleaf history rewind t:<time|snapshotId> <scope> [w:<world>] [layers:<0,1,2,3>] [containers:<policy>] [players:<selector>] [preview]` : Runs off-tick (`S-005`) to resolve the nearest snapshot `<= <time>` (or explicit `snapshot:<id>`), reconstructs affected sections/layers in `O(1)` slab hops (`<= 2` reads per section), and computes the exact diff against live chunks.
  - **Optional Preview -> Confirm Gate:** Passing `preview` (or exceeding `history.commands.require-preview-above-blocks`, default `4096`, or using `r:global` or `containers:force-with-audit`) returns a read-only summary (target snapshot ID and timestamp, modified block count, touched chunk/region/shard count, modified container count, affected entity count) and mints a sender-bound `<token>` (TTL `60 s`, clickable in chat) locking all scope and policy arguments. Below that threshold without `preview`, `rewind` executes directly after off-tick diff planning.
- `/goldleaf history undo <undoId> [preview]` : Reverses a prior `rewind` (or `ADR-055` `rollback`) using its auto-committed pre-operation undo checkpoint (`tierFlags` bit `8`), supporting the same optional `preview` -> `confirm <token>` gate.
- `/goldleaf history confirm <token>` : Executes a previewed `rewind`, `rollback`, `undo`, or `purge` using the exact plan and policies locked at preview time (`confirm` accepts zero policy flags so previewed parameters cannot drift at execution time).
- `/goldleaf history cancel [token]` : Discards a pending preview token before TTL expiry.
- `/goldleaf history purge <age> [preview]` : Prunes expired segments older than `<age>` (always requires `confirm <token>` unless run non-interactively from console with explicit confirmation).

*(Action inspection and selective rollback verbs (`inspect`, `lookup`, `page`, `rollback`, and `index`) share this exact `/goldleaf history` tree and `key:value` grammar; see [`goldleaf-ADR-055`](goldleaf-ADR-055-causal-ast-attributed-audit-and-split-plane-sidecar-index.md) section 4.1. When `history.snapshots.enabled = true` and `history.actions.enabled = false`, snapshot verbs work normally and action verbs return a configurable `S-007` disabled message.)*

#### 5.2 Unified `key:value` Parameter Grammar & Fine-Grained Permissions

| Category | Tokens | Normative Rules |
|---|---|---|
| **Time** | `t:30m`, `t:7d`, `t:2026-12-17T18:30:00Z`, `snapshot:<id>` | Relative durations, ISO-8601 UTC timestamps, or explicit snapshot IDs. |
| **Scope** | `r:<radius>`, `r:global`, `box:<x1,y1,z1,x2,y2,z2>`, `region:<rx,rz>`, `w:<world>` | Required on `rewind` and `rollback`. Omitting scope fails closed unless `r:global` is passed with `goldleaf.history.override`. |
| **Layers & Policies** | `layers:<0,1,2,3>`, `containers:<quarantine-diff\|skip-containers\|paired-playerdata\|force-with-audit>`, `players:<name\|uuid\|in-scope>`, `preview` | Declared on the initial command and hashed into `<token>` when previewed. `players:` is valid only with `containers:paired-playerdata` (`in-scope` resolves players whose snapshot-`T` or current coordinates intersect `<scope>`). |

**Permissions (Decoupling Root `/goldleaf` from `goldleaf.hud`):** `GoldLeafAdminCommand` shall allow any sender holding at least one child `goldleaf.*` permission to invoke `/goldleaf`, enforcing per-verb RBAC on the shared history tree:
- `goldleaf.history.inspect`: `inspect`, `page`
- `goldleaf.history.lookup`: `lookup`, `snapshots`, `status`, `page`
- `goldleaf.history.rollback`: `rollback`, `undo`, `confirm`, `cancel`
- `goldleaf.history.rewind`: `rewind`, `undo`, `confirm`, `cancel`
- `goldleaf.history.override`: `r:global`, `containers:force-with-audit`, `conflicts:overwrite-with-audit`
- `goldleaf.history.admin`: `purge`, `index`

#### 5.3 Region-Safe Execution, Multi-Shard Routing, and Anti-Dupe Policy
1. **Off-Tick Reconstruction (`S-005`):** In standalone mode, `GoldLeafPitrRestoreCoordinator` reads `<snapshots-root>/` directly on the off-tick snapshot worker pool; in clustered mode, it fetches historical chunk/section slabs from local `:GoldLeaf:storage-daemon` over the authenticated loopback Unix-domain socket (`.goldleaf-storage.sock`) or remote `S_storage` peers via `0x27` using the same `LcpArchiveEngine` decoder.
2. **Region Partitioning, Two-Pass Apply, Multi-Shard Dispatch, and Context-Aware Claim Enforcement (`F-001..F-003`, `S-001`, `S-003`):** Block diffs are grouped into `PaperBulkBlockEditSpi.BulkEditBatch` ops. Local-region partitions dispatch through `GoldLeafBulkBlockEditService`, which partitions by Folia region section, enforces `RegionShardFence` and context-aware `ClaimVerifier` (`S-003`, receiving `ClaimVerificationContext(opKind: REWIND|ROLLBACK|UNDO, actorUuid, actorName, claimOverrideGranted)` so authorized staff/plugin repairs inside a victim's claim are not blocked when `goldleaf.history.override` is held), executes writes on the owning region thread in **deterministic two-pass order** (Pass 1 solid/support blocks and clearance of replaced multi-block remnants with neighbor-shape updates suppressed; Pass 2 attached blocks such as torches/redstone/signs/rails/ladders, fluids/waterlogged blocks, and multi-block doors/beds/double-chests in bottom-up `(y, z, x)` order, validating adjacent live sibling blocks across `box:`/`r:` scope boundaries and skipping incompatible orphaned half-blocks with explicit `skippedBoundaryHalfBlocks` reporting), increments `LevelChunkSection#sectionEpoch`, schedules Starlight relights, broadcasts updated chunk packets (plus `0x10` dirty voxels to shard subscribers), and notifies registered read-only `WorldHistoryService.PostBatchMutationListener` hooks with `(opKind, txId, undoId, worldId, chunkX, chunkZ, changedCoordRange)`. Remote-leased partitions route via authenticated `0x28` `LSHD` history-apply RPC fenced by `expectedLeaseEpoch` to the owning primary shard under one cluster-wide `undoId`; unleased/hibernated regions follow `history.commands.offline-region-policy` (`reject` default fail-closed).
3. **Container and PlayerData Anti-Dupe Policies (`containers:`):** Rewinding a chest (`layer 1`) to snapshot `T` while players retain post-`T` items in their current inventory duplicates items. `/goldleaf history rewind` enforces one of four explicit modes:
   - `quarantine-diff` *(default)*: Restores all non-container blocks and terrain (`layer 0` + non-inventory `layer 1`), leaves modified inventory containers untouched, and writes an itemized container-diff report (coordinates, missing/extra stacks between live and `T`) for operator inspection.
   - `skip-containers`: Restores blocks and non-inventory block entities while skipping all `Container` block entities.
   - `paired-playerdata`: Atomically rewinds modified containers together with `layer 3` playerdata snapshots at epoch `T` for the explicitly specified `players:` selector. Online players are fenced and resynced on their owning region thread (routed to the player's current hosting shard in sharded deployments, failing closed if mid-`0x14` handoff). Offline players (`OFFLINE_NOT_HOSTED`) are patched atomically on `S_storage` (or the standalone off-tick playerdata store) while holding a bounded per-UUID login fence (`playerdata-login-fence-ttl-seconds`) across the 2-phase commit, rejecting/deferring concurrent logins with a configurable `S-007` retry message until commit or abort completes (`S-002`, `S-004`).
   - `force-with-audit` *(requires `goldleaf.history.override`)*: Rewinds containers unconditionally and emits a structured `WARNING` audit record containing actor, coordinates, and stack deltas (`S-004`).
4. **Configurable Operator Feedback (`S-007`):** Busy-queue rejections, disabled-engine notices, invalid syntax, unknown/expired preview tokens, remote-shard fence or offline-region rejections, and container-quarantine summaries route through configurable message keys rather than hardcoded strings.

#### 5.4 `LSHD` v1 Wire Protocol Specification: `0x27` (`FRAME_HISTORY_QUERY_RPC`) and `0x28` (`FRAME_HISTORY_APPLY_RPC`)

`LshdHistoryRpcCodec` in `:GoldLeaf:sharding-common` defines the shared authenticated binary wire contract for both `goldleaf-ADR-054` (snapshots/rewind) and companion `goldleaf-ADR-055` (actions/lookup/rollback/conflict-check). Both frame types sit directly after `0x25` (`FRAME_ELASTIC_CONTROL`, `goldleaf-ADR-042`) and `0x26` (`FRAME_STORAGE_HEARTBEAT`, `goldleaf-ADR-043`) and encode all multi-byte integers in Big-Endian (`DataOutputStream` / `DataInputStream`) with zero Zstd/Zlib/LZ4 outer compression (`PITR-01`, `AUDIT-01`).

- **Strict Read/Write Plane Split:**
  - `0x27` (`FRAME_HISTORY_QUERY_RPC`) is read-only, targets always-on `S_storage` daemons, triggers `0` compute wakes on `HIBERNATED` shards, and performs `0` disk or world mutations.
  - `0x28` (`FRAME_HISTORY_APPLY_RPC`) carries all mutating operations (owner-shard region apply, 2-phase cross-shard `paired-playerdata` sync, cluster-wide `undo`, gated offline-region patch, and `S_storage` maintenance) and enforces strict replay protection, idempotency, and `expectedLeaseEpoch` fencing (`S-004`).

##### 5.4.1 Outer `A.1.1` Authenticated Envelope (`30 B` Fixed Framing)

Every `0x27` and `0x28` UDP datagram uses `GoldLeafShardPeerTransport#wrapAuthenticatedEnvelope` / `unwrapAuthenticatedEnvelope` verbatim (`MAX_UDP_DATAGRAM_BYTES = 65_507`):

| Offset | Size | Type | Field | Constraints / Semantics |
|---|---:|---|---|---|
| `0` | `4 B` | `int32` | `PEER_FRAME_MAGIC` | Fixed `0x4C534844` (`"LSHD"`). |
| `4` | `1 B` | `uint8` | `PEER_FRAME_VERSION` | Fixed `0x01`; unknown versions rejected fail-closed (`S-004`). |
| `5` | `1 B` | `uint8` | `frameType` | `0x27` (`FRAME_HISTORY_QUERY_RPC`) or `0x28` (`FRAME_HISTORY_APPLY_RPC`). |
| `6` | `4 B` | `int32` | `bodyCrc32c` | Hardware Castagnoli `CRC-32C` over `bodyBytes[0..bodyLen-1]`. |
| `10` | `16 B` | `byte[16]` | `authTag` | `HMAC-SHA256(clusterSecret, header[0..5] \|\| bodyBytes)` truncated to `16` bytes, verified via constant-time `MessageDigest#isEqual`. |
| `26` | `4 B` | `int32` | `bodyLen` | Exact `bodyBytes` length in `[1, 65_477]`; trailing bytes rejected fail-closed (`S-004`). |
| `30` | `bodyLen` | `byte[]` | `bodyBytes` | Shared RPC fragment header + op-specific payload fragment (`§5.4.2`). |

*(Local JVM <-> `:GoldLeaf:storage-daemon` loopback IPC over `.goldleaf-storage.sock` reuses the exact same `bodyBytes` payload inside a 4-byte length-prefixed stream frame so local and LAN paths share one codec with zero wire drift.)*

##### 5.4.2 Shared RPC Fragment Header (Inside `bodyBytes` for Both `0x27` and `0x28`)

| Order | Type | Field | Constraints / Semantics |
|---:|---|---|---|
| 1 | `uint8` | `wireVersion` | Fixed `1`; unknown versions rejected fail-closed (`S-004`). |
| 2 | `uint8` | `op` | Operation code (`0x01..0x06`, `0x08..0x0A` requests; `0x81..0x86`, `0x88..0x8A` responses with MSB `0x80` set; `0x07` fragment ACK/NACK). |
| 3 | `int64, int64` | `requestId` | `UUID` (`msb`, `lsb`) correlating request, response, and fragment ACK/NACK streams and keying `0x28` idempotency. |
| 4 | `UTF` | `originNodeId` | Sender node or storage-daemon ID (`1..64` chars, non-blank). |
| 5 | `UTF` | `targetNodeId` | Intended receiving node or storage-daemon ID (`1..64` chars; `targetNodeId != localNodeId` rejected fail-closed). |
| 6 | `int64` | `frameSeq` | Monotonic per-`(originNodeId, frameType)` sequence (`> 0`; sliding replay window enforced on `0x28`). |
| 7 | `int64` | `timestampMillis` | Sender UTC wall-clock ms (`\|now - ts\| <= clockSkewMaxMs`, default `30_000 ms`). |
| 8 | `uint16` | `chunkIndex` | `0`-based fragment index (`0 <= chunkIndex < chunkCount`). |
| 9 | `uint16` | `chunkCount` | Total fragments in message (`1..MAX_HISTORY_FRAGMENTS`, cap `1_024`). |
| 10 | `uint8` | `status` | `0x00` on requests; unified status code on responses (`§5.4.3`). |
| 11 | `int32` | `reassembledCrc32c` | Hardware `CRC-32C` over the full reassembled `payload` across all `chunkCount` fragments (`0` when total payload is `0 B`). |
| 12 | `int32` | `payloadLen` | Fragment byte length in `[0, MAX_HISTORY_CHUNK_PAYLOAD_BYTES]` (`48_000 B` LAN ceiling; WAN/WireGuard default `960 B` keeps worst-case 64-char node-ID datagrams at `<= 1_169 B < 1_232 B` IPv6/UDP MTU). |
| 13 | `byte[payloadLen]` | `payload` | Slice of op-specific Big-Endian payload; full reassembled payload capped at `MAX_HISTORY_REASSEMBLED_BYTES = 8_388_608` (`8 MiB`, `S-004`). |

##### 5.4.3 Unified Status Codes (`status: uint8`)

| Code | Name | Semantics / Fail-Closed Handling (`S-004`, `S-007`) |
|---|---|---|
| `0x00` | `STATUS_OK` | Operation succeeded with complete coverage. |
| `0x01` | `STATUS_NOT_FOUND` | No snapshot, action slab, or `undoId` exists for the requested scope. |
| `0x02` | `STATUS_PARTIAL_COVERAGE` | Response valid, but `>= 1` `S_storage` peer or segment is degraded/offline; coordinator surfaces explicit warning and never treats coverage as complete for `preserve-newer`. |
| `0x03` | `STATUS_LEASE_FENCED` | `expectedLeaseEpoch` mismatch, `0x20` cutover race, or active lease detected; `0` mutations performed. |
| `0x04` | `STATUS_REGION_OFFLINE` | Target region is unleased or `HIBERNATED` and `offline-region-policy == "reject"`; `0` mutations performed. |
| `0x05` | `STATUS_PLAYER_IN_HANDOFF` | Target player for `containers:paired-playerdata` is mid-`0x14` handoff; aborted before container mutation. |
| `0x06` | `STATUS_CONFLICT_UNVERIFIED` | Post-target `S_storage` peer has no reachable replica during `preserve-newer` check; rollback refused fail-closed. |
| `0x07` | `STATUS_POLICY_DISABLED` | Target engine, `storage-daemon-offline-patch`, or privileged override is disabled on receiver. |
| `0x08` | `STATUS_BUSY_BACKPRESSURE` | Receiver RPC queue or `GoldLeafBulkBlockEditService` queue saturated; retryable with backoff (`S-007`). |
| `0x09` | `STATUS_REPLAY_OR_SKEW` | `timestampMillis` outside `clockSkewMaxMs` or non-monotonic/replayed `frameSeq`. |
| `0x0A` | `STATUS_DUPLICATE_TX_ALREADY_APPLIED` | `requestId`/`txId` already completed on this receiver; cached response summary returned without re-applying. |
| `0x0B` | `STATUS_CORRUPT_ARCHIVE` | `SEC-DED` `DED` or `CRC-32C` archive fault detected on disk (`S-004`). |
| `0xFF` | `STATUS_INTERNAL_ERROR` | Unexpected receiver failure; concise diagnostic UTF attached. |

##### 5.4.4 `0x27` (`FRAME_HISTORY_QUERY_RPC`) Reassembled Op Payloads (Read-Only, `0` Compute Wakes)

| Request / Response Op | Name | Reassembled Request Payload (`Big-Endian`) | Reassembled Response Payload (`Big-Endian`) |
|---|---|---|---|
| `0x01` / `0x81` | `HQ_OP_STATUS` | Empty (`0 B`). | `storageNodeId:UTF`, `storageState:u8`, `flags:u8` (`bit0=snapshotsOn, bit1=actionsOn, bit2=linkSnapshots`), `sidecarMode:u8`, `snapshotBytesUsed:i64`, `snapshotCapBytes:i64`, `actionBytesUsed:i64`, `actionCapBytes:i64`, `oldestSnapshotMs:i64`, `newestSnapshotMs:i64`, `oldestActionMs:i64`, `newestActionMs:i64`, `snapshotEpochCount:u32`, `actionSegmentCount:u32`, `auditRingDropsTotal:i64`, `secDedRepairsTotal:i64`, `sidecarFallbacksTotal:i64`, `offlineReplicaCount:u16`. |
| `0x02` / `0x82` | `HQ_OP_SNAPSHOT_LIST` | `minTimeMs:i64`, `maxTimeMs:i64`, `tierMask:u8` (`bit0=Hot, bit1=Warm, bit2=Cold, bit3=Undo`), `worldId:UTF` (`""`=all), `hasRegionFilter:bool`, `rx:i32`, `rz:i32`, `maxResults:u16` (`1..1_024`). | `coverageFlags:u8` (`bit0=COMPLETE, bit1=PARTIAL_DEGRADED, bit2=TRUNCATED`), `epochCount:u16`, `epochs[] = (epochId:u32, wallTimeMs:i64, tierFlags:u16, undoId:UUID, dictEpochId:u32, wmCount:u16, watermarks[] = (worldId:UTF, rx:i32, rz:i32, originNodeId:UTF, leaseEpoch:i64, regionTickWatermark:i64))`. |
| `0x03` / `0x83` | `HQ_OP_SNAPSHOT_DIFF` | `targetEpochId:u32` (`0`=resolve nearest `<= targetTimeMs`), `targetTimeMs:i64`, `undoId:UUID` (non-zero resolves undo epoch), `worldId:UTF`, `scopeKind:u8` (`1=BOX, 2=REGION, 3=WORLD`), `minX..maxZ:6*i32`, `layerMask:u8`, `containerPolicy:u8`, `playerSelectorKind:u8` (`0=NONE, 1=UUID_LIST, 2=IN_SCOPE`), `playerUuids[]` (`u16 <= 256`), `diffMode:u8` (`0=SUMMARY_ONLY, 1=FULL_PATCH_SLABS`), `baselineRootCount:u16`, `baselineChunkRoots[] = (rx:i32, rz:i32, localChunkIdx:u16, chunkMerkleHash64:i64)`. | `resolvedEpochId:u32`, `resolvedWallTimeMs:i64`, `originNodeId:UTF`, `leaseEpoch:i64`, `coverageFlags:u8`, `missingRegions[]` (`u16`), `changedBlocks:u32`, `changedContainers:u32`, `changedEntities:u32`, `affectedPlayers:u16`, `dictEpochId:u32`, `dictCrc32c:i32`, `[if diffMode==1]` structured zero-Zstd `LCP-ICD-1.0` voxel/octant patch blocks, `DictNbtDiffSlab` BE/container entries (or quarantine summaries), entity records, and `layer 3` playerdata `DictNbtSnapshot` entries. |
| `0x04` / `0x84` | `HQ_OP_ACTION_QUERY` | `queryMode:u8` (`0=POINT_INSPECT, 1=FILTER_LOOKUP, 2=CAUSE_LOOKUP, 3=ROLLBACK_CANDIDATES`), `worldId:UTF`, `minTimeMs:i64`, `maxTimeMs:i64`, `scopeKind:u8` (`0=GLOBAL, 1=POINT, 2=BOX, 3=REGION, 4=CHUNK`), `minX..maxZ:6*i32`, `includeActorUuids[]` (`u16 <= 64`), `excludeActorUuids[]` (`u16 <= 64`), `includeActorNames[]` (`u16 <= 64`, e.g. `#tnt`, `#hopper`), `excludeActorNames[]` (`u16 <= 64`), `includeActionMask16:u16` (bits `0..10` covering blocks, containers, signs, chat, commands, entity-kills, hanging-entities), `excludeActionMask16:u16`, `includeMaterialIds[]` (`u16 <= 64`), `excludeMaterialIds[]` (`u16 <= 64`), `rootCauseId:i64` (`0`=unset), `maxResults:u32` (`1..65_536`), `cursorEpochId:u32`, `cursorEventSeq:u32`. | `coverageFlags:u8` (`bit0=COMPLETE, bit1=PARTIAL_OFFLINE_PEER, bit2=SIDECAR_FALLBACK_USED, bit3=HAS_MORE`), `nextCursorEpochId:u32`, `nextCursorEventSeq:u32`, `scannedEpochs[] = (worldId:UTF, rx:i32, rz:i32, epochId:u32, originNodeId:UTF, leaseEpoch:i64)` (for `RF >= 2` replica dedup), `eventCount:u32`, `rows[] = (wallTimeMs:i64, leaseEpoch:i64, eventSeq:u32, rootCauseId:i64, worldId:UTF, x:i32, y:i32, z:i32, catAction:u8, actorUuid:UUID, actorName:UTF, oldState:UTF, newState:UTF, itemId:UTF, amountDelta:i32, metaLen:u16, metaBytes)`. |
| `0x05` / `0x85` | `HQ_OP_CONFLICT_CHECK` | `worldId:UTF`, `rx:i32`, `rz:i32`, `earliestTargetMs:i64`, `upperBoundMs:i64`, `coordCount:u32` (`1..65_536`), `coords[] = (x:i32, y:i32, z:i32, lastTargetMs:i64, lastTargetLeaseEpoch:i64, lastTargetEventSeq:u32)`. | `coverageFlags:u8` (`bit0=COMPLETE` required by `preserve-newer`), `minCoveredEpochId:u32`, `maxCoveredEpochId:u32`, `maxCoveredTimeMs:i64`, `conflictCount:u32`, `conflicts[] = (x:i32, y:i32, z:i32, laterActorUuid:UUID, laterActorName:UTF, laterTimeMs:i64, laterAction:u8)`. |
| `0x06` / `0x86` | `HQ_OP_PURGE_PREVIEW` | `targetSubsystemMask:u8` (`bit0=snapshots, bit1=actions`), `cutoffTimeMs:i64` (`> 0`). | `coverageFlags:u8`, `candidateSnapshotSegments:u32`, `candidateSnapshotBytes:i64`, `candidateActionSegments:u32`, `candidateActionBytes:i64`, `pinnedByLinkCount:u32`. |
| `0x07` | `HQ_OP_FRAG_ACK` | `ackedUpToChunkIndex:u16`, `missingCount:u8` (`0..64`), `missingChunkIndices:u16[missingCount]`. | No response (triggers selective UDP resend of listed fragments). |
| `0x08` / `0x88` | `HQ_OP_ACTOR_LOOKUP` | `lookupMode:u8` (`0=BY_NAME, 1=BY_UUID`), `actorName:UTF` (`""` when `BY_UUID`), `actorUuid:UUID` (`0,0` when `BY_NAME`), `maxResults:u16` (`1..64`). | `coverageFlags:u8`, `entryCount:u16`, `entries[] = (actorUuid:UUID, actorName:UTF, firstSeenMs:i64, lastSeenMs:i64)`. |
| `0x09` / `0x89` | `HQ_OP_CLIP_LIST` | Reserved for companion `goldleaf-ADR-057` (`LCTK-07`) read-only clip catalog queries over `S_storage`. | Clip metadata headers and shard-coverage summary (`goldleaf-ADR-057`). |
| `0x0A` / `0x8A` | `HQ_OP_CLIP_FETCH` | Reserved for companion `goldleaf-ADR-057` (`LCTK-07`) read-only clip GOP/manifest fetches over `S_storage`. | Verbatim `"LCTK"` / `"LCAM"` / `"LCGP"` / `"LCDI"` slabs (`goldleaf-ADR-057`). |

##### 5.4.5 `0x28` (`FRAME_HISTORY_APPLY_RPC`) Reassembled Op Payloads (Fenced Mutating Execution & Maintenance)

| Request / Response Op | Name | Target | Reassembled Request Payload (`Big-Endian`) | Reassembled Response Payload (`Big-Endian`) |
|---|---|---|---|---|
| `0x01` / `0x81` | `HA_OP_REGION_APPLY` | Owning Primary Compute Shard | `txId:UUID`, `undoId:UUID`, `actorUuid:UUID`, `actorName:UTF` (`<= 32`), `sourceKind:u8` (`1=REWIND, 2=ROLLBACK, 3=UNDO`), `worldId:UTF`, `rx:i32`, `rz:i32`, `expectedLeaseEpoch:i64` (`> 0`), `flags:u16` (`bit0=COMMIT_PRE_OP_UNDO, bit1=DRY_RUN_VALIDATE, bit2=ENFORCE_CLAIMS_S003, bit3=OVERRIDE_PRIVILEGED`), `containerPolicy:u8`, `conflictPolicy:u8`, `layerMask:u8`, `batchSeq:u16`, `batchTotal:u16`, `dictEpochId:u32`, `dictCrc32c:i32`, `statePalette[]` (`u16 <= 4_096`, UTF canonical block states so IDs never depend on JVM-local NMS ordinals), `voxelOpCount:u32` (`<= 65_536`), `voxelOps[]` (fixed `6 B` / `48 b` each, Big-Endian, sorted by region section + chunk: `bits[47:46]=0` reserved fail-closed, `bits[45:36]=localChunkIdx:u10`, `bits[35:24]=localYzx:u12`, `bits[23:16]=sectionY:i8`, `bits[15:0]=paletteIdx:u16`), `beOps[]` (`u32`, `(x:i32, y:i32, z:i32, opKind:u8, isContainer:bool, nbtLen:u32, dictNbtBytes)`), `entityOps[]` (`u32`, `(entityUuid:UUID, opKind:u8, x:f64, y:f64, z:f64, nbtLen:u32, dictNbtBytes)`). | `txId:UUID`, `undoId:UUID`, `worldId:UTF`, `rx:i32`, `rz:i32`, `batchSeq:u16`, `observedLeaseEpoch:i64`, `appliedBlocks:u32`, `skippedClaimBlocks:u32`, `skippedConflictBlocks:u32`, `skippedBoundaryHalfBlocks:u32`, `appliedBlockEntities:u32`, `quarantinedContainers:u32`, `appliedEntities:u32`, `undoCheckpointEpochId:u32`, `quarantineSummaries[]` (`u16 <= 256`: `(x:i32, y:i32, z:i32, containerType:UTF, missingSummary:UTF, extraSummary:UTF)`), `diagnosticMessage:UTF`. |
| `0x02` / `0x82` | `HA_OP_PLAYERDATA_SYNC` | Player's Hosting Compute Shard (online) or `S_storage` Daemon (offline) | `txId:UUID`, `undoId:UUID`, `actorUuid:UUID`, `actorName:UTF`, `phase:u8` (`1=FENCE_AND_CAPTURE_UNDO, 2=APPLY_PLAYERDATA, 3=RELEASE_FENCE_ABORT`), `targetPlayerUuid:UUID`, `targetSnapshotEpochId:u32`, `targetWallTimeMs:i64`, `fenceTtlSeconds:u16` (`[5, 60]`, used for offline `S_storage` login fence), `playerDataNbtLen:u32`, `dictNbtBytes` (empty on phases `1` and `3`; `layer 3` `DictNbtSnapshot` on phase `2`). | `txId:UUID`, `undoId:UUID`, `targetPlayerUuid:UUID`, `phase:u8`, `playerState:u8` (`0=ONLINE_FENCED, 1=ONLINE_APPLIED, 2=OFFLINE_NOT_HOSTED, 3=MID_HANDOFF_0x14_ABORT, 4=RELEASED, 5=OFFLINE_FENCED, 6=OFFLINE_APPLIED`), `undoPlayerDataEpochId:u32`, `diagnosticMessage:UTF`. |
| `0x03` / `0x83` | `HA_OP_UNDO_EXEC` | Owning Primary Compute Shard | `txId:UUID`, `targetUndoId:UUID`, `newUndoId:UUID`, `actorUuid:UUID`, `actorName:UTF`, `worldId:UTF`, `rx:i32`, `rz:i32`, `expectedLeaseEpoch:i64` (`> 0`), `flags:u16`. | Identical metrics layout to `HA_OP_REGION_APPLY` response (`observedLeaseEpoch`, `appliedBlocks`, `skippedClaimBlocks`, `skippedConflictBlocks`, `skippedBoundaryHalfBlocks`, `appliedBlockEntities`, `appliedEntities`, `undoCheckpointEpochId`, `diagnosticMessage`). |
| `0x04` / `0x84` | `HA_OP_OFFLINE_PATCH` | `S_storage` Daemon (`offline-region-policy == "storage-daemon-offline-patch"` only) | `txId:UUID`, `undoId:UUID`, `actorUuid:UUID`, `actorName:UTF`, `worldId:UTF`, `rx:i32`, `rz:i32`, `lastKnownLeaseEpoch:i64` (fails closed with `STATUS_LEASE_FENCED` if any active shard holds `leaseEpoch > lastKnownLeaseEpoch` or owns the region), `containerPolicy:u8`, `layerMask:u8`, followed by the same `dictEpochId`, `statePalette[]`, `voxelOps[]`, `beOps[]`, and `entityOps[]` patch block as `HA_OP_REGION_APPLY`. | `txId:UUID`, `undoId:UUID`, `worldId:UTF`, `rx:i32`, `rz:i32`, `appliedBlocks:u32`, `appliedBlockEntities:u32`, `appliedEntities:u32`, `newWalSeq:i64`, `replicatedPeerCount:u8`, `diagnosticMessage:UTF`. |
| `0x05` / `0x85` | `HA_OP_STORAGE_MAINT` | `S_storage` Daemon | `txId:UUID`, `actorUuid:UUID`, `actorName:UTF`, `maintOp:u8` (`1=PURGE_EXECUTE, 2=INDEX_REBUILD, 3=INDEX_SET_MODE`), `targetSubsystemMask:u8`, `cutoffTimeMs:i64`, `sidecarMode:u8`, `confirmTokenHash64:i64` (non-zero required on `PURGE_EXECUTE`). | `txId:UUID`, `maintOp:u8`, `purgedSegments:u32`, `reclaimedBytes:i64`, `rebuiltSidecars:u32`, `activeSidecarMode:u8`, `durationMs:i64`, `diagnosticMessage:UTF`. |
| `0x06` / `0x86` | `HA_OP_CLIP_FRAGMENT_SHIP` | `S_storage` Daemon | Reserved for companion `goldleaf-ADR-057` (`LCTK-07`) cross-shard GOP fragment shipping tagged `(clipId, originNodeId, leaseEpoch)`. | `clipId:UUID`, `acceptedGops:u16`, `stitchedEndTick:i64`, `diagnosticMessage:UTF`. |
| `0x07` | `HA_OP_FRAG_ACK` | Peer Sender | `ackedUpToChunkIndex:u16`, `missingCount:u8` (`0..64`), `missingChunkIndices:u16[missingCount]`. | No response (triggers selective UDP resend of listed fragments). |
| `0x08` / `0x88` | `HA_OP_CLIP_MAINT` | `S_storage` Daemon | Reserved for companion `goldleaf-ADR-057` (`LCTK-07`) clip pin/unpin/bake/purge maintenance. | `txId:UUID`, `clipId:UUID`, `maintOp:u8`, `reclaimedBytes:i64`, `diagnosticMessage:UTF`. |

##### 5.4.6 Receiver Safety, Reassembly Bounds, and 2-Phase Execution Guarantees (`S-002`, `S-004`, `S-005`)

1. **Off-Tick Execution (`S-005`):** All `0x27`/`0x28` envelope verification, HMAC/CRC checks, fragment reassembly, and archive reads execute exclusively on the LSHD/off-tick worker pool; live world mutations (`HA_OP_REGION_APPLY`, `HA_OP_UNDO_EXEC`, `HA_OP_PLAYERDATA_SYNC`) hand off to owning Folia region threads through `GoldLeafBulkBlockEditService` or the player's owning region scheduler (`F-001..F-003`).
2. **Bounded Reassembly and Idempotency (`S-002`, `S-004`):** Each receiver caps concurrent incomplete fragment reassembly streams at `MAX_INFLIGHT_STREAMS = 64` (`32 MiB` aggregate memory ceiling, `15 s` stale-stream eviction TTL, releasing buffers in `finally`), returning `STATUS_BUSY_BACKPRESSURE` above cap. Each `0x28` receiver retains a bounded FIFO idempotency cache (`4_096` entries, `300 s` TTL) keyed by `(requestId, txId)` so UDP retries return `STATUS_DUPLICATE_TX_ALREADY_APPLIED` with the prior summary instead of re-mutating world state.
3. **2-Phase Cross-Shard and Offline `paired-playerdata` Sequencing:** Before dispatching any container-mutating `HA_OP_REGION_APPLY` batch under `containers:paired-playerdata`, the coordinator sends `HA_OP_PLAYERDATA_SYNC` (`phase = 1`, `FENCE_AND_CAPTURE_UNDO`) to each targeted player's hosting shard.
   - **Online branch:** If the player is online and fenced (`playerState = 0` `ONLINE_FENCED`), the hosting shard holds the player's inventory fence and records `undoPlayerDataEpochId`. If any player reports `STATUS_PLAYER_IN_HANDOFF` (`0x05` / `playerState = 3`) or fails fencing, the coordinator sends `phase = 3` (`RELEASE_FENCE_ABORT`) to all fenced targets and aborts with zero container mutations.
   - **Offline branch (`OFFLINE_NOT_HOSTED`, `playerState = 2`):** When the player is not hosted on any compute shard, the coordinator dispatches `HA_OP_PLAYERDATA_SYNC` (`phase = 1`) to `S_storage` (or the standalone off-tick playerdata store) with `fenceTtlSeconds` (`history.snapshots.playerdata-login-fence-ttl-seconds`, default `15`, bounded `[5, 60]`). `S_storage` acquires a per-UUID login fence (rejecting or deferring any concurrent login/playerdata load for `targetPlayerUuid` with a configurable `S-007` retry message), captures the current authoritative `layer 3` playerdata into `undoPlayerDataEpochId`, and replies `playerState = 5` (`OFFLINE_FENCED`). Only after all online and offline fences succeed do container apply batches and `phase = 2` (`APPLY_PLAYERDATA`) execute: `S_storage` writes the target `layer 3` playerdata atomically (`tmp + FileChannel#force(true) + ATOMIC_MOVE + parent-dir fsync`, mirrored across `RF >= 2` `S_storage` peers via `0x22`), releases the login fence, and returns `playerState = 6` (`OFFLINE_APPLIED`). On abort (`phase = 3`) or hard TTL expiry, the login fence releases deterministically with zero playerdata mutations (`S-002`, `S-004`).
4. **Fail-Closed `HA_OP_OFFLINE_PATCH` Guard:** Receivers running with default `offline-region-policy = "reject"` reject `HA_OP_OFFLINE_PATCH` immediately with `STATUS_POLICY_DISABLED` (`0x07`). When explicitly enabled on both coordinator and `S_storage`, the daemon acquires `.goldleaf-storage.lock`, verifies zero live lease in `GoldLeafShardLeaseTable` / `0x13` gossip above `lastKnownLeaseEpoch`, commits a pre-operation undo checkpoint, writes the patch via `LcaRegionFileStorage`, and replicates the updated deltas across `RF >= 2` `S_storage` peers.

---

### 6. Layer 1 Public Service Contract (`io.papermc.paper.history.WorldHistoryService`, `:GoldLeaf:folia-api`, `PITR-09`)

To let external moderation, bulk-edit (WorldEdit/FAWE), custom-machinery, protection, and spatial-index plugins integrate directly with GoldLeaf's snapshot and action planes without registering Bukkit event listeners or coupling to `dev.leafcraft.goldleaf.*` internals, `:GoldLeaf:folia-api` exposes an upstream-candidate `io.papermc.paper.history.WorldHistoryService` interface free of GoldLeaf branding (`GL-PATCH-001`, `REQ-GL-ARCH-002`), matching `ChunkTelemetryService` (`goldleaf-ADR-006`) and `KinematicTelemetryService` (`goldleaf-ADR-056`) `get()`/`register()` discovery:

```java
package io.papermc.paper.history;

public interface WorldHistoryService {
    boolean isSnapshotsEnabled();
    boolean isActionsEnabled();

    // Seam 1: Async Query, Diff & Historical Actor Lookup (S-005, full 0x27 parity)
    CompletableFuture<List<SnapshotInfo>> listSnapshotsAsync(SnapshotQuery query);
    CompletableFuture<SnapshotDiffSummary> diffSnapshotAsync(SnapshotDiffRequest request);
    CompletableFuture<ActionQueryPage> queryActionsAsync(ActionQueryRequest request);
    CompletableFuture<List<ActorHistoryEntry>> lookupActorUuidAsync(String actorName);
    CompletableFuture<List<ActorHistoryEntry>> lookupActorNamesAsync(UUID actorUuid);
    CompletableFuture<Long> createCheckpointAsync();

    // Live surgical execution (S-003, S-005; delegates to two-pass GoldLeafBulkBlockEditService)
    CompletableFuture<RestoreOutcome> rewindBoxAsync(RewindRequest request);
    CompletableFuture<RestoreOutcome> rollbackAsync(RollbackRequest request);
    CompletableFuture<RestoreOutcome> undoAsync(UUID undoId, UUID requesterUuid, String requesterName);

    // Seam 2: Zero-Allocation Write-Side Attribution Context & Explicit Ring Entry Points (AUDIT-04)
    long allocateRootCauseId();
    long pushAttributionContext(@Nullable UUID actorUuid, String actorName, long rootCauseId);
    void popAttributionContext(long contextToken);
    boolean logBlockMutation(String worldId, int x, int y, int z,
                             String oldStateSpec, String newStateSpec, ActionType actionType,
                             @Nullable UUID actorUuid, String actorName, long rootCauseId);
    boolean logContainerDelta(String worldId, int x, int y, int z,
                              String itemSpec, int signedDelta,
                              @Nullable UUID actorUuid, String actorName, long rootCauseId);

    // Seam 3: Context-Aware ClaimHook (S-003) & Read-Only Post-Batch Mutation Hook
    void registerClaimHook(String hookId, ClaimHook hook);
    void unregisterClaimHook(String hookId);
    boolean registerPostBatchMutationListener(String listenerId, PostBatchMutationListener listener);
    boolean unregisterPostBatchMutationListener(String listenerId);

    static @Nullable WorldHistoryService get() { ... }
    static void register(@Nullable WorldHistoryService service) { ... }
}
```

Normative SPI guarantees (shared with `goldleaf-ADR-055`):
1. **Full `0x27` Async Query & Diff Parity (`S-005`):** `ActionQueryRequest` exposes `[minTimeMs, maxTimeMs]` bounds, `ScopeKind` (`GLOBAL | POINT | CHUNK | BOX | REGION`), inclusion and exclusion filters (actors, `actionMask16` including entity kills and hanging entities, materials), `rootCauseId`, container stack deltas (`itemId`, `amountDelta`, metadata), and cursor pagination (`cursorEpochId`, `cursorEventSeq`, `maxResults`), always completing off-tick. `lookupActorUuidAsync` / `lookupActorNamesAsync` query the archive's actor manifest (`0x27` `HQ_OP_ACTOR_LOOKUP` in clustered mode) so external moderation plugins resolve historical UUIDs and name changes without SQL.
2. **Zero-Allocation Write-Side Attribution (`AUDIT-04`):** `pushAttributionContext` / `popAttributionContext` operate on a bounded per-region primitive context stack (`depth <= 16`, fail-closed on overflow/mismatched pop, `0` tick-thread heap allocation) so bulk-edit and custom-block plugins attribute downstream engine mutations to the initiating player or plugin tag (`#worldedit`, `#machine:<id>`). Explicit `logBlockMutation` and `logContainerDelta` write directly into `RegionAuditRing` without firing Bukkit events (compatibility convenience aliases `recordBlockPlace`/`recordBlockBreak`/`recordContainerTransaction` delegate to the same ring path).
3. **Context-Aware Claim Verification (`S-003`) & Post-Batch World Mutation Hook:** `ClaimHook#canModifyBlock(ClaimVerificationContext ctx, String worldId, int x, int y, int z)` receives `ClaimVerificationContext(OperationKind opKind, @Nullable UUID actorUuid, String actorName, boolean claimOverrideGranted)` where `opKind in {REWIND, ROLLBACK, UNDO}` and `claimOverrideGranted` is true only when `goldleaf.history.override` is satisfied. After `GoldLeafBulkBlockEditService` commits each `rewind`, `rollback`, or `undo` region partition, registered read-only `PostBatchMutationListener` hooks (capped at `max-post-batch-listeners = 16`, throwing listeners quarantined after a single `WARNING` per `S-004`) receive `(opKind, txId, undoId, worldId, chunkX, chunkZ, minX, minY, minZ, maxX, maxY, maxZ, appliedBlockCount)` so external spatial-index plugins (shop/machine registries, tile map renderers) stay coherent when Bukkit block events are bypassed.

---

### 7. Unified Offline History CLI (`LcaHistoryCli`, `PITR-08`)

`LcaHistoryCli` lives in `api/anvil-api` (pure Java 17, MIT-licensed, shared with `goldleaf-ADR-055` and matching `LcaMigrationCli`'s `--output` convention from `goldleaf-ADR-014`) and executes offline via `--goldleaf-history`. Pointing `--archive` at the parent `history/` directory auto-discovers `snapshots/` and `actions/` (with `--snapshots <dir>` and `--actions <dir>` overrides if stored separately):

```bash
# List committed snapshots, tiers, region watermarks, and integrity flags
java -jar goldleaf.jar --goldleaf-history snapshots --archive <history-dir> [--format text|json]

# Checkout a point-in-time world, region, or bounding box into valid LCA-ICD-3.0 .lca + playerdata .dat
java -jar goldleaf.jar --goldleaf-history checkout --archive <history-dir> \
  --time 2026-12-17T18:30:00Z --scope world|region:0,0|box:x1,y1,z1,x2,y2,z2 \
  --output <output-dir> [--layers 0,1,2,3]

# Full cryptographic/ECC/structural integrity audit across snapshots and actions (exits nonzero on fault, S-004)
java -jar goldleaf.jar --goldleaf-history verify --archive <history-dir> [--deep-decode]

# Non-destructive 4-tier recovery into a clean target directory (never mutates source segments)
java -jar goldleaf.jar --goldleaf-history heal --archive <history-dir> --output <healed-dir>
```

- `verify` checks every `EpochMapHeader`, `BlockDirEntry`, and `MapEntry` `SEC-DED` syndrome, verifies head/tail map agreement, validates every referenced slab's `"LCPB"` header and `CRC-32C`, verifies zero dangling `anchorBlockId`/`deltaBlockId`/`dictEpochId` references, cross-checks state-linked references if `actions/` is present, and (with `--deep-decode`) runs full `L_inf = 0` decode checks across all layers.
- `heal` executes Tiers 1..4 recovery (`PITR-04`), writes repaired segments and maps into `<healed-dir>`, and emits a machine-readable JSON fault manifest listing every quarantined `(layerId, worldId, rx, rz, cx, cz, sectionY, octantIdx, epochId)`.

---

### 8. Configuration Schemas and Fail-Closed Validation Bounds

#### 8.1 `config/goldleaf.yml` (`history`, `history.commands`, & `history.snapshots`)

```yaml
history:
  exclude-worlds: []                        # Glob patterns (<= 128 entries, <= 128 chars) skipped by snapshots/actions & world-registry.meta
  commands:
    aliases: []                             # Opt-in top-level aliases (e.g. ["glh"]); /goldleaf h is built-in
    preview-ttl-seconds: 60                 # [10, 600]; sender-bound preview token lifetime
    require-preview-above-blocks: 4096      # >= 0; 0 requires preview->confirm for every mutation
    offline-region-policy: "reject"         # reject | acquire-temp-lease | storage-daemon-offline-patch
    max-post-batch-listeners: 16            # [1, 64]; cap on WorldHistoryService PostBatchMutationListener registrations
  snapshots:
    enabled: true                           # Enabled by default in standalone mode (auto-delegates when storage-daemon.enabled = true)
    archive-dir: "history/snapshots"        # Relative to world/server root (standalone mode)
    hot-epoch-interval-seconds: 300         # [60, 900]; intra-window transient churn coalescing
    hot-retention-hours: 24                 # [1, 168]
    warm-epoch-interval-minutes: 60         # [15, 360]
    warm-retention-days: 14                 # [0, 90]
    cold-retention-days: 30                 # [0, 365]; 0 disables Cold tier
    max-archive-gb: 8                       # [1, 4096]; hard disk cap enforced by LcpCompactor
    max-write-mbps: 16                      # [1, 512]; token-bucket TBW ceiling
    flush-batch-kb: 1024                    # [256, 8192]; coalesced fdatasync floor (ADR-043 E3-A)
    segment-max-mb: 128                     # [16, 1024]; unpreallocated pool segment rotation
    compact-dead-ratio: 0.40                # [0.10, 0.85]
    include-playerdata: true                # Layer 3 lossless dict-NBT snapshots
    playerdata-login-fence-ttl-seconds: 15  # [5, 60]; offline paired-playerdata 2PC login fence TTL (S-002)
    live-rewind-max-blocks: 262144          # [1024, 4194304]; per-command bounding-box safety cap
    default-container-policy: "quarantine-diff" # quarantine-diff | skip-containers | paired-playerdata | force-with-audit
```

#### 8.2 `storage-daemon.toml` (Clustered Host-Daemon Extension to `goldleaf-ADR-043`)

```toml
[history]
exclude-worlds = []                         # Shared ephemeral-world exclusion globs (<= 128 entries)

[history.snapshots]
enabled = false
archive-root = "history/snapshots"          # Under <storage-root>/history/snapshots/
hot-epoch-interval-seconds = 300
hot-retention-hours = 24
warm-epoch-interval-minutes = 60
warm-retention-days = 14
cold-retention-days = 30
max-archive-gb = 64
max-write-mbps = 16
flush-batch-kb = 1024
segment-max-mb = 128
compact-dead-ratio = 0.40
include-playerdata = true
playerdata-login-fence-ttl-seconds = 15     # [5, 60]; per-UUID offline login fence TTL
cold-erasure-export = false                 # Optional export of Cold checkpoints to 0x21 EC store
```

Fail-closed validation bounds (`S-004`):
- `flush-batch-kb >= 256` (rejects `< 256 KiB` values proven in `goldleaf-ADR-043` `E3-A` to trigger `> 2x` `btrfs` OS WAF).
- `exclude-worlds` shall contain at most `128` non-blank glob patterns (`<= 128` chars each); `max-post-batch-listeners` in `[1, 64]`; `playerdata-login-fence-ttl-seconds` in `[5, 60]`; `preview-ttl-seconds` in `[10, 600]`; `require-preview-above-blocks >= 0`; `offline-region-policy` restricted to `reject | acquire-temp-lease | storage-daemon-offline-patch`; `hot-epoch-interval-seconds` in `[60, 900]`; `warm-epoch-interval-minutes * 60 >= hot-epoch-interval-seconds`; `max-archive-gb >= 1`; `max-write-mbps >= 1`; `segment-max-mb` in `[16, 1024]`; `compact-dead-ratio` in `[0.10, 0.85]`; and `default-container-policy` restricted to the four enumerated values.
- If `storage-daemon.enabled = true` and `goldleaf.yml` enables local standalone writing to the same `<snapshots-root>`, startup fails closed with `IllegalStateException` (`PITR-05`).

---

### 9. Rule D-005 4-Part Implementation Blueprint

This ADR is the formal `Rule D-005` cross-module design proposal prior to implementation.

#### Part 1: Affected Modules and Classes

| Module | Target Class / File | Classification | Responsibility |
|---|---|---|---|
| `api/anvil-api` | `LcpArchiveFormat`, `LcpWorldRegistry`, `LcpSlabPool`, `LcpMerkleOctantPool`, `LcpMerkleDiffEngine`, `LcpEpochMap`, `LcpVoxelDeltaCodec`, `LcpDictNbtCodec`, `LcpCompactor`, `LcpArchiveEngine` | Proposed Addition | Pure Java 17 zero-Zstd `LCP-ICD-1.0` codec, immutable persisted `worldUuid <-> u16` registry (`world-registry.meta`, never recycles IDs), persistent CoW `4x4x4` Merkle octant tree (`ChunkMerkleRoot` -> `SectionMerkleNode` -> `OctantSlab`) with `O(1)` subtree diffing, content-addressed `CRC-32C` slab pool, duplicated `SEC-DED` `PitrEpochMap`, star-anchored `VoxelDelta4D` and `DictNbtDiffSlab`, tiered mark-and-sweep compactor, and 4-tier bit-rot recovery (`PITR-01..06`). |
| `api/anvil-api` | `LcaHistoryCli` | Proposed Addition | Unified offline `--goldleaf-history` CLI (shared with `goldleaf-ADR-055`) supporting `snapshots`, `checkout`, `verify`, and `heal` without booting a server (`PITR-08`). |
| `:GoldLeaf:folia-api` | `io.papermc.paper.history.WorldHistoryService` (+ query/diff/claim-context/post-batch-listener records) | Proposed Addition | Layer 1 upstream-candidate public SPI free of GoldLeaf branding (`GL-PATCH-001`, `REQ-GL-ARCH-002`, `get()`/`register()` discovery) exposing async query/diff/actor-UUID lookup (`S-005`), zero-alloc write-side attribution context, context-aware `ClaimHook`, and read-only `PostBatchMutationListener` (`PITR-09`). |
| `:GoldLeaf:sharding-common` | `LshdHistoryRpcCodec` (`0x27` / `0x28`) | Proposed Addition | Authenticated `LSHD` v1 wire codecs (`HMAC-SHA256` + `CRC-32C`) for cross-shard `S_storage` history scatter-gather queries (`0x27`, including `HQ_OP_ACTOR_LOOKUP` and exclusion filters) and `expectedLeaseEpoch`-fenced owner-shard apply batches + offline login-fenced `HA_OP_PLAYERDATA_SYNC` (`0x28`). |
| `:GoldLeaf:folia-server` | `GoldLeafPitrService`, `GoldLeafWorldHistoryService` | Proposed Addition | Layer 2 `WorldHistoryService` + `PaperHistorySpi.Provider` implementation, off-tick standalone snapshot capture queue (honoring `history.exclude-worlds` and `LcpWorldRegistry`), disabled automatically when `:GoldLeaf:storage-daemon` owns snapshots (`PITR-05`, `PITR-09`, `S-005`). |
| `:GoldLeaf:folia-server` | `GoldLeafPitrRestoreCoordinator`, `GoldLeafHistoryCommand`, `OfflinePlayerDataLoginFence` | Proposed Addition | Unified `/goldleaf history` command parser (`key:value` grammar, optional preview -> confirm token store, `goldleaf.history.*` RBAC), off-tick historical diff builder, automatic pre-operation undo checkpoint writer (`undoId`), container/playerdata anti-dupe policy enforcer (including offline per-UUID login-fenced 2PC), local two-pass `GoldLeafBulkBlockEditService` dispatch, and `0x27`/`0x28` multi-shard coordinator (`PITR-07`, `S-003`, `S-005`). |
| `:GoldLeaf:folia-server` | `GoldLeafBulkBlockEditService`, `GoldLeafCommands`, `GoldLeafConfig`, `LcaRegionStorageProvider`, `StorageBootstrapRegistrar`, `ShardingHibernationHook` | Existing Targets | Add context-aware `ClaimVerifier` (`ClaimVerificationContext`), deterministic two-pass apply ordering with boundary half-block validation, and `PostBatchMutationListener` fan-out in `GoldLeafBulkBlockEditService`; register `/goldleaf history` (shorthand `h`) and decouple root `/goldleaf` gate from `goldleaf.hud`; parse `history.exclude-worlds`, `history.commands.*`, and `history.snapshots.*` + fail-closed bounds; wire non-blocking post-flush tap, pre-cutover/pre-hibernation flush drain, and clean shutdown drain (`S-001`, `S-002`, `S-003`, `S-007`). |
| `:GoldLeaf:storage-daemon` | `DaemonPitrArchiver`, `DaemonPlayerDataLoginFence` | Proposed Addition | Consumes committed `GWAL` (`0x1A`) and `0x22` playerdata frames inside `:GoldLeaf:storage-daemon` (`S_storage`), owns authoritative `world-registry.meta` and per-UUID offline `HA_OP_PLAYERDATA_SYNC` login fences under `.goldleaf-storage.lock`, tags watermarks with `(originNodeId, leaseEpoch)`, drives `LcpArchiveEngine`, and serves zero-wake read-only checkout/actor-lookup RPC over `.goldleaf-storage.sock` and `0x27` (`PITR-05`, `PITR-06`, `PITR-07`). |

#### Part 2: Before and After Architecture Summary
- **Before:** Operators choose between periodic full `.lca` world copies (`609.13 GB/day` across 100 active regions in `goldleaf-ADR-043` `E3-C`, requiring full-server downtime to revert a griefed region) or external CoreProtect SQL databases (`80..200+ B`/event with B-tree bloat and unfiltered transient churn); `:GoldLeaf:storage-daemon` discards superseded `GWAL` chunk versions on compaction and overwrites `<uuid>.dat.zst` playerdata mirrors.
- **After:** A single pure-Java 17 lossless 4D spatiotemporal archive engine (`LcpArchiveEngine` in `api/anvil-api`) serves both standalone servers and clustered `:GoldLeaf:storage-daemon` hosts, encoding all four Minecraft state layers with zero Zstd solid streams (`L_inf = 0`), content-addressed slab deduplication (`0 B` unchanged sections), star-anchored `O(1)` time travel (`<= 2` slab reads), 4-tier `SEC-DED`/`CRC-32C` fault isolation, bounded tiered compaction, unified offline `--goldleaf-history` checkout/verify/heal, and live region-safe `/goldleaf history rewind|undo` (including multi-shard `0x27`/`0x28` coordination and zero-wake reads on hibernated shards) via `GoldLeafBulkBlockEditService`.

#### Part 3: Governing Requirements and Safety Invariants
- **Requirement ID:** `REQ-GL-STOR-010` (`PLANNED` in [`REQUIREMENTS.md`](../REQUIREMENTS.md) and [`TRACEABILITY.md`](../TRACEABILITY.md)).
- **Governing ADRs:** `goldleaf-ADR-005`, `goldleaf-ADR-006`, `goldleaf-ADR-011`, `goldleaf-ADR-030`, `goldleaf-ADR-034`, `goldleaf-ADR-036`, `goldleaf-ADR-042`, `goldleaf-ADR-043`, `goldleaf-ADR-044`, `goldleaf-ADR-050`, `goldleaf-ADR-055`, `goldleaf-ADR-056`, `goldleaf-ADR-057`, `leaf-video-ADR-003`.
- **Safety and Threading Invariants:**
  - `S-001`: Deterministic two-pass bulk apply and `box:`/`r:` boundary half-block validation prevent self-inflicted attachment pops, fluid leaks, and orphaned multi-block halves during surgical restore.
  - `S-002`: Every `FileChannel`, memory-mapped index handle, lock handle, off-tick executor, offline `paired-playerdata` login fence (bounded TTL), and chunk restore ticket releases on all normal and error paths in `finally`.
  - `S-003`: Live `/goldleaf history rewind` and `undo` preserve context-aware `ClaimVerifier` (`ClaimVerificationContext` with permission-gated override flag) and `RegionShardFence` through `GoldLeafBulkBlockEditService` (and `expectedLeaseEpoch` fencing on remote `0x28` shard dispatch).
  - `S-004`: Fail-closed validation on format versions, `SEC-DED` `DED` errors, `CRC-32C` mismatches, hash-collision byte verification, monotonic non-recycled `worldUuid <-> u16` registry exhaustion, single-writer fencing, partial `S_storage` outage reporting, `leaseEpoch` mismatches during `0x20` cutover, offline-region mutations, throwing `PostBatchMutationListener` quarantine, and config bounds; zero silent corruption skipping.
  - `S-005`: Zero synchronous disk, archive, IPC, `LSHD` RPC, or decode I/O on Folia region tick threads.
  - `S-007`: Configurable operator feedback messages for busy queues, disabled-engine notices, syntax errors, fence/offline-region rejections, and container quarantine summaries.
  - `F-001..F-003`: All live block, block-entity, entity, and playerdata mutations execute on owning Folia region threads.

#### Part 4: Risks, Trade-Offs, and Mitigations

| Risk / Failure Mode | Severity | Concrete Mitigation |
|---|---|---|
| **Container / playerdata item duplication during live rewind** | High | Default `containers:quarantine-diff` withholds container overwrites and reports exact stack diffs; operators must explicitly select `paired-playerdata` (`layer 3`, routed to the player's current hosting shard in sharded clusters) or `force-with-audit` (`goldleaf.history.override`, `PITR-07`). |
| **Dual-writer corruption between standalone JVM and `storage-daemon`** | Critical | Single-writer advisory lock (`.goldleaf-snapshots.lock` / `.goldleaf-storage.lock`) plus startup fail-closed guard disabling local JVM snapshot writes whenever `storage-daemon.enabled = true` (`PITR-05`). |
| **Lease cutover (`0x20`) or shard hibernation racing a multi-shard rewind** | High | Remote `0x28` apply batches carry `expectedLeaseEpoch` checked against `RegionShardFence` (failing closed on mismatch); unleased/hibernated regions fail closed by default (`offline-region-policy = "reject"`); `0x20` `QUIESCE` and `beforeHibernate()` flush final `0x1A` state before handing off ownership. |
| **Region migration splitting historical epochs across multiple `S_storage` hosts** | High | Every `PitrEpochMap` region watermark carries `(originNodeId, leaseEpoch)`, `RF >= 2` mirrors replicate `0x1A` deltas to backup `S_storage` hosts, Cold checkpoints replicate to `ColdRegionBlobStore` / `0x21`, and `0x27` scatter-gather merges by `(wallTimeMillis, leaseEpoch)` with explicit partial-coverage warnings if an `S_storage` peer is offline (`S-004`). |
| **Cross-region inconsistency on wall-clock snapshots in Folia** | Medium | Each `PitrEpochMap` stores per-region `(worldId, rx, rz, originNodeId, leaseEpoch) -> regionTickWatermark` so `layer 0/1/2` within any region come from one consistent flush generation; operators are informed that distant regions are epoch-window bounded. |
| **64-bit content-hash collision aliasing unrelated sections** | High | Every `contentHash64` hit verifies exact byte-for-byte payload equality against the candidate slab before reusing `sourceBlockId` (`PITR-02`, `S-004`). |
| **Compaction I/O starving live NVMe chunk reads** | Medium | Token-bucket write cap (`max-write-mbps = 16`), coalesced `>= 1 MiB` `fdatasync`, unpreallocated segments (`1.07x` WAF), and `compact-dead-ratio = 0.40` floor (`PITR-06`). |
| **Dynamic dungeon/minigame world churn saturating or aliasing `worldId: u16`** | High | Persist an immutable monotonic `worldUuid <-> u16` registry (`world-registry.meta`, never recycling deleted world IDs, failing closed at `65,534`) and exclude ephemeral worlds via `history.exclude-worlds` globs before registry enrollment (`PITR-02`, `S-004`). |
| **Offline player race-logging in during `containers:paired-playerdata` restore** | High | Hold a short-lived per-UUID login fence (`playerdata-login-fence-ttl-seconds`) on `S_storage`/standalone store across the 2-phase `HA_OP_PLAYERDATA_SYNC` commit, deferring concurrent logins until atomic `layer 3` rename or abort release (`PITR-07`, `S-002`, `S-004`). |
| **Attachment pops, fluid leaks, or orphaned multi-block halves on `box:`/`r:` restore** | Medium | Execute deterministic two-pass apply inside `GoldLeafBulkBlockEditService` (Pass 1 solid/support blocks, Pass 2 attached/fluid/multi-block blocks bottom-up) and validate live sibling blocks across restore boundaries, skipping incompatible halves with explicit `skippedBoundaryHalfBlocks` accounting (`PITR-07`, `S-001`). |
| **Larger storage size for opaque plugin PDC/book text vs. Zstd solid blocks** | Low | Native columnar string dictionaries (`DictStructuresStream` + `shared-*.lcpd`) compress repeated keys/tags losslessly without introducing Zstd multi-chunk corruption blast radius (`PITR-01`, `PITR-04`). |

---

## Invariants & Requirements

| Req ID | Invariant (`shall` / `shall not`) | Locked Default / Bound | Verification Test(s) |
|---|---|---|---|
| `REQ-GL-STOR-010` | Lossless 4D spatiotemporal snapshot archive (`.lcp`, `LCP-ICD-1.0`) shall prohibit Zstd/Zlib/LZ4 solid streams and external dictionaries (`PITR-01`), decouple immutable `256 B`-aligned `CRC-32C` content-addressed slabs and persistent CoW `4x4x4` Merkle octant trees (`ChunkMerkleRoot -> SectionMerkleNode -> OctantSlab`, `0 B` inline uniform octants/sections, `O(1)` pointer-equality subtree diffing) from duplicated `SEC-DED` `PitrEpochMap` checkpoints with `(originNodeId, leaseEpoch)` watermarks, exact-byte dedup verification, immutable non-recycled `worldUuid <-> u16` registry (`world-registry.meta`), and `history.exclude-worlds` filtering (`PITR-02`), bound random-access node decode to `<= 2` reads via star-anchored `SectionMerkleNode`/`VoxelDelta4D`/`DictNbtDiffSlab` (`PITR-03`), enforce 4-tier `64`-voxel / single-slab fault isolation (`PITR-04`), run a unified Java 17 `:anvil-api` engine across standalone off-tick and clustered `:GoldLeaf:storage-daemon` (`S_storage`) modes under single-writer fencing with zero-wake hibernated reads (`PITR-05`), enforce tiered compaction with `>= 1 MiB` coalesced `fdatasync` and bounded TBW (`PITR-06`), dispatch live `/goldleaf history` (`rewind`, `undo`) surgical operations (unified `key:value` grammar, optional `preview` -> `confirm <token>`, fine-grained `goldleaf.history.*` permissions, `0x27`/`0x28` multi-shard routing) through deterministic two-pass `GoldLeafBulkBlockEditService` with context-aware `ClaimVerifier`, boundary half-block validation, `PostBatchMutationListener` notifications, cluster-wide pre-operation undo checkpoints, and online/offline login-fenced `paired-playerdata` container anti-dupe policies (`PITR-07`), provide unified offline `--goldleaf-history` `snapshots`/`checkout`/`verify`/`heal` CLI (`PITR-08`), and expose Layer 1 `io.papermc.paper.history.WorldHistoryService` in `:GoldLeaf:folia-api` free of GoldLeaf branding (`PITR-09`). | `history.snapshots.enabled = true` (standalone; `max-archive-gb = 8`; `storage-daemon.toml` defaults `false`), `history.exclude-worlds = []`, `require-preview-above-blocks = 4096`, `preview-ttl-seconds = 60`, `offline-region-policy = "reject"`, `max-post-batch-listeners = 16`, `playerdata-login-fence-ttl-seconds = 15` (`[5, 60]`), `flush-batch-kb = 1024` (`>= 256`), `max-write-mbps = 16`, star delta `<= 16` octants or `<= 0.65 * anchor`, `<= 2` node hops, `64`-voxel octant blast radius, `default-container-policy = "quarantine-diff"` | `LcpFormatAndFaultIsolationTest`, `LcpWorldRegistryTest`, `LcpMerkleOctantDiffParityTest`, `LcpStarDeltaParityTest`, `LcpTieredCompactionTest`, `LshdHistoryRpcCodecTest`, `GoldLeafPitrRestoreCoordinatorTest`, `GoldLeafWorldHistoryServiceTest`, `LcaHistoryCliTest` |

---

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Zstd (`RFC 8878`) Solid Blocks + External Trained Dictionary** | A single bit flip in a Zstd FSE/Huffman header or LZ77 back-reference invalidates an entire `64 KiB..1 MiB` solid block (destroying dozens of chunks/epochs simultaneously), and corrupting the external dictionary causes total archive loss (`PITR-01`, `PITR-04`). |
| **CoreProtect-Style SQLite/MySQL Row-Per-Event B-Trees** | Incurs `80..200+ B` per block event due to row headers, page slack, and 2-3 B-tree indexes, records unfiltered transient water/piston/hopper tick churn, and causes database write stalls under high survival load. |
| **Fixed-`K` 4D Temporal Superblock Cubes (`16x16x16xK`)** | Requires buffering `K` epochs before flushing (or rewriting partial cubes on crash), increasing dirty-window RPO and memory pressure compared to append-only star-anchored deltas over an immutable slab pool. |
| **Periodic Full `.lca` Region Copies** | Measured at `609.13 GB/day` across 100 active regions in `goldleaf-ADR-043` `E3-C` (`361.9%` of a `300 TBW` QLC SSD over 5 years) and requires offline server restarts to revert a single griefed chunk. |
| **Flat `16x16x16` Section-Only Slabs Without `4x4x4` Merkle Octant Sharing** | Empirically measured in `GoldLeafCausalAstStorageBenchmarkTest` as `1.03x..1.86x` larger on disk (`0.88` vs `0.70 MiB` realistic, `0.95` vs `0.51 MiB` storm), `2.8x..8.2x` slower on `8x8x8` surgical box diffs (`64.8` vs `7.9 us`), and `64x` coarser on 1-bit fault blast radius (`4,096` vs `64` voxels) because every edited section must be decoded and re-serialized at `4,096`-voxel granularity. |
| **Periodic Base + Linear Reverse-Delta Chains (`t -> t-1 -> ... -> 0`)** | Random-access checkout at epoch `T` walks `O(N)` sequential deltas, and a single corrupted intermediate delta breaks all older timestamps in that chain (`PITR-03`, `PITR-04`). |
| **Retaining Historical Chunk Slabs Inside Live `r.<rx>.<rz>.lca` Files** | Inflates live region working sets, degrades page-cache density for active gameplay reads, and conflicts with `LcaLiveArchive#compactIfFragmented` (`goldleaf-ADR-050`). |

---

## Consequences

- **Positive:**
  - Eliminates periodic full-world backup write amplification while delivering minute-level RPO and `O(1)` (`<= 2`-hop) random-access point-in-time recovery across blocks, biomes, light, block entities, scheduled ticks, entities, POI, and playerdata.
  - Bounds bit-rot and NVMe sector corruption strictly to individual `4x4x4` `CRC-32C`-framed octants (`64` voxels) and self-contained slabs with transparent `SEC-DED` pointer repair and zero Zstd cascading failure modes.
  - Unifies standalone single-node servers and clustered `goldleaf-ADR-043` `:GoldLeaf:storage-daemon` hosts on one pure-Java 17 `:anvil-api` format and offline verification/healing CLI.
  - Enables live, region-safe surgical bounding-box restores (`O(1)` Merkle subtree diffing) on running Folia servers with automatic pre-restore undo epochs and container/playerdata anti-dupe controls.
- **Negative / Trade-offs:**
  - High-entropy arbitrary text inside third-party plugin PDC or book-and-quill NBT payloads achieves slightly lower raw byte compression without outer Zstd/LZ77, traded deliberately for single-slab fault isolation and `O(1)` independent decode.
  - Maintaining the causal `contentHash64 -> sourceBlockId` deduplication index (for octants, section nodes, and chunk roots) and `PitrEpochMap` metadata requires bounded off-heap/memory-mapped RAM (`~4..16 MiB` per active server/daemon) and periodic mark-and-sweep segment compaction.
  - Per-player forensic attribution (`u:<player>` selective rollback and Causal Action DAG logging) lives in companion opt-in [`goldleaf-ADR-055`](goldleaf-ADR-055-causal-ast-attributed-audit-and-split-plane-sidecar-index.md) so state PITR remains decoupled from tick-thread actor capture.

---

## Verification & Acceptance Plan (For Future Implementation)

Implementation of `goldleaf-ADR-054` shall satisfy all four verification gates (`docs/dev/VERIFICATION_GATES.md` / `REQ-GL-STOR-010`) before promotion from `Proposed` to `Accepted`:

1. **`Gate 1` Deterministic Unit, Fault-Injection, and Parity Tests:**
   - `LcpFormatAndFaultIsolationTest` (`api/anvil-api`): Bit-exact `L_inf = 0` round-trip across all 4 layers; 1-bit flip injection into `EpochMapHeader`, `BlockDirEntry`, and `MapEntry` verifies Tier 1 transparent `SEC-DED` repair; 1-bit flip injection inside a `MerkleOctant4x4x4` slab verifies `64`-voxel quarantine while the other `63` octants in the section decode intact; full `4 KiB` sector zeroing inside `seg-*.lcpb` verifies Tier 4 quarantine affects strictly intersecting slabs while `100%` of neighboring sections, chunks, and layers decode intact; verifies zero Zstd/Zlib/LZ4 magic headers appear anywhere in `.lcp` outputs.
   - `LcpWorldRegistryTest` (`api/anvil-api`): Verifies monotonic `worldUuid <-> u16` assignment (`1..65534`), non-recycling across world delete/recreate, fail-closed rejection at `65,534` cap (`S-004`), duplicated head/tail `CRC-32C` failover on `world-registry.meta`, and zero-enrollment exclusion for worlds matching `history.exclude-worlds` globs.
   - `LcpMerkleOctantDiffParityTest` (`api/anvil-api`): Verifies bit-exact `L_inf = 0` equivalence between Merkle octant `O(1)` pointer-equality bounding-box/chunk diffs and brute-force dense voxel diffs across `REALISTIC_SMP`, `ADVERSARIAL_HIGH_ENTROPY`, and `GRIEF_AND_FARM_STORM` profiles, plus zero-injection 24-epoch single-voxel history parity and inline uniform octant/section `0 B` pool accounting.
   - `LcpStarDeltaParityTest` (`api/anvil-api`): Randomized multi-epoch edits across `100+` epochs verify `<= 2` node reads per section checkout, exact-byte `contentHash64` collision guard (forced colliding hash test), re-anchoring above `16` dirty octants or `> 65%` size, and `0 B` payload allocation on revert-to-anchor or unchanged epochs.
   - `LcpTieredCompactionTest` (`api/anvil-api`): Hot -> Warm -> Cold retention transitions, Roaring-bitmap mark-and-sweep compaction via atomic sibling segment swap (crash injection mid-compaction leaves prior `pitr-head.meta` intact), `max-archive-gb` enforcement, and `max-write-mbps` pacing.
   - `LshdHistoryRpcCodecTest` (`:GoldLeaf:sharding-common`): Verifies exact Big-Endian round-trip across every `0x27` (`0x01..0x0A`) and `0x28` (`0x01..0x08`) opcode (including `HQ_OP_ACTION_QUERY` exclusion filters + `CHUNK` scope, `HQ_OP_ACTOR_LOOKUP`, `skippedBoundaryHalfBlocks`, and offline `HA_OP_PLAYERDATA_SYNC` `playerState` `0..6` with `fenceTtlSeconds`), `A.1.1` `HMAC-SHA256` + `CRC-32C` fail-closed rejection on tamper/truncation/trailing bytes, clock-skew and `frameSeq` replay rejection, `targetNodeId` mismatch rejection, `960 B` WAN-MTU and `48_000 B` LAN fragmentation + selective `FRAG_ACK` reassembly with `MAX_INFLIGHT_STREAMS` / `8 MiB` cap enforcement, reserved-bit fail-closed checks on `48 b` `voxelOps[]`, and `0` Zstd/Zlib/LZ4 headers on wire payloads.
   - `GoldLeafPitrRestoreCoordinatorTest` (`:GoldLeaf:folia-server`): Off-tick diff computation (`S-005`), unified `/goldleaf history` `key:value` parsing, optional `preview` -> `confirm <token>` policy locking, fine-grained `goldleaf.history.*` permissions + decoupled root `/goldleaf` gate, automatic cluster-wide pre-operation undo checkpoint creation (`undo <undoId>`), deterministic two-pass `GoldLeafBulkBlockEditService` apply (solid/support before torches/redstone/fluids/doors + `box:`/`r:` boundary half-block validation) + context-aware `ClaimVerifier` (`ClaimVerificationContext` with `goldleaf.history.override` gating, `S-003`) + `RegionShardFence` / `0x28` `expectedLeaseEpoch` fence enforcement, fail-closed `offline-region-policy`, `0`-wake `0x27` reads over `S_storage`, and all four `containers:` modes including offline `paired-playerdata` per-UUID login fencing (concurrent login rejected during 2PC, TTL release on coordinator abort, atomic `layer 3` patch).
   - `GoldLeafWorldHistoryServiceTest` (`:GoldLeaf:folia-server`): Verifies `WorldHistoryService.get()`/`register()` discovery without GoldLeaf branding (`GL-PATCH-001`), non-blocking `CompletableFuture` snapshot/diff/action-query/actor-UUID lookup parity (`S-005`), zero-allocation `pushAttributionContext`/`popAttributionContext` + direct `logBlockMutation`/`logContainerDelta` ring writes, context-aware `ClaimHook` invocation, and read-only `PostBatchMutationListener` notifications + throwing-listener quarantine (`S-004`).
   - `LcaHistoryCliTest` (`api/anvil-api`): End-to-end offline `--goldleaf-history` `snapshots`, `checkout --output` emitting valid `LCA-ICD-3.0` `.lca` files readable by `LcaRegionReader`, `verify` returning exit code `0` on clean archives and nonzero on injected corruption, and `heal --output` reconstructing a damaged archive into a clean directory without mutating source files.
   - `GoldLeafMinimaxDominanceProofTest` (`api/anvil-api`): Disk-backed empirical verification of Theorem A minimax section dispatch (`SEC_MODE_FULL_RLE` co-located `SEC-DED` octant bundle, `SEC_MODE_STAR_DELTA`, `SEC_MODE_FLAT_PALETTE`, `SEC_MODE_RAW_PACKED`), Theorem C bounded disk I/O (`0` write-path dedup reads via synchronized 128-bit SHA-256 keys in `LcpSlabPool` and frontier hash/root caching in `LcpMerkleOctantPool`, `<= 2` sequential slab reads per full-section checkout), and Tier 4 `64`-voxel fault quarantine across reopened archives (`corruptSlabLocations` + `SEC-DED` header healing + per-octant `CRC-32C`).
2. **Minimax Competitive Bounds and Disk-Backed Measurements (`LcpSlabPool`, `LcpMerkleOctantPool`):**
   - **Minimax Section Bound:** For every `16x16x16` section `S`, `LcpMerkleOctantPool#putSection` selects `argmin` across inline uniform (`0 B`), star-anchored CoW delta (`<= 16` dirty octants), co-located bundled Merkle (`SEC_MODE_FULL_RLE`), `SEC-DED`-palette flat section (`SEC_MODE_FLAT_PALETTE`), and bit-packed raw section (`SEC_MODE_RAW_PACKED`), bounding encoded size to `min(Merkle, StarDelta, FlatPalette, RawPacked) + O(1)` bytes while preserving per-octant `CRC-32C` (`64`-voxel blast radius) across all non-uniform modes.
   - **Bounded Disk I/O:** Synchronized 128-bit SHA-256 content keys in `LcpSlabPool` plus active-frontier root/voxel hashes eliminate write-path verification disk reads (`0` reads on duplicate commit), while co-locating newly created octants inside each `SectionMerkleNode` slab bounds full-section checkout to `1` slab read for anchors/flat/raw sections and `<= 2` slab reads for star deltas.
   - **Measured Disk-Backed Results (`GoldLeafMinimaxDominanceProofTest`):**
     - `16`-chunk x `24`-section terrain across `12` sparse-edit epochs: `LCP-Minimax = 127,744 B` on disk vs `Zstd(3)` snapshots (`146,024 B`), `LZ4` snapshots (`752,274 B`), and raw (`75,497,472 B`), with `0` disk reads on duplicate epoch commit and `<= 2` slab reads per section checkout.
     - Adversarial `32`-state sparse-ID dense noise (all `64` octants non-uniform): `SEC_MODE_FLAT_PALETTE` = `3,072 B` (vs `16,384 B` raw), `1` slab read, `0` lost voxels on `SEC-DED` palette 1-bit flip, and strictly `64` voxels quarantined on octant slice 1-bit flip.
     - Adversarial `4,096`-state white noise: `SEC_MODE_RAW_PACKED` = `6,656 B` (vs `16,384 B` raw), `1` slab read.
   - **Optional Native C11/SIMD Acceleration (`LcpNativeCodecSpi`, `goldleaf-ADR-028` ABI `4u`):** `:anvil-api` remains standalone pure Java 17 and delegates `4x4x4` octant packing/unpacking, `SEC_MODE_FLAT_PALETTE` / `SEC_MODE_RAW_PACKED` section packing/unpacking, and `SEC-DED (72, 64)` batch decoding through `LcpNativeCodecSpi` (provided in `:GoldLeaf:folia-server` by `GoldLeafLcpNativeCodecProvider` -> `GoldLeafNativeBridge` `critical(true)` FFM leaves `<= 50 us` p99, gated by `native-accel.pitr-codec` and `-Dgoldleaf.native.disable=true`). `GoldLeafPitrAuditNativeParityBenchmarkTest` verifies byte-for-byte Java-vs-Native slab parity across `scalar` and `AVX2+BMI2`, `ASan`/`UBSan` cleanliness (`testGoldLeafNativeSanitizers`), and post-C2 `Gate 10` speedups (`17.71x` / `99.7%` alloc cut on `gl_lcp_pack_flat_section`, `17.18x` / `98.3%` alloc cut on `gl_lcp_pack_raw_section`, `2.78x` on `gl_lcp_pack_octant64`, `3.18x` / `85.9%` alloc cut on `gl_lcp_secded_decode_batch`; `secDedEncodeBatch` stays routed to pure Java via `STATUS_FALLBACK` per `Gate 10`).
3. **`Gate 2..4` Static, Diff, and Hardware Acceptance:**
   - All 7 locks in `GoldLeaf/scripts/check_goldleaf_invariants.py`, `GoldLeaf/scripts/check_goldleaf_definitions.py`, and `scripts/lint_doc_register.py --check-prose` pass with zero errors.
   - Promote `REQ-GL-STOR-010` from `PLANNED` to `ACTIVE` in `REQUIREMENTS.md` and `TRACEABILITY.md`, and register static predicates in `INVARIANT_CONTRACTS.json`.

---

## References

- **Primary External Citations (verified in [`REFERENCES.md`](../REFERENCES.md)):**
  - G. Castagnoli, S. Bräuer, & M. Herrmann, *"Optimization of Cyclic Redundancy-Check Codes with 24 and 32 Parity Bits,"* *IEEE Transactions on Communications*, 41(6):883-892, 1993 ([DOI: 10.1109/26.231911](https://doi.org/10.1109/26.231911)) - Hardware `CRC-32C` slab and header framing.
  - D. Sheinwald et al., [RFC 3385: iSCSI CRC/Checksum Considerations](https://www.rfc-editor.org/info/rfc3385), Sept. 2002 & J. Satran et al., [RFC 3720: iSCSI](https://www.rfc-editor.org/info/rfc3720), Apr. 2004 - `CRC-32C` framing properties.
  - R. W. Hamming, *"Error Detecting and Error Correcting Codes,"* *Bell System Technical Journal*, 29(2):147-160, 1950 ([DOI: 10.1002/j.1538-7305.1950.tb00463.x](https://doi.org/10.1002/j.1538-7305.1950.tb00463.x)) & M. Y. Hsiao, *"A Class of Optimal Minimum Odd-Weight-Column SEC-DED Codes,"* *IBM J. Res. Develop.*, 14(4):395-401, 1970 - Extended Hamming `(72, 64)` `SEC-DED` pointer protection.
  - S. Chambi, D. Lemire, O. Kaser, & R. Godin, *"Better bitmap performance with Roaring bitmaps,"* *Software: Practice and Experience*, 46(5):709-719, 2016 ([DOI: 10.1002/spe.2325](https://doi.org/10.1002/spe.2325)) - Compaction live-set marking and sparse octant/delta bitmaps.
  - G. M. Morton, *"A Computer Oriented Geodetic Data Base and a New Technique in File Sequencing,"* IBM Ltd., Ottawa, Canada, Mar. 1966 - 3D Morton (Z-order) space-filling curve inside `4x4x4` `OctantSlab` encoding.
  - J. Skilling, *"Programming the Hilbert curve,"* *AIP Conference Proceedings*, 707(1):381-387, 2004 ([DOI: 10.1063/1.1751381](https://doi.org/10.1063/1.1751381)) - Spatial octant/voxel ordering in `LCA-ICD-3.0` and `VoxelDelta4D`.
  - G. L. Steele Jr., D. Lea, & C. H. Flood, *"Fast Splittable Pseudorandom Number Generators,"* *ACM OOPSLA '14*, pp. 453-472, 2014 ([DOI: 10.1145/2660193.2660195](https://doi.org/10.1145/2660193.2660195)) - `SplitMix` 64-bit mixing for `contentHash64`.
  - Y. Collet & M. Kucherawy (Ed.), [RFC 8878: Zstandard Compression and the `application/zstd` Media Type](https://www.rfc-editor.org/info/rfc8878), Feb. 2021 - Evaluated and rejected for solid-stream `.lcp` archive storage due to multi-chunk bit-rot blast radius.
- **Related GoldLeaf ADRs:**
  - [`goldleaf-ADR-005`](goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md): Native `.lca` Format (`LCA-ICD-3.0`) Adoption Across Disk, Memory, and Network
  - [`goldleaf-ADR-006`](goldleaf-ADR-006-native-chunk-telemetry-and-execution-mask-spi.md): Native Chunk Telemetry and Execution Mask SPI (`ChunkTelemetryService` Layer 1 discovery pattern)
  - [`goldleaf-ADR-011`](goldleaf-ADR-011-folia-operational-ergonomics-and-region-context-watchdog-diagnostics.md): Folia Operational Ergonomics, Region-Context Watchdog Diagnostics, and Region-Safe Admin Commands
  - [`goldleaf-ADR-014`](goldleaf-ADR-014-zero-friction-migration-cli-honest-auto-tuner-and-technical-parity-surface.md): Offline Migration CLI (`.lca <-> .mca`), Hardware Auto-Tuner Config Surface, and Technical-Vanilla Parity Compatibility
  - [`goldleaf-ADR-030`](goldleaf-ADR-030-true-zero-copy-gpu-dma-and-disk-to-active-memory-activation.md): True Zero-Copy GPU DMA and Symmetric Disk-to-Active-Memory `.lca` Activation (ICD v3)
  - [`goldleaf-ADR-034`](goldleaf-ADR-034-disaggregated-sharded-storage-and-player-state-handoff.md): Disaggregated Sharded World Storage & Authoritative Player-State Handoff
  - [`goldleaf-ADR-036`](goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md): Spatially-Aware Load-Balanced Placement, Live Lease Transfers, Crowd Offload & Declustered RAID Redundancy
  - [`goldleaf-ADR-042`](goldleaf-ADR-042-elastic-sharding-hibernation-and-demand-redistribution.md): Elastic Sharding, Zero-Idle Hibernation, Proxy-Automated Wake, and 3-Axis Demand Redistribution
  - [`goldleaf-ADR-043`](goldleaf-ADR-043-always-on-host-storage-daemon-and-wal-raid-plane.md): Always-On Host Storage Daemon, Single-Segment Chunk-Delta WAL, and Decoupled LAN RAID Plane
  - [`goldleaf-ADR-044`](goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md): Default-Active Lock-Free Paper Plugin Compatibility & Engine-Managed Locality
  - [`goldleaf-ADR-050`](goldleaf-ADR-050-zero-alloc-connection-ring-and-vfs-extent-latched-lca-io.md): Zero-Allocation Bounded `Connection` Packet Ring Buffer and VFS Extent-Latched `.lca` Concurrent I/O
  - [`goldleaf-ADR-055`](goldleaf-ADR-055-causal-ast-attributed-audit-and-split-plane-sidecar-index.md): Zero-Zstd Causal Action DAG Attributed Audit (`LCAU-1.0`), Split-Plane Rebuildable Sidecar Indexes, and Conflict-Aware Selective Undo
  - [`goldleaf-ADR-056`](goldleaf-ADR-056-generalized-kinematic-telemetry-and-lag-compensated-context-spi.md): Generalized Kinematic Telemetry, Combat Rewind, and Local Voxel-Delta Context SPI (`KinematicTelemetryService`)
  - [`goldleaf-ADR-057`](goldleaf-ADR-057-lctk-spatiotemporal-kinematic-clip-format-and-virtual-replay.md): Zero-Zstd Spatiotemporal Kinematic Clip Format (`LCTK-ICD-1.0`), Trigger-Flushed Archival, and Packet-Only Virtual Replay
- **Monorepo Sibling Specifications and Empirical Benchmarks (provenance references):**
  - `api/anvil-api/docs/ICD.md` (`LCA-ICD-3.0`: `SEC_EXT_RANK_EXCLUDED`, `SEC_EXT_GRAY_BITPLANES`, `LCA_LIGHT_TABLE_V1`, `ChunkPatchTail`, `ColumnarBlockEntityStream`, `ColumnarTickStream`, `DictStructuresStream`, 4-tier bit-rot recovery)
  - `api/anvil-api/src/test/java/io/github/dailystruggle/anvil/GoldLeafCausalAstStorageBenchmarkTest.java` (Verified empirical prototype for persistent CoW `4x4x4` Merkle octant sharing, `O(1)` subtree diffing, and `64`-voxel fault isolation across `REALISTIC_SMP`, `ADVERSARIAL_HIGH_ENTROPY`, and `GRIEF_AND_FARM_STORM`)
  - `api/anvil-api/docs/adr/anvil-api-ADR-005-performance-gated-entropy-and-prediction-carryovers.md`
  - `api/anvil-api/docs/adr/anvil-api-ADR-007-zero-copy-offheap-mode-a-io-gather-write-and-prioritized-dictionaries.md`
  - `api/anvil-api/docs/adr/anvil-api-ADR-008-single-authoritative-on-disk-lca-format.md`
  - `leaf-video/docs/adr/leaf-video-ADR-003-spatiotemporal-database-decode-map-and-causal-compaction.md` (`DecodeMapPacket` `LCV_MAP1`, content-addressed pool, flattened star dependencies, unflattened layers)
  - `corpus-atlas/docs/adr/corpus-atlas-ADR-009-dual-regime-corpus-compiler-multi-facet-evidence-and-split-plane-isolation.md` & `corpus-atlas/docs/adr/corpus-atlas-ADR-010-tri-regime-temporal-stream-compiler-multi-lens-auditing-and-federated-interop.md` (Split-plane isolation and causal AST temporal compaction precedents)
- **Verified GoldLeaf Source Files:**
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/LcaRegionStorageProvider.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/LcaMigrationCli.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/ShardedColdStorageCoordinator.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compat/GoldLeafBulkBlockEditService.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compat/ServerLevelBulkBlockEditExecutor.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/diagnostics/GoldLeafCommands.java`
