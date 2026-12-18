# goldleaf-ADR-034: Disaggregated Sharded World Storage & Authoritative Player-State Handoff

- **Status:** Accepted (Implemented)
- **Date:** 2026-11-29
- **Context:** GoldLeaf (`LeafCraftDev/GoldLeaf`), Quicksilver (`LeafCraftDev/Quicksilver`), `goldleaf-ADR-001` (Stage 4 Native Sharding), `goldleaf-ADR-002` (§2 Tiered Routing), `goldleaf-ADR-005` (`.lca` Region Storage), `S-002`, `S-004`, `S-005`.

---

## 1. Context & Problem Statement

In a multi-node `GoldLeaf` + `Quicksilver` cluster, each Folia shard holds a disjoint set of `RegionShardFence` leases covering `16x16` Folia sections (aligned `2x2` into `32x32` `.lca` regions, or `1:1` at `gridExponent = 5`). Without storage partitioning and plane separation, multi-node sharding suffers from three structural flaws:

1. **Disk Capacity & SSD Write-Endurance (TBW) Amplification:** If every shard writes any chunk it touches (including read-only halo chunks across a seam) to its own local NVMe, disk consumption scales as $O(N)$ instead of $O(1)$ per world, SSD wear increases linearly with cluster size, and concurrent writers risk diverging `.lca` region files.
2. **Durability vs. Local NVMe Cost Trade-Off:** Pure shared-nothing local NVMe saves capacity and TBW by $1/N$, but losing a single worker drive loses that shard's unique regions and blocks dynamic region migration or failover onto another host.
3. **Player & Session State Divergence:** Unlike terrain (`region/`, `entities/`, `poi/`), players roam across shards. Storing `playerdata/<uuid>.dat` only on each shard's local filesystem causes inventory loss, item duplication hazards, and stale spawn coordinates when a player returns to an origin shard.

---

## 2. Architectural Inspiration: Google / YouTube Disaggregated Serving & Storage

This design applies the core storage principles of **Google/YouTube's serving architecture** (Colossus/GFS durable cold blob store + edge/worker NVMe hot cache + Bigtable/Vitess single-writer shard ownership + Spanner/Vitess strongly-consistent metadata plane) directly to sharded Minecraft:

| Google / YouTube Concept | GoldLeaf + Quicksilver Equivalent | Role & Guarantee |
|---|---|---|
| **Colossus (Durable Cold Blob Origin)** | `ColdRegionBlobStore` (`FileSystemColdRegionBlobStore` / shared NAS / CephFS / object store) | Durable single source of truth for cold `r.<rx>.<rz>.lca` region files; enables failover and dynamic worker rebalancing. |
| **Edge / Worker NVMe Cache (Zipfian Long-Tail)** | Local shard NVMe `.lca` directory + `ShardedColdStorageCoordinator` LRU eviction | Holds only each shard's **hot working set** (active spawn, bases, highways). Rarely visited long-tail regions are flushed asynchronously and evicted from local NVMe once confirmed durable in the cold store. |
| **Bigtable / Vitess Single-Writer Tablet Lease** | `RegionShardFence` (`GoldLeafShardLeaseTable`) + `LcaRegionStorageProvider` write fence | At most **one** shard writes a given `32x32` `.lca` region file at a time. Remotely leased halo chunks are strictly read-only on non-owning shards and are **never written** to local disk. |
| **Spanner / Vitess Metadata & Session Plane** | Inline `LSHD` `0x15` (`FRAME_PLAYER_STATE_SNAPSHOT`) + optional `shared-playerdata-dir` | Decouples small, strongly-consistent player state (`playerdata`) from large terrain blobs so inventory, health, XP, enderchest, and exact position transfer atomically across shards. |

---

## 3. Decision

### 3.1 Terrain Blob Plane: Lease-Gated Local NVMe Write-Back Cache + Async Cold Origin

1. **Single-Writer Lease Write Fence (`LcaRegionStorageProvider`):**
   - When `sharding.enabled = true` and `sharding.storage.enforce-lease-write-fence = true`, `LcaRegionStorageProvider` checks `RegionShardFence#isRemoteLeasedSection` (by `worldId` and Folia section coordinates) before executing `startWrite`, `write`, `finishWrite`, or `commitAndGetSplicedChunkFrameCoW`.
   - Writes targeting remotely leased sections are skipped cleanly: any attached `DirectFreshLcaWritePayload` releases its off-heap resources immediately (`S-002`), and the `fencedRemoteWritesSkipped` (`LongAdder`) counter increments. No disk I/O is issued for halo chunks.
2. **Off-Tick Read-Through Cold Hydration (`ColdRegionBlobStore`):**
   - `ColdRegionBlobStore` defines a minimal, pluggable Layer 2 SPI (`fetchRegionIfPresent`, `uploadRegionAtomic`, `hasRegion`, `close`), with `FileSystemColdRegionBlobStore` built in using temp-file + `StandardCopyOption.ATOMIC_MOVE` for shared POSIX/NFS/CephFS/NAS mounts.
   - On a local NVMe cache miss in `LcaRegionStorageProvider#readData` / `read` / `readRawChunkFrame` (strictly on Moonrise I/O threads, `S-005`), if a `ColdRegionBlobStore` is configured and the chunk is not remotely leased, GoldLeaf hydrates `r.<rx>.<rz>.lca` from the cold store onto local NVMe before opening the region.
