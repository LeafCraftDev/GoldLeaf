# goldleaf-ADR-038: Tiered Ghost View-Ring Residency, Dynamic Per-Region Simulation Distance, and Pure-CPU Entity Collapse

## Status

Accepted (Implemented: Lossless CPU Fast Paths, cgroup-v2 Page-Cache Advisor, `ConfinedMobEpochFolder` & Tier-2 Ghost View-Ring Default-On; Dynamic Simulation Distance Opt-In)

## Date

2026-12-09

## Context

`goldleaf-ADR-037` eliminated major GC tail-latency spikes via JDK 25 Generational ZGC, `-XX:+UseCompactObjectHeaders`, `TickThreadScratchPool`, lazy entity collections, and pressure-gated Mode A outer-ring compaction. On high-player, high-mob workloads (e.g., 50 spread-out players, ~20,000 view-distance chunks, ~8,000 mobs), two orthogonal bottlenecks remain:

1. **Physical RAM & Container Page-Cache Ceiling:** Every chunk inside `view-distance` outside `simulation-distance` remains hydrated in Moonrise's chunk map (`LevelChunk`, `LevelChunkSection` wrappers, Starlight nibbles, biome palettes), and `RegionizedPlayerChunkLoader` keeps `tickViewDistance` static under region pressure. On memory-capped Linux containers (Docker/Pterodactyl cgroup v2), spilling clean `.lca` chunks via buffered I/O can also shift RSS from JVM heap into OS page cache.
2. **Mean Tick MSPT on Pure-CPU Hosts:** `BrainBitmaskCompiler` (`goldleaf-ADR-035`) was gated behind `entities.gpu-acceleration: false`, leaving CPU-only hosts paying full `Brain`, `GoalSelector`, `WalkNodeEvaluator` (`EnumSet` + `MutableBlockPos` + repeated static block classification), stationary `Entity#collide` sweeps, and confined-mob AI ticks every tick.

## Decision

Introduce four composable, Folia-region-safe subsystems backed by four numbered feature patches (`0041`–`0044`) and strict default-activation governance:

### 1. Pure-CPU Lossless AI Bitmask Gates & Section-Epoch `PathType` Cache (Default `true`, Patch `0041`)

- **`CpuBrainGate` (`dev.leafcraft.goldleaf.compute.CpuBrainGate`):** Decouples `BrainBitmaskCompiler.CompiledBrainLayout` precondition gating and allocation-free running-behavior iteration (`startNonRunning`, `tickRunning`, `FlatMemoryTable`) from `EntitySlabTickCoordinator.isEnabled()`. Custom `BehaviorControl` subclasses and `Behavior` subclasses overriding `hasRequiredMemories` automatically bypass bitmask rejection. Config: `entities.cpu-brain-bitmask-gate: true`.
- **`GoalSelectorBitmaskGate` (`dev.leafcraft.goldleaf.compute.GoalSelectorBitmaskGate`):** Replaces per-tick `EnumMap` sweeps in `GoalSelector` with a 4-slot `WrappedGoal[]` locked-flag array, flat `WrappedGoal[]` snapshot, `long runningMask`, and exact-class (`goal.getClass() == ...`) vanilla goal bitmask pre-filtering fed by `Mob#serverAiStep()`. Stateful vanilla goals and all custom/plugin `Goal` subclasses fail closed (`return true`). Config: `entities.cpu-goal-selector-bitmask-gate: true`.
- **`ChunkEpochPathTypeCache` (`dev.leafcraft.goldleaf.compute.ChunkEpochPathTypeCache`):** Attaches a lazy 4-bit packed nibble array (`2,048 B`/section) to `LevelChunkSection` fenced by `LevelChunkSection#paper$getSectionEpoch()`. Dynamic, stateful, and neighbor-dependent blocks encode to `SENTINEL_DYNAMIC_OVERRIDE (15)` so live vanilla evaluation always runs. Wired into `PathfindingContext` (supporting both `PathNavigationRegion` and `ServerLevel` non-blockingly, `S-005`) and `WalkNodeEvaluator` (eliminating per-probe `EnumSet<PathType>` and `MutableBlockPos` allocations). Config: `entities.chunk-epoch-path-type-cache: true`.

