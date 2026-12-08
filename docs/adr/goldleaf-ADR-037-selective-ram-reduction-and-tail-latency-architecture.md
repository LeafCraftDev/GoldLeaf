# goldleaf-ADR-037 — Selective Active-RAM Reduction and Tail-Latency Architecture

**Status:** Accepted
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

- In `lca-compact-generated-outer-ring-mode: auto`, `GoldLeafSectionLifecycleManager#shouldCompactGeneratedOuterRing(...)` compacts `FULL`-only (`< FullChunkStatus.BLOCK_TICKING`) outer-ring chunks off-tick after the 1 s quiet delay regardless of JVM heap size, still bounded by `MAX_PENDING_TASKS` and `GoldLeafActivePinnedArena.global().isOverOffHeapBudget()`.
- `GoldLeafSectionLifecycleManager#onLoadedChunkFull(...)` extends the same 1 s off-tick Mode A snapshot/compaction pipeline to `.mca`-loaded chunks whose sections are backed by on-heap `SimpleBitStorage` while `< BLOCK_TICKING`.
- `ColdSectionBackingSpi#setOuterRingReadOnly(boolean)` and `SectionLifecycleSpi#onChunkPromotedToTicking(ServerLevel, LevelChunk)` mark cold sections of `< BLOCK_TICKING` chunks read-only with respect to hot-read promotion: `shouldPromoteOnHotRead()` returns `false` while `outerRingReadOnly` is `true`, whereas write-triggered `shouldPromoteToHotMutable()` remains active. Upgrading a chunk to `>= BLOCK_TICKING` immediately clears `outerRingReadOnly`.

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| Region-owned `RegionizedWorldData` scratch pools | Scales memory with active region count (50+ pools on disjoint worlds) and requires region-data lookup on every hot-loop collision/pathfind call |
| Defaulting to Generational ZGC on all hardware (including 4-core / 2 GiB hosts) | ZGC load/store barriers consume higher steady-state CPU on small 4-core workstations where G1GC without `AlwaysPreTouch` preserves better tick headroom |
| Making public `LivingEntity#collidableExemptions` nullable | Risks `NullPointerException` in NMS plugins accessing the public field directly; `LazyUuidSet` captures the backing-array savings with zero API risk |
| Removing DataFixerUpper or enabling EAR/DAB throttling by default | Violates `S-004` world/playerdata upgrade safety and `goldleaf-ADR-008` / `goldleaf-ADR-014` vanilla technical-farm parity |
| Lowering heap-pressure threshold (e.g., 40%) instead of immediate outer-ring compaction | Still allows thousands of outer-ring view-distance chunks to inflate Old Gen and slow GC marking before backpressure kicks in |

## Consequences

- **Positive:**
  - Lower active JVM heap footprint and reduced per-object header overhead (`-XX:+UseCompactObjectHeaders`) across chunks, entities, and registries.
  - Eliminates permanent per-mob Old-Gen pathfinding retention, per-tick collision/push `ArrayList` churn, and empty per-mob collection overhead.
  - Keeps outer-ring `FULL`-only chunks (both freshly generated and `.mca`-loaded) off-heap in Mode A slabs across all heap sizes without border reads thrashing them back onto heap.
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
