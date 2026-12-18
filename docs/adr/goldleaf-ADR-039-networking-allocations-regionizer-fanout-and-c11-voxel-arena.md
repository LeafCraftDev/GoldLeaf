# goldleaf-ADR-039: Networking & Hot-Loop Allocation Overhaul, Level 34–44 Regionizer Stub Deferral, Phase-Split Read-Only Fan-Out, and Persistent C11 Voxel Arena

- **Status:** Accepted (Implemented — Allocation Overhaul, Stub Deferral & Read-Only Fan-Out Default-On; C11 Voxel Arena Opt-In)
- **Date:** 2026-12-09
- **Deciders:** LeafCraft Engineering (`GoldLeaf`)
- **Related ADRs:** `goldleaf-ADR-001`, `goldleaf-ADR-003`, `goldleaf-ADR-008`, `goldleaf-ADR-009`, `goldleaf-ADR-013`, `goldleaf-ADR-014`, `goldleaf-ADR-028`, `goldleaf-ADR-035`, `goldleaf-ADR-037`, `goldleaf-ADR-038`

---

## 1. Context & Measured Evidence

Live 50-player `bamboo` JFR allocation and CPU profiling (`gl-c11-spawner.jfr`, 22,050 loaded chunks, ~9,850 entities, `102.75 ms` single-region P50, `21.1 GiB / 35s` tick-thread allocations) alongside source inspection of `GoldLeaf` (`Folia 26.3+`, JDK 25, C11 FFM) identified four orthogonal, evidence-backed bottlenecks spanning `pvp30`, `walk50`, multi-player survival, and single-region `night50`:

1. **Networking & Hot-Loop Allocation Firehose (`~75%+` of tick-thread allocations + `~15%` leaf CPU):**
   - `net.minecraft.network.Connection` forces every outbound packet through `pendingActions` as `new PacketSendAction(...)`, allocating an unused `AtomicBoolean` in `WrappedConsumer`, a capturing `Consumer<Connection>` lambda, a queue node, and a second capturing `Runnable` lambda on Netty submission — consuming **`68.9%` (`14.55 GiB / 35s`)** of all tick-thread allocations.
   - `BlockGetter#forEachBlockIntersectedBetween` allocates a fresh `LongOpenHashSet`, `Vec3`/`AABB`/`Optional` wrappers, and up to three `betweenCornersInDirection` iterators per entity movement step (`~1.0+ GiB / 35s`).
   - `EntityFluidInteraction#update` invokes `removeIf` / `values().forEach` and allocates a deflated `AABB` plus repeated `level.getChunk(..., FULL)` probes on every entity every tick, even on dry mobs.
   - `CollisionUtil#getCollisionsForBlocksOrWorldBorder` allocates `new LazyEntityCollisionContext(entity)` + `MutableBlockPos` and hashes `chunkSource.getChunk(...)` on every call.
2. **Folia `Level 34..44` Regionizer False-Merge Trap:**
   - `ThreadedTicketLevelPropagator` propagates level `33` (`FULL`) outward 11 chunks to `MAX_LEVEL = 44`, creating `1,408` empty `INACCESSIBLE` stub `NewChunkHolder`s per player (`radius 10 -> 21` chunks = `336` blocks) and registering all of them in `ThreadedRegionizer`. Adjacent players separated by `671` blocks (`41.94` chunks) therefore overlap stub footprints (`42` chunks) and merge into a single region despite `351` blocks of unloaded space between them.
3. **Idle Cores During Single-Region Overload:**
   - When players congregate inside one region on a multi-core host, `N - 1` tick threads sit idle while the single region saturates on read-heavy `NaturalSpawner` filtering and off-heap `EntityComputeSlab` evaluation. Parallelizing mutating `Entity#aiStep` / `GoalSelector` breaks Bukkit/Folia synchronous event contracts (`F-001`), whereas phase-split **read-only, zero-event** fan-out preserves 100% plugin and vanilla parity.
4. **C11 Allocation Control Where Amortization Beats FFM Boundary Cost:**
   - Per-entity FFM calls for tiny scalar checks lose to marshaling overhead, whereas **persistent, `sectionEpoch`-synced `2 KiB` off-heap voxel tiles** amortize across whole `WalkNodeEvaluator` A* path searches (`1` FFM call per `findPath`, zero `Node`/`Map` heap churn) and a batched `K5` air/fluid/collision pre-pass fused into the existing once-per-tick `EntityComputeSlab` dispatch (`0` extra FFM calls).

---

## 2. Decision

We adopt a four-pillar architecture preserving strict Layer 1 Thin-SPI separation (`goldleaf-ADR-001`, `GL-PATCH-001`), vanilla technical parity (`goldleaf-ADR-008`, `ADR-013`, `ADR-014`), and deterministic resource teardown (`S-002`, `S-004`, `S-005`):