### 2. Closed-Loop Per-Region Dynamic Simulation Distance & Formal Contraption Pinning (Default `false`, Patch `0042`)

- **`DynamicSimulationDistanceController` (`dev.leafcraft.goldleaf.scheduler.DynamicSimulationDistanceController`):** Paired with `RegionChunkPacer` per Folia `TickRegionData` (propagating across `copyForSplit()` / `mergeConservativeFrom()`). Combines region EWMA MSPT, JVM heap ratio, and `GoldLeafActivePinnedArena` slab occupancy into `effectiveSimDistance` clamped to `[dynamic-sim-min-distance, configuredTickDistance]` with asymmetric hysteresis (`stepDownHoldTicks = 40`, `stepUpCalmTicks = 200`, step size `1`) and forward velocity-cone retention (`d == effectiveSim + 1`), without shrinking `sendViewDistance` or `loadViewDistance`.
- **`ChunkFarmPinEvaluator` (`dev.leafcraft.goldleaf.scheduler.ChunkFarmPinEvaluator`):** Enforces a formally defined 4-rule non-sticky mechanical contraption predicate instead of sticky placement flags (`paper$exemptionFlags`) or crop growth counters:
  1. **Live Non-Sticky Mechanical Signal:** `chunk.getBlockTicks().count() >= 2`, OR non-removed mechanical block entities (`HopperBlockEntity`, `AbstractFurnaceBlockEntity`, `BrewingStandBlockEntity`, `CrafterBlockEntity`, `SpawnerBlockEntity`) `>= 2`, OR per-tick mechanical telemetry delta `(redstone + hopper + piston) >= 2`.
  2. **Sustained Qualification & Grace Window:** Requires `>= 3` distinct active sample ticks inside a `40`-tick sliding window before pinning; expires after `100` quiet ticks.
  3. **Lag-Source Cutoff & Emergency Yield:** Immediately disqualifies chunks exceeding `pendingBlockTicks > 128`, `mechanicalOpsDelta > 256`, or any active `ChunkExecutionMask` suppression; yields globally when region EWMA MSPT `>= 48.0 ms`; caps pinned chunks at `64` per region (`S-002`).
  4. **Explicit Scope Boundary:** Pure entity-only farms without redstone/hoppers/spawners are outside this mechanical predicate and rely on `dynamic-sim-min-distance` or standard server/plugin chunk tickets.
- `tickMap` remains anchored to `configuredTickDistance` so leaving range or disconnecting always releases `TICK_TICKET_LEVEL` with zero ticket leaks (`S-002`). Config: `threading.dynamic-simulation-distance-enabled: false`.

### 3. Tier-2 Ghost View-Ring & JDK 25 FFM Linux Page-Cache Advisor (Default `true`, Patches `0043`, `0049`, `0050`)