3. **Async Write-Back Checkpointing & Fail-Closed LRU Eviction (`ShardedColdStorageCoordinator`):**
   - Runs on a dedicated off-tick daemon scheduler (`S-005`, `AutoCloseable` per `S-002`), never blocking Folia region tick threads.
   - `LcaRegionStorageProvider` records dirty `(worldId, regionX, regionZ, localPath)` entries on local writes. `GoldLeafShardEngine#onRegionInactive` / `onRegionDestroy` also trigger eager dirty flushes.
   - Periodically (`sharding.storage.cold-sync-interval-sec`) and on shutdown, dirty `.lca` files are uploaded atomically to `ColdRegionBlobStore`.
   - When `sharding.storage.local-nvme-cache-max-mb > 0`, `ShardedColdStorageCoordinator` runs LRU eviction across local `.lca` files with **three mandatory fail-closed guards (`S-004`)**:
     1. **Closed-FD guard:** Never evict a `.lca` file currently open in `LcaRegionFileStorage#getOpenRegionIfCached(rx, rz)`.
     2. **Not-locally-leased guard:** Never evict a region currently holding an active local lease in `GoldLeafShardLeaseTable`.
     3. **Verified-cold-durability guard:** Never delete a local `.lca` file unless its latest `(lastModifiedMillis, fileSize)` has been confirmed uploaded to `ColdRegionBlobStore` (and `hasRegion` returns `true`).

### 3.2 Player / Session Metadata Plane: Inline `LSHD` `0x15` Handoff + Optional Shared `playerdata`

1. **Inline Atomic Player-State Snapshot (`LSHD` v1 Frames `0x15` / `0x16`):**
   - Extends `RegionMigrationHook` with two default methods: `onPlayerStateSnapshotReady(ServerLevel, UUID, String targetShardId, byte[] encodedNbt)` and `consumePendingPlayerState(UUID)`.
   - Right after closing open non-inventory containers in `ServerPlayer#doTick` (preventing container dupes) and immediately before emitting `0x14` (`FRAME_PLAYER_HANDOFF`), `ServerPlayer` encodes its authoritative `CompoundTag` via **`PlayerStateDictionaryCodec`** — a **zero-decompression shared-dictionary binary NBT codec** (`CODEC_SHARED_DICT_V1 = 0x01`) with a **top-level field offset directory** for **O(1) random-access reads** (`readTopLevelField(payload, "Pos")` / `"Dimension"` / `"Health"` without decoding `Inventory` or `recipeBook`), avoiding GZIP/zlib CPU overhead on the hot seam-crossing path.
   - **Reliable-UDP Framing (`0x15` + `0x16` ACK):** `GoldLeafShardEngine` splits outgoing snapshots into **MTU-safe (`1,200`-byte) fragments** carrying `(transferId, fragmentIndex, totalFragments, crc32c)` — avoiding IP fragmentation, rejecting corrupted datagrams fail-closed via CRC-32C (`S-004`), confirming complete reassembly via **`0x16` (`FRAME_PLAYER_STATE_ACK`)**, and supporting bounded ARQ retransmission (`retransmitUnackedPlayerStates()`).
   - On the target shard, `PrepareSpawnTask` checks `RegionMigrationHook#consumePendingPlayerState(uuid)` **before** loading `playerdata/<uuid>.dat` from disk. When present, the inbound snapshot is decoded directly via `PlayerStateDictionaryCodec.decode(...)` (with transparent fallback for legacy GZIP payloads) and used as the player's authoritative state (inventory, enderchest, health, XP, potion effects, and coordinates), eliminating both inventory divergence and stale-spawn stalls.
   - **Fail-Closed Size Guard (`S-004`):** If a player's encoded state exceeds `MAX_PLAYER_STATE_SNAPSHOT_BYTES` (`128 × 1,200 = 153,600` bytes), `GoldLeafShardEngine` logs a `WARNING` and skips UDP `0x15` cleanly (falling back to `shared-playerdata-dir` if configured) instead of silently truncating.
2. **Optional Shared `playerdata` Directory (`sharding.storage.shared-playerdata-dir`):**
   - When configured, `PlayerDataStorage` resolves `playerdata/<uuid>.dat` inside the shared POSIX/NFS path (atomic temp-file + `Util.safeReplaceFile`) so cold logins, disconnects, and oversized-NBT fallbacks share a single authoritative playerdata store across all shards.

---

## 4. Configuration (`config/goldleaf.yml`)

All settings live under `sharding.storage` and are dormant no-ops when `sharding.enabled: false`:

