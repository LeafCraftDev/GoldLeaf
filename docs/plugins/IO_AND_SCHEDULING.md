# Non-Hydrating I/O, Sub-Tick Scheduling, and Bulk Block Edits

Back to router: **[`README.md`](./README.md)**.

GoldLeaf adds four public `:folia-api` contracts for plugins that read world data at scale, react between 50 ms tick boundaries, or perform large block edits without blocking region threads ([`S-005`](../DEFINITIONS.md#s-005)) or leaking chunk tickets ([`S-002`](../DEFINITIONS.md#s-002)).

---

## 1. Non-Hydrating Chunk & Region NBT Reads (`PaperChunkDataReadSpi`)

`io.papermc.paper.spi.PaperChunkDataReadSpi` ([`goldleaf-ADR-005`](../adr/goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md), [`goldleaf-ADR-044`](../adr/goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md) section 8.1) reads raw uncompressed Mojang chunk NBT off-tick directly from GoldLeaf's active `.lca` or `.mca` storage backend without waking Folia regionizers, acquiring chunk tickets (`S-002`), or opening `region/*.mca` files on disk (`S-005`).

### Public Methods & Records

| Member | Signature / Fields | Behavior |
| :--- | :--- | :--- |
| `isRegistered()` | `boolean` | `true` when GoldLeaf's Layer 2 storage backend is bound; `false` on the built-in no-op fallback |
| `listPopulatedRegionsAsync` | `(String worldName) -> CompletableFuture<List<RegionCoord>>` | Lists sorted `(regionX, regionZ)` region coordinates off-tick |
| `readChunkNbtAsync` | `(String worldName, int chunkX, int chunkZ) -> CompletableFuture<Optional<ChunkNbtData>>` | Reads one chunk's uncompressed Mojang NBT compound off-tick |
| `readRegionNbtAsync` | `(String worldName, int regionX, int regionZ) -> CompletableFuture<RegionNbtSnapshot>` | Reads all populated chunks in a `32x32` region off-tick |
| `resolveWorldNameForRegionFolder` | `(@Nullable Path regionFolder) -> Optional<String>` | Maps a world's `region/` path to the canonical world identifier managed by the provider |
| `ChunkNbtData` | `(String worldName, int chunkX, int chunkZ, ReadSource source, byte[] uncompressedNbtBytes)` | `source` is `ReadSource.HOT_MEMORY`, `COLD_DISK`, or `REMOTE_REPLICA` |
| `RegionNbtSnapshot` | `(String worldName, int regionX, int regionZ, Map<Integer, byte[]> chunksByLocalIndex)` | Keyed by `RegionNbtSnapshot.localIndex(chunkX, chunkZ)` = `((chunkZ & 31) << 5) | (chunkX & 31)` |

### Usage

```java
if (PaperChunkDataReadSpi.isRegistered()) {
    PaperChunkDataReadSpi.readRegionNbtAsync("world", regionX, regionZ)
        .thenAccept(snapshot -> {
            int baseChunkX = snapshot.regionX() << 5;
            int baseChunkZ = snapshot.regionZ() << 5;
            snapshot.chunksByLocalIndex().forEach((localIdx, uncompressedNbt) -> {
                int cx = baseChunkX + (localIdx & 31);
                int cz = baseChunkZ + ((localIdx >>> 5) & 31);
                // Decode uncompressed Mojang compound NBT off-tick (no Zlib/Gzip wrapper)
            });
        })
        .exceptionally(ex -> {
            plugin.getLogger().warning("Region NBT read failed: " + ex.getMessage());
            return null;
        });
}
```

**Integration example:** `GoldLeaf/bluemap-lca-addon/` (`LcaBlueMapRegion.java`) compiles solely against `:folia-api` and uses `resolveWorldNameForRegionFolder`, `readChunkNbtAsync`, and `readRegionNbtAsync` to feed uncompressed chunk NBT into a renderer without touching `.lca` or `.mca` files directly.

---

## 2. Async Read-and-Dispatch Router (`AsyncReadRouter`)

`io.papermc.paper.threadedregions.scheduler.AsyncReadRouter` ([`goldleaf-ADR-002`](../adr/goldleaf-ADR-002-sub-tick-interrupt-scheduling-and-latency-tiered-routing.md)) separates off-tick read work from region-owned state mutations so read-heavy tasks do not stall the 20 TPS tick cadence.

`AsyncReadRouter.get()` is always non-null: GoldLeaf installs `TieredChunkReadRouter` during boot, and stock implementations fall back to `AsyncReadRouter.DefaultAsyncReadRouter.INSTANCE`.

### Public Methods

- `submitAsyncRead(Supplier<T> asyncReader, Executor asyncExecutor)` -> `CompletableFuture<T>`: executes `asyncReader` off-tick on `asyncExecutor` and propagates any exception onto the returned future ([`S-004`](../DEFINITIONS.md#s-004)).
- `readAndDispatch(Supplier<T> asyncReader, Executor asyncExecutor, Consumer<T> regionConsumer, Executor targetRegionExecutor)` -> `CompletableFuture<T>`: runs `asyncReader` on `asyncExecutor`, dispatches `regionConsumer` on `targetRegionExecutor` (for example a region, entity, or global immediate scheduler adapter), and completes with the read value once the continuation finishes.

```java
AsyncReadRouter router = AsyncReadRouter.get();
Executor regionExec = task ->
    Bukkit.getRegionScheduler().execute(plugin, world, chunkX, chunkZ, task);

router.readAndDispatch(
    () -> loadExternalPlayerProfile(playerId),
    asyncIoExecutor,
    profile -> applyProfileOnRegionThread(player, profile),
    regionExec
);
```

Internally, GoldLeaf's `TieredChunkReadRouter` resolves server-side chunk probes across five tiers (Tier 0 clean local / halo snapshot, Tier 1 dirty frozen snapshot, Tier 2 local non-blocking interrupt, Tier 3 off-thread cold `.lca`/`.mca` disk, Tier 4 remote shard RPC) without waking unloaded regionizers.

---

## 3. Sub-Tick Immediate & Mid-Tick Read-Only Scheduler Extensions

GoldLeaf extends Folia's scheduler interfaces in `:folia-api` with default fallback methods (`goldleaf-ADR-002`), so plugins using them compile and run on stock Folia without conditional reflection:

| Scheduler Interface | Method | Behavior on GoldLeaf | Fallback on Stock Folia |
| :--- | :--- | :--- | :--- |
| `EntityScheduler` | `executeImmediate(Plugin, Runnable run, @Nullable Runnable retired)` | Wakes the owning region between ticks when idle via `WakeupCoalescer` | `execute(plugin, run, retired, 1L)` |
| `GlobalRegionScheduler` | `executeImmediate(Plugin, Runnable run)` | Wakes the global region between ticks when idle | `execute(plugin, run)` |
| `RegionScheduler` | `executeReadOnlyMidTick(Plugin, World, int chunkX, int chunkZ, Runnable run)` | Runs a strictly read-only task at the next mid-tick phase boundary under a bounded micro-budget | `execute(plugin, world, chunkX, chunkZ, run)` |
| `RegionScheduler` | `submitReadOnlyMidTick(Plugin, World, int chunkX, int chunkZ, Supplier<T> query)` | Runs a strictly read-only `Supplier<T>` mid-tick and returns `CompletableFuture<T>` | `execute(...)` completing a `CompletableFuture<T>` |

**Read-only contract:** Callbacks passed to `executeReadOnlyMidTick` and `submitReadOnlyMidTick` must never mutate blocks, entities, inventories, or world state. Use `RegionScheduler#execute` or `EntityScheduler#executeImmediate` for state mutations.

---

## 4. Region-Partitioned Bulk Block Edits (`PaperBulkBlockEditSpi`)

`io.papermc.paper.spi.PaperBulkBlockEditSpi` ([`goldleaf-ADR-044`](../adr/goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md) section 8.3) replaces direct `PalettedContainer` or `LevelChunkSection` array edits (which fail preflight with `DEVIATION_SPARSE_LCA_RESIDENCY`) with a region-partitioned, `.lca`-aware bulk mutation pipeline.

GoldLeaf's provider (`GoldLeafBulkBlockEditService` + `ServerLevelBulkBlockEditExecutor` + `ColdLcaDirectBlockEditExecutor`):
1. Partitions operations by Folia region section.
2. Skips sections leased to remote shards under `RegionShardFence` and reports their count in `BulkEditResult#remoteFencedBlocks()`.
3. Evaluates the caller-supplied `ClaimVerifier` (`S-003`) before mutating blocks and reports denied coordinates in `BulkEditResult#claimDeniedBlocks()`.
4. Applies mutations on each owning region thread for loaded chunks (updating `LevelChunkSection#sectionEpoch`, heightmaps, and Starlight relighting only when opacity/emission changes), or routes unloaded chunks through direct cold `.lca` updates without hydrating the chunk.

### Public Types & Methods

- `BlockEditOp(int x, int y, int z, String blockStateSpec)`: single block mutation (`blockStateSpec` e.g. `"minecraft:oak_stairs[facing=north]"`).
- `BulkEditBatch(String worldName, @Nullable UUID actorId, List<BlockEditOp> operations, boolean triggerRelight, boolean notifyClients)`.
- `CuboidFillRequest(String worldName, @Nullable UUID actorId, int minX, int minY, int minZ, int maxX, int maxY, int maxZ, String blockStateSpec, boolean triggerRelight, boolean notifyClients)`: normalizes reversed min/max bounds and avoids allocating one `BlockEditOp` per block.
- `ClaimVerifier` (`@FunctionalInterface`: `boolean isAllowed(@Nullable UUID actorId, String worldName, int x, int y, int z)`, plus `ClaimVerifier.ALLOW_ALL`).
- `BulkEditResult(int appliedBlocks, int skippedBlocks, int claimDeniedBlocks, int remoteFencedBlocks, int touchedRegions, long durationNanos)`.
- Static entry points: `PaperBulkBlockEditSpi.isRegistered()`, `submitBulkEdit(BulkEditBatch, ClaimVerifier)`, `submitCuboidFill(CuboidFillRequest, ClaimVerifier)`.

### Usage

```java
if (PaperBulkBlockEditSpi.isRegistered()) {
    PaperBulkBlockEditSpi.ClaimVerifier verifier =
        (actor, worldName, x, y, z) -> claims.canBuild(actor, worldName, x, y, z);

    // 1. Discrete block list
    PaperBulkBlockEditSpi.BulkEditBatch batch = new PaperBulkBlockEditSpi.BulkEditBatch(
        "world",
        player.getUniqueId(),
        List.of(
            new PaperBulkBlockEditSpi.BlockEditOp(10, 64, 10, "minecraft:stone"),
            new PaperBulkBlockEditSpi.BlockEditOp(11, 64, 10, "minecraft:oak_stairs[facing=north]")
        ),
        /* triggerRelight = */ true,
        /* notifyClients = */ true
    );
    PaperBulkBlockEditSpi.submitBulkEdit(batch, verifier).thenAccept(res -> {
        plugin.getLogger().info(
            "Applied=" + res.appliedBlocks()
                + " denied=" + res.claimDeniedBlocks()
                + " fenced=" + res.remoteFencedBlocks()
        );
    });

    // 2. Uniform cuboid fill (no per-block record allocation)
    PaperBulkBlockEditSpi.CuboidFillRequest fill = new PaperBulkBlockEditSpi.CuboidFillRequest(
        "world", player.getUniqueId(),
        0, 64, 0, 31, 70, 31,
        "minecraft:sandstone", true, true
    );
    PaperBulkBlockEditSpi.submitCuboidFill(fill, verifier);
}
```