- **`GhostViewRingTracker` & `GhostChunkInvalidationRegistry` (`dev.leafcraft.goldleaf.storage`):** Preserves Moonrise's `sendViewDistance <= loadViewDistance` and `broadcastMap` invariants intact. Clean, sent outer-ring chunks (`d > R_evict`, zero non-player tickets checked via `ChunkHolderManager#hasOtherChunkTickets`, `!chunk.isUnsaved()`, tenured heap above `triggerHeapRatio`) and **freshly generated untouched outer-ring chunks** (`goldleaf$isGeneratedFresh() && !goldleaf$isPostGenModified() && !persistentDataContainer.dirty()`, zero non-player tickets, `d > R_evict`) release `PLAYER_TICKET` (`GENERATED_TICKET_LEVEL`), transition to `CHUNK_TICKET_STAGE_GHOST` (mapped to `MAX_TICKET_LEVEL + 1` to prevent double-release on `loadTicketCleanup`, `S-002`), and store `(chunkKey -> sectionEpochDigest)` in a primitive `Long2LongOpenHashMap` without sending `ClientboundForgetLevelChunkPacket`. Releasing `PLAYER_TICKET` on untouched fresh outer chunks delegates a single off-tick zero-copy Mode A `.lca` flush to `NewChunkHolder#unloadStage2` (guarded by `DirectFreshReleaseLatch`, or skipped if `skip-save-unmodified-cold-chunks: true`). This avoids retaining outer-ring `LevelChunk` instances on heap until periodic autosave while keeping player/plugin-modified unsaved chunks protected by `!isUnsaved`.
- `LevelChunk#markUnsaved()` signals `GhostChunkInvalidationRegistry.global().onChunkMutated(chunkKey)` lock-free across Folia regions (`F-001`..`F-003`), waking stationary viewers in O(1) via `GhostViewRingTracker#hasAnyInvalidated()`. On approach (`R_recall = R_evict - 1` or forward velocity cone), chunks recall asynchronously from `.lca` (`S-005`) and skip redundant `PlayerChunkSender.sendChunk` when the recalled digest matches; invalidated digests force a full resend. Leaving `broadcastMap` sends exactly one `ClientboundForgetLevelChunkPacket`; disconnect/halo transfer cleans up all viewer registrations (`S-002`). Config: `storage.ghost-view-ring-enabled: true`, `storage.ghost-view-ring-max-evictions-per-tick: 32`.
- **`LinuxPageCacheAdvisor` (`dev.leafcraft.goldleaf.nativeaccel.LinuxPageCacheAdvisor`):** Binds `libc` `open`, `posix_fadvise(POSIX_FADV_DONTNEED = 4)`, and `close` directly via JDK 25 `Linker.nativeLinker().defaultLookup()` with zero `libgoldleaf_native.so` ABI bump and zero `:anvil-api` changes. Auto-detects cgroup v2 limits via `/sys/fs/cgroup/memory.max`, enforces `!TickThread.isTickThread()` (`S-005`), closes every file descriptor in `finally` (`S-002`), and fails closed with one `WARNING` on non-Linux/restricted runtimes (`S-004`). Invoked off-thread from `LcaRegionStorageProvider#flush()`. Config: `native-accel.page-cache-advisor-enabled: true` (auto-gated to Linux cgroup v2).
- **Region-Sorted Recall Batching, Rotational-Aware `CHUNK_DATA` Read Coalescing & Clean-Reload Guard (Patch `0047`):**
  - **`RegionRecallBatchSorter` (`dev.leafcraft.goldleaf.storage.RegionRecallBatchSorter`):** Groups each player's dequeued `loadQueue` batch by `(chunkX >> 5, chunkZ >> 5)` anchored on each region's earliest arrival rank (preserving forward lookahead while preventing intra-batch region ping-pong), paired with a bounded 32-entry non-blocking skip window in `RegionizedPlayerChunkLoader#loadingQueue` so ready chunks from completed regions advance immediately into `genQueue`. Config: `storage.region-sorted-recall-batching-enabled: true`.
  - **`RegionSortedIoReadBatcher` (`dev.leafcraft.goldleaf.storage.RegionSortedIoReadBatcher`):** Coalesces `Priority <= NORMAL` async `RegionFileType.CHUNK_DATA` reads in `MoonriseRegionFileIO.RegionDataController` into fair FIFO-of-regions bursts (`maxBurstPerRegion = 32`, `maxConcurrentRegions = 2`) so each `.lca` region's read-ahead buffer serves contiguous reads before eviction without desynchronizing tiny `ENTITY_DATA`/`POI_DATA` archives or starving moving players. Urgent reads (`Priority >= HIGHER`) bypass immediately and live `updatePriority` promotions detach/propagate with exact-once execution (`S-002`, `S-004`, `S-005`). Auto-detects Linux rotational storage via `/proc/self/mountinfo` + `/sys/block/*/queue/rotational` (`storage.io-read-region-elevator-mode: auto`).
  - **Clean-Reload Unsaved Guard (`ChunkAccess#goldleaf$clearDeserializationUnsaved`):** Clears deserialization-induced `unsaved`, PDC dirty, and tick-list dirty flags off-tick at the end of `LcaDirectSectionSerializer` and `ChunkLoadTask` strictly when all 5 no-mutation preconditions hold (`ChunkType.LEVELCHUNK`, `lightCorrect`, no primed heightmaps, empty `UpgradeData`/post-processing, current `DataVersion`), preventing unmodified reloaded chunks from forcing redundant shutdown saves or blocking Ghost View-Ring eviction.

