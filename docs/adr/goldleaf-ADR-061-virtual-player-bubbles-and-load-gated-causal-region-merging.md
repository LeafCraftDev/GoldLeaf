# goldleaf-ADR-061: Virtual Player Bubbles and Load-Gated Causal Region Merging

- **Status:** Accepted (Milestones 1 & 3 Implemented; Milestone 2 Cross-Seam `VirtualPlayerPresence` Entity Tracking Follow-On)
- **Date:** 2026-12-21
- **Supersedes / Amends:** Extends `goldleaf-ADR-041` (`ContextualRegionSplitSpi` and `GoldLeafContextualRegionSplitPolicy`), `goldleaf-ADR-044` (`EngineManagedLocalityRouter`), `goldleaf-ADR-046` (`RegionLocal<T>` and simulation-only `ThreadedRegionizer` admission), and `goldleaf-ADR-050` (`ConnectionPacketRing`).

---

## 1. Context and Empirical Evidence of Relevancy

Stock Folia's `ThreadedRegionizer` partitions a world into `16x16`-chunk (`256x256`-block) sections at `grid-exponent: 4` surrounded by a `1`-section empty halo and merges any adjacent regions through unbounded transitive connected components. Even with GoldLeaf's `goldleaf-ADR-041` empty-halo seam splitting and `goldleaf-ADR-046` simulation-only admission, live 9-way `bamboo` benchmarks (`logs/bench-real-crap-20261221/mixed_9way_dispersed_8c8g.json`, `2026-12-21`, `8c/16t` CCD0, `8G` budget, `view-distance=12`, `sim-distance=8`, four settlements spaced `2,048` blocks apart with `15%` flying explorers) exposed two concrete bottlenecks:

1. **Percolation Mega-Blob Merging Below Single-Region Overload Threshold:**
   - `GoldLeafContextualRegionSplitPolicy#shouldSkipEmptyHaloMerge` previously checked only whether a single neighbor region exceeded `enterMspt = 35.0 ms`. When four healthy `15-20 ms` settlements were bridged by three diagonal flying explorers (`Bot_0057@(1091,170,1170)`, `Bot_0073@(1488,170,1851)`, `Bot_0111@(1572,170,1974)`), each individual region sat below `35.0 ms`, so `ThreadedRegionizer#addChunk` welded all four settlements (`200` players, `3,223` entities) onto a single tick thread (`Folia Region Scheduler Thread #2`: `97.5%` util at `696.50 ms` MSPT / `1.43 TPS` while `Median Region TPS` remained `20.00` and total JVM CPU sat at `4.66c / 16` threads).
   - After an adverse bridge merge, `recordRegionMerged` also installed a `20 s` split cooldown that suppressed recovery splits even when the merged region collapsed past `50.0 ms` (`< 20 TPS`).
2. **Linear `O(mobs * players)` Nearest-Player Scans Inside Populated Regions:**
   - The `10.43 s` watchdog dump on `Folia Region Scheduler Thread #2` (`State: RUNNABLE`) landed directly in `TemptGoal.canUse -> ServerEntityGetter.getNearestPlayer -> ServerEntityGetter.getNearestEntity`, which linearly scanned every `ServerPlayer` in `getLocalPlayers()` across the entire merged region even when `TargetingConditions.range` was `10.0` blocks (`TemptGoal`) or `8.0-40.0` blocks (`LookAtPlayerGoal` / hostile mob targeting).

---

## 2. Architectural Decisions

### 2.1 Milestone 1: Load-Gated Causal Region Merging, Seam Flux Tracking, and Spatial `getNearestPlayer` (`REQ-GL-SCHED-008`, Active)

