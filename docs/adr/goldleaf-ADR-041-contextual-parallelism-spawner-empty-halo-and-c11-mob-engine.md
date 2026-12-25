# goldleaf-ADR-041: Contextual Parallelism, Full Read-Only `NaturalSpawner` Proposals, Empty-Halo Region Breaking, and Hybrid C11 Slab Parallel Mob Engine

- **Status:** Accepted (Implemented: Track 1 Contextual Splitting & Track 2 Read-Only Fan-Out Default-On; Track 3 C11 Parallel Mob + Kinematic Engine Opt-In)
- **Date:** 2026-12-09
- **Supersedes / Amends:** Extends `goldleaf-ADR-001` (Hybrid Engine Fork Charter), `goldleaf-ADR-008`, `goldleaf-ADR-028`, `goldleaf-ADR-035`, `goldleaf-ADR-037`, `goldleaf-ADR-039`, and `goldleaf-ADR-040`.

---

## 1. Context & Measured Bottlenecks

Live `bamboo` benchmarks (`JDK 25.0.4.1`, `64`-core Threadripper) after `goldleaf-ADR-040` proved `-51.9%` to `-59.8%` OS `VmRSS` reductions on `vd=16..24` persisted worlds (`1.37–1.82 GiB` vs. Stock Folia `2.85–4.53 GiB`) and `-36.6%` RSS on `night50` (`3.22 GiB` vs. `5.08 GiB`). However, single-region `night50` (`50` players, `vd=8/sd=8`, EAR off, `-Xmx4G`) exposed three remaining structural bottlenecks:

