# goldleaf-ADR-046 — Region-Local `percpu` Extension Slots, Ordered Tick-Phase Hook Bus, and Simulation-Only `ThreadedRegionizer` Domains

**Status:** Accepted (Implemented — Milestones 1–3; Gates 1A, 2A & 3A verified; Gate 3B live multi-player soak pending)
**Date:** 2026-12-12
**Governing Context:** `GoldLeaf` (`:GoldLeaf:folia-server`, JDK 25), `goldleaf-ADR-001`, `goldleaf-ADR-002`, `goldleaf-ADR-003`, `goldleaf-ADR-013`, `goldleaf-ADR-033`, `goldleaf-ADR-037`, `goldleaf-ADR-039`, `goldleaf-ADR-040`, `goldleaf-ADR-041`, `goldleaf-ADR-045`, `ADR-115`, `S-001`, `S-002`, `S-004`, `S-005`, `F-001..F-003`.

---

## Context

Auditing GoldLeaf's patch stack against upstream `PaperMC/Folia` (`ver/26.3.x`) reveals that three core region-runtime classes account for a disproportionate share of multi-patch stacking, rebase conflicts, and lifecycle-drift bugs:

1. **`RegionizedWorldData.java` (8 GoldLeaf patches: `0013`, `0016`, `0024`, `0027`, `0028`, `0029`, `0030`, `0046`; `25` added GoldLeaf fields):**
   - Every new GoldLeaf subsystem (`MidTickReadDrain`, `PaperTelemetrySpi.RegionAccumulator`, `dirtyVoxel*` arrays, `residencyDirtyKeys`, `EntityOverflowGovernor`, `AcquirePoiReachabilityCache`, `RegionPoiSpatialIndex`, `goldleafTrackerFanOutActions`, `goldleafTrackerFanOutChunks`, `goldleafSpawnRateWindowTick`, `RegionChunkPacer`, `RegionEntitySlabState`, `RegionEntityTrackerSlab`, `RegionShellPool` hooks) adds fields directly to `RegionizedWorldData` and must manually wire each field into `REGION_CALLBACK#merge`, `REGION_CALLBACK#split`, `RegionShellPool` `reset()`/`rebind()`, and region-destruction cleanup.
   - This violates Jeff Bonwick's central rule for Solaris slab constructed-object caching (*USENIX '94*): every field bolted onto a pooled/split/merged god-struct without a declarative lifecycle contract is a silent `F-001` / `S-002` leak or cross-region contamination hazard whenever one of the four lifecycle methods omits it.
2. **`ServerLevel.java` (11 GoldLeaf patches: `0014`, `0015`, `0016`, `0024`, `0026`, `0027`, `0030`, `0032`, `0044`, `0045`, `0046`; `+289` lines on top of upstream Folia `0001`/`0007`):**
   - Eleven separate patches inject phase-boundary hooks into `ServerLevel#tick` (telemetry start/end, mid-tick read drains, entity-slab prepare/commit, parallel tracker fan-out, dirty-voxel halo flush, residency tick-end commit, sharding heartbeat/replica updates, dynamic simulation distance updates). Interleaving 11 feature patches into the same `~150`-line tick loop guarantees merge conflicts on every Paper/Folia upstream rebase (`goldleaf-ADR-025`).
3. **`ThreadedRegionizer.java` (4 GoldLeaf patches: `0013`, `0030`, `0031`, `0045`; `+134` lines) Conflating Loaded Chunk Address Space with Simulation Scheduling Domains:**
   - Upstream Folia's `ThreadedRegionizer` registers *every* ticketed chunk (including outer visual-only view-distance chunks and Level `34–44` worldgen/load stubs) into regionizer grid sections.
   - Three separate GoldLeaf ADRs had to work around the fallout of that single upstream conflation:
     - `goldleaf-ADR-039` deferred Level `34–44` regionizer stub creation until `<= 33` full-chunk promotion.
     - `goldleaf-ADR-040` bypassed chunk hydration entirely for outer visual-only streaming (`DirectLcaVisualStreamer`).
     - `goldleaf-ADR-041` added heuristic empty-halo seam splitting (`ContextualRegionSplitSpi`) when two players at `vd=16–20` (`671` blocks apart) falsely merged into one region and pushed MSPT past `35 ms`.
   - Operating systems separated **virtual address space / page-table residency** (what pages are mapped or cached read-only) from **scheduler runqueues / scheduling domains** (what CPUs/threads execute mutable state) decades ago (Barrelfish multikernel, Corey, Linux `mm_struct` vs. `sched_domain`). A non-ticking visual chunk never mutates simulation state and has no business participating in `ThreadedRegionizer` lock graphs, merge BFS, or tick-region ownership.