1. **Two-Regime Load-Gated Merge Condition (`ContextualRegionSplitSpi` & `GoldLeafContextualRegionSplitPolicy`):**
   - Extend `ContextualRegionSplitSpi.Provider` with a default-compatible overload:
     `shouldSkipEmptyHaloMerge(ServerLevel world, long sourceRegionId, double sourceRollingMspt5s, long neighbourRegionId, double neighbourRollingMspt5s, int seamFluxScore, long nowNanos)`.
   - **Light + Light Regime (`combinedMspt < COMBINED_MERGE_BUDGET_MSPT`, `16.0 ms`, or `idleTickThreads <= 0`):** Preserve stock Folia merging simplicity with zero seam overhead when headroom is plentiful.
   - **Heavy + Heavy / Bridge-Weld Guard (`combinedMspt >= 16.0 ms` and `idleTickThreads > 0`):** Refuse empty-halo merges when `sourceRollingMspt5s + neighbourRollingMspt5s >= 16.0 ms` (or when `neighbourRollingMspt5s >= enterMspt`, `35.0 ms`) unless causal seam flux meets `STRONG_MERGE_FLUX_THRESHOLD = 4`. In `ThreadedRegionizer#addChunk`, track the maximum rolling 5-second MSPT among already-discovered `nearbyRegions` (`sourceOrBridgeMspt`) so a newly created bridge section with `0.0 ms` own MSPT cannot weld two separate `9-15 ms` settlements across its opposite empty halos.
   - **Emergency Overload Split Bypass (`EMERGENCY_SPLIT_MSPT = 75.0 ms`):** In `GoldLeafContextualRegionSplitPolicy#shouldAttemptContextualSplit`, when `regionRollingMspt5s >= 75.0 ms` (`1.5x` tick budget, `< 13.3 TPS` severe overload) and `idleTickThreads > 0`, bypass the `20 s` post-merge cooldown while still enforcing the bounded `2 s` `ATTEMPT_BACKOFF_MAX_NANOS` guard so BFS recalculation cannot thrash under `regionLock` (moderate `35-74 ms` overload retains the full `20 s` cooldown hysteresis).

2. **Bounded Per-Region Causal Seam Flux Tracker (`RegionSeamFluxTracker`, `RegionLocal<T>` Slot):**
   - Register `GoldLeafRegionLocals.SEAM_FLUX_TRACKER` (`goldleaf:seam_flux_tracker`, `RegionLocal<RegionSeamFluxTracker>`, `goldleaf-ADR-046`) with explicit `merge` (`DISCARD_FROM`), `split` (`RESET_TARGET`), `reset`, and `destroy` cleanup (`S-002`).
   - Track directed/canonical section-edge crossings (packed undirected `(min(secKeyA, secKeyB), max(secKeyA, secKeyB))` in a bounded `MAX_TRACKED_EDGES = 256` open-addressed table) for active cross-section redstone, piston, fluid, and combat interactions, decaying counts periodically on `ON_TICK_END` so transient one-off crossings expire while sustained multi-section contraptions or fights satisfy `seamFluxScore >= STRONG_MERGE_FLUX_THRESHOLD` (`4`) and retain exact vanilla synchronous locality (`goldleaf-ADR-008`).

3. **Bounded Spatial `NearbyPlayers` Fast Path for `ServerEntityGetter#getNearestPlayer` & `getNearbyPlayers`:**
   - Expose `TargetingConditions#paper$getRange()` in Layer 1 (`TargetingConditions.java`).
   - In `ServerEntityGetter#getNearestPlayer(TargetingConditions, LivingEntity, double, double, double)`, when `source != null`, `range > 0.0`, `source.distanceToSqr(x, y, z) == 0.0`, and the region's `NearbyPlayers` index is available:
     - Use `NearbyPlayers.NearbyMapType.GENERAL_REALLY_SMALL` (`3`-chunk radius / `48` blocks) when `range <= 24.0` blocks (conservative `2x` margin covering `TemptGoal`, `LookAtPlayerGoal`, and short-range hostile goals).
     - Use `NearbyPlayers.NearbyMapType.GENERAL_SMALL` (`10`-chunk radius / `160` blocks) when `range <= 128.0` blocks (covering zombies, skeletons, blazes, and ghasts).
     - If the spatial chunk bucket is `null` or empty, return `null` in `O(1)` without scanning `getLocalPlayers()`.
     - Otherwise evaluate the exact same `TargetingConditions#test` and squared-distance minimum over the spatial bucket, falling back verbatim to `getLocalPlayers()` whenever `source == null`, `range <= 0.0`, `range > 128.0`, or `source` is not at `(x, y, z)`.
   - Apply the same conservative `GENERAL_REALLY_SMALL` / `GENERAL_SMALL` bucket lookup to `ServerEntityGetter#getNearbyPlayers(TargetingConditions, LivingEntity, AABB)` when the query `AABB` fits within the map radius around its center.