### 4. Confined-Mob Epoch Folding & Stationary Floor Collision Guard (Patch `0044`)

- **`StationaryFloorCollisionGuard` (`dev.leafcraft.goldleaf.compute.StationaryFloorCollisionGuard`, default `true`):** Short-circuits `Entity#collide` to `Vec3.ZERO` if and only if `xZero && zZero && movement.y < 0.0`, `currentBox.minY == (double) floorY`, the supporting block at `(supportBlockX, floorY - 1, supportBlockZ)` strictly overlaps `currentBox` by `> 1.0E-7`, has a verified non-dynamic full-cube `Shapes.block()` collision shape, and `LevelChunkSection#paper$getSectionEpoch()` matches the cached epoch (`S-001`, `S-005`). Config: `entities.stationary-floor-collision-guard: true`.
- **`ConfinedMobEpochFolder` (`dev.leafcraft.goldleaf.compute.ConfinedMobEpochFolder`, default `true`):** Implements `ADR-131` Regime 2 quiet-window folding for strictly confined vanilla mobs with `3x3x3` `sectionEpoch` watches, exact scheduled wakeups, and `0`-tick fail-open wakeups on `LivingEntity#hurtServer`, `LivingEntity#knockback`, `LivingEntity#push`, `Mob#interact`, player proximity, or any watched `sectionEpoch++`. Custom plugin `Mob` and `Goal` subclasses fail closed. Config: `entities.confined-mob-epoch-folding: true`.

## Invariants & Governance

- **`S-001`..`S-007`:** Zero unsafe placement or collision divergence; zero leaked chunk tickets, viewer registrations, or native file descriptors; zero swallowed exceptions; zero blocking I/O or `posix_fadvise` on tick threads.
- **`F-001`..`F-003`:** All per-entity, per-player, and per-region structures remain single-region owned; cross-region ghost invalidation uses lock-free concurrent registries; `RegionChunkPacer` propagates dynamic simulation-distance and contraption-pin state across Folia region splits and merges.

## Verification

- `CpuBrainAndGoalGateParityTest`, `ChunkEpochPathTypeCacheTest`, `DynamicSimulationDistanceControllerTest`, `ChunkFarmPinEvaluatorTest`, `GhostViewRingTrackerTest`, `LinuxPageCacheAdvisorTest`, `ConfinedMobEpochFolderParityTest`, `StationaryFloorCollisionGuardTest` (`50` new tests across all four engines, `0` failures, `0` skipped; `70/70` combined across new + existing `GoldLeafConfigTest`/`RegionChunkPacerTest`/`LcaRegionStorageProviderTest`).
- Consolidated live Night-50 50-player A/B benchmark (`scripts/bench_goldleaf_night50_ram.py`, `goldleaf-auto`, `-Xmx6G`, seed `20261208`, 60s steady window after 30s settle, 1 merged region):

