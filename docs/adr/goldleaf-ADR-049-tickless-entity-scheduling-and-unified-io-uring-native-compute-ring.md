# goldleaf-ADR-049 — Tickless Entity Scheduling (`NO_HZ` + Timer Wheel + Section-Epoch Waitqueues) and Unified `io_uring`-Style Native Compute Ring

**Status:** Accepted (Implemented — Milestones 1 & 2, `TICKLESS-01..07`)
**Date:** 2026-12-12
**Governing Context:** `GoldLeaf` (`:GoldLeaf:folia-server`, JDK 25), `goldleaf-ADR-008`, `goldleaf-ADR-009`, `goldleaf-ADR-013`, `goldleaf-ADR-027`, `goldleaf-ADR-028`, `goldleaf-ADR-035`, `goldleaf-ADR-038`, `goldleaf-ADR-039`, `goldleaf-ADR-041`, `goldleaf-ADR-045`, `goldleaf-ADR-046`, `ADR-115`, `S-001`, `S-002`, `S-004`, `S-005`, `F-001`.

---

## Context

Two tightly coupled scaling ceilings emerge across GoldLeaf's entity simulation and native/GPU offload subsystems:

1. **Per-Tick Polling Sprawl Across the Entity Class Hierarchy (`24` GoldLeaf patches, `+1,043 / -264` lines):**
   - Across `Mob.java` (`8` patches: `0027`, `0036`, `0038`, `0041`, `0042`, `0044`, `0045`, `0046`; `+410/-109`), `Entity.java` (`7` patches: `0027`, `0029`, `0032`, `0033`, `0041`, `0044`, `0046`; `+291/-69`), `LivingEntity.java` (`6` patches: `0027`, `0029`, `0032`, `0033`, `0041`, `0046`; `+199/-63`), and `Brain.java` (`3` patches: `0027`, `0038`, `0046`; `+143/-23`), GoldLeaf weaves **six separate per-tick polling fast paths** into Mojang's entity loop:
     - `ConfinedMobEpochFolder` (`0041`),
     - `StationaryFloorCollisionGuard` (`0041`),
     - `CpuBrainGate` (`0038`),
     - `GoalSelectorBitmaskGate` (`0038`),
     - `EntityComputeSlab` (`K1`–`K5`, `0027`, `0036`), and
     - `ParallelMobEngineCoordinator` (`0045`).
   - Even when a farm contains `2,000` confined villagers or stationary passive mobs doing zero work, `RegionizedWorldData#entityTickList` still wakes **every single entity every `50 ms` (`O(N_loaded_mobs)`)** just to branch through `if (folded)` / `if (stationary)` / `if (cpuBrainGate)` guards and pollute L1/L2 CPU caches.
   - Operating systems solved the identical `1000 Hz` idle-wakeup bottleneck with **tickless kernels (`CONFIG_NO_HZ`)**, **Hashed Hierarchical Timer Wheels** (Varghese & Lauck, *SOSP '87*), and **event waitqueues**: a sleeping process leaves the scheduler runqueue entirely (`O(active)` cost) until either its exact timer fires or a hardware/kernel interrupt wakes it with zero latency.
2. **Fragmented Off-Heap FFM / GPU Marshaling Layers (`4+` Separate Native Compute Coordinators):**
   - GoldLeaf currently maintains four independent off-heap marshaling rings and dispatch loops:
     - `EntityComputeSlab` / `EntitySlabTickCoordinator` (`goldleaf-ADR-035`, `K1`–`K4`),
     - `SectionVoxelTileArena` / `ParallelPathfindingCoordinator` (`goldleaf-ADR-039`, C11 A*),
     - `ParallelMobEngineCoordinator` (`goldleaf-ADR-041`, C11 mob & kinematic step), and
     - `RegionEntityTrackerSlab` / `GpuTrackerBroadPhaseCoordinator` (`goldleaf-ADR-027`/`029`/`039`),
     plus `DeferredChunkSectionCodec` / `GpuChunkWirePipeline` (`goldleaf-ADR-045`).
   - Each subsystem duplicates off-heap descriptor packing, FFM downcall setup, `ActiveSlab` / `OffHeapDirtyOverlay` pinning, and CPU-vs-GPU fallback routing. Linux's **`io_uring`** (Jens Axboe, 2019) replaced fragmented per-subsystem syscall/DMA wrappers with **one persistent shared-memory Submission Queue / Completion Queue (SQ/CQ) ring**: callers enqueue typed fixed-size SQEs and ring **one doorbell** per phase.

---

## Decision

GoldLeaf shall refactor entity dormancy and native/GPU compute dispatch around two OS primitives enforcing seven normative invariants (`TICKLESS-01..07`): (1) **tickless `NO_HZ` entity scheduling** backed by a per-region **Hashed Hierarchical Timer Wheel** and **Section-Epoch Waitqueue**, and (2) a **unified `io_uring`-style off-heap SQ/CQ native compute ring** (`NativeComputeRing`) shared across CPU SIMD (`libgoldleaf_native`), OpenCL, Vulkan, and NPU (`K4`) backends.

### 1. Normative Specifications & Invariants (`TICKLESS-01..07`)

1. **`TICKLESS-01` (True $O(\text{active})$ Dormant Entity Dequeue — `NO_HZ` Runqueue):**
   - Each `RegionizedWorldData` (registered as a `RegionLocal<TicklessEntityScheduler>` slot per `goldleaf-ADR-046`) shall separate entities into:
     - the **active runqueue** (`entityTickList`, ticked every `50 ms`), and
     - **dormant sleeping entities** (dequeued **only** from `entityTickList`, paying `0` CPU cycles per tick while asleep, while remaining registered in `EntityLookup` / chunk entity slices so spatial queries, raycasts, selectors, `Entity#push` collisions, and minecart/boat pickups continue to observe them identically to vanilla).
   - An entity shall enter `DORMANT` strictly when it satisfies **exact lossless vanilla quiescence criteria** (generalizing `ConfinedMobEpochFolder` and `StationaryFloorCollisionGuard`, `goldleaf-ADR-008`, `goldleaf-ADR-038`):
     - resting stably on solid non-fluid ground with zero velocity and zero active knockback/gravity delta,
     - no active combat target, no active `Navigation` path, no pending `Brain`/`Goal` activation within the next tick, no active status effects ticking every tick (poison/wither/fire/freezing), no active vehicle/passenger motion, and
     - all vanilla-parity exclusions respected (e.g., never putting players, projectiles, falling blocks, TNT, redstone-coupled minecarts, or active farm-mechanics mobs with `P1..P4` interactions to sleep).
2. **`TICKLESS-02` (Per-Region Hashed Hierarchical Timer Wheel & Lossless Timer/TTL Catch-Up):**
   - Every dormant entity with a future scheduled vanilla event (despawn check, ambient sound/wander roll, villager restock/gossip cooldown, breeding/aging completion, sheep wool eat roll, `Brain` memory TTL expiration such as iron-farm `GOLEM_DETECTED_RECENTLY`) shall be inserted into a per-region **primitive Hashed Timer Wheel** (Varghese & Lauck *SOSP '87*, e.g. `256`-slot L0 wheel for `1..255` ticks + `64`-slot L1 wheel for `256..16,383` ticks, zero per-tick object allocation via intrusive entity wheel-link indices).
   - **Sleep Cap, Schedule Boundaries, Geometric Despawn Sampling & Exact Sub-Timer Catch-Up:** Because `tickCount += sleptTicks` alone does not advance internal mob counters or `Brain` memory TTLs, `TicklessEntityScheduler` shall cap each entity's scheduled sleep deadline at `min(activeBrainMemoryTtl, ticksUntilNextScheduleBoundary(dayTime), breedingOrAgeDeadline, restockOrGossipDeadline, nextDespawnRollTick)` (covering villager/bee/fox `dayTime` schedule transitions at `2000`, `9000`, `11000`, `12000`; excluding entities carrying actively decaying `Brain` memories that trigger side effects before expiry). For `32..128`-block despawn-eligible hostile mobs (`noActionTime > 600`), the scheduler shall either keep them awake or **pre-sample a geometric random variable `Geom(1/800)` upon sleep entry** and schedule the exact despawn roll tick on the timer wheel (preserving vanilla's exact hazard-rate distribution in `O(1)` time without coalescing `K` ticks into a single `1/800` roll). Upon wakeup, it applies exact delta catch-up to `tickCount`, `LivingEntity#noActionTime`, `Mob#ambientSoundTime`, `AgeableMob#age` / `Animal#inLove`, and `Brain` memory TTLs before executing the vanilla tick (`goldleaf-ADR-008`, `goldleaf-ADR-019`).
   - Advancing the timer wheel takes **$O(1)$ amortized time per tick** and wakes only entities whose exact target tick arrived.
3. **`TICKLESS-03` (Zero-Latency Section-Epoch & Event Interrupt Waitqueues — Same-Tick Wake-Drain):**
   - Every dormant entity shall register its watched `(chunkKey, sectionY)` coordinates (its bounding box + `1`-block support/surroundings) in a per-region **Section-Epoch Waitqueue** (`Long2ObjectOpenHashMap<IntArrayList>` of entity slot IDs, cleared on `RegionLocal#onReset` / partitioned on `onSplit`).
   - **Same-Tick (`0`-Tick) Wakeup Semantics Over `EntityTickList`:** Because `EntityTickList` iterates `IteratorSafeOrderedReferenceSet` (which deliberately skips elements added *during* an active iteration), merely calling `entityTickList.add(mob)` during the entity-tick loop would defer execution to the *next* tick (`1`-tick latency). To guarantee true **0-tick latency**, mid-tick wakeups shall enqueue into a bounded per-region `sameTickWakeQueue` drained immediately after the main `entityTickList` pass, guarded by a per-entity `lastTickedTick` stamp so an entity that already ticked earlier in the same tick is never double-ticked (`S-001`).
   - Any of the following **interrupt events** shall wake affected entities with **0-tick latency** (preserving exact vanilla reaction timing):
     - **Block / fluid / piston / redstone & remote light edits:** `sectionEpoch++` on a watched section — and Starlight light-level updates propagating into a dormant mob's block position from adjacent chunks or sky-column roof edits above it — immediately drain that section's waitqueue bucket into the active runqueue (and `sameTickWakeQueue` if mid-entity-tick).
     - **Player proximity bucket entry *and* departure:** a player entering the mob's activation/look-at/tempt radius, **or departing beyond the `128`-block instant-despawn radius** (`NearbyPlayers` bucket change), wakes the affected waitqueue so hostile despawn fires on the exact vanilla tick.
     - **Non-player mob-to-mob AI targeting (iron farms & predators):** a hostile mob entering line-of-sight of a dormant villager (zombie panic / golem spawn), an iron golem spotting a dormant hostile mob, or a wolf spotting a dormant sheep shall wake the target (or exclude villagers/predator-prey mobs within active hostile-detection rules from sleeping), preserving exact vanilla iron-farm and mob-interaction mechanics.
     - **Daylight, weather & clock-time transitions (sun-sensitive & scheduled mobs):** undead/sun-sensitive dormant mobs (zombies, skeletons, phantoms) register in a lightweight per-region sun-sensitive waitqueue woken immediately when `dayTime` (`Level#getOverworldClockTime`) crosses sunrise or rain/thunder clears; `ServerClockManager#setTotalTicks` jumps (`/time set` or players sleeping through night) shall immediately fire both the sunrise waitqueue and `dayTime`-capped schedule waitqueues.
     - **Direct entity interaction & active collisions:** damage, knockback, active-entity collision (`Entity#push`, minecart/boat pickup via retained `EntityLookup` residency), player right-click interaction, leash, potion splash, explosion impulse, or plugin Bukkit API mutation (`setVelocity`, `teleport`, `setTarget`, `setHealth`).
     - **Chunk & region lifecycle unlinking (`F-001`, `S-002`):** chunk unload, `31 -> 32` entity-ticking demotion, entity removal, and Folia region splits shall deterministically unlink dormant entities from both the timer wheel and all `SectionEpochWaitQueue` buckets so no stale entity handles remain scheduled.
   - **Vanilla `P1..P4` Farm Parity Invariant (`goldleaf-ADR-008`, `S-001`):** Any iron farm, villager trading hall, mob-spawner drop chute, piston crusher, water elevator, or entity-cramming contraption shall produce bit-identical or statistically indistinguishable vanilla behavior because water flow, block movement, entity cramming, daylight burning, and villager panic/gossip immediately trigger wake interrupts.
4. **`TICKLESS-04` (Consolidating Entity Class Patch Sprawl Into One Lifecycle Hook):**
   - Once `TicklessEntityScheduler` owns sleep/wake transitions at the region scheduler boundary, redundant inline guard blocks inside `Mob.java`, `Entity.java`, `LivingEntity.java`, and `Brain.java` (`0036`, `0038`, `0041`) shall collapse into a single thin Layer 1 sleep-eligibility & interrupt hook (`EntitySleepSpi`), cutting entity-class patch churn by `> 60%`.
5. **`TICKLESS-05` (Unified `io_uring`-Style Off-Heap SQ/CQ Native Compute Ring (`NativeComputeRing`)):**
   - GoldLeaf shall replace the four separate native/GPU descriptor-marshaling loops (`EntityComputeSlab`, `SectionVoxelTileArena`, `ParallelMobEngineCoordinator`, `RegionEntityTrackerSlab`) with **one per-region / per-worker persistent off-heap `NativeComputeRing`** allocated via `NativeOffHeapAllocator` (`goldleaf-ADR-045`):
     - **Submission Queue (SQ):** Power-of-two ring of fixed **`64`-byte cache-line-aligned `GlComputeSqe` structs** (`uint16_t opcode`, `uint16_t flags`, `uint32_t item_count`, `uint64_t user_data`, `uint64_t input_ptr`, `uint64_t output_ptr`, `uint64_t aux_ptr`, `uint64_t desc_table_ptr`, `uint64_t param0`, `uint64_t param1`).
     - **Completion Queue (CQ):** Power-of-two ring of fixed **`16`-byte `GlComputeCqe` structs** (`uint64_t user_data`, `int32_t status`, `uint32_t result_count`).
     - **Standardized Opcodes:**
       - `GL_OP_MOB_STEP` (`0x01`) — `ParallelMobEngine` AI/look/goal step (`ADR-041`),
       - `GL_OP_KINEMATIC_STEP` (`0x02`) — `K1/K2/K3a` kinematic & fluid/collision sweep (`ADR-035`/`041`),
       - `GL_OP_VOXEL_ASTAR` (`0x03`) — `SectionVoxelTileArena` A* pathfinding (`ADR-039`),
       - `GL_OP_TRACKER_DELTA` (`0x04`) — `C11`/GPU entity tracker broad-phase delta (`ADR-027`/`039`),
       - `GL_OP_K4_INT8_INFER` (`0x05`) — quantized `INT8` neural/MLP planner (`ADR-035`).
       *(Off-tick chunk wire encoding from `goldleaf-ADR-045` runs on dedicated network encoder workers, not region tick threads, and shall remain decoupled from per-region `NativeComputeRing` dispatch.)*
   - Java writes all SQEs for a tick phase directly into the off-heap SQ ring and rings **one non-`critical(true)` FFM doorbell** (`gl_compute_ring_submit(ring_ptr, sq_tail)`), avoiding per-kernel FFM crossing overhead and GC safepoint stalls (`goldleaf-ADR-028`).
6. **`TICKLESS-06` (Single `QsbrReclaimer` Epoch Lifecycle & Pluggable Backend Routing):**
   - Every `NativeComputeRing` submission executes under the **exact `QsbrReclaimer` epoch protocol** specified in `goldleaf-ADR-045` (`enterOnline()` / `exitToQuiescent()` for synchronous CPU SIMD `RegionReadOnlyFanOut` execution; single `pinAsyncLease()` per submitted ring wave for asynchronous GPU OpenCL/Vulkan/NPU dispatch), guaranteeing zero UAF across all `GlLiveSectionDesc` pointers (`S-002`).
   - `GoldLeafWorkloadArbiter` (`goldleaf-ADR-027`) routes each SQE batch transparently to `CPU_SIMD` (`AVX-512` / `AVX2` / `NEON` / scalar), `OPENCL`, `VULKAN`, or `NPU_INT8` using the exact same `GlComputeSqe` descriptor layout—and fails closed per-CQE (`GL_ERR_*` -> deterministic Java fallback + `WARNING` telemetry, `S-004`).
7. **`TICKLESS-07` (Deterministic Off-Heap Cleanup & ABI Version Sequencing (`S-002`, `S-004`)):**
   - Per-region `NativeComputeRing` buffers shall be owned by a `RegionLocal<NativeComputeRing>` slot (`goldleaf-ADR-046`) and freed deterministically in `onDestroy()` + `RegionShellPool` teardown (`S-002`).
   - `GlComputeSqe` / `GlComputeCqe` layout shall be verified at compile/startup via `_Static_assert(sizeof(GlComputeSqe) == 64)` / `_Static_assert(sizeof(GlComputeCqe) == 16)` and `GOLDLEAF_NATIVE_ABI_VERSION` handshake (`S-004`). Because `goldleaf_native.h` is currently `1u` and `goldleaf-ADR-045` (`ZCR-08`) already reserves `1u -> 2u` for 8-byte `OffHeapDirtyOverlay` / `GlLiveSectionDesc`, introducing `NativeComputeRing` after `ADR-045` shall bump `GOLDLEAF_NATIVE_ABI_VERSION` **`2u -> 3u`** (or co-land atomically under `2u` only if both ship in the same ABI cutover) so stale native binaries always fail closed.

---

### 2. System Architecture

```text
1. Tickless Entity Scheduling (NO_HZ — O(active) Instead of O(loaded))
-----------------------------------------------------------------------
RegionizedWorldData (RegionLocal<TicklessEntityScheduler>)
  +-- Active entityTickList  ---> Tick ONLY active mobs every 50 ms
  +-- Dormant Entities (0 cycles/tick while asleep):
        +-- Hashed Timer Wheel (L0: 256 ticks, L1: 64x256 ticks)
        |     -> Wakes on exact despawn / wander / aging / restock tick
        +-- Section-Epoch Waitqueue (sectionKey -> dormant entity IDs)
              <- Interrupt: sectionEpoch++ (block/fluid/redstone edit)
              <- Interrupt: player proximity bucket entry
              <- Interrupt: damage / knockback / push / interact / API write
              ==> 0-tick wakeup back onto Active entityTickList

2. Unified io_uring-Style Native Compute Ring (1 ABI, 1 Doorbell / Phase)
-----------------------------------------------------------------------
Java Tick Phase (ON_PRE_ENTITY_TICK / ON_POST_ENTITY_TICK / ON_POST_BROADCAST)
   |  Write 64B GlComputeSqe entries into off-heap SQ ring:
   |  [GL_OP_MOB_STEP] [GL_OP_KINEMATIC_STEP] [GL_OP_VOXEL_ASTAR] [GL_OP_TRACKER_DELTA]
   v  Ring 1 FFM doorbell: gl_compute_ring_submit(ring, sq_tail) under QsbrReclaimer
+-------------------------------------------------------------------+
|  NativeComputeRing Dispatcher (libgoldleaf_native + Arbiter)      |
|   +-- CPU SIMD (AVX-512 / AVX2 / NEON) via RegionReadOnlyFanOut   |
|   +-- OpenCL / Vulkan GPU (async wave + EpochPinCounter)          |
|   +-- NPU INT8 (K4PathPlanner, ADR-035)                           |
+-------------------------------------------------------------------+
   |  Write 16B GlComputeCqe results into off-heap CQ ring
   v
Java Serial Commit (Exact vanilla entity/world order, F-001)
```

---

### 3. Affected Classes & Module Scope

All modifications remain strictly inside `:GoldLeaf:folia-server`:

- **Native C11 (`GoldLeaf/folia-server/native/`):** `goldleaf_native.h` (`GlComputeSqe`, `GlComputeCqe`, `GlComputeRing`, `gl_compute_ring_submit`), `goldleaf_compute_ring.c`, `goldleaf_native_test.c` (`ASan`/`UBSan`/`LSan`).
- **Layer 1 SPI (`io.papermc.paper.spi`):** New `EntitySleepSpi` (consolidating inline dormancy guards from `Mob.java`, `Entity.java`, `LivingEntity.java`, `Brain.java`).
- **Layer 2 (`dev.leafcraft.goldleaf.compute`, `nativeaccel`):** New `TicklessEntityScheduler`, `HashedEntityTimerWheel`, `SectionEpochWaitQueue`, `NativeComputeRing`; migrate `EntitySlabTickCoordinator`, `ParallelMobEngineCoordinator`, `ParallelPathfindingCoordinator`, `SectionVoxelTileArena`, and `GpuTrackerBroadPhaseCoordinator` onto `NativeComputeRing` SQEs; integrate `ConfinedMobEpochFolder` and `StationaryFloorCollisionGuard` as dormancy predicates of `TicklessEntityScheduler`.

---

### 4. Staged Delivery & Mandatory Verification Gates

1. **Milestone 1 — `HashedEntityTimerWheel`, `SectionEpochWaitQueue` & `TicklessEntityScheduler` (`TICKLESS-01..04`):**
   - Implement the zero-allocation timer wheel, section-epoch waitqueue, and `EntitySleepSpi`; migrate confined villagers and stationary passive mobs off `entityTickList` onto `TicklessEntityScheduler`.
   - **Gate 1A:** `TicklessEntitySchedulerParityTest` verifying: (i) true `0`-tick same-tick wakeup (including mid-entity-tick `sameTickWakeQueue` drain with `lastTickedTick` double-tick guard) on block break beneath mob, water placement, piston push, player approach and `> 128`-block departure despawn, sunrise/rain-clear undead burning, active-entity push/minecart pickup, damage, and Bukkit `setVelocity`/`teleport` (`S-001`), (ii) exact `tickCount` / `noActionTime` / `Brain` TTL / `age` catch-up and vanilla `P1..P4` farm parity (iron farm, trading hall, drop chute, entity cramming, `goldleaf-ADR-008`), (iii) `RegionLocal` `split`/`merge`/`reset` waitqueue correctness (`goldleaf-ADR-046`), and (iv) `> 5x` tick-time reduction on a `2,000`-confined-mob benchmark.
2. **Milestone 2 — Unified `NativeComputeRing` (`TICKLESS-05..07`, Deferred / Conditional on Profiler Evidence After `ADR-045` `QsbrReclaimer`):**
   - Milestone 1 (`TicklessEntityScheduler`) ships completely independently of `NativeComputeRing`. Only pursue Milestone 2 if profiling demonstrates measurable per-tick FFM/GPU dispatch overhead (`> 0.5 ms/tick`) justifying the additional C11 ring dispatcher and `2u -> 3u` ABI cutover.
   - When justified, implement the `64 B` SQE / `16 B` CQE off-heap ring in C11 + Java (`NativeOffHeapAllocator` + `QsbrReclaimer`) and migrate `ParallelMobEngineCoordinator`, `SectionVoxelTileArena`, `EntitySlabTickCoordinator`, and `RegionEntityTrackerSlab` to emit SQEs into `NativeComputeRing`.
   - **Gate 2A:** Native `ASan`/`UBSan`/`LSan` ring stress tests + `NativeComputeRingParityTest` asserting bit-exact parity against existing coordinators, fail-closed `GL_ERR_*` Java fallback (`S-004`), `0` leaked off-heap bytes across region destroy/pool cycles (`S-002`), and reduced FFM boundary overhead per tick.

---

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Keep Polling Every Entity Every Tick With Inline Guards (`ConfinedMobEpochFolder`, `CpuBrainGate`)** | Still scales as $O(N_{\text{loaded}})$ per tick, incurs virtual dispatch and cache misses across thousands of idle farm mobs every `50 ms`, and forces `24` stacked patches across `Mob`/`Entity`/`LivingEntity`/`Brain`. |
| **Java `PriorityQueue<WakeupEvent>` / `ScheduledExecutorService` for Entity Sleep** | Heap-allocates nodes (`O(log N)` heap sift per entity) and creates GC pressure on large mob farms. A fixed-array intrusive Hashed Hierarchical Timer Wheel is strictly `O(1)` amortized with zero per-tick allocation. |
| **Maintain Separate FFM/GPU Marshaling Coordinators Per Kernel** | Duplicates descriptor packing, pinning, QSBR epoch management, and CPU/GPU arbiter logic across four subsystems, increasing maintenance cost and ABI surface whenever `GlLiveSectionDesc` evolves (`ADR-045`). |

---

## Consequences

- **Positive:**
  - Shifts large-farm and high-entity-count servers from $O(N_{\text{loaded}})$ per-tick polling to true **$O(N_{\text{active}})$** tickless scheduling while keeping 0-tick vanilla wakeup fidelity.
  - Shrinks stacked patches across `Mob.java`, `Entity.java`, `LivingEntity.java`, and `Brain.java` by consolidating six inline guards behind `EntitySleepSpi`.
  - Unifies CPU SIMD, OpenCL, Vulkan, and NPU (`K4`) offload behind one `io_uring`-style SQ/CQ ABI and one `QsbrReclaimer` epoch lifecycle (`ADR-045`).
- **Negative / Trade-offs:**
  - Requires auditing every entity-wake interrupt source (especially plugin-driven direct NMS mutations and custom block physics) so a sleeping mob can never miss a vanilla wakeup trigger; any entity type with uncertain side effects must remain permanently non-sleepable (`S-001` fail-safe default).
  - Introduces a new C11 ring dispatcher (`goldleaf_compute_ring.c`) that must be kept strictly covered by `ASan`/`UBSan`/`LSan` CI checks (`goldleaf-ADR-028`).

---

## References

- Related ADRs:
  - `GoldLeaf/docs/adr/goldleaf-ADR-008-mob-ai-optimization-boundary-and-farm-parity-gate.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-027-steady-state-gpu-cpu-workload-arbiter-and-non-worldgen-offload.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-028-native-c11-simd-accelerator-boundary-via-jdk25-ffm.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-035-write-through-dma-entity-compute-slab-and-heterogeneous-entity-offload.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-038-tiered-ghost-residency-and-cpu-entity-collapse.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-039-networking-allocations-regionizer-fanout-and-c11-voxel-arena.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-041-contextual-parallelism-spawner-empty-halo-and-c11-mob-engine.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-045-unified-zero-copy-chunk-residency-and-single-pass-native-wire-pipeline.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-046-region-local-extension-slots-tick-phase-bus-and-simulation-only-regionizer.md`
- Verified Source Seams & Patches:
  - `GoldLeaf/folia-server/minecraft-patches/features/0027-*`, `0029-*`, `0032-*`, `0033-*`, `0036-*`, `0038-*`, `0041-*`, `0042-*`, `0044-*`, `0045-*`, `0046-*` (`Mob.java`, `Entity.java`, `LivingEntity.java`, `Brain.java`)
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/ConfinedMobEpochFolder.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/StationaryFloorCollisionGuard.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/EntityComputeSlab.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/SectionVoxelTileArena.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/ParallelMobEngineCoordinator.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/RegionEntityTrackerSlab.java`
- Foundational OS, Systems Literature & Specifications:
  - G. Varghese & A. Lauck, *"Hashed and Hierarchical Timing Wheels: Data Structures for the Efficient Implementation of a Timer Facility,"* *11th ACM SOSP ('87)*, pp. 171–180, 1987, [DOI: 10.1145/41457.37504](https://doi.org/10.1145/41457.37504); extended journal version *"Hashed and Hierarchical Timing Wheels: Efficient Data Structures for Implementing a Timer Facility,"* *IEEE/ACM Transactions on Networking*, 5(6):824–834, Dec. 1997, [DOI: 10.1109/90.650142](https://doi.org/10.1109/90.650142).
  - Linux Kernel Tickless Idle (`CONFIG_NO_HZ_IDLE` / `CONFIG_NO_HZ_FULL`, `kernel/time/tick-sched.c`) and waitqueue wakeup model.
  - J. Axboe, *"Efficient IO with `io_uring`,"* Linux Kernel `5.1+`, 2019 ([kernel.dk/io_uring.pdf](https://kernel.dk/io_uring.pdf)) (shared-memory SQ/CQ ring batch submission).
  - OpenJDK [JEP 454: Foreign Function & Memory API](https://openjdk.org/jeps/454); Khronos Group [OpenCL](https://registry.khronos.org/OpenCL/specs/unified/html/OpenCL_API.html) & [Vulkan](https://www.khronos.org/registry/vulkan/specs/1.2-extensions/html/chap2.html) specifications.