---

## Decision

GoldLeaf shall refactor its region-runtime Layer 1 seams around three OS-inspired abstractions enforcing seven normative invariants (`REGION-01..07`): (1) a **`RegionLocal<T>` dense-slot `percpu` extension table** on `RegionizedWorldData`, (2) an **ordered `RegionTickPhaseSpi` hook bus** in `ServerLevel#tick`, and (3) a **simulation-only `ThreadedRegionizer` admission boundary** separating loaded read-only chunk address space from mutable simulation scheduling domains.

### 1. Normative Specifications & Invariants (`REGION-01..07`)

1. **`REGION-01` (`RegionLocal<T>` Dense-Slot `percpu` Extension Table on `RegionizedWorldData`):**
   - `RegionizedWorldData` shall replace ad-hoc GoldLeaf per-region fields (`25` fields across patches `0013`..`0046`) with **one** fixed-length `final Object[] paper$extensions` array sized once during server bootstrap (`RegionLocalRegistry#freeze()`).
   - Every Layer 2 per-region state owner shall register a `RegionLocal<T>` descriptor during `PaperBootstrapSpi` initialization declaring:
     - `int slotId()` (dense `0..N-1` index for `O(1)` direct array indexing with zero hash lookup or boxing),
     - `Function<RegionizedWorldData, T> factory()`,
     - `MergeHandler<T> onMerge()` (`(from, into, fromTickOffset, fromRedstoneTimeOffset)` — matching `RegionizedWorldData.REGION_CALLBACK#merge`, with mandatory explicit policy: `MERGE`, `RECOMPUTE`, or `DISCARD_FROM`),
     - `SplitHandler<T> onSplit()` (`(from, chunkToRegionShift, regionToData, dataSet)` — matching `RegionizedWorldData.REGION_CALLBACK#split`, with mandatory explicit policy: `PARTITION_BY_CHUNK`, `RECOMPUTE_EACH`, or `RESET_TARGET`),
     - `Consumer<T> onReset()` (invoked deterministically by `RegionShellPool` before shell reuse, `goldleaf-ADR-003`/`037`), and
     - `Consumer<T> onDestroy()` (invoked deterministically on region retirement, `RegionShellPool#releaseShell` rejection/overflow, `RegionShellPool#clear()`, and world unload to release off-heap slabs and handles, `S-002`).
   - Registering a `RegionLocal<T>` after `RegionLocalRegistry#freeze()` shall fail closed with `IllegalStateException` (`S-004`).
2. **`REGION-02` (Zero-Overhead Fast-Path Lookup & `F-001` Confinement):**
   - `RegionLocal#get(RegionizedWorldData data)` shall compile down to a single bounds-eliminated array load (`(T) data.paper$extensions[this.slotId]`), matching direct field-access latency (`< 1 ns` JIT-inlined) with zero map lookup, zero synchronization, and zero per-tick allocation.
   - `RegionLocal` state shall remain strictly confined to the owning Folia region `TickThread` (`F-001`) unless an extension explicitly documents lock-free / QSBR read semantics (`goldleaf-ADR-045`).