| Profile Variant | Chunks / Entities | Steady RSS P50 (MiB) | Live Heap (MiB) | Steady GC P99 / Max (ms) | MSPT P50 / P95 / Max (ms) | Min TPS |
|---|---|---:|---:|---:|---:|---:|
| `baseline-adr038-off` | 17,866 / 8,368 | 8,051.0 | 4,393.5 | 0.03 / 0.04 | 262.07 / 287.16 / 303.16 | 3.42 |
| `adr038-default` (CPU fast paths `true`, opt-ins `false`) | 18,322 / 7,890 | 7,814.5 | 4,298.3 | 0.03 / 0.04 | 242.71 / 268.93 / 276.93 | 3.59 |
| `adr038-full-optin` (all ADR-038 tracks `true`) | 18,358 / 7,454 | 8,080.6 | 4,449.5 | 0.06 / 0.21 | 157.59 / 196.02 / 202.39 | 4.94 |

*Note on Ghost View-Ring default promotion (`2026-12-11`, Patch `0050`):* Hardened with tenured/Old-Gen occupancy checks (`AdaptiveChunkGenBackpressure#currentTenuredHeapOccupancy`), multi-player ticket exclusion (`ChunkHolderManager#hasOtherChunkTickets`), lock-free O(1) stationary-viewer live recall (`GhostViewRingTracker#hasAnyInvalidated`), and post-send eviction of **freshly generated untouched outer-ring chunks** (`isFreshUntouchedOuterChunk`) into off-tick zero-copy `.lca` unload (`DirectFreshReleaseLatch`). Promoted `storage.ghost-view-ring-enabled: true` and `storage.ghost-view-ring-max-evictions-per-tick: 32` to pair symmetrically with `storage.direct-lca-visual-streaming: true` across both persisted and fresh exploration worlds. Verified live on Paperclip `39191574a30f` / Bundler `e0138db18a86` (`GoldLeafTestSuite` `695/696` pass; `vd=16` Paperclip soak + `SIGKILL` mid-autosave recovery + `--goldleaf-migrate --verify` `3,385/3,385` chunks, `0` corrupt, `78.02%` `.lca` savings; 4-bot `48 b/s` `vd=16` `sim=10` ZGC flight `394.8–397.4 ch/s` fresh gen / `409.0–416.6 ch/s` cold reload with `16.00/16` lookahead, `-31.8%` to `-32.2%` live heap vs. Stock Folia, `0` errors).

- Spinning-HDD region-sorted recall verification (`scripts/bench_goldleaf_hdd_recall.py`, 2× Toshiba MG07ACA14TE 7200 RPM Btrfs RAID1 on `sdc`+`sdd`, 16 bots straddling region corners, `VD=12`, `sim=4`, 72 persisted `.lca` archives = `158.5 MiB`, `residency-cache-max-mb: 0`, verified 1–2 extents/file and `os.sync()` + `POSIX_FADV_DONTNEED` page-cache drop before each cold phase):

| Variant (Zero-Writeback Confirmed Pair) | Spawn Avg Read | Spawn MB/s (Busy) | Chunks Loaded @18s | Flight Avg Read | Flight MB/s (Busy) | Client Flight Chunks (20s) | Lookahead Mean / P10 / Min | Wall % / Void % / RB |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Unsorted (`batching=false`, `elevator=false`) | 9.41 ms | 3.13 (84.4%) | 3,813 / 13,456 | 6.49 ms | 1.80 (100.0%) | 866 (43.2/s) | 2.24 / 0 / 0 | 63.4% / 37.6% / 53 |
| Player-sort + `CHUNK_DATA` FIFO coalescing (`auto`) | **2.82 ms (-70.1%)** | **6.73 (+115%) (72.0%)** | **13,339 / 13,456 (99.1%)** | **2.69 ms (-58.5%)** | **6.34 (+252%) (78.1%)** | **4,062 (+369%) (202.9/s)** | **6.97 / 5 / 3** | **0.0% / 0.0% / 0** |

