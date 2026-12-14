# goldleaf-ADR-037 — Selective Active-RAM Reduction and Tail-Latency Architecture

**Status:** Accepted (Implemented)
**Date:** 2026-12-08

## Context

Active multi-player survival workloads (e.g., 50 disjoint players across a `5000x5000` world, `~20,000` loaded chunks, and `~8,000` simulated mobs) expose two tightly coupled JVM performance pressures on Minecraft `26.3+` / Folia servers:

1. **Live Old-Gen heap bloat** from unpacked outer-ring `FULL`-only chunk sections, permanent per-mob pathfinding caches retained across ticks (`BinaryHeap`, `Int2ObjectOpenHashMap<Node>` never cleared in `NodeEvaluator#done()`, `Long2ObjectOpenHashMap<PathType>`, `Object2BooleanOpenHashMap<AABB>`), and eager empty per-entity collections (`AttributeMap`, `EntityEquipment`, `LivingEntity`).
2. **Young-Gen allocation churn and GC pause tails** from per-tick collision and entity-push `ArrayList` allocations (`Entity#collide(Vec3)`, `LivingEntity#pushEntities()`) combined with legacy Aikar-style JVM flags (`-Xms == -Xmx`, `-XX:+AlwaysPreTouch`, G1GC evacuation stalls under large live sets).

Attempting to chase an irreducible clean-room native idle-RSS floor (Metaspace, JIT code cache, Mojang registries, DataFixerUpper) or enabling gameplay-altering mob throttling (Entity Activation Range / DAB / villager lobotomizing) by default violates GoldLeaf's core guarantees (`goldleaf-ADR-008`, `goldleaf-ADR-013`, `goldleaf-ADR-014`, `S-004`). Instead, GoldLeaf targets four high-ROI, 100% vanilla- and plugin-parity-preserving levers tailored to its JDK 25 + Folia + `.lca` off-heap architecture.

## Decision

GoldLeaf adopts a four-pillar selective active-RAM and tail-latency architecture:

### Pillar 1 — JDK 25 Runtime & Adaptive GC Profiles (`goldleaf-launch.py` + `HardwareConfigAdvisor`)

- `GoldLeaf/scripts/goldleaf-launch.py` adds `--gc-profile {auto,zgc,g1,none}` (default `auto`), `--max-ram <size>`, `--soft-max-ram <size>`, `--uncommit-delay <seconds>` (default `30`), and `--no-compact-headers`.
- Resolved JDK 25 flag matrix for `--gc-profile=auto`:

| Host Envelope | Compact Headers (JDK 25+) | Selected Collector & Flags | Rationale |
|---|---|---|---|
| `>= 6` logical cores AND resolved max heap `>= 4 GiB` | `-XX:+UseCompactObjectHeaders` | `-XX:+UseZGC -XX:+ZUncommit -XX:ZUncommitDelay=<sec>` (plus `-XX:SoftMaxHeapSize` when `--soft-max-ram` is set) | Sub-millisecond GC pauses under heavy chunk/mob churn and active OS page uncommit after bursts |
| `< 6` logical cores OR resolved max heap `< 4 GiB` | `-XX:+UseCompactObjectHeaders` | `-XX:+UseG1GC -XX:+ParallelRefProcEnabled -XX:MaxGCPauseMillis=100 -XX:G1ReservePercent=15 -XX:InitiatingHeapOccupancyPercent=25` (never `-XX:+AlwaysPreTouch` or forced `-Xms == -Xmx`) | Preserves 4-core workstation CPU floor where G1 uses less steady-state barrier CPU than ZGC while avoiding pre-touched empty RAM |

- Explicit operator `--jvm-arg` GC or compact-header flags always take precedence without emitting duplicate or conflicting JVM flags.
- `compute_cache_key(...)` hashes the final resolved JVM flag list so Leyden AOT archives never mismatch runtime GC or object-header configuration; if JDK 25 `AOTMode=create` rejects archived heap objects under ZGC or the 256 KiB single-object cap, the launcher falls back to `-XX:-AOTClassLinking` with a clear `stderr` diagnostic.
- `HardwareConfigAdvisor` emits strictly informational (`INFO`) startup advisories without mutating configs:
  - `COMPACT_OBJECT_HEADERS_AVAILABLE`: JDK 25+ running without `-XX:+UseCompactObjectHeaders`.
  - `PRETOUCH_SMALL_HOST`: `-XX:+AlwaysPreTouch` active on a host with `<= 8 GiB` total RAM.