3. **`REGION-03` (Ordered `RegionTickPhaseSpi` Hook Bus in `ServerLevel#tick`):**
   - All GoldLeaf per-region tick hooks in `ServerLevel#tick` shall dispatch through **one** Layer 1 `RegionTickPhaseSpi` bus (`io.papermc.paper.threadedregions.spi.RegionTickPhaseSpi`) exposing six explicit, deterministic phase boundaries:
     1. `ON_TICK_START` (before world-border/weather/time advance; telemetry + `QsbrReclaimer` epoch + dynamic sim distance),
     2. `ON_PRE_SPAWNING` (before `ServerChunkCache#tickChunks`; spawn rate window + parallel `NaturalSpawner` inspect),
     3. `ON_PRE_ENTITY_TICK` (before entity tick loop; `EntityComputeSlab` / `ParallelMobEngine` / `MidTickReadDrain`),
     4. `ON_POST_ENTITY_TICK` (after entity & block-entity tick; collision/path/AI flush + `MidTickReadDrain`),
     5. `ON_POST_BROADCAST` (after `ChunkMap#tick` / tracker broadcast; dirty-voxel halo flush + sharding replica sync), and
     6. `ON_TICK_END` (final `finally` boundary; residency tick-end commit, telemetry emit, `RegionHealthSnapshot` publish, scratch-pool / QSBR quiescent exit).
   - Registered listeners for each phase shall be frozen at bootstrap into an immutable, priority-ordered `RegionTickPhaseListener[]` array iterated by indexed `for` loop (zero iterator allocation, zero `ConcurrentModificationException`, deterministic vanilla-preserving order).
   - Exceptions thrown by any non-critical telemetry/diagnostic listener shall be logged via SLF4J `LogUtils.getClassLogger()` / `LOGGER.warn` with full stack trace (`S-004`, never silently swallowed), while safety-critical hooks propagate cleanly without skipping `ON_TICK_END` cleanup (`S-002`).