1. **Tight-Heap G1 Compaction Thrash (`goldleaf-launch.py`):** `-XX:MaxHeapFreeRatio=35` caused `89` GCs / `444.7 ms` STW under `-Xmx4G` `night50` (vs. Stock Folia's `18` GCs / `82.2 ms`) because G1 repeatedly shrank and re-expanded around a `~2.4 GiB` live set.
2. **Incomplete `NaturalSpawner` Read Fan-Out (`~26–32%` / `~35–43 ms` of overloaded 1-region ticks):** `goldleaf-ADR-039`'s `ServerChunkCache#tickSpawningChunksWithReadOnlyFanOut` only offloaded the 1-block `paper$isStartPosEligibleReadOnly` start check (`< 10%` of spawner CPU), leaving the entire 3-group random walk, nearest-player bound, neighbor-chunk lookup, biome/structure `getMobsAt`, and placement filtering serial on the owning `TickThread`.
3. **Static Regionizer Geometry & Serial Bulk Mob Ticking (`~46–52%` of overloaded 1-region ticks):**
   - `ThreadedRegionizer` applies a fixed `48`-chunk (`768`-block) merge distance at `grid-exponent: 4` and gates dead-section splits on `maxDeadRegionPercent = 1/6` regardless of region MSPT or idle tick threads.
   - Inside truly unsplittable single regions (dense farms, arenas, compact SMPs), bulk wilderness (`!EntityOverflowGovernor.isFarmExempt`) mob kinematics, collisions, target scans, and wander steering still execute single-threaded in Java even when live `.lca` Mode A `FLAT_BITPACK` slabs (`goldleaf-ADR-040`) are already pinned off-heap.

---

## 2. Architectural Decisions

### 2.1 Baseline Hygiene: G1 Uncommit Ratio Tuning (`goldleaf-launch.py`)
- Raise the default G1 `-XX:MaxHeapFreeRatio` from `35` to `50` (`35` retained on tight `<= 2 GiB` heaps) while retaining `-XX:MinHeapFreeRatio=15` and `-XX:G1PeriodicGCInterval=15000`.
- Explicit operator `--jvm-arg -XX:MaxHeapFreeRatio=...` always takes precedence and feeds into `compute_cache_key(...)`.

### 2.2 Track 2: Full Read-Only Parallel `NaturalSpawner` Proposal Engine (`100%` Vanilla & Bukkit Parity)
- Active whenever `threading.intra-region-read-fanout-enabled` is `true`, `RegionReadFanOutSpi.isFanOutActive(level, workCount)` is `true`, `captureTreeGeneration` is `false`, `EnvironmentAttributeSystem#paper$isNaturalMobSpawnsReadOnlySafe()` is `true`, and `ChunkGenerator#paper$hasCustomGetMobsAt()` is `false`.
- **Phase 1 (Owning `TickThread`):** Handles inhabited time, thunder, `worldBorder`, `shardFence`, active `(chunk, category)` slot filtering (`canSpawn && maxSpawns > 0`), and captures immutable hoisted read-only state (`owningRegion`, `worldBorder`, respawn coordinates, `hasPreSpawnListeners`, `localPlayers`, `structureManager`, `generator`, and a single tick-start `baseSeed = level.random.nextLong()`).
- **Phase 2 (Parallel Read-Only Workers via `RegionReadFanOutSpi.dispatchRange`):**
  - Each slot uses a deterministic local `LegacyRandomSource` seeded via SplitMix64 mixing of `(baseSeed, slotIndex)`, with zero live `level.random` reads off-tick.
  - Workers verify neighbor chunk ownership via `level.getChunkIfLoadedImmediately(cx, cz)` + `level.regioniser.getRegionAtUnsynchronised(cx, cz) == owningRegion` + `FullChunkStatus.ENTITY_TICKING`, with zero `TickThread.isTickThreadFor(...)`, zero `getCurrentWorldData()`, and zero blocking chunk loads (`S-005`).
  - Structure overrides with unloaded reference chunks or Nether Fortress `NETHER_BRICKS` candidates set `deferredSlots[slot] = 1` for exact serial execution in Phase 3.
  - When `!hasPreSpawnListeners`, workers apply a strictly in-chunk `SpawnPlacementTypes` (`ON_GROUND`, `IN_WATER`, `IN_LAVA`) read-only pre-filter; when `hasPreSpawnListeners == true`, workers never pre-drop candidates before the owning `TickThread` fires `PreCreatureSpawnEvent`.
- **Phase 3 (Owning `TickThread` Serial Commit):** Walks slots in deterministic order `0..workCount-1`, re-checks live per-player and global mobcaps, executes deferred slots serially, and commits surviving `SpawnProposal` records through exact vanilla `PreCreatureSpawnEvent`, `SpawnPlacements.isSpawnPositionOk`, `SpawnPlacements.checkSpawnRules`, `level.noCollision`, `getMobForSpawn`, `isValidPositionForMob`, `finalizeSpawn`, `addFreshEntityWithPassengers`, `afterSpawn`, `trackEntity`, and `updateFailurePlayerMobTypeMap`.
- **Fail-Closed (`S-004`):** Any worker exception or `dispatchRange == false` falls back to exact serial `spawnCategoryForPositionInternal` for all eligible slots.
- **Per-Player Mobcap Short-Circuit (2026-12-13 Amendment, `goldleaf-ADR-048` / `goldleaf-ADR-013`):** All four `perPlayerMobSpawns` loops across `ServerChunkCache` and `NaturalSpawner` shall short-circuit immediately on `limit - chunkMap.getMobCountNear(player, mobCategory) <= 0` (`maxSpawns = 0`), preserving mathematically identical mobcap semantics (`S-001`) while eliminating redundant `O(players × chunks × categories)` cap scans once any nearby player's category is saturated.

### 2.3 Track 1: Contextual Region-Breaking Heuristics (`Empty-Halo Seam Split`, Default-On)
- Gated behind `threading.contextual-region-splitting-enabled` (default `true`), `threading.contextual-region-split-enter-mspt` (default `35.0`), and `threading.contextual-region-split-cooldown-seconds` (default `20`).
- Implemented via Layer 1 `io.papermc.paper.threadedregions.spi.ContextualRegionSplitSpi` and Layer 2 `dev.leafcraft.goldleaf.threading.GoldLeafContextualRegionSplitPolicy` registered in `ThreadingBootstrapRegistrar`.
- **Folia Regionizer Halo Invariant Proof:**
  - Every non-empty `ThreadedRegionSection` (`chunkCount > 0`) MUST retain its complete `emptySectionCreateRadius` halo inside its own region so `TickThread#isTickThreadFor(..., 4)` (called from `CollisionUtil`) and `nonEmptyNeighbourBits` remain exact.
  - In `ThreadedRegionizer#addChunk`: contextual fencing ONLY skips merges into an empty neighbor section (`neighbourSection.isEmpty()`) at `Math.max(Math.abs(dx), Math.abs(dz)) > this.emptySectionCreateRadius` when the neighbor region is overloaded (`>= enterMspt`) with `idleTickThreads > 0` and outside cooldown. All `<= emptySectionCreateRadius` and non-empty neighbors merge unconditionally.
  - In `ThreadedRegionizer#onRegionRelease`: when overloaded with idle threads and outside cooldown, `removeDeadSections` bypasses `maxDeadRegionPercent = 1/6`, and forced BFS runs for bounded region sizes (`sectionCount in [4, 1024]`, keeping lock-held work bounded under `regionLock`). Inside BFS, edges are skipped ONLY when **both** `curr.isEmpty()` and `candidate.isEmpty()`, inspecting `recalculateSections.get(neighbourKey)` before removing so `candidate` stays intact for its own non-empty cluster.
  - At `grid-exponent: 4`, two non-empty clusters separated by `2` empty sections (`32` chunks / `512` blocks, e.g. `x=0` and `x=3`) split cleanly into `{0, 1}` and `{2, 3}` while keeping every active section's `16`-chunk halo; clusters separated by `1` empty section (`x=0` and `x=2`, sharing `x=1`) never split; activating a chunk inside `x=1` or `x=2` merges the two regions automatically on `addChunk`.
  - Per-region cooldown timestamps are stored in a bounded `ConcurrentHashMap<Long, Long>` evicted via `recordRegionRemoved(regionId)` (`S-002`).

### 2.4 Track 3: Hybrid C11 Slab Parallel Mob & Kinematic Engine (Opt-In for `!isFarmExempt` Mobs)
- Gated behind `entities.parallel-mob-engine-enabled` (default `false`), `entities.parallel-mob-engine-enter-mspt` (default `35.0`), `entities.parallel-mob-engine-exit-mspt` (default `25.0`), `entities.parallel-mob-engine-min-mobs` (default `128`), and `entities.parallel-mob-engine-max-workers` (default `0`, auto-scaling to idle tick threads up to `16`, valid range `[0, 32]`).
- **Native C11 ABI (`goldleaf_native.h` / `goldleaf_native_core.c`):**
  - Open-addressed Fibonacci-hash `GlSparseVoxelGrid` mapping 64-bit packed `(secX, secY, secZ)` keys (`INT64_MIN` = empty) to `GlLiveSectionDesc` (`GL_TILE_MODE_LIVE_FLAT_BITPACK`, `GL_TILE_MODE_UNIFORM`, `GL_TILE_MODE_NIBBLE_2KIB`, `GL_TILE_MODE_LIVE_DELTA_ROARING`), supporting arbitrarily large merged regions at signed `±30,000,000` coordinates.
  - `_Static_assert`-verified `GlParallelMobIn96` (`96 B`), `GlParallelMobOut80` (`80 B`), and `GlParallelPlayer32` (`32 B`) structs, alongside `gl_parallel_kinematic_step_range(...)` for eligible kinematic entities (`ItemEntity`, `ExperienceOrb`, in-ground `AbstractArrow`).
  - `gl_parallel_mob_step_range(...)` executes strictly read-only over inputs, players, and `GlSparseVoxelGrid` and writes only `out_mobs[i]`. Immediately emits `GL_MOB_OUT_DEFER_TO_SERIAL` on any fluid, hazard/special block, non-full-cube collision block, unmapped section boundary, sunlit sun-sensitive mob, complex step-up collision, or clear-LOS survival player within `followRange` (`GL_MOB_OUT_ACQUIRED_TARGET | GL_MOB_OUT_DEFER_TO_SERIAL`). Otherwise computes deterministic xorshift32 wander/idle steering, vanilla gravity (`-0.08`, `* 0.98`), ground drag (`0.91 * 0.6`), and exact full-cube AABB sweeps, emitting `GL_MOB_OUT_COMMIT_OK` (`+ ON_GROUND`, `CROSSED_CHUNK`, `GOAL_UPDATED`).
- **Java Coordinator & Layer 1 Hook (`ParallelMobEngineSpi`, `ParallelMobEligibility`, `ParallelMobEngineCoordinator`, `ServerLevel`, `Mob`):**
  - Eligibility requires `!EntityOverflowGovernor.isFarmExempt(mob)`, strict vanilla ground-mob allowlist (`Zombie`, `Husk`, `Skeleton`, `Stray`, `Creeper`, `Spider`, `CaveSpider`, `Cow`, `Sheep`, `Pig`, `Chicken`), dry/not-burning/no-effects/no-vehicle/no-passenger/no-target/no-hurt state, and zero registered `EntityMoveEvent` listeners.
  - Before `RegionReadFanOutSpi.dispatchRange`, the owning `TickThread` pins every live `GoldLeafOffHeapModeABlockSectionBacking` inserted into `GlSparseVoxelGrid` via `tryPinForGatherWrite()` (`ActiveSlab#tryPinForIo()`), builds the thread-confined immutable `GlSparseVoxelGrid` completely before worker handoff, and releases every pin unconditionally in `finally` (`S-002`).
  - Deterministic serial commit on the owning `TickThread` applies `GL_MOB_OUT_COMMIT_OK` updates (`setPosRaw`, `setBoundingBox`, `setDeltaMovement`, rotation, `onGround`, `tickCount++`, `noActionTime++`, `levelCallback.onMove()` on `GL_MOB_OUT_CROSSED_CHUNK`), marks `mob.paper$setParallelC11Ticked(true)` so `ServerLevel#tick` skips `guardEntityTick(this::tickNonPassenger, mob)` while preserving `entity.checkDespawn()` for every entity, and leaves all `GL_MOB_OUT_DEFER_TO_SERIAL` mobs on exact vanilla `Mob#tick`.
  - Per-thread off-heap `NativeBlock` buffers are freed cleanly on `GoldLeafBootstrap#shutdown()` (`S-002`).

---

## 3. Rollout Policy & Verification Gates

- **Default Rollout (`Tracks 1 & 2 Default-On; Track 3 Opt-In`):**
  - `goldleaf-launch.py` G1 `-XX:MaxHeapFreeRatio=50` (`35` on `<= 2 GiB` heaps) active immediately.
  - Track 1 (`threading.contextual-region-splitting-enabled: true`) and Track 2 (`threading.intra-region-read-fanout-enabled: true`) are enabled by default.
  - Track 3 (`entities.parallel-mob-engine-enabled: false`) remains opt-in by default.
- **Verification Gates:**
  - `python3 -m unittest GoldLeaf/scripts/test_goldleaf_launch.py`
  - `./gradlew :folia-server:testGoldLeafNativeSanitizers` (ASan + UBSan over `GlSparseVoxelGrid` and `gl_parallel_mob_step_range`)
  - `./gradlew :folia-server:test` (`ParallelNaturalSpawnerProposalTest`, `ContextualRegionSplitTest`, `ParallelMobEngineParityTest`, `GoldLeafTestSuite`)
  - `./gradlew rebuildPatches` + `python3 GoldLeaf/scripts/patch_static_audit.py` (`0` errors, strict `GL-PATCH-001`)
  - Live `bamboo` benchmarks via `scripts/bench_goldleaf_suite.py` comparing Stock Folia `26.3` against Tracks 2, 1, 3 individually and stacked.


---

## References

- Related ADRs: [`goldleaf-ADR-003`](goldleaf-ADR-003-gradient-modeled-region-threading-and-small-machine-overhead-elimination.md), [`goldleaf-ADR-008`](goldleaf-ADR-008-mob-ai-optimization-boundary-and-farm-parity-gate.md), [`goldleaf-ADR-028`](goldleaf-ADR-028-native-c11-simd-accelerator-boundary-via-jdk25-ffm.md), [`goldleaf-ADR-035`](goldleaf-ADR-035-write-through-dma-entity-compute-slab-and-heterogeneous-entity-offload.md), [`goldleaf-ADR-039`](goldleaf-ADR-039-networking-allocations-regionizer-fanout-and-c11-voxel-arena.md)
- External Literature & Upstream Heritage:
  - G. L. Steele Jr., D. Lea, & C. H. Flood, *"Fast Splittable Pseudorandom Number Generators,"* *ACM OOPSLA '14*, pp. 453–472, 2014, [DOI: 10.1145/2660193.2660195](https://doi.org/10.1145/2660193.2660195) (SplitMix64).
  - [`PaperMC/Folia`](https://github.com/PaperMC/Folia) (`ThreadedRegionizer` & `NaturalSpawner`).