### Pillar 2 — `TickThread`-Scoped Hot-Loop Scratch Pools (`TickThreadScratchPool`)

- Layer 1 SPI `io.papermc.paper.threadedregions.spi.TickThreadScratchPool` attaches one pool directly to each Folia `TickThread` (`O(tickThreads)` = 4–8 pools total even with 50+ disjoint regions; `TickThreadScratchPool.current()` returns `null` off-tick or when disabled).
- Independent per-subsystem re-entrancy guards (`PathScratch`, `CollisionScratch`, and `pushList`) ensure nested plugin callbacks or off-tick callers fall back transparently to local allocations with zero aliasing or cross-thread data races (`F-001..F-003`).
- `PathFinder`, `NodeEvaluator`, `WalkNodeEvaluator`, `SwimNodeEvaluator`, and `FlyNodeEvaluator` borrow pooled pathfinding structures (`BinaryHeap`, `Node[32]`, `Node[4]`/`Node[6]`, `Int2ObjectOpenHashMap<Node>`, `Long2ObjectOpenHashMap<PathType>`, `Object2BooleanOpenHashMap<AABB>`, target lists) in `findPath(...)` / `prepare(...)` and unconditionally null-clear and return them in `finally` / `done()`.
- `Entity#collide(Vec3)` and `LivingEntity#pushEntities()` (when `goldleaf-ADR-035` GPU push is inactive, via `Level#getPushableEntitiesInto(...)`) borrow and null-clear reusable `ArrayList`s in `try/finally`.
- `TickRegionScheduler` invokes `TickThreadScratchPool#onTickEnd()` at tick completion; every `1,200` ticks (configurable via `config/goldleaf.yml`: `threading.scratch-pool-enabled`, `threading.scratch-pool-shrink-interval-ticks >= 20`), oversized FastUtil maps, `BinaryHeap` arrays, and `ArrayList`s trim back to bounded floor capacities so transient spikes are never retained permanently.

### Pillar 3 — Lazy Per-Entity Subsystems & `LazyUuidSet`

- `AttributeMap` lazily allocates `attributes`, `attributesToSync`, and `attributesToUpdate` (initial capacity `4`) on first write; read-only calls return vanilla defaults or `Collections.emptySet()`, and `ServerEntity#sendDirtyEntityData()` / `LivingEntity#refreshDirtyAttributes()` guard `.clear()` with `!isEmpty()`.
- `EntityEquipment` holds a nullable `EnumMap<EquipmentSlot, ItemStack>` allocated on first non-empty `set(...)`; empty `isEmpty()`, `get(...)`, `has(...)`, `tick(Entity)`, `dropAll()`, `clear()`, and `CODEC` encoding execute zero-allocation fast paths.
- `LivingEntity` lazily allocates private `activeEffects`, `lastEquipmentItems`, and `activeLocationDependentEnchantments`, while initializing CraftBukkit's public `Set<UUID> collidableExemptions` to Layer 1 `io.papermc.paper.util.LazyUuidSet` (an `AbstractSet<UUID>` with a `null` `HashSet<UUID>` delegate until first `.add()`), preserving direct NMS field and Bukkit API compatibility without NPEs.

### Pillar 4 — Outer-Ring Cold Chunk Compaction & Read-Promotion Guard

- In `lca-compact-generated-outer-ring-mode: auto`, `GoldLeafSectionLifecycleManager#shouldCompactGeneratedOuterRing(...)` compacts `FULL`-only (`< FullChunkStatus.BLOCK_TICKING`) outer-ring chunks off-tick after the 1 s quiet delay on constrained heaps (`maxHeapBytes <= 2 GiB`) or once live heap occupancy reaches `lca-compact-heap-pressure-ratio` (default `0.70`), still bounded by `MAX_PENDING_TASKS` and `GoldLeafActivePinnedArena.global().isOverOffHeapBudget()`. Explicit `"always"` compacts unconditionally; `"off"` disables compaction.
- `GoldLeafSectionLifecycleManager#onLoadedChunkFull(...)` extends the same 1 s off-tick Mode A snapshot/compaction pipeline to `.mca`-loaded chunks whose sections are backed by on-heap `SimpleBitStorage` while `< BLOCK_TICKING`, skipping the 1 s chunk-task callback entirely when no section has a cold backing and `shouldCompactGeneratedOuterRing(...)` is `false`.
- `ColdSectionBackingSpi#setOuterRingReadOnly(boolean)` and `SectionLifecycleSpi#onChunkPromotedToTicking(ServerLevel, LevelChunk)` mark cold sections of `< BLOCK_TICKING` chunks read-only with respect to hot-read promotion: `shouldPromoteOnHotRead()` returns `false` while `outerRingReadOnly` is `true`, whereas write-triggered `shouldPromoteToHotMutable()` remains active. Upgrading a chunk to `>= BLOCK_TICKING` immediately clears `outerRingReadOnly`.