4. **Coalesced Per-Tick Locator-Bar Waypoints, Borrowed Idle EDF Workers & Non-Blocking Tick-Thread Guards (`S-005`):**
   - `Entity#setPosRaw` and `ServerChunkCache#move` coalesce locator-bar dirty flags (`ServerPlayer#paper$waypointDirty` and `ServerWaypointManager#markNonPlayerWaypointDirty`) only when integer `blockPosition` changes, flushing once per region tick in `MinecraftServer#tickChildren` via `ServerWaypointManager#flushDirtyForRegion(RegionizedWorldData)` with `O(N)` precomputed transmit/receive ranges (`WaypointTransmitter#doesSourceIgnoreReceiver(source, receiver, txRange, rxRange)`), `Reference2ObjectOpenHashMap` per-player connection maps, stationary-source `EntityBlockConnection` skips, and zero same-region lambda allocations.
   - `TickRegionScheduler#tryDispatchBorrowedWorkSteal` allows `RegionReadOnlyFanOut` to borrow idle threads directly from Folia's existing `EDFSchedulerThreadPool` via transient `WorkStealHelperTick` tasks (`PENDING -> RUNNING -> DONE | CANCELLED`, cancelling unstarted helpers once work drains so fully busy pools never deadlock, `S-002`, `F-001`, with cached `configuredThreadCount` avoiding per-check `getAliveThreads()` allocations).
   - `Level#fastClip` uses non-blocking `getChunkIfLoadedImmediately` instead of synchronous `getChunk` (`S-005`), and `RegionPoiSpatialIndex$LiveChunkSectionSource#loadChunkBucket` schedules non-blocking `ChunkHolderManager#schedulePoiChunkLoadAsync` for loaded chunks instead of parking a Folia tick thread in `loadPoiChunk` (`S-002`, `S-005`).
5. **Profiler-Driven Single-Threaded Hot-Path Eliminations (`M1b` `smp_single_200.jfr`):**
   - `ChunkAccess#paper$getTickingSectionBitmask` caches the 32-bit ticking-section mask updated on `LevelChunkSection` `0 <-> 1` ticking-block transitions, `recalcBlockCounts`, and sparse-section materialization (`2.3%` JFR hotspot).
   - `ChunkMap#collectSpawningChunks` validates `LevelChunk#paper$lastTrackedChunk` in `O(1)` via `goldleaf$isCurrentFor` (`2.5%` JFR hotspot).
   - `InsideBlockEffectApplier$StepBasedCollector` lazy-allocates step maps/lists and skips `flushStep()` when `hasEffectsInStep == false` (`1.6%` JFR hotspot + top allocation).
   - `TickingBlockEntity#paper$isChunkTicking` lets `LevelChunk.BoundTickingBlockEntity` check `LevelChunk#getFullStatus()` directly in `Level#tickBlockEntities` without `ChunkHolderManager#getChunkHolder` hash lookups (`1.0-1.5%` JFR hotspot).
   - `Level#paper$getDespawnRange` caches an ordinal-indexed `DespawnRangePair[]` array for `Mob#checkDespawn` (`1.0%` JFR hotspot).
   - `EntityEquipment#paper$multiplyMobVisibility` + `PlayerEquipment` override avoid `EquipmentSlot.VALUES` iterator allocation in `LivingEntity#getVisibilityPercent` when slots are empty (`0.7%` JFR hotspot).
   - `GhostViewRingTracker` caches the viewer's `AtomicInteger` pending-invalidation counter from `GhostChunkInvalidationRegistry#registerGhostAndGetCounter` (`1.3%` JFR hotspot, cleared on empty/`clearAll` per `S-002`).