- Btrfs compressed CoW vs. `chattr +C` (`nodatacow`) HDD persistence verification (same Toshiba MG07ACA14TE Btrfs RAID1 `/mnt/storage`, `compress=zstd:3`, 16 bots, `VD=12`, `sim=4`, 72 `.lca` files across repeated write cycles):

| HDD Filesystem Layout & Variant | `.lca` Extents (`filefrag`) | Spawn Avg Read / MB/s | Flight Avg Read / MB/s | Client Flight Chunks (20s) | Lookahead Mean / P10 / Min | Wall % / Void % / RB |
|---|---:|---:|---:|---:|---:|---:|
| Btrfs CoW (`compress=zstd:3`), Unsorted | 61–284 | 33.29 ms / 2.25 | 9.69 ms / 1.41 | 691 (34.5/s) | 1.99 / 0 / 0 | 66.1% / 43.6% / 0 |
| Btrfs CoW (`compress=zstd:3`), Default (`auto`) | 61–284 | 36.61 ms / 2.08 | 11.96 ms / 1.54 | **910 (+31.7%) (45.5/s)** | 2.14 / 0 / 0 | 67.4% / **16.0%** / 0 |
| `chattr +C` (`nodatacow`), Unsorted (2 write cycles) | 1–5 | 5.37 ms / 5.21 | 4.33 ms / 4.22 | 4,269 (213.1/s) | 7.16 / 6 / 5 | 0.0% / 0.0% / 0 |
| `chattr +C` (`nodatacow`), Default (`auto`, 3 write cycles) | **3–5 (median 4)** | **2.51 ms (-53.4%) / 8.02** | 4.41 ms / **5.21** | **4,127 (206.0/s)** | **7.14 / 6 / 5** | **0.0% / 0.0% / 0** |

*Operational guidance on Btrfs HDDs:* Default `auto` remains a `+31.7%` win even on heavily fragmented `compress=zstd:3` CoW worlds, and applying `chattr +C` (`nodatacow`) to an empty world directory prior to world creation keeps `.lca` archives at `3–5` extents across repeated saves.

- NVMe SSD non-regression verification (`scripts/bench_goldleaf_hdd_recall.py`, Samsung SSD 9100 PRO 2TB `nvme0n1`, `/home`, Btrfs `compress=zstd:1`, `rotational=0`, 16 bots straddling region corners, `VD=12`, `sim=4`, 72 persisted `.lca` files = `151–170 MiB`, `POSIX_FADV_DONTNEED` before each cold phase):

| NVMe Variant | Spawn Avg Read | Flight Avg Read | Client Flight Chunks/s | Lookahead Mean / P10 / Min | Wall % / Void % / RB | P50 MSPT | TPS Min |
|---|---:|---:|---:|---:|---:|---:|---:|
| Unsorted (`batching=false`, `elevator=false`, steady-state mean) | 0.119 ms | 0.331 ms | 191.1/s | 7.32 / 6 / 5 | 0.0% / 0.0% / 0 | 25.54 ms | 18.75 |
| Default SSD (`batching=true`, `elevator=auto` → off, steady-state mean) | 0.117 ms | **0.144 ms** | **199.3/s (+4.3%)** | 7.24 / 6 / 5 | 0.0% / 0.0% / 0 | 26.16 ms | 18.81 |
| Forced Both ON (`batching=true`, `elevator=true`) | 0.111 ms | 0.441 ms | 180.9/s | 7.30 / 6 / 5 | 0.0% / 0.0% / 0 | 26.68 ms | 18.73 |

- Unit tests `RegionRecallBatchSorterTest` and `RegionSortedIoReadBatcherTest` verify priority-anchored region grouping, signed lexicographic `packRegionKey` ordering, FIFO-of-regions fairness bursts, live urgent priority promotion with exact-once execution, concurrent producer safety, and Linux `/proc/self/mountinfo` + `/sys/block/*/queue/rotational` detection.