### Pillar 1 — Networking, Fluid, Block-Step & 4×4 Chunk-Cache Overhaul (Always-On Layer 1)
- **`Connection` (`PacketSendAction` & FIFO-safe fast-path):** Remove the dead `AtomicBoolean` from `WrappedConsumer`, implement `Runnable` directly on `PacketSendAction` (zero capturing lambdas), and take an uncontended direct-send fast-path only **after** acquiring `flushingQueue.compareAndSet(false, true)` and verifying `pendingActions.isEmpty()`, re-checking `canWritePackets()` immediately after releasing `flushingQueue` to guarantee strict FIFO packet ordering under concurrent senders.
- **`TickThreadScratchPool` extensions:** Add re-entrancy-guarded `BlockStepScratch` (`LongOpenHashSet` + `MutableBlockPos`), reusable `LazyEntityCollisionContext` + `MutableBlockPos`, and a 16-slot direct-mapped 4×4 `LevelChunk` cache (`world == cachedWorld && chunk.isLoaded()`, wiped unconditionally in `onTickEnd()`).
- **Zero-allocation movement & fluid paths:** Scalar-inline `BlockGetter#forEachBlockIntersectedBetween` (with an exact same-block-box fast-path when integer bounds match and `tX > 1 && tY > 1 && tZ > 1`), add a `dirty` skip flag and primitive bounds/cached chunk reads to `EntityFluidInteraction#update`, and route `CollisionUtil#getCollisionsForBlocksOrWorldBorder` (`!loadChunks`) through the 4×4 cache and reusable collision context.
- **Zero-allocation `ActivationRange` & lock-free `GhostChunkInvalidationRegistry` fast-path (2026-12-13 Amendment):** Extend Pillar 1's hot-loop allocation overhaul to `ActivationRange#activateEntities` (paired with `goldleaf-ADR-037` Pillar 2, eliminating `~71%` of `400p` JVM allocations and `~5 ms/tick` of overlapping player scans via `RegionizedWorldData` primitive bounds + dual-mode direct/spatial scan) and replace `ConcurrentHashMap#isEmpty()` (`sumCount()`) checks on `GhostChunkInvalidationRegistry#hasAnyInvalidated` / `onChunkMutated` with atomic entry-count volatile reads (`goldleaf-ADR-038`, `S-005`).

### Pillar 2 — `Level 34..44` Regionizer Stub Deferral (Default-On)
- Controlled by `threading.defer-unloaded-regionizer-stubs` (default `true`), bridged to Layer 1 via `PaperThreadingSpi`.
- When enabled, `ChunkHolderManager#createChunkHolder` defers `onChunkHolderCreate` (`regioniser.addChunk`) for empty `INACCESSIBLE` level `34..44` stubs. `NewChunkHolder#paper$ensureInRegioniser()` registers the holder atomically under ticket/scheduling locks as soon as `ticketLevel <= 33` (`FULL_LOADED_TICKET_LEVEL`) or generation/entity/POI state attaches.
- `ChunkHolderManager#removeChunkHolder` guards `autoSaveQueue.remove` and `onChunkHolderDelete` on `holder.paper$isInRegioniser()`.
- Unowned (`regioniser.getRegionAtUnsynchronised == null`) pure-stub unload sections in `ChunkUnloadQueue` are drained single-threaded from the Global Region tick (`ChunkHolderManager#processUnownedStubUnloads()`) under `ticketLockArea` + `schedulingLockArea`, preventing stub leaks (`S-002`).

### Pillar 3 — Phase-Split Read-Only Dynamic Intra-Region Parallelism (Default-On)
- Controlled by `threading.intra-region-read-fanout-{enabled,enter-mspt,exit-mspt,max-workers}` (default `enabled: true`, `enter-mspt: 35.0`, `exit-mspt: 25.0`, `max-workers: 0` [auto-scale to idle tick threads up to `16`], fail-closed bounds validation).
- `TickRegionScheduler` tracks live `activeTickingRegions` and exposes `getAvailableIdleTickThreads(int maxWorkers)` and current region 5s rolling MSPT; Layer 1 invokes Layer 2 via `RegionReadFanOutSpi`.
- `RegionReadOnlyFanOut` manages bounded daemon workers (`GoldLeaf-ReadFanOut-N`, shut down cleanly in `GoldLeafBootstrap`, `S-002`), engages with MSPT hysteresis only when `idleTickThreads >= 1`, and fails closed to serial execution on any worker exception (`S-004`):
  - **Read-only `NaturalSpawner` candidate fan-out:** Owning `TickThread` snapshots chunks and pre-draws deterministic per-chunk probe coordinates/seeds; workers evaluate read-only block/fluid/distance/biome/structure eligibility into disjoint candidate arrays; owning `TickThread` instantiates mobs and dispatches `PreCreatureSpawnEvent`/`CreatureSpawnEvent` serially in exact chunk order.
  - **Parallel `EntityComputeSlab` off-heap slices:** Splits `0..n_entities` across `1 + idleWorkers` slices executing `gl_entity_slab_eval_k1k2k3_range` over read-only `EntityIn32[]` into disjoint `out_ent[start..end)` slots.