### 2.2 Milestone 2: Virtual Player Bubbles (Multi-Region Context Supply, `REQ-GL-SCHED-009`, Planned)

- Decouple a player's observation and simulation bubble (`view-distance`, `simulation-distance`, entity tracking, mob sightlines) from single-region ownership.
- Home region owns the player's physical chunk and immediate reach core. Neighbor regions intersecting the player's virtual bubble across a fenced seam subscribe to an immutable, tick-published `VirtualPlayerPresence` snapshot (reusing the in-JVM presence semantics of `CrossShardPlayerReplicaManager`, `goldleaf-ADR-034`/`036`) and emit chunks, block deltas, and tracked-entity packets directly into the player's thread-safe `ConnectionPacketRing` (`goldleaf-ADR-050`), while routing cross-seam interactions and plugin API calls via `EngineManagedLocalityRouter` (`goldleaf-ADR-044`).

### 2.3 Milestone 3: Virtual Seam Fence & Load-Weighted Min-Cut Splitting (`REQ-GL-SCHED-009`, Active)

- `VirtualSeamSpi` (Layer 1 SPI) + `VirtualSeamFenceRegistry` (`MAX_SEAM_EDGES_PER_WORLD = 1024`, `60 s` TTL, `volatile boolean hasAnyActiveSeam` fast guard, causal auto-dissolution at `>= 4`) + `LoadWeightedMinCutPartitioner` (clean-room deterministic Edmonds-Karp max-flow/min-cut on `6 <= V <= 512` section graphs, `seed distance >= max(3, 2 * mergeRadius + 1)`, `INF` capacity on causal-flux edges, `>= 20%` load-balance gate) prevent Pass 1/Pass 2 explorer bridge welds in `ThreadedRegionizer#addChunk` and split already-merged multi-cluster blobs in `ThreadedRegionizer#onRegionRelease`.
- Cross-seam player movement, collision, chunk streaming, block edits, neighbor updates, entity queries, and POI reads reuse GoldLeaf's existing `TELEPORT_FLAG_SILENT_HALO_TRANSFER`, `CollisionUtil` halo reads, `RegionizedPlayerChunkLoader` cross-seam sends/unloads, `clampCrossSeamEntityQueryBox`, and `queueTickTaskQueue` hooks while keeping both sides authoritative local Folia regions (`isRemoteLeasedSection == false`). Sustained causal flux (`>= 4`) dissolves the virtual seam and invokes `ThreadedRegionizer#mergeSectionsIfUnfenced` to restore synchronous locality (`goldleaf-ADR-008`).
- **Retired-Region `NearbyPlayers` Detach (`0079`, `S-002`):** On region retirement and split cleanup, detach `NearbyPlayers` tracking entries deterministically so retired regions do not retain stale player references across virtual-seam splits.
- **Milestone 3 Gate:** `VirtualSeamAndMinCutSplitTest` (registered in `GoldLeafThreadingTestSuite`) verifies seam fencing, causal dissolution, min-cut partition balance, and retired-region `NearbyPlayers` cleanup.

---

## 3. Verification Gates