```yaml
sharding:
  enabled: false
  storage:
    enforce-lease-write-fence: true
    cold-store-dir: ""
    local-nvme-cache-max-mb: 0
    cold-sync-interval-sec: 60
    inline-player-state-handoff: true
    shared-playerdata-dir: ""
    cold-upload-max-mbps: 240
    overlap-ring-regions: 1
    peer-delta-sync-enabled: true
```

---

## 5. Amendment: Generic Subscriber Packed Updates, Optimistic Block Arbitration, Overlap Pinning & Chunk-Hash `.lca` Delta Dedup

To eliminate inter-shard network amplification on 1 Gbps links and remove any player-visible "read-only" wall at shard boundaries, `goldleaf-ADR-034` is extended with four mechanisms:

1. **Generic Subscriber-Based Packed Updates (`LSHD` `0x18` + `0x10`):**
   - Any shard loading or keeping a live copy of a `32x32` region `(worldId, regionX, regionZ)` subscribes via `FRAME_REGION_SUBSCRIPTION` (`0x18`, with TTL heartbeat) and unsubscribes on unload/close (`LcaRegionStorageProvider`).
   - `GoldLeafShardEngine#flushRegionHalo` routes `0x10` packed voxel updates strictly to active region subscribers (never broadcasting to unsubscribed shards or `Quicksilver`).
2. **Optimistic Block-Edit Arbitration with Authoritative Reconcile (`LSHD` `0x17`):**
   - Thin volatile-null-checked hooks in `ServerPlayerGameMode#destroyBlock` and `useItemOn` invoke `RegionShardArbitrator#onOptimisticBlockAction` when targeting a remotely leased section, preserving `0 ms` local responsiveness while forwarding `FRAME_BLOCK_ACTION_INTENT` (`0x17`) to the lease owner.
   - The lease owner executes authoritative checks and emits a `0x10` packed update (or rollback) to all active region subscribers.
3. **Chunk-Hash `.lca` Manifest Delta Sync (`LSHD` `0x19` / `0x1A`) & Peer-First Hydration:**
   - Before transferring terrain across peers, shards exchange compact `(chunkIndex, contentHash64)` manifests (`0x19`) and ship only changed chunks (`0x1A` with CRC-32C + content-hash verification, `S-004`), transferring `0 B` for identical chunks.
   - `ShardedColdStorageCoordinator#hydrateIfMissingLocally` attempts peer-first hydration (`PeerRegionHydrator`) before falling back to `ColdRegionBlobStore#fetchRegionIfPresent`.
4. **1-Region Overlap Pinning & Token-Bucket Cold-Upload Pacing:**
   - Local `.lca` regions within `overlap-ring-regions` (default `1`) of an active remote lease or live subscription are pinned against local NVMe LRU eviction (`ShardedColdStorageCoordinator#isPinnedOverlapRegion`) and updated off-tick via `LcaRegionStorageProvider#applyInboundOverlapChunkDelta` without marking the non-owning shard as an authoritative cold-store writer (`S-004`).
   - `ShardedColdStorageCoordinator#flushDirtyRegions` paces `ColdRegionBlobStore#uploadRegionAtomic` via an off-tick token-bucket ceiling (`cold-upload-max-mbps`, default `240` Mbps / `30 MB/s`, `0` = unlimited) so `save-all` bursts cannot saturate a 1 Gbps link (`S-005`).

---

## 6. Invariants & Verification

- **`S-002` (Resource Teardown):** Fenced writes immediately call `DirectFreshLcaWritePayload#releaseResources()`; `ShardedColdStorageCoordinator` and `ColdRegionBlobStore` implement idempotent `AutoCloseable` shutdown in `ShardingBootstrapRegistrar`.
- **`S-004` (Fail-Closed Durability & Validation):** LRU eviction refuses to delete unuploaded, dirty, open, or locally-leased `.lca` files; malformed/oversized `0x15` frames are rejected with `WARNING` logs; invalid config bounds fail startup closed.
- **`S-005` (Zero Tick-Thread Blocking I/O):** All cold-store uploads, evictions, and read-through hydrations execute strictly off-tick (dedicated background daemon or Moonrise I/O threads).
- **Verified By:** `dev.leafcraft.goldleaf.storage.GoldLeafShardedStorageTest` (wired into `GoldLeafTestSuite`).


---

## References

- Related ADRs: [`goldleaf-ADR-001`](goldleaf-ADR-001-folia-26x-thin-spi-fork-and-world-engine-plan.md), [`goldleaf-ADR-005`](goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md), [`goldleaf-ADR-036`](goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md)
- External Literature & Standards:
  - G. Castagnoli, S. Bräuer, & M. Herrmann, *"Optimization of Cyclic Redundancy-Check Codes with 24 and 32 Parity Bits,"* *IEEE Trans. Communications*, 41(6):883–892, 1993, [DOI: 10.1109/26.231911](https://doi.org/10.1109/26.231911) (CRC-32C framing, [RFC 3385](https://www.rfc-editor.org/info/rfc3385) / [RFC 3720](https://www.rfc-editor.org/info/rfc3720)).
  - [`PaperMC/Folia`](https://github.com/PaperMC/Folia) (region threading and `TickRegionScheduler` ownership model).
