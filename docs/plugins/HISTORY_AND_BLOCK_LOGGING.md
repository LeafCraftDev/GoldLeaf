# Compact Block-Logger Storage and World History API (`LCAU-1.0`, `LCP-ICD-1.0`, `WorldHistoryService`)

Back to router: **[`README.md`](./README.md)**.

GoldLeaf ships two complementary, SQL-free, zero-Zstd history subsystems governed by [`goldleaf-ADR-054`](../adr/goldleaf-ADR-054-lossless-4d-spatiotemporal-pitr-and-surgical-restore.md) (4D snapshots, `LCP-ICD-1.0`) and [`goldleaf-ADR-055`](../adr/goldleaf-ADR-055-causal-ast-attributed-audit-and-split-plane-sidecar-index.md) (causal action audit, `LCAU-1.0` + `LCAX-1.0`). Both storage engines live in `api/anvil-api` (pure Java 17, MIT) and are exposed on the server through `io.papermc.paper.history.WorldHistoryService` (`:folia-api`).

---

## 1. Storage Architecture, Footprint, and Fault Isolation

Traditional SQL block loggers insert one database row per block edit or hopper move across multiple B-tree indexes. GoldLeaf's `LCAU-1.0` archive lifts contiguous bursts into typed causal AST roots (`CAUSE_BOX_FILL`, `CAUSE_EXPLOSION`, `CAUSE_PISTON_OSC`, `CAUSE_WATER_CYCLE`, `CAUSE_HOPPER_BURST`, `CAUSE_STROKE`) interleaved with atomic residual events, keeps query indexes in decoupled rebuildable `.lcax` sidecar files (`0 B` injected into data slabs), and frames every chunk sub-block with hardware `CRC-32C` plus Extended Hamming `(72,64)` [`SEC-DED`](../DEFINITIONS.md#hamming-sec-ded) directory pointers.

Measured across `249,984` events per profile (`24` epochs, `64` real Minecraft `26_3_R1` chunks, `SHA-256` exact round-trip parity verified in `GoldLeafPitrAuditBenchmarkTest`, `GoldLeafCausalAstStorageBenchmarkTest`, and `scripts/bench_pitr_audit_sqlite.py`; see `goldleaf-ADR-055` section 2):

| Workload Profile | CoreProtect SQLite 3.51 (500k ref) | Per-Col `LZ4` | Per-Col `Zstd(3)` | `LCAU-1.0` Solo (0-Zstd) | `LCAU-1.0` State-Linked (+ `LCP-ICD-1.0`) |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `REALISTIC_SMP` | `84.83 B/ev` | `8.20 B/ev` | `5.33 B/ev` | **`2.96 B/ev`** (`0.84M` enc / `6.26M` dec ev/s) | **`2.93 B/ev`** (`90.3%` lifted) |
| `ADVERSARIAL_HIGH_ENTROPY` | `N/A` | `16.58 B/ev` | `11.59 B/ev` | **`10.91 B/ev`** (`0.49M` enc / `4.34M` dec ev/s) | **`10.23 B/ev`** (`0%` burst) |
| `GRIEF_AND_FARM_STORM` | `N/A` | `7.35 B/ev` | `4.45 B/ev` | **`1.96 B/ev`** (`1.24M` enc / `14.62M` dec ev/s) | **`1.90 B/ev`** (`96.0%` lifted) |

Key storage properties:
- **Decoupled rebuildable sidecars (`LCAX-1.0`):** `BLOOM_4B` adds `0.54 B/ev` external index overhead (`212.3 us` p50 point hit, `9.9 us` p50 point miss on `REALISTIC_SMP`). Missing or corrupt sidecars fall back to the immutable `LCAU` data plane with `0` lost events and rebuild byte-identically without rewriting data segments.
- **Chunk-granular fault blast radius:** A 1-bit flip inside a `Zstd(3)` solid block destroys `22.46%..37.29%` of epoch events; `LCAU-1.0` chunk slabs quarantine `0.07%..0.10%` (`221x..564x` smaller blast radius), and `100/100` injected 1-bit pointer flips repair in place via `SEC-DED`.
- **`O(1)` retention pruning:** `purgeSegmentsOlderThan` unlinks expired immutable segment and sidecar files directly with no table locks or `VACUUM` pauses.
- **4D snapshots (`LCP-ICD-1.0`):** Persistent CoW `4x4x4` Merkle octant tree across 4 layers (`0`: voxels/biomes/light, `1`: block entities + scheduled ticks, `2`: entities + POI, `3`: playerdata) with star-anchored `O(1)` random-access checkout (`<= 2` node reads) and `64`-voxel (`4x4x4`) 1-bit fault isolation.

---

## 2. Server-Side Plugin API (`WorldHistoryService`)