- **Milestone 1 Gates:**
  - `LoadGatedCausalMergeTest`: verifies (i) `light + light` regions (`7 ms + 7 ms < 16 ms`) merge freely, (ii) `heavy + heavy` regions (`9 ms + 10 ms >= 16 ms`) refuse bridge merges across empty halos when `idleTickThreads > 0` and `seamFluxScore < 4`, (iii) sustained cross-seam causal flux (`>= 4`) overrides the guard and allows synchronous merging, (iv) emergency overload (`>= 75 ms`) bypasses post-merge `20 s` cooldown while respecting `2 s` attempt backoff, and (v) `RegionSeamFluxTracker` bounds tracked edges (`<= 256`), decays cleanly, and clears on `merge`/`split`/`reset`/`destroy` (`S-002`).
  - `SpatialNearestPlayerParityTest`: verifies `TargetingConditions#paper$getRange()`, spatial radius selection (`<= 24.0` -> `GENERAL_REALLY_SMALL`, `<= 128.0` -> `GENERAL_SMALL`, `> 128.0` / `<= 0.0` -> fallback), and exact parity with linear `getLocalPlayers()` scans.
  - `CoalescedWaypointAndNonBlockingClipTest`: verifies `WaypointTransmitter#doesSourceIgnoreReceiver` range parity, `ServerWaypointManager#flushDirtyForRegion` per-tick coalescing and `O(N)` attribute reads, and `S-002` cleanup on `untrackWaypoint` / `breakAllConnections`.
  - `BorrowedEdfWorkStealTest`: verifies parallel execution on borrowed `EDFSchedulerThreadPool` threads, zero deadlock when all EDF threads are saturated by real regions, exact permit release (`S-002`), and cached `getConfiguredTickThreads()`.
  - `SingleThreadHotPathParityTest`: verifies lazy `StepBasedCollector` ordering, `EntityEquipment` non-empty/visibility fast path, `TickingBlockEntity#paper$isChunkTicking` fallback, and `GhostViewRingTracker` cached pending-invalidation lifecycle (`S-002`).
  - Existing `ContextualRegionSplitTest`, `RegionLocalLifecycleTest`, `patchStaticAudit`, `verifyInvariantGate`, and live `bamboo` `8c/8G` `smp-dispersed` re-benchmark comparing `a52d0f9` baseline (`100p` healthy, `696.5 ms` @ `200p`) against Milestone 1.

---

## 4. Consequences and Trade-offs

- **Positive:** Prevents four healthy `15-20 ms` settlements from cascading into a single-thread mega-blob through empty-halo flyer bridges without shrinking Folia's section grid or weakening `F-001` halo invariants; eliminates `O(mobs * players)` linear player scans on `TemptGoal` and hostile targeting.
- **Negative / Trade-offs:** `RegionSeamFluxTracker` requires bounded edge tracking (`<= 256` edges per region) and periodic tick-end decay; full non-empty corridor cuts require Milestone 2 (`VirtualPlayerPresence`) before Milestone 3 can place virtual seams between directly adjacent non-empty sections.

---

## References

- Related ADRs: [`goldleaf-ADR-008`](goldleaf-ADR-008-mob-ai-optimization-boundary-and-farm-parity-gate.md), [`goldleaf-ADR-034`](goldleaf-ADR-034-disaggregated-sharded-storage-and-player-state-handoff.md), [`goldleaf-ADR-036`](goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md), [`goldleaf-ADR-041`](goldleaf-ADR-041-contextual-parallelism-spawner-empty-halo-and-c11-mob-engine.md), [`goldleaf-ADR-044`](goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md), [`goldleaf-ADR-045`](goldleaf-ADR-045-unified-zero-copy-chunk-residency-and-single-pass-native-wire-pipeline.md), [`goldleaf-ADR-046`](goldleaf-ADR-046-region-local-extension-slots-tick-phase-bus-and-simulation-only-regionizer.md), [`goldleaf-ADR-050`](goldleaf-ADR-050-zero-alloc-connection-ring-and-vfs-extent-latched-lca-io.md).
- External Prior Art:
  - [`PaperMC/Folia`](https://github.com/PaperMC/Folia) (`ThreadedRegionizer` section graph and halo invariants).
  - [`Tuinity/Moonrise`](https://github.com/Tuinity/Moonrise) (`NearbyPlayers` spatial player chunk maps).
  - [`CaffeineMC/lithium`](https://github.com/CaffeineMC/lithium) (architectural prior art for vanilla-equivalent single-threaded server optimization categories; GoldLeaf implementations are clean-room and derived directly from JFR profiling).
  - G. Karypis & V. Kumar, *"A Fast and High Quality Multilevel Scheme for Partitioning Irregular Graphs,"* *SIAM Journal on Scientific Computing*, 20(1):359-392, 1998, [DOI: 10.1137/S1064827595287997](https://doi.org/10.1137/S1064827595287997) (load-weighted graph partitioning and min-cut formulation for Milestone 3).