## Amendment (2026-12-13): 3-Tier `RAM <-> VRAM <-> SSD` Chunk Residency & Layer-1-Pure `OffHeapMemoryPressureSpi`

1. **Unified Off-Heap Pressure Coupling (Patch `0053`, `OffHeapMemoryPressureSpi`, `StorageBootstrapRegistrar`):** `ca.spottedleaf.moonrise.spi.OffHeapMemoryPressureSpi` exposes `globalOccupancyRatio()` (defaulting safely to `0.0D` prior to Layer 2 bootstrap, `S-006`, zero GoldLeaf imports in Layer 1) backed by `NativeOffHeapAllocator::globalBudgetOccupancyRatio`. `RegionizedPlayerChunkLoader` feeds `OffHeapMemoryPressureSpi.globalOccupancyRatio()` into `DynamicSimulationDistanceController#tickRegionSample` as `slabUsedRatio` and `Math.max(tenuredHeapRatio, offHeapRatio)` into `GhostViewRingTracker#shouldEvictToGhost` so sustained off-heap or heap pressure shrinks simulation distance (preserving contraptions via `ChunkFarmPinEvaluator`) and accelerates outer-ring RAM -> VRAM -> SSD rotation.
2. **Off-Tick Discrete-GPU Clean-`.lca` VRAM L2 Tier (`VramChunkTierCache`, `LcaRegionStorageProvider`, `DirectLcaVisualStreamer`, `LcaDirectSectionSerializer`):** Discrete PCIe GPUs host a circular `64 MiB`-slab clean-`.lca` cache (`storage.vram-chunk-tier-enabled: true`, `storage.vram-chunk-tier-max-mb: -1` auto-scaling to `min(2048 MiB, 25% VRAM)`, auto-disabled on CPU-only and unified-memory GPUs/APUs). SSD remains 100% authoritative for crash durability; all SSD write paths use two-phase per-chunk write fencing (`beginWrite`/`commitWrite`/`abortWrite`) so concurrent reads fail closed to SSD while failed pre-SSD writes preserve valid cached frames (`S-001`, `S-004`, `S-005`). On VRAM read hits (`DirectLcaLoadPayload`), `LcaDirectSectionSerializer#tryActivateDirectProtoChunk` activates non-uniform `.lca` sections directly into unpinned `ActiveSlab`s via `GoldLeafOffHeapBlockSectionBacking#fromOffHeapSectionSliceToActiveSlab` under a `try/finally` lease guard (`S-002`), matching SSD direct activation with zero `heapStagingCopies` and zero `recalcBlockCounts()`. Verified by `VramChunkTierCacheTest`, `ActiveSlabUnifiedResidencyTest`, and `GhostViewRingTrackerTest`.


---

## References

- Related ADRs: [`goldleaf-ADR-005`](goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md), [`goldleaf-ADR-028`](goldleaf-ADR-028-native-c11-simd-accelerator-boundary-via-jdk25-ffm.md), [`goldleaf-ADR-030`](goldleaf-ADR-030-true-zero-copy-gpu-dma-and-disk-to-active-memory-activation.md), [`goldleaf-ADR-040`](goldleaf-ADR-040-full-lca-native-chunk-residency-and-zero-hydration-streaming.md), [`goldleaf-ADR-047`](goldleaf-ADR-047-two-axis-player-working-set-pager-and-refault-distance-ghost-policy.md)
- External Platform Specifications & Standards:
  - OpenJDK [JEP 454: Foreign Function & Memory API](https://openjdk.org/jeps/454).
  - Linux Kernel [Control Group v2 (`cgroup-v2`)](https://docs.kernel.org/admin-guide/cgroup-v2.html) documentation (page-cache residency advisor).
  - Y. Collet & M. Kucherawy (Ed.), [RFC 8878: Zstandard Compression and the `application/zstd` Media Type](https://www.rfc-editor.org/info/rfc8878), Feb. 2021.