`io.papermc.paper.history.WorldHistoryService` is in `:folia-api` and wired automatically at boot by `StorageBootstrapRegistrar` (and drained before engine close during `GoldLeafBootstrap#shutdown()`, [`S-002`](../DEFINITIONS.md#s-002)). 4D `.lcp` snapshots are always active as part of GoldLeaf's storage layer (`8 GiB` default cap with `SUB-06` co-compression, delegating automatically to `storage-daemon` when configured), and causal action audit (`history.actions.enabled`) defaults to `true` (`4 GiB` default cap; setting `history.actions.enabled: false` reduces action mutation seams to a single volatile read at `~0 ns` and zero allocation).

> **Capture wiring:** Native server hooks in `PaperHistorySpi` (patch `0065`) automatically record vanilla block breaks/placements/explosions/fire (including pre-removal `BlockEntity` NBT with zero allocation for plain blocks), piston moves, container clicks and hopper moves (including non-empty `ItemStack` `DataComponentPatch` metadata with repeating plain-`#hopper` farm exclusion and zero allocation on plain stackable items), Tier 1 entity kills and container minecarts (preserving `Motion` velocity and items), hanging/armor-stand placements and breaks, proximal `4x4x4`-octant collapsed unnamed mob kills, sign edits, chat, commands, `playerdata/<uuid>.dat`, `advancements/<uuid>.json`, `stats/<uuid>.json`, and off-tick hash-deduplicated `level.dat` + `data/*.dat`. Plugins performing synthetic world mutations outside vanilla hooks can invoke `WorldHistoryService#record*` explicitly.

### Recording Mutations and Causal Roots

Each Folia region owns a fixed-size primitive `RegionAuditRing` (`24 B` packed `3 x long` per slot, default `4,096` slots/region). Recording through `WorldHistoryService` avoids tick-thread `BlockState`/`ItemStack` allocations and preserves Paper's `hopper.disable-move-event: true`:

```java
WorldHistoryService history = WorldHistoryService.get();
if (history != null && history.isActionsEnabled()) {
    long causeId = history.allocateRootCauseId();

    history.recordBlockPlace(
        "world", player.getUniqueId(), player.getName(),
        x, y, z, "minecraft:air", "minecraft:oak_planks", causeId
    );
    history.recordBlockBreak(
        "world", player.getUniqueId(), player.getName(),
        x, y + 1, z, "minecraft:glass", "minecraft:air", causeId
    );
    history.recordContainerTransaction(
        "world", null, "#hopper",
        chestX, chestY, chestZ, "minecraft:diamond", -4, causeId
    );
}
```

### Off-Tick Forensic Queries and Snapshot Listing

All lookup and snapshot methods execute off-tick ([`S-005`](../DEFINITIONS.md#s-005)) and return `CompletableFuture`:

```java
WorldHistoryService history = WorldHistoryService.get();
if (history != null && history.isActionsEnabled()) {
    // Point inspection
    history.inspectBlockAsync("world", x, y, z, minTick, maxTick)
        .thenAccept(records -> {
            for (WorldHistoryService.ActionRecord rec : records) {
                // rec.worldId(), rec.tick(), rec.actorName(), rec.actionType(),
                // rec.oldStateSpec(), rec.newStateSpec(), rec.amount(), rec.rootCauseId()
            }
        });

    // Cubic radius lookup (actorName == null matches all actors)
    history.lookupRadiusAsync("world", cx, cy, cz, 25, "Alice", minTick, maxTick);

    // Cross-region actor lookup
    history.lookupActorAsync("Alice", minTick, maxTick);
}

if (history != null && history.isSnapshotsEnabled()) {
    history.listSnapshotsAsync().thenAccept(snapshots -> {
        // SnapshotInfo(epochId, tier, wallTimeMillis, entryCount)
    });
    history.createCheckpointAsync().thenAccept(epochId -> {
        // Committed epochId or -1L if skipped
    });
}
```

### Claim Hooks, Selective Rollbacks, Surgical Rewinds, and Undos

Rollbacks and rewinds compute diffs off-tick, honor registered claim verifiers (`S-003`), commit an automatic pre-operation undo checkpoint (`RestoreOutcome#undoId()`), and apply edits through `GoldLeafBulkBlockEditService` (including unloaded cold `.lca` chunks):

```java
WorldHistoryService history = WorldHistoryService.get();
if (history != null) {
    // Register a protection hook honored by rollbacks, rewinds, and undos (S-003)
    history.registerClaimHook("my-claims", (actorUuid, worldId, x, y, z) ->
        claimsManager.canBuild(actorUuid, worldId, x, y, z)
    );

    // Selective player rollback preserving newer edits by other actors
    history.rollbackPlayerAsync(
        "world", "Griefer",
        minX, minY, minZ, maxX, maxY, maxZ,
        minTick, maxTick,
        "preserve-newer",     // or "overwrite-with-audit"
        "quarantine-diff",    // or "skip-containers", "paired-playerdata", "force-with-audit"
        moderatorUuid, moderatorName
    ).thenAccept(outcome -> {
        if (outcome.isSuccess() && outcome.undoId() != null) {
            // Reversible via: history.undoAsync(outcome.undoId(), moderatorUuid, moderatorName)
        }
    });

    // Undo an entire causal burst (explosion, schematic paste, custom causeId)
    history.rollbackCauseAsync(
        "world", causeId, "preserve-newer", "quarantine-diff", moderatorUuid, moderatorName
    );

    // Surgical 4D snapshot rewind of a bounding box to a retained epochId
    history.rewindBoxAsync(
        "world", targetEpochId, minX, minY, minZ, maxX, maxY, maxZ,
        "quarantine-diff", moderatorUuid, moderatorName
    );
}
```

Unregister claim hooks during `onDisable()` via `history.unregisterClaimHook("my-claims")` (`S-002`).

### `CoreProtectCompatView` (Integration Example)

As a concrete example of adapting existing block-logger Java call patterns onto `LCAU-1.0` with no SQL database, `WorldHistoryService#coreProtectCompat()` provides `CoreProtectCompatView` (API version `10`, enabled when `history.actions.enabled: true` and `actions.coreprotect-api-compat: true`):

```java
WorldHistoryService history = WorldHistoryService.get();
if (history != null && history.isCoreProtectCompatEnabled()) {
    WorldHistoryService.CoreProtectCompatView cp = history.coreProtectCompat();
    cp.logPlacement("Alice", "world", x, y, z, "minecraft:air", "minecraft:stone");
    cp.blockLookupAsync("world", x, y, z, minTick, maxTick).thenAccept(rows -> {
        // 10-element String[] row layout:
        // [0]=tick, [1]=actor, [2]=x, [3]=y, [4]=z,
        // [5]=newSpec (or container signedDelta), [6]=oldSpec (or container itemSpec),
        // [7]=actionCode, [8]=worldId, [9]=rootCauseId
    });
}
```

Direct JDBC queries against legacy `co_*` SQL tables are outside this interface.

---

## 3. Standalone Embedding (`LcauArchiveEngine`, `LcpArchiveEngine`, `LcaHistoryCli`)

Plugins building standalone block loggers, cross-server audit pipelines, or offline forensic tools can embed `api/anvil-api`'s archive engines directly (Java 17+, zero Bukkit/NMS dependencies):

### Action Audit (`io.github.dailystruggle.anvil.audit.LcauArchiveEngine`)

- Open: `LcauArchiveEngine.openWritable(auditRoot, auditConfig, optionalLinkedPitr)` or `openReadOnly(...)` (`Closeable`, `S-002`).
- Write: `appendRegionEpoch(worldId, rx, rz, events, pitrStartEpochId, pitrEndEpochId)` -> `AppendReport`.
- Query: `inspectBlock(worldId, x, y, z, minTick, maxTick)`, `lookupRadius(...)`, `lookupActor(...)`, `readAllEvents(...)`.
- Plan reverts: `planPlayerRollback(...)`, `planCausalUndo(...)`.
- Maintain: `rebuildSidecars(SidecarMode)`, `purgeSegmentsOlderThan(cutoffTick)`, `verify()`.

### 4D Snapshots (`io.github.dailystruggle.anvil.pitr.LcpArchiveEngine`)

- Open: `LcpArchiveEngine.openWritable(archiveRoot, pitrConfig)` or `openReadOnly(...)` (`Closeable`, `S-002`).
- Write: `beginEpoch(...)` -> `putChunkVoxels(worldId, cx, cz, sections)` / `putLayerNbt(layerId, worldId, rx, rz, localIdx, nbtMap)` -> `commit(...)`.
- Query: `listEpochIds()`, `loadEpoch(epochId)`, `checkoutChunkVoxels(...)`, `diffBox(...)`, `voxelHistory(...)`.
- Maintain: `compact(...)`, `verify(...)`, `heal(...)`.

### Offline CLI (`io.github.dailystruggle.anvil.audit.LcaHistoryCli`)

Invoke via `java -jar goldleaf-26.3-paperclip.jar --goldleaf-history <subcommand>` (`snapshots`, `checkout`, `query`, `export`, `rebuild-index`, `verify`, `heal`) or programmatically via `LcaHistoryCli.run(args, out, err)` for offline inspection, export, and bit-rot verification without booting a server ([`S-004`](../DEFINITIONS.md#s-004)).