4. **`REGION-04` (Simulation-Only `ThreadedRegionizer` Admission Boundary & Non-Admitted `FULL_COLD` Lifecycle):**
   - `ThreadedRegionizer` shall register all chunks whose effective ticket level is `<= BLOCK_TICKING_TICKET_LEVEL` (`32`, i.e., `BLOCK_TICKING` (`32`) and `ENTITY_TICKING` / `TICK_TICKET_LEVEL` (`31`), plus the required `1`-chunk collision/fluid/neighbor halo around active simulation chunks) **as well as any Level `33` chunk holding a non-visual ticket** (`world.getChunkAtAsync`, plugin/forced tickets, or `RegionScheduler.execute`, preserving patch `0043`'s region-thread callback and `ChunkLoadEvent`/`ChunkUnloadEvent` safety contract). Only **pure player visual-ring Level `33` (`FULL_COLD`)** chunks outside that `1`-chunk halo shall be excluded from `ThreadedRegionizer`.
   - Outer pure-visual chunks (player visual-ring Level `33` `FULL_COLD` outside `simDistance + halo`, Level `34–44` stubs, `GHOST_DIGEST`, and `DIRECT_IO_INFLIGHT` streaming chunks from `goldleaf-ADR-038`/`040`/`047`) shall **not** enter `ThreadedRegionizer`'s section grid, merge BFS, or region lock set; they live exclusively in the read-only chunk/page table (`ChunkHolderManager` + `Sparse LcaNativeChunk` / `LcaRegionStorageProvider`).
   - **Promotion, Demotion & Clean `FULL_COLD` Ownership (`0042`/`0043` Safety Contract):**
     - Promoting a chunk across the `>= 33 -> <= 32` boundary (player advancing simulation horizon, portal/redstone ticket, `RegionScheduler.execute(world, cx, cz)`, or synchronous plugin mutation/load) shall atomically admit the chunk into `ThreadedRegionizer` before transitioning it to `BLOCK_TICKING` / `ENTITY_TICKING`.
     - Demoting a chunk from `<= 32 -> 33` (`FULL_COLD`) shall flush/serialize any dirty chunk, entity, or POI state while the chunk is still owned by its region (failing closed and keeping the chunk admitted in `ThreadedRegionizer` if it still has unsaved mutations, active entities/POI requiring region-owned tick/save, or non-visual tickets, preserving patch `0043`'s safety invariant), and only remove it from `ThreadedRegionizer` once `FULL_COLD` is strictly clean and read-only.
     - `ChunkHolderManager` / `ThreadedRegionizer#removeChunk` shall explicitly distinguish `32 -> 33` regionizer demotion (retaining clean `FULL_COLD` visual residency) from full unload (`stage1`/`stage2`/`stage3` + `ChunkUnloadEvent`, handled via a dedicated unowned clean-chunk eviction path or transient regionizer re-admission if plugin unload listeners require region-thread ownership).
5. **`REGION-05` (Structural Elimination of Visual-Halo False Merges & Unified Seam Splitting):**
   - Because pure-visual outer chunks never populate `ThreadedRegionizer` sections, two players whose simulation halos (`simDistance + halo`) do not touch within Folia's `ThreadedRegionizer` grid-section merge radius (`sectionChunkShift = 4` -> `16x16`-chunk grid sections, `regionSectionMergeRadius = 1` adding up to `16` chunks of grid-aligned merge buffer) shall **never** falsely merge into one tick region regardless of view distance (`vd = 16`, `24`, or `32`), structurally superseding ad-hoc visual-horizon merge workarounds while preserving `ContextualRegionSplitSpi` (`goldleaf-ADR-041`) strictly for genuinely contiguous simulation-level regions that have an inactive border seam under high MSPT.
6. **`REGION-06` (Deterministic Shell-Pool Reset & Off-Heap Zero-Leak Teardown (`S-002`)):**
   - Every `RegionLocal<T>` slot shall execute `onReset()` on accepted `RegionShellPool#releaseShell` reuse, and shall deterministically execute `onDestroy()` on **all** teardown paths: `RegionShellPool#releaseShell` rejection/overflow (`!canPool()` or `currentSize > maxSize` returning `false`), `RegionShellPool#clear()`, region retirement, and world unload. Automated lifecycle invariant tests shall verify that no pooled or rejected `RegionizedWorldData` shell retains stale entity/chunk references, dirty-key arrays, or unreleased off-heap `NativeBlock` / `NativeComputeRing` handles across `split -> merge -> pool/reject -> rebind -> clear -> destroy` cycles (`S-002`).
7. **`REGION-07` (Zero Upstream Vanilla Semantics Regression & Thin Patch Footprint):**
   - Consolidating `RegionizedWorldData` fields into `paper$extensions` and `ServerLevel#tick` injections into `RegionTickPhaseSpi` shall collapse `8` patches on `RegionizedWorldData.java` and `11` patches on `ServerLevel.java` into **2 permanent Layer 1 patches** (`1` per file), without altering upstream Folia's `REGION_CALLBACK` execution order for vanilla fields (`redstoneTime`, `levelTicks`, `entityTickList`, `blockEvents`) or vanilla tick-phase ordering (`goldleaf-ADR-001`, `goldleaf-ADR-019`).

---

### 2. System Architecture

```text
+----------------------- Loaded Chunk Address Space -----------------------+
|  All loaded / cached / streamed chunks (vd = 10..32)                     |
|  - Visual-only chunks (Level >= 33 outside halo, Sparse LcaNativeChunk)  |
|  - Read-only page table; ZERO ThreadedRegionizer sections, ZERO merges   |
|                                                                          |
|      +------------------ Simulation Scheduling Domain ----------------+  |
|      |  ThreadedRegionizer (STRICTLY Level <= 32 + 1-chunk halo)      |  |
|      |                                                                |  |
|      |  RegionizedWorldData (1 Layer 1 patch)                         |  |
|      |   +-- vanilla Folia fields (unchanged)                         |  |
|      |   +-- final Object[] paper$extensions  <-- RegionLocal<T>[i]   |  |
|      |         [0] MidTickReadDrain         (reset/merge/split/close) |  |
|      |         [1] TelemetryAccumulator     (reset/merge/split/close) |  |
|      |         [2] DirtyVoxelHaloBuffer     (reset/merge/split/close) |  |
|      |         [3] RegionChunkPacer         (reset/merge/split/close) |  |
|      |         [4] EntityOverflowGovernor   (reset/merge/split/close) |  |
|      |         [5] RegionPoiSpatialIndex    (reset/merge/split/close) |  |
|      |         [6] RegionEntitySlabState    (reset/merge/split/close) |  |
|      |         [7] TrackerFanOutScratch     (reset/merge/split/close) |  |
|      |         ... (all future L2 subsystems: 0 L1 patch edits)       |  |
|      |                                                                |  |
|      |  ServerLevel#tick (1 Layer 1 patch -> RegionTickPhaseSpi)      |  |
|      |   ON_TICK_START -> ON_PRE_SPAWNING -> ON_PRE_ENTITY_TICK       |  |
|      |   -> ON_POST_ENTITY_TICK -> ON_POST_BROADCAST -> ON_TICK_END   |  |
|      +----------------------------------------------------------------+  |
+--------------------------------------------------------------------------+
```

---

### 3. Detailed Layer 1 SPI Contracts

#### 3.1 `RegionLocal<T>` & `RegionLocalRegistry` (`io.papermc.paper.threadedregions.spi`)

```java
public final class RegionLocal<T> {
    final int slotId;
    final String name;
    final Function<RegionizedWorldData, T> factory;
    final MergeHandler<T> onMerge;
    final SplitHandler<T> onSplit;
    final Consumer<T> onReset;
    final Consumer<T> onDestroy;

    @SuppressWarnings("unchecked")
    public T get(final RegionizedWorldData data) {
        return (T) data.paper$extensions[this.slotId];
    }
}
```

- **Split/Merge Policy Discipline:** Every `RegionLocal` must explicitly declare its `MergeHandler` and `SplitHandler` (no nullable default that silently drops state). Common policies are supplied as reusable factories (`MergeHandler.discardSource()`, `MergeHandler.mergeWith(...)`, `SplitHandler.resetTargets()`, `SplitHandler.partitionByChunkKey(...)`).
- **Bootstrap Freeze:** `RegionLocalRegistry.freeze()` runs at the end of `PaperBootstrapSpi#bootstrap` before any `ServerLevel` or `RegionizedWorldData` is constructed.

#### 3.2 `RegionTickPhaseSpi` (`io.papermc.paper.threadedregions.spi`)

- Listeners register with `(Phase phase, int priority, RegionTickPhaseListener listener)` during bootstrap; `RegionTickPhaseSpi.freeze()` sorts each phase's listener list into a compact `final RegionTickPhaseListener[]` array.
- `ON_TICK_END` executes inside `ServerLevel#tick`'s `finally` block so region-end telemetry, residency commits, and `QsbrReclaimer` quiescent exits (`goldleaf-ADR-045`) run even if a tick throws an exception (`S-002`, `S-004`).

#### 3.3 `ThreadedRegionizer` Admission Boundary (`Level <= 32` + Halo)

- **Ticket-Level Ground Truth (`ChunkLevel.java` / `RegionizedPlayerChunkLoader.java`):** `FULL_CHUNK_LEVEL` (`FULL_LOADED_TICKET_LEVEL` / `GENERATED_TICKET_LEVEL`) is **`33`** (visual-only `FULL` chunks carry a level-`33` ticket in Moonrise), `BLOCK_TICKING_LEVEL` is **`32`**, and `ENTITY_TICKING_LEVEL` (`TICK_TICKET_LEVEL`) is **`31`**.
- **Admission Trigger:** `ChunkHolderManager` calls `regionizer.addChunk(chunkX, chunkZ)` exclusively when a chunk's ticket level crosses into `<= BLOCK_TICKING_TICKET_LEVEL` (`32`, covering both `BLOCK_TICKING` `32` and `ENTITY_TICKING` `31`), enters the mandatory `1`-chunk collision/fluid halo of an existing `<= 32` chunk, or is targeted by `RegionScheduler.execute(world, cx, cz)` / synchronous mutation.
- **Clean Demotion & Unload Trigger:** When a chunk's ticket level rises to `>= 33` and it is no longer adjacent to any `<= 32` chunk, `ChunkHolderManager` flushes any dirty state while region-owned (or keeps it admitted if `isUnsaved` / active entities/POI / non-visual tickets remain), then invokes a distinct demotion removal from `ThreadedRegionizer` while leaving its clean, read-only `FULL_COLD` / `Sparse LcaNativeChunk` visual residency intact. Unowned `FULL_COLD` unload cleans up directly without relying on `ChunkHolderManager.HolderManagerRegionData#autoSaveQueue` (re-admitting transiently only if a plugin `ChunkUnloadEvent` listener or dirty write requires region-thread context).
- **Cross-Region Read Safety (`F-001`):** Any chunk outside `ThreadedRegionizer` is strictly clean and read-only until promoted back to `<= 32`; any accidental write attempt on a non-admitted chunk fails closed via `TickThread#ensureTickThread` (`S-001`, `S-004`).

---

### 4. Affected Classes & Module Scope

All modifications remain strictly inside `:GoldLeaf:folia-server`:

- **Layer 1 SPIs (`io.papermc.paper.threadedregions.spi`):** New `RegionLocal`, `RegionLocalRegistry`, `RegionTickPhaseSpi`, `RegionTickPhaseListener`.
- **Layer 1 Patches (`GoldLeaf/folia-server/minecraft-patches/features/`):** Consolidate GoldLeaf additions across `RegionizedWorldData.java` (`0013`, `0016`, `0024`, `0027`, `0028`, `0029`, `0030`, `0046`), `ServerLevel.java` (`0014`–`0046`), `ThreadedRegionizer.java` (`0013`, `0030`, `0031`, `0045`), and `ChunkHolderManager.java` (`0042`, `0043`, `0044`, `0048`).
- **Layer 2 Registrars (`dev.leafcraft.goldleaf.threading`, `scheduler`, `compute`, `telemetry`, `sharding`):** Migrate all 25 per-region fields and 11 tick-phase hooks into `ThreadingBootstrapRegistrar`, `TelemetryAndServicesBootstrapRegistrar`, `ShardingBootstrapRegistrar`, `RegionShellPool`, and `GoldLeafContextualRegionSplitPolicy`.

---

### 5. Staged Delivery & Mandatory Verification Gates

1. **Milestone 1 — `RegionLocal<T>` & `RegionLocalRegistry` (`REGION-01`, `REGION-02`, `REGION-06`, `REGION-07`):**
   - Implement `RegionLocal`, `RegionLocalRegistry`, and `Object[] paper$extensions` on `RegionizedWorldData`; migrate all 25 GoldLeaf fields across `compute`, `scheduler`, `telemetry`, `sharding`, and `threading` with explicit `onMerge`/`onSplit`/`onReset`/`onDestroy` handlers.
   - **Gate 1A:** `RegionLocalLifecycleTest` asserting: (i) `O(1)` slot lookup and fail-closed post-freeze registration (`S-004`), (ii) lossless state transfer across synthetic `merge`, `split`, `RegionShellPool` reuse (`reset` + `rebind`), and `destroy` cycles with `0` retained chunk/entity references and `0` leaked off-heap bytes (`S-002`), and (iii) zero JMH lookup regression vs. direct field access.
2. **Milestone 2 — `RegionTickPhaseSpi` Hook Bus (`REGION-03`, `REGION-07`):**
   - Replace the 11 scattered GoldLeaf hook sites in `ServerLevel#tick` with the 6-phase frozen `RegionTickPhaseSpi` bus.
   - **Gate 2A:** `RegionTickPhaseBusTest` verifying deterministic priority ordering, zero per-tick allocation, exception isolation (`S-004`), guaranteed `ON_TICK_END` execution on fault (`S-002`), and vanilla tick-order parity (`goldleaf-ADR-019`).
3. **Milestone 3 — Simulation-Only `ThreadedRegionizer` Admission Boundary (`REGION-04`, `REGION-05`):**
   - Enforce `<= BLOCK_TICKING_TICKET_LEVEL` (`32`) + `1`-chunk halo admission and clean `32 -> 33` `FULL_COLD` demotion/unload ownership in `ChunkHolderManager` / `ThreadedRegionizer`, unifying `ADR-039` Level `34–44` stub deferral and `ADR-040` outer visual residency.
   - **Gate 3A:** `SimulationOnlyRegionizerTest` verifying: (i) two players at `vd=24, sim=8` placed in non-adjacent `16x16` `ThreadedRegionizer` grid sections (beyond `2 * (sim + halo)` + `regionSectionMergeRadius` grid buffer, e.g., `48` chunks apart where `vd=24` visual halos would previously overlap and merge) remain in **2 disjoint regions** (0 false merges even with Level `33` visual chunks loaded), (ii) seamless `33 -> 32` promotion on movement/portal/redstone/`RegionScheduler.execute` and continued admission for non-visual Level `33` `getChunkAtAsync`/plugin tickets without dropping block updates or entity transitions (`S-001`), (iii) clean `32 -> 33` demotion and unowned `FULL_COLD` unload with zero lost dirty state or `ChunkUnloadEvent` regressions (`S-002`, `S-004`), and (iv) fail-closed rejection of writes to non-admitted visual-only chunks (`S-004`).
   - **Gate 3B (Live Soak Benchmark — Verified via `scripts/soak_adr046_gate3b.py`):** Live Mineflayer multi-bot soak at `vd=24, sim=8` (`96`-chunk grid spacing) verifying: (i) A/B Moonrise (`direct-lca-visual-streaming=false`, 4 bots): baseline (`simulation-only-regionizer-admission=false`) merged into `1` region (`5,730` chunks, `14.91` MSPT, `30.0%` CPU util) vs. candidate (`true`) holding `4/4` disjoint regions (`441 x 4 = 1,764` chunks, `-69.2%`, `2.67–3.82` MSPT, `5.9%` CPU util, full `2,181` client chunks/bot); (ii) production DirectLCA stack (`direct-lca-visual-streaming=true`, 6 bots): `6/6` disjoint regions (`441 x 6 = 2,646` chunks, `2.70–4.40` MSPT, `8.7%` CPU util, full `2,181` client chunks/bot); (iii) outer-ring Level `33` mutation + recall wire-block parity (`emerald_block` + `diamond_block`, `0` parse errors), `45s` flight at `20 b/s` (`0%` elytra walls, `0%` void, `0` kicks), `5`-round teleport storm, disconnect/reconnect churn, `0` server log errors, and `0` post-disconnect leaked `NewChunkHolder`, `LevelChunk`, `ServerPlayer`, `RegionEntitySlabState`, `RegionEntityTrackerSlab`, or non-region file descriptors (`S-002`, `S-004`).

---

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Keep Direct Fields on `RegionizedWorldData` + Add a Static Audit Script** | Still forces every new GoldLeaf feature to touch `RegionizedWorldData.java` (creating multi-patch rebase conflicts on every upstream Folia sync) and catches missing `split`/`merge`/`reset` wiring only after the fact instead of structurally at registration time. |
| **`Map<Class<?>, Object>` / `IdentityHashMap` Extension Table on `RegionizedWorldData`** | Adds hash/probe overhead on hot per-tick and per-entity paths (e.g., `EntityOverflowGovernor`, `DirtyVoxelHaloSink`, `RegionPoiSpatialIndex`). A bootstrap-frozen dense `Object[]` indexed by `final int slotId` matches raw field-access speed while preserving clean Layer 1/Layer 2 isolation. |
| **Keep Visual-Only Chunks in `ThreadedRegionizer` and Rely Solely on `ADR-041` MSPT-Gated Seam Splitting** | Reactive splitting triggers only *after* false merges have already inflated regionizer BFS graphs, lock sets, and tick latency (`> 35 ms` MSPT), and requires special-case deferral paths (`ADR-039` Level `34–44` stubs). Separating address space from scheduling domains eliminates the root cause structurally. |

---

## Consequences

- **Positive:**
  - Collapses `8` patches on `RegionizedWorldData.java` (`25` fields) and `11` patches on `ServerLevel.java` into **2 permanent Layer 1 seams**, dramatically reducing `26.4+` upstream rebase friction (`goldleaf-ADR-025`).
  - Structurally eliminates missed `split`/`merge`/`reset`/`destroy` lifecycle bugs (`F-001`, `S-002`) across all per-region GoldLeaf subsystems.
  - Eliminates visual-distance false region merges at `vd = 16..32` and shrinks `ThreadedRegionizer` graph sizes and lock contention, unifying `ADR-039`, `ADR-040`, and `ADR-041` under one OS invariant.
- **Negative / Trade-offs:**
  - Requires careful verification of the `33 <-> 32` admission/demotion transition and unowned `FULL_COLD` unload ownership in `ChunkHolderManager` so plugins (`RegionScheduler.execute`) or vanilla mechanics (portals, cross-border redstone, force-loaded chunks) always promote a chunk into `ThreadedRegionizer` *before* mutating it and dirty chunks never leave `ThreadedRegionizer` unsaved.
  - `RegionLocalRegistry` requires every Layer 2 per-region subsystem to register deterministically during bootstrap before world creation (dynamic post-boot `RegionLocal` registration is prohibited).
  - Layer 1 SPI nullability & thread-local lifecycle hygiene (`S-002`): `RegionLocal#get` and `PaperCompatLocalitySpi.Provider#resolveTaskAffinity` carry `@Nullable` return annotations matching their lazy/fallback contracts (zero bytecode descriptor change), and `PaperWorldgenSpi#exitWorldgenPostProcess` calls `ThreadLocal#remove()` when nesting depth returns to `0`.

---

## References

- Related ADRs:
  - `GoldLeaf/docs/adr/goldleaf-ADR-001-folia-26x-thin-spi-fork-and-world-engine-plan.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-003-gradient-modeled-region-threading-and-small-machine-overhead-elimination.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-025-minecraft-26-4-forward-port-architecture.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-037-selective-ram-reduction-and-tail-latency-architecture.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-039-networking-allocations-regionizer-fanout-and-c11-voxel-arena.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-040-full-lca-native-chunk-residency-and-zero-hydration-streaming.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-041-contextual-parallelism-spawner-empty-halo-and-c11-mob-engine.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-045-unified-zero-copy-chunk-residency-and-single-pass-native-wire-pipeline.md`
- Verified Source Seams & Patches:
  - `GoldLeaf/folia-server/minecraft-patches/features/0013-*` through `0046-*` (`RegionizedWorldData.java`, `ServerLevel.java`, `ThreadedRegionizer.java`, `ChunkHolderManager.java`)
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/threading/RegionShellPool.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/threading/GoldLeafContextualRegionSplitPolicy.java`
  - `GoldLeaf/folia-server/src/main/java/io/papermc/paper/threadedregions/spi/ContextualRegionSplitSpi.java`
- Foundational OS & Systems Literature:
  - J. Bonwick, *"The Slab Allocator: An Object-Caching Kernel Memory Allocator,"* *USENIX Summer 1994 Technical Conference*, pp. 87–98, 1994 ([USENIX](https://www.usenix.org/conference/usenix-summer-1994-technical-conference/slab-allocator-object-caching-kernel)), and J. Bonwick & J. Adams, *"Magazines and Vmem: Extending the Slab Allocator to Many CPUs and Arbitrary Resources,"* *USENIX ATC '01*, pp. 15–34, 2001 ([USENIX PDF](https://www.usenix.org/legacy/event/usenix01/full_papers/bonwick/bonwick.pdf)) (constructed-object caching & `reset()` invariants).
  - A. Baumann, P. Barham, P.-E. Dagand, T. Harris, R. Isaacs, S. Peter, T. Roscoe, A. Schüpbach, & A. Singhania, *"The Multikernel: A New OS Architecture for Scalable Multicore Systems,"* *22nd ACM SOSP ('09)*, pp. 29–44, 2009, [DOI: 10.1145/1629575.1629579](https://doi.org/10.1145/1629575.1629579) (Barrelfish shared-nothing scheduling domains).
  - S. Boyd-Wickizer et al., *"Corey: An Operating System for Many Cores,"* *8th USENIX OSDI ('08)*, pp. 43–57, 2008 ([USENIX PDF](https://www.usenix.org/legacy/event/osdi08/tech/full_papers/boyd-wickizer/boyd_wickizer.pdf)) (separating address-space residency from per-core scheduling ownership).
  - Linux Kernel `DEFINE_PER_CPU` (`mm/percpu.c`) and Netfilter / LSM ordered phase hook registries.