### Pillar 4 — Persistent Off-Heap C11 Voxel Arena (`WalkNodeEvaluator` Whole-A* + Batched `K5`, Opt-In)
- Controlled by `entities.voxel-arena-enabled` (default `false`) and `entities.voxel-arena-max-mib` (default `64`, `[8, 512]`).
- `SectionVoxelTileArena` manages lazy, `sectionEpoch`-synced `2,048`-byte (`4` bits/voxel: `SOLID_FULL`, `FLUID`, `HAZARD_SPECIAL`, `NON_EMPTY_COL`) off-heap tiles via `NativeOffHeapAllocator` (`GlobalSession`), enforcing LRU cap eviction and deterministic `freeNow()` on chunk unload (`SectionLifecycleSpi`) and server shutdown (`S-002`).
- Native C11 `gl_voxel_astar_walk` runs whole terrestrial A* in `_Thread_local` arenas for vanilla `WalkNodeEvaluator` mobs with zero custom malus overrides, returning `GL_ASTAR_FALLBACK_SPECIAL` immediately on any `0x4` special/hazard voxel or missing tile so `PathFinder` falls back seamlessly to Java.
- Native C11 `gl_entity_slab_eval_k5_prepass` runs fused inside `gl_entity_slab_eval_k1k2k3_range` (zero extra FFM calls), setting fail-closed `GL_K5_FLUID_FREE`, `GL_K5_COLLISION_FREE`, and `GL_K5_SPECIAL_FREE` flags consumed by `EntityFluidInteraction` and `Entity#collide`.

---

## 3. Configuration Bounds (Fail-Closed)

| Key (`config/goldleaf.yml`) | Type | Default | Valid Range |
|---|---|---:|---|
| `threading.defer-unloaded-regionizer-stubs` | `boolean` | `true` | `true` / `false` |
| `threading.intra-region-read-fanout-enabled` | `boolean` | `true` | `true` / `false` |
| `threading.intra-region-read-fanout-enter-mspt` | `double` | `35.0` | `[5.0, 200.0]` |
| `threading.intra-region-read-fanout-exit-mspt` | `double` | `25.0` | `[1.0, enter-mspt]` |
| `threading.intra-region-read-fanout-max-workers` | `int` | `0` (`auto`, up to `16`) | `[0, 32]` |
| `entities.voxel-arena-enabled` | `boolean` | `false` | `true` / `false` |
| `entities.voxel-arena-max-mib` | `int` | `64` | `[8, 512]` |

---

## 4. Parity, Safety & Non-Goals

- **Parity (`ADR-008`, `ADR-013`, `ADR-014`):** Zero behavioral divergence in packet FIFO ordering, fluid impulses/camera immersion, block-step visitor sequences, mob spawn RNG/events, door/fence/hazard pathfinding, or `isTickThreadFor(..., 4)` collision guarantees.
- **Safety (`F-001..F-003`, `S-002`, `S-004`, `S-005`):** Zero cross-thread JVM world/entity mutation by fan-out workers; zero leaked off-heap `NativeBlock`s, worker threads, or stub `NewChunkHolder`s; zero blocking I/O on tick/fan-out threads.
- **Non-Goals:** Does not replace `SharedBroadcastPacketEncoder` (`ADR-009`), does not alter `paper-global.yml`'s default `grid-exponent: 4`, does not parallelize mutating `Entity#aiStep` / `GoalSelector` across threads, and does not mirror custom `VoxelShape` geometry into C11.


---

## References

- Related ADRs: [`goldleaf-ADR-003`](goldleaf-ADR-003-gradient-modeled-region-threading-and-small-machine-overhead-elimination.md), [`goldleaf-ADR-009`](goldleaf-ADR-009-entity-tracker-scaling-off-tick-packet-encoding-and-lca-anti-xray-spi.md), [`goldleaf-ADR-028`](goldleaf-ADR-028-native-c11-simd-accelerator-boundary-via-jdk25-ffm.md), [`goldleaf-ADR-041`](goldleaf-ADR-041-contextual-parallelism-spawner-empty-halo-and-c11-mob-engine.md)
- External Platform Specifications & Libraries:
  - OpenJDK [JEP 454: Foreign Function & Memory API](https://openjdk.org/jeps/454).
  - [`netty/netty`](https://github.com/netty/netty) (Apache-2.0; packet transport and event loops).
  - [`PaperMC/Folia`](https://github.com/PaperMC/Folia) (`ThreadedRegionizer`).