### Amendment (2026-12-08) — JFR-Verified Java-Path Inline Budget, Zero-Alloc Disabled Fast-Paths, Lazy OpenCL, and Pressure-Gated Auto Compaction

Live `bamboo` A/B isolation and 30-second JFR profiling (64-core Threadripper, JDK `25.0.4.1`, `-Xmx6G`, G1GC, `entities.gpu-acceleration: false`, `worldgen.opencl-gpu-enabled: false`) confirmed that Pillars 1–3 reduced total JVM allocations by `-14.3%` (`11,445.8 -> 9,809.2 MiB / 30s`) and clean steady-state STW GC time by `-34.3%` (`29.02 -> 19.06 ms`), while isolating four Java-path and native-RSS regressions. The following four invariants are added to `goldleaf-ADR-037`:

1. **`PalettedContainer#get` C2 `MaxInlineSize` Budget (`<= 35` B):** Inline cold-backing and promotion logic inflated `get(int, int, int)` to `56` bytes and `get(int)` to `53` bytes (exceeding HotSpot C2's `35`-byte `MaxInlineSize` limit) and performed a double `volatile` read of `paper$coldBacking` on every hot `get(x, y, z)` call (`15.1%–18.6%` of region-tick CPU in JFR vs `0.0%` in Stock Folia). `get(int, int, int)` shall delegate directly to `this.get(this.strategy.getIndex(x, y, z))` (`15` B), and `get(int)` (`<= 33` B) and `set(int, T)` shall outline their cold branches into `private paper$getCold(int)` and `private paper$setCold(int, T)` with race-safe `backing == null` fallback to `this.data`, guarded mechanically by a JDK 25 `java.lang.classfile.ClassFile` unit test asserting `codeLength <= 35`.
2. **Zero-Allocation `ArbiterPolicy` Caching & `EntitySlabTickCoordinator` Atomic Fast-Path:** `GoldLeafWorkloadArbiter.GLOBAL` shall cache an immutable `CachedConfigPolicy(GoldLeafConfig config, ArbiterPolicy policy)` record in an `AtomicReference` keyed by `GoldLeafConfig` identity and explicitly invalidated by `GoldLeafConfig#init(...)`, eliminating the `35–60 MiB / 30s` tick-thread policy-allocation leak. `EntitySlabTickCoordinator` shall gate `pollBeforeEntityTick`, `endEntityTick`, `endRegionTick`, `tryApplyGpuPush`, `lookupNearestPlayerDist2`, `isRegionK4OverflowActive`, and `shouldSkipMobAiStep` on `AtomicBoolean EVER_ACTIVATED` (latched via `compareAndSet(false, true)` on first enabled `beginRegionTick` and cleared in `shutdownAll()`) so disabled servers skip `THREAD_CONTEXT.get()` while preserving `S-002` lease cleanup on mid-tick hot-disable.
3. **Lazy OpenCL Initialization for Background `.lca` Consumers:** `GoldLeafOpenClBridge.isInitializedAndAvailable()` and `GoldLeafComputeServiceImpl.isGpuInitializedAndAvailable()` provide non-initializing GPU readiness checks (`loadCompleted && nativeLoaded && initResult > 0`). `GoldLeafActivePinnedArena#acquireFreshSlab` and `AutosaveLcaPackCoordinator` (`isGpuPackingActive`, `packBatchToSlab`, `getOrAcquireKernelHandle`) shall check `isInitializedAndAvailable()` so CPU-mode servers avoid loading `libOpenCL.so` and GPU ICDs at idle (`-332 MiB` `RssFile`/`RssShmem` + `-173 MiB` `Arena Chunk`), while GPU-enabled servers activate OpenCL DMA slabs and GPU autosave packing automatically once a primary GPU feature initializes OpenCL.
4. **Pressure-Gated `auto` Outer-Ring Compaction & Clean Benchmark Telemetry:** Unconditionally compacting `127,327` fresh outer-ring sections on a pegged 1-region 22k-chunk fresh world added `+8.9 ms` MSPT from tick-thread `scheduleChunkTask` copy/swap callbacks and off-heap border reads. Restoring `maxHeapBytes <= 2 GiB || liveHeapOccupancy >= pressureRatio` in `auto` mode eliminates fresh-world tick overhead on ample heaps while keeping `.lca` disk-loaded sections natively off-heap and preserving automatic compaction under heap pressure. `scripts/bench_goldleaf_night50_ram.py` shall snapshot `gc.log` and `/proc/<pid>/status` (`RssAnon`/`RssFile`/`RssShmem`) before running `jcmd GC.class_histogram` so heap-inspection Full GCs never contaminate steady-state GC metrics.

### Amendment (2026-12-13) — Shared Copy-on-Write `PlayerAdvancements` Template, Lazy `AdvancementProgress`, and Zero-Alloc Dual-Mode `ActivationRange`

Live `bamboo` `jcmd VM.native_memory` + `GC.class_histogram` profiling (`1,200p` 8-region `4,570 MiB` RSS / `2,280 MiB` live heap; `400p` 1-region `20.08 ms` MSPT / `137.6 MiB/s` allocs) proved that (a) `PlayerAdvancements` eagerly cloning `~1,200` empty `AdvancementProgress` maps and `4,042` identical `TriggerInstanceKey` entries per online player consumed **`~850–900 MiB` (`~36%` of total live heap)** at `1,200p`, and (b) `ActivationRange.activateEntities` accounted for **`~25–28%` (`~5.0–5.5 ms/tick`)** of `400p` region-tick CPU and **`~71%`** of all JVM allocations (`new ArrayList<>()`, `8× AABB` + `AABB[]` per player per tick). To advance Pillar 2 (`TickThread` scratch reuse), Pillar 3 (lazy per-entity subsystems), and `goldleaf-ADR-001`'s Barbell Memory Floor without altering vanilla/Paper gameplay or plugin contracts (`S-001..S-004`, `F-001`):

1. **Shared Immutable `ServerAdvancementManager` Trigger Template & Lazy `PlayerAdvancements`:** `ServerAdvancementManager#goldleaf$getOrBuildTemplate()` builds an immutable `GoldLeafAdvancementTemplate` (`defaultActiveTriggers` + `automaticTriggerAdvancements`) keyed by `(this.advancements identity, size)` so dynamic `CraftMagicNumbers.loadAdvancements` replacements invalidate automatically. `PlayerAdvancements` binds `sharedTriggers` on `registerListeners(manager)` without eagerly calling `getOrStartProgress(holder)` (and `updateTreeVisibility` checks `this.progress.get(holder)` lazily), copy-on-writing a single `CriterionTrigger` map only upon actual grant/revoke and substituting an `EMPTY_TRIGGER_MAP` sentinel when a player drains all listeners for a trigger so `getTriggerMapForType` never falls back to `sharedTriggers`. `getOrStartProgress(holder)` retains its exact lazy-materialization contract for Bukkit/Paper API callers.
2. **Zero-Allocation Dual-Mode `ActivationRange` (`RegionizedWorldData` Scratch):** `RegionizedWorldData` owns reusable primitive player AABB bounds (`goldleafActivationPlayerBounds`), per-type clamped range array, scratch entity list, and `ActivationEntityPredicate` (all released in `resetForPool()`, `S-002`). `ActivationRange#activateEntities` marks local players active once and chooses between Mode A (single pass over region-owned `worldData.allEntities` when `entityCount <= activePlayers * 64`, avoiding `160k+` `TickThread.isTickThreadFor` and overlapping spatial lookups while preserving exact `<`/`>` AABB bounds and `Math.min(maxRange, typeRange)` clamping) and Mode B (spatial `EntityLookup.getEntities` into the reusable scratch list with `ActivationEntityPredicate` filtering out already-active entities).

### Amendment (2026-12-13) — Global CAS Off-Heap Hard Budget & `--ram-limit` Total-Process Budgeting

To enforce deterministic total-process RAM envelopes under sustained worldgen and mutation pressure without soft-cap overshoots (`S-002`, `S-004`):
1. `NativeOffHeapAllocator` enforces one atomic Global CAS Ledger (`RESERVED_OFFHEAP_BYTES`) spanning every live `NativeBlock` and every OpenCL-pinned `GoldLeafActivePinnedArena.ActiveSlab` via idempotent `ExternalReservation` tokens (`tryReserveExternalBytes`, `tryAllocateZeroed`, `SegmentPool#tryAcquireBudgeted`), invoking rate-limited, non-reentrant reclaim hooks (`QsbrReclaimer` + `trimPooledSlabs` + `DIRTY_OVERLAY_POOL.trimIdleBytes`) before failing closed to heap fallback.
2. `GoldLeaf/scripts/goldleaf-launch.py` and `scripts/goldleaf_ram_budget.py` provide `--ram-limit <size>` total-RAM budgeting that derives dynamic `-Xms`, budgeted `-Xmx`, `storage.max-offheap-slab-mb`, and `MALLOC_ARENA_MAX=4`, keeping `--max-ram` backward-compatible when `--ram-limit` is omitted.

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| Region-owned `RegionizedWorldData` scratch pools | Scales memory with active region count (50+ pools on disjoint worlds) and requires region-data lookup on every hot-loop collision/pathfind call |
| Defaulting to Generational ZGC on all hardware (including 4-core / 2 GiB hosts) | ZGC load/store barriers consume higher steady-state CPU on small 4-core workstations where G1GC without `AlwaysPreTouch` preserves better tick headroom |
| Making public `LivingEntity#collidableExemptions` nullable | Risks `NullPointerException` in NMS plugins accessing the public field directly; `LazyUuidSet` captures the backing-array savings with zero API risk |
| Removing DataFixerUpper or enabling EAR/DAB throttling by default | Violates `S-004` world/playerdata upgrade safety and `goldleaf-ADR-008` / `goldleaf-ADR-014` vanilla technical-farm parity |
| Unconditional `auto` outer-ring compaction on large fresh-world heaps (`> 2 GiB`, `< 70%` live) | Live `bamboo` `night50` profiling showed compacting `127,327` fresh outer-ring sections added `+8.9 ms` MSPT on a pegged single region thread; pressure-gating `auto` (`<= 2 GiB || occupancy >= pressureRatio`) keeps `.lca` disk loads off-heap and triggers automatically when heap tightens while keeping `"always"` available as an explicit opt-in |

## Consequences

- **Positive:**
  - Lower active JVM heap footprint and reduced per-object header overhead (`-XX:+UseCompactObjectHeaders`) across chunks, entities, and registries.
  - Eliminates permanent per-mob Old-Gen pathfinding retention, per-tick collision/push `ArrayList` churn, and empty per-mob collection overhead.
  - Keeps `.lca` disk-loaded sections natively off-heap and compacts fresh/legacy outer-ring `FULL`-only chunks automatically on constrained heaps (`<= 2 GiB`) or under heap pressure (`>= 70%`) without border reads thrashing them back onto heap.
  - Recovers HotSpot C2 inlining on `PalettedContainer#get`, eliminates `35–60 MiB / 30s` disabled `ArbiterPolicy` churn, and eliminates `~505 MiB` idle OpenCL driver/arena RSS on CPU-mode servers.
  - Eliminates multi-second G1GC tail spikes on 6+ core / 4+ GiB hosts via Generational ZGC + `-XX:+ZUncommit`, while keeping 100% vanilla and Bukkit/Folia plugin parity.
- **Negative / Trade-offs:**
  - Adds a modest, bounded off-tick CPU cost for compacting freshly loaded `.mca` outer-ring chunks into Mode A slabs (throttled by `MAX_PENDING_TASKS` and off-heap slab budget).
  - First-write lazy materialization introduces a predictable single null-check branch on entity attribute/equipment/effect access paths.
  - Distinct GC/header flag profiles produce separate content-addressed Leyden `.aot` cache files under `.goldleaf-aot/`.

## References

- `GoldLeaf/scripts/goldleaf-launch.py` and `GoldLeaf/scripts/test_goldleaf_launch.py`
- `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/config/HardwareConfigAdvisor.java`
- `GoldLeaf/folia-server/src/main/java/io/papermc/paper/threadedregions/spi/TickThreadScratchPool.java`
- `GoldLeaf/folia-server/src/main/java/io/papermc/paper/util/LazyUuidSet.java`
- `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafSectionLifecycleManager.java`
- `scripts/bench_goldleaf_night50_ram.py`
- Related ADRs: `goldleaf-ADR-001`, `goldleaf-ADR-003`, `goldleaf-ADR-005`, `goldleaf-ADR-008`, `goldleaf-ADR-013`, `goldleaf-ADR-014`, `goldleaf-ADR-016`, `goldleaf-ADR-019`, `goldleaf-ADR-030`, `goldleaf-ADR-035`
