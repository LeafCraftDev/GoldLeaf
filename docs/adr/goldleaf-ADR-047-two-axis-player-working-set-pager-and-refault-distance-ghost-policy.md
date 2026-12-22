# goldleaf-ADR-047: Two-Axis Player Working-Set Pager (`PlayerWorkingSetPagerSpi`) and Refault-Distance Ghost Eviction

- **Status:** Proposed
- **Date:** 2026-12-12
- **Governing Context:** `GoldLeaf` (`:GoldLeaf:folia-server`, JDK 25), `goldleaf-ADR-020`, `goldleaf-ADR-033`, `goldleaf-ADR-036`, `goldleaf-ADR-038`, `goldleaf-ADR-040`, `goldleaf-ADR-045`, `goldleaf-ADR-046`, `ADR-115`, `S-001`, `S-002`, `S-004`, `S-005`, `F-001..F-003`.

---

## Context

`RegionizedPlayerChunkLoader.java` is the single most frequently patched file in GoldLeaf's feature stack: **13 GoldLeaf patches** (`0014`, `0023`, `0026`, `0030`, `0032`, `0039`, `0040`, `0044`, `0046`, `0047`, `0048`, `0049`, `0050`) totaling **`+912 / -102` lines** on top of upstream Folia `0001`.

Inspecting why `0048`, `0049`, and `0050` were needed reveals two fundamental OS-level design issues:

1. **Overloaded 1-Dimensional Stage Byte (`CHUNK_TICKET_STAGE_* = 0..7`):**
   - Upstream Moonrise encodes both *server chunk residency* and *client packet mirror state* into a single linear byte (`0..5`).
   - To add Tier-2 ghost view rings (`goldleaf-ADR-038`, patch `0040`) and unhydrated direct `.lca` visual streaming (`goldleaf-ADR-040`, patch `0044`), GoldLeaf had to append `CHUNK_TICKET_STAGE_GHOST = 6` and `CHUNK_TICKET_STAGE_DIRECT_LCA_PENDING = 7` plus ad-hoc side fields on `PlayerChunkLoaderData`: `preservedClientChunks` (`0032`), `pendingCrossRegionSends` (`0032`), `goldleaf$ghostViewRingTracker` (`0040`), `goldleaf$recalledGhostDigests` (`0040`), `paper$directVisualStreamQueue` (`0044`), and `paper$directStreamSessionGen` (`0044`).
   - Because server residency and client mirror state are orthogonal axes, cramming them into one linear enum creates a combinatorial tangle of edge-case races: stationary viewer invalidation (`0048`), direct-stream session races (`0049`), and halo-crossing `preservedClientChunks` forget leaks (`0032`, `S-002`).
   - In virtual memory systems (Linux `mm/`, Mach External Pager), a page's **backing residency** (on disk, I/O in flight, shadow/ghost metadata, cold RAM, hot active) is strictly orthogonal to a process's **PTE / TLB mirror state** (unmapped, fault in flight, mapped clean at epoch `E`, dirty/needs shootdown).
2. **Static Thresholds in `GhostViewRingTracker` (`goldleaf-ADR-038`):**
   - `GhostViewRingTracker` (`dev.leafcraft.goldleaf.storage.GhostViewRingTracker`) currently stores `chunkKey -> sectionEpochDigest` in `Long2LongOpenHashMap ghostDigests` and decides eviction using static radius/margin/heap thresholds (`DEFAULT_EVICT_MARGIN_BEYOND_SIM = 2`, `DEFAULT_RECALL_HYSTERESIS = 1`, `heapUsedRatio`).
   - Linux's page-cache workingset algorithm (`mm/workingset.c`, Johannes Weiner) and ARC/CAR (Megiddo & Modha, *FAST '03*; Bansal & Modha, *FAST '04*) demonstrated that **recording presence alone cannot distinguish sequential scans from cyclic working sets**:
     - Straight-line elytra flight has infinite refault distance -> outer chunks should be evicted immediately behind `sim + 1` *before* tenured heap ever approaches a high-water mark.
     - Circling or patrolling around a large technical base has short refault distance -> aggressive outer eviction causes repeated disk readback thrash (`evict -> recall -> evict -> recall`) unless the eviction ring backs off automatically.

---

## Decision

GoldLeaf shall decouple player chunk working-set policy from Moonrise's `RegionizedPlayerChunkLoader` by introducing (1) an explicit **2-axis PTE-style state table (`ServerResidencyState x ClientMirrorState`)**, (2) a Mach-style **`PlayerWorkingSetPagerSpi`** Layer 1 mechanism boundary, and (3) **refault-distance adaptive ghost eviction** in `GhostViewRingTracker`, enforcing seven normative invariants (`PAGER-01..07`).

### 1. Normative Specifications & Invariants (`PAGER-01..07`)

1. **`PAGER-01` (Orthogonal 2-Axis PTE State Representation):**
   - Each player-tracked chunk coordinate `(chunkX, chunkZ)` shall be represented by two explicit, orthogonal state fields packed into a single `byte` (or compact per-chunk descriptor) rather than a linear `0..7` stage:
     - **`ServerResidencyState` (low nibble, 3 bits; per-player ticket/view residency):**
       - `UNLOADED_DISK` (`0`): absent from this player's resident set (on `.lca` disk or ungenerated).
       - `DIRECT_IO_INFLIGHT` (`1`): async direct `.lca` visual stream read in flight (`DirectLcaVisualStreamer`, `goldleaf-ADR-040`).
       - `GHOST_DIGEST` (`2`): server payload released by this player; only `(sectionEpochDigest, evictSeq)` shadow entry retained (`goldleaf-ADR-038`).
       - `LOAD_OR_GEN_INFLIGHT` (`3`): asynchronous full-chunk recall (`GHOST_DIGEST -> SIM_TICKING`) or fresh worldgen (`genQueue`, `0050`) in flight off tick threads (`S-005`), fenced by `sessionGen`.
       - `FULL_COLD` (`4`): `ChunkStatus.FULL` (Level `33`) resident in server memory as clean read-only / `Sparse LcaNativeChunk` (outside `ThreadedRegionizer`, `goldleaf-ADR-046`).
       - `SIM_TICKING` (`5`): this player holds a simulation ticket (`<= BLOCK_TICKING_TICKET_LEVEL`, `32` / `ENTITY_TICKING_LEVEL`, `31`, admitted to `ThreadedRegionizer`).
     - **`ClientMirrorState` (high nibble, 2 bits):**
       - `NOT_SENT` (`0`): client holds no copy of this chunk.
       - `SEND_INFLIGHT` (`1`): packet/direct-wire encode or Netty flush in flight for `sessionGen`.
       - `CLIENT_CLEAN` (`2`): client holds an up-to-date copy matching `clientEpochDigest`.
       - `CLIENT_DIRTY` (`3`): client holds a stale copy invalidated by a server block/light mutation (`GhostChunkInvalidationRegistry`, `0048`/`0049`); requires resend or delta refresh.
2. **`PAGER-02` (Mechanically Checkable Transition Table, Per-Player vs. Global Residency, & Client-Forget Invariant):**
   - All state mutations shall pass through one centralized transition table (`PlayerWorkingSetStateMachine`), enforcing hard invariants checked by unit tests and debug assertions:
     - **Per-Player Ticket vs. Global Residency Separation:** `PlayerWorkingSetPager` transitions record **this player's** ticket and view state. Demoting or evicting a chunk from one player's `SIM_TICKING` / `FULL_COLD` ring releases *only that player's* ticket; actual `ThreadedRegionizer` removal and global server-chunk eviction occur **only** when the global `NewChunkHolder` has zero remaining simulation tickets from other players, zero external non-player tickets (`!hasNonPlayerTickets`), and zero unsaved dirty state (`!isUnsaved`, matching `GhostViewRingTracker.java`).
     - **Client-Forget Invariant (`S-001`, `S-002`):** `ClientboundForgetLevelChunkPacket` shall be emitted **if and only if** `ClientMirrorState` transitions from `!= NOT_SENT` to `NOT_SENT` (preventing both leaked client chunks on disconnect/halo-crossing and premature forget packets during `FULL_COLD -> GHOST_DIGEST` server eviction).
     - **Clean Ghost-Recall Skip Invariant:** Transitioning `(GHOST_DIGEST, CLIENT_CLEAN(D)) -> (LOAD_OR_GEN_INFLIGHT, CLIENT_CLEAN(D)) -> (FULL_COLD | SIM_TICKING, CLIENT_CLEAN(D))` skips chunk packet resend **if and only if** `D != GhostViewRingTracker.INVALIDATED_OR_ABSENT` (`Long.MIN_VALUE`), `D != GhostViewRingTracker.INVALIDATED_SENTINEL` (`Long.MIN_VALUE + 1L`), and `currentSectionEpochDigest == D` (`0L` is a valid SplitMix64 digest and shall not be treated as absent/invalid); if invalidated (`CLIENT_DIRTY` or `currentDigest != D`), the state machine unconditionally schedules a fresh send (`SEND_INFLIGHT`) and clears the stale digest.
     - **Live-Chunk Precedence Before Direct `.lca` Stream (`S-001`):** Before transitioning `(UNLOADED_DISK, NOT_SENT)` into `DIRECT_IO_INFLIGHT` (reading `.lca` from disk), the pager shall check global `ChunkHolderManager`: if a live `LevelChunk` is already resident in server memory (e.g., held in `SIM_TICKING` by another player with unsaved edits), the pager shall capture a live wire lease (`goldleaf-ADR-045`) and register in the dimension's `GhostChunkInvalidationRegistry` rather than streaming stale bytes from `.lca` disk.
     - **Session-Generation Fence (`0049`):** Any async `DIRECT_IO_INFLIGHT`, `LOAD_OR_GEN_INFLIGHT`, or `SEND_INFLIGHT` completion whose `sessionGen != loader.sessionGen` (e.g., player teleported, switched dimensions, crossed shard halo, or disconnected) shall be discarded idempotently with deterministic `ByteBuf` / `ActiveSlab` release and ticket cleanup (`S-002`).
3. **`PAGER-03` (Mach External Pager Boundary: `PlayerWorkingSetPagerSpi`):**
   - `RegionizedPlayerChunkLoader` (Layer 1) shall be reduced to **mechanism only**: computing the player's target spatial rings (`simRadius`, `visualRadius`, velocity/facing priority cone from `goldleaf-ADR-020`, `RegionChunkPacer` AIMD/water-filling budgets from `goldleaf-ADR-033`) and invoking `PlayerWorkingSetPagerSpi` (`ca.spottedleaf.moonrise.spi.PlayerWorkingSetPagerSpi`):
     - `faultVisual(player, chunkKey, priority, budget)`
     - `promoteSim(player, chunkKey)`
     - `demoteSim(player, chunkKey)`
     - `evictOuter(player, chunkKey, evictBudget)`
     - `onChunkInvalidated(chunkKey, newSectionEpochDigest)`
     - `onRegionTransfer(player, oldRegion, newRegion, preservedSet)`
     - `onPlayerDisconnect(player)`
   - All policy logic (`DirectLcaVisualStreamer`, `GhostViewRingTracker`, `GhostChunkInvalidationRegistry`, `AdaptiveChunkGenBackpressure`, `DynamicSimulationDistanceController`, `preservedClientChunks` handoff) shall live exclusively in Layer 2 behind `PlayerWorkingSetPagerSpi`, collapsing 13 stacked GoldLeaf patches on `RegionizedPlayerChunkLoader.java` into **1–2 clean Layer 1 patches**.
4. **`PAGER-04` (Refault-Distance Shadow Entries in `GhostViewRingTracker`):**
   - `GhostViewRingTracker` shall maintain a monotonic per-player eviction counter `long evictSeq` (incremented **strictly** when a chunk is actually evicted from `SIM_TICKING` or `FULL_COLD`, matching Linux `mm/workingset.c`) and pack or pair `(long sectionEpochDigest, long evictSeq)` for every ghosted chunk (stored in parallel primitive `Long2LongOpenHashMap` or packed table with zero per-chunk object allocation). Direct-streamed chunks that were never hydrated (`DIRECT_IO_INFLIGHT -> GHOST_DIGEST`) shall stamp `evictSeq = NEVER_EVICTED` (`-1L`) without incrementing `evictSeq`, so flying into freshly streamed terrain never falsely registers a short refault distance.
   - On recall of an actually evicted ghosted chunk (`ghost.evictSeq != NEVER_EVICTED`), the pager shall compute:
     `refaultDistance = tracker.currentEvictSeq - ghost.evictSeq`
   - **Adaptive Eviction Policy (Linux `mm/workingset.c` / ARC Rule):**
     - Define `activeWorkingSetChunks = (2 * (simRadius + margin) + 1)^2` (Chebyshev square matching Moonrise and `GhostViewRingTracker`, or exact resident chunk count for this player).
     - **Thrash / Orbit Regime (`refaultDistance <= activeWorkingSetChunks`):** Player is re-entering recently evicted chunks (orbiting a base or patrolling a farm). Increment an EWMA thrash signal `refaultPressure` and automatically expand `effectiveEvictMargin` (up to `visualRadius - simRadius`, bounded by tenured heap safety ceiling) to eliminate disk readback thrash.
     - **Streaming / Scan Regime & Anti-Stall Decay (`refaultDistance == INFINITY` or `>> activeWorkingSetChunks`):** Player is traversing fresh terrain (straight elytra flight / exploration). Because outer evictions stop and `currentEvictSeq` freezes once `effectiveEvictMargin` saturates at `visualRadius - simRadius`, `refaultPressure` shall decay on a monotonic **time/chunk-travel cadence** (e.g., per player chunk-step or fixed tick window with zero refaults) in addition to non-refaulting evictions, contracting `effectiveEvictMargin -> 1` behind `sim + 1` proactively before tenured GC pressure builds (`goldleaf-ADR-037`, `goldleaf-ADR-038`).
     - **Bounded Beyond-Visual Shadow Ring:** On visual-ring exit, `GhostViewRingTracker` shall emit `ForgetLevelChunkPacket` (clearing client mirror state) while optionally retaining a tiny bounded FIFO shadow ring (`<= 256` recent `(chunkKey, evictSeq)` entries, `~4 KiB`/player) so patrol orbits slightly wider than `visualRadius` still register refault distance without unbounded memory growth.
5. **`PAGER-05` (Per-Dimension Coherent Invalidation Across All Residency States):**
   - `GhostChunkInvalidationRegistry` shall be instantiated **strictly per `ServerLevel`** (never sharing a process-wide global `(chunkX, chunkZ)` table across Overworld, Nether, End, or custom dimensions) so chunk coordinates cannot collide across dimensions.
   - Block or light mutations on any chunk shall publish an invalidation signal to that dimension's registry (`levelRegistry.onChunkMutated(chunkKey)` / `invalidate(chunkKey, newDigest)`) that transitions any watching player in that `ServerLevel` whose state is `(GHOST_DIGEST | FULL_COLD, CLIENT_CLEAN)` to `CLIENT_DIRTY` (never requiring a full-player scan on every block edit; indexed via a bounded chunk-key -> watching-player or epoch-stamp table).
   - Stationary viewers observing a chunk mutated by another player or redstone machine shall always receive updated visuals without waiting for a chunk-border crossing (`0048`/`0049` invariant).
6. **`PAGER-06` (Lossless Region-Transfer & Multi-Shard Halo Preservation):**
   - Region transfers (`0032`) and cross-shard halo handoffs (`goldleaf-ADR-036`) shall pass the player's `(ServerResidencyState, ClientMirrorState)` table cleanly through `onRegionTransfer`, preserving `CLIENT_CLEAN` chunks in the overlap zone with zero redundant resends and zero phantom `ForgetLevelChunkPacket` glitches.
7. **`PAGER-07` (Backpressure & Non-Blocking I/O Guarantees (`S-005`)):**
   - All `faultVisual` disk reads and `genQueue` admissions shall enforce `AdaptiveChunkGenBackpressure` (`0050`) and `RegionChunkPacer` AIMD limits (`goldleaf-ADR-033`) asynchronously off tick threads (`S-005`); no state transition inside `PlayerWorkingSetPagerSpi` may perform synchronous chunk or disk I/O.

---

### 2. System Architecture & 2-Axis Transition Table

```text
RegionizedPlayerChunkLoader (Layer 1 — Mechanism Only, 1-2 patches)
  - Computes target spatial rings: simRadius, visualRadius, heading cone (ADR-020)
  - Applies RegionChunkPacer budgets (ADR-033)
  - Delegates coordinate events --> PlayerWorkingSetPagerSpi (Layer 1 SPI)
                                           |
                                           v
                        GoldLeafWorkingSetPager (Layer 2 Policy)
                          +-- 2-Axis State Table: (ServerResidency x ClientMirror)
                          +-- GhostViewRingTracker (sectionEpochDigest + evictSeq refault)
                          +-- DirectLcaVisualStreamer (zero-hydration .lca -> wire, ADR-040/045)
                          +-- GhostChunkInvalidationRegistry (TLB shootdown equivalent)
                          +-- AdaptiveChunkGenBackpressure (in-flight genQueue cap)
```

#### Key 2-Axis State Transitions

| Event | Before `(Server, Client)` | After `(Server, Client)` | Side Effect |
|---|---|---|---|
| Enter visual ring (existing `.lca`, no live `LevelChunk`) | `(UNLOADED_DISK, NOT_SENT)` | `(DIRECT_IO_INFLIGHT, SEND_INFLIGHT)` | Check `ChunkHolderManager` first: if live `LevelChunk` exists, stream via live `ADR-045` wire lease instead of disk; else queue async direct `.lca` stream (`sessionGen`) |
| Enter visual ring (ungenerated) | `(UNLOADED_DISK, NOT_SENT)` | `(LOAD_OR_GEN_INFLIGHT, NOT_SENT)` | Queue async worldgen via `genQueue` (`0050`, `sessionGen`, `S-005`) |
| Direct `.lca` wire sent | `(DIRECT_IO_INFLIGHT, SEND_INFLIGHT)` | `(GHOST_DIGEST, CLIENT_CLEAN(D))` | Record `(D, NEVER_EVICTED)` (**do not** increment `evictSeq`); 0 chunk hydration |
| Enter sim ring (clean ghost) | `(GHOST_DIGEST, CLIENT_CLEAN(D))` | `(LOAD_OR_GEN_INFLIGHT, CLIENT_CLEAN(D))` | Add player sim ticket + queue async recall (`sessionGen`); record `refaultDistance` |
| Enter sim ring (dirty ghost) | `(GHOST_DIGEST, CLIENT_DIRTY)` | `(LOAD_OR_GEN_INFLIGHT, CLIENT_DIRTY)` | Add player sim ticket + queue async recall (`sessionGen`) |
| Async recall/gen completes (clean) | `(LOAD_OR_GEN_INFLIGHT, CLIENT_CLEAN(D))` | `(SIM_TICKING, CLIENT_CLEAN(D))` | Admit to `ThreadedRegionizer`; **skip packet resend** iff `D` valid (`!= INVALIDATED_OR_ABSENT/SENTINEL`) and `digest == D` (else transition to `SEND_INFLIGHT`) |
| Async recall/gen completes (dirty/unsent) | `(LOAD_OR_GEN_INFLIGHT, NOT_SENT \| CLIENT_DIRTY)` | `(SIM_TICKING, SEND_INFLIGHT)` | Admit to `ThreadedRegionizer` + send fresh packet (`ADR-045`) |
| Leave sim ring (outer visual) | `(SIM_TICKING, CLIENT_CLEAN(D))` | `(GHOST_DIGEST, CLIENT_CLEAN(D))` | Release **this player's** sim ticket; **no forget packet**; stamp `(D, evictSeq++)`; global regionizer removal + chunk eviction occur only if no other player/external tickets and `!isUnsaved` |
| Block/light edit on ghosted chunk | `(GHOST_DIGEST, CLIENT_CLEAN(D))` | `(GHOST_DIGEST, CLIENT_DIRTY)` | Per-`ServerLevel` TLB shootdown; resend if within visual ring |
| Leave visual ring | `(*, CLIENT_CLEAN \| CLIENT_DIRTY)` | `(UNLOADED_DISK, NOT_SENT)` | Emit **exactly one** `ForgetLevelChunkPacket`; move `(chunkKey, evictSeq)` to bounded beyond-visual shadow ring |
| Teleport / disconnect mid-flight | `(DIRECT_IO_INFLIGHT \| LOAD_OR_GEN_INFLIGHT, *)` | `(UNLOADED_DISK, NOT_SENT)` | Bump `sessionGen`; async completion drops, releases `ByteBuf` & tickets (`S-002`) |

---

### 3. Affected Classes & Module Scope

All modifications remain strictly inside `:GoldLeaf:folia-server`:

- **Layer 1 SPI (`ca.spottedleaf.moonrise.spi`):** New `PlayerWorkingSetPagerSpi` (consolidating overlapping hooks from `DirectVisualStreamSpi`, `PlayerChunkPrioritySpi`, and `ChunkLoadBackpressureSpi`).
- **Layer 1 Patch (`GoldLeaf/folia-server/minecraft-patches/features/`):** Collapse GoldLeaf's 13 patches on `RegionizedPlayerChunkLoader.java` (`0014`, `0023`, `0026`, `0030`, `0032`, `0039`, `0040`, `0044`, `0046`–`0050`) into 1–2 mechanism-only patches delegating to `PlayerWorkingSetPagerSpi`.
- **Layer 2 Policy (`dev.leafcraft.goldleaf.storage`, `network`, `scheduler`, `security`):** New `GoldLeafWorkingSetPager` + `PlayerWorkingSetStateMachine`; extend `GhostViewRingTracker` with `evictSeq` refault-distance tracking and EWMA `refaultPressure`; unify `DirectLcaVisualStreamer`, `GhostChunkInvalidationRegistry`, `DynamicSimulationDistanceController`, and `AdaptiveChunkGenBackpressure` behind the single state machine.

---

### 4. Staged Delivery & Mandatory Verification Gates

1. **Milestone 1: Pure 2-Axis State Machine & Refault-Distance Policy (`PAGER-01`, `PAGER-02`, `PAGER-04`):**
   - Implement `PlayerWorkingSetStateMachine` (pure Java, zero NMS dependency) and extend `GhostViewRingTracker` with `evictSeq` refault-distance tracking + adaptive `effectiveEvictMargin`.
   - **Gate 1A:** Exhaustive state-transition property test (`PlayerWorkingSetStateMachineTest`) asserting every `(ServerResidencyState x ClientMirrorState x Event)` cell preserves the Client-Forget Invariant, Clean Ghost-Recall Skip Invariant, and Session-Generation Fence (`0` leaked client chunks, `0` duplicate forgets, `0` stale sends), plus `GhostRefaultDistancePolicyTest` simulating (a) straight-line elytra scan (proving `effectiveEvictMargin` contracts to `1`) and (b) base-orbiting loop (proving `effectiveEvictMargin` backs off and cuts disk recalls by `> 80%`).
2. **Milestone 2: `PlayerWorkingSetPagerSpi` & Layer 1 Patch Consolidation (`PAGER-03`, `PAGER-05`, `PAGER-06`, `PAGER-07`):**
   - Wire `RegionizedPlayerChunkLoader` to `PlayerWorkingSetPagerSpi` and collapse patches `0040`, `0044`, `0048`, `0049`, `0050` into the unified Layer 2 pager.
   - **Gate 2A:** Integration & `LeafFuzz` regression suite (`WorkingSetPagerIntegrationTest`) covering stationary-viewer block edits (`0048`), mid-stream teleport/disconnect (`0049`, `S-002`), halo-crossing `preservedClientChunks` (`0032`), high-speed elytra flight under tight heap (`0050`), and `directBufferLeakCount == 0`.

---

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Continue Appending Linear `CHUNK_TICKET_STAGE_*` Constants (`8`, `9`, ...)** | Every new state multiplies edge-case interactions across `0..N` in `RegionizedPlayerChunkLoader.java`, directly reproducing the `0048`–`0050` race-fix cascade and worsening `26.4+` rebase conflicts. |
| **Static Heap-Ratio Eviction Thresholds Only (No Refault Distance)** | Heap ratio reacts only *after* Tenured Gen fills up (causing GC spikes during fast elytra flight) and cannot distinguish a player scanning new chunks from a player orbiting their base (causing unnecessary disk readback thrash on low-RAM servers). |
| **Full ARC Dual-LRU Ghost Lists (`T1/T2/B1/B2`) Per Player** | Full ARC doubly-linked LRU lists allocate per-entry nodes and duplicate Moonrise's spatial ring geometry. Packing `evictSeq` alongside `sectionEpochDigest` in `GhostViewRingTracker` captures Linux `workingset.c`'s refault-distance signal with zero extra pointer-chasing structures. |

---

## Consequences

- **Positive:**
  - Collapses `13` stacked GoldLeaf patches on `RegionizedPlayerChunkLoader.java` into `1–2` clean mechanism patches, turning GoldLeaf's highest-churn file into a stable SPI seam.
  - Converts combinatorial ghost/direct-stream/invalidation/halo-transfer races into a small, exhaustively testable 2-axis state machine.
  - Automatically adapts outer-ring eviction between straight-line elytra flight (minimal RAM, zero GC lag) and base-orbiting gameplay (minimal disk readback thrash).
- **Negative / Trade-offs:**
  - Adds `8 B` per ghosted chunk entry (`evictSeq` alongside `sectionEpochDigest`, `~16 KiB` per player at `vd = 24`) in `GhostViewRingTracker`.
  - Requires keeping `RegionizedPlayerChunkLoader`'s Layer 1 mechanism seam synchronized with Moonrise ring-iterator changes during upstream Paper/Folia rebases (a far smaller surface than maintaining 13 intertwined feature patches).

---

## Amendment (2026-12-22): Cross-Seam Watch Epoch Guard, Clean Disk-Reload Ghost Skip, and Read-Only Dynamic-Sim Preservation (`0082`, `0084`)

Live `bamboo` opt-in runs (`dynamic-simulation-distance-enabled: true`, `vd=12`, `sd=8`, `15%` explorers) exposed three runtime defects across `RegionizedPlayerChunkLoader`, `GhostViewRingTracker`, and `GoldLeafWorkingSetPager`:

1. **Cross-Seam Async Watch Race (`Already sent chunk`):** Stale async `addReceivedChunk` tasks scheduled from cross-seam halo sends could execute after `sendUnloadChunkRaw` or ghost eviction and re-register the player, throwing `IllegalStateException: Already sent chunk`; cross-region ghost eviction also mutated `vanillaChunkHolder` directly off the owning region thread (`F-001`).
2. **Ghost View-Ring Resend Storm on Reload & Cross-Seam Sends:** Cross-seam halo sends bypassed `paper$workingSetPager.canSkipChunkPacketResend`, and chunks cleanly reloaded from `.lca` had in-memory section epochs reset to `0`, failing strict digest equality even when `GhostChunkInvalidationRegistry` confirmed zero mutations while ghosted.
3. **40 Hz `dynamicSimCap` Oscillation on Player Movement (`probeA_single200_dynsim.jfr`):** `RegionizedPlayerChunkLoader#updatePlayer(ServerPlayer)` (`417` JFR samples) and `add()` called 0-arg `PlayerChunkLoaderData#update()` -> `update(Integer.MAX_VALUE, null)`, snapping `tickViewDistance` back to `configuredTickDistance` on every move packet and back down on `tick()`, causing `3,923 ch/s` resend churn and `18.7%` server CPU in `update()` (including `170` samples in `GhostViewRingTracker#isInvalidated` querying `GhostChunkInvalidationRegistry` when `pendingInvalidations == 0`).

**Decisions (`0082`, `0084`):**
- Add per-chunk `paper$crossSeamWatchEpochs` CAS guards canceling stale async `addReceivedChunk` completions on unload, ghost eviction, `sendChunk`, and `remove()`, route cross-region ghost-eviction `moonrise$removeReceivedChunk` through `queueTickTaskQueue` (`F-001`), add defensive duplicate-tracking heal with `WARN` logging (`S-004`), and stagger `periodicDynamicSimRefresh` per player (`(gameTime + id) % 20 == 0`).
- Wire `canSkipChunkPacketResend` and `onServerChunkSent` into the cross-seam halo send path (`0082`), and add `GhostViewRingTracker#areAllSectionEpochsZero(LevelChunk)` plus a 3-argument `canSkipChunkPacketResend(recalledDigest, currentDigest, cleanDiskReloadWithZeroEpochs)` so clean disk-reloaded chunks (`!isUnsaved && !generatedFresh && allSectionEpochsZero`) skip redundant wire packets when not invalidated.
- Add read-only `currentEffectiveSimulationDistance(int configuredMaxSim)` on `DynamicSimulationDistanceController` and `RegionChunkPacer` (never advancing hysteresis streaks) and resolve it inside 0-arg `PlayerChunkLoaderData#update()` (`0084`).
- Short-circuit `GhostViewRingTracker#isInvalidated(long)` on `!hasAnyInvalidated()` (`AtomicInteger.get() == 0`, zero `Long` boxing) and cache the immutable `GhostViewRingTracker.Config` snapshot in `GoldLeafWorkingSetPager#ghostConfigFromGoldLeaf()`.

**Verification:** `WorkingSetPagerIntegrationTest`, `GhostViewRingTrackerTest`, `DynamicSimulationDistanceControllerTest#currentEffectiveSimulationDistanceIsReadOnlyAndPreservesSteppedDownCap`, and live `bamboo` re-verification (`m2gc3i_single_optins.md` and `m2gc3i_dispersed_optins.md`: `0` `Already sent chunk` crashes, `0` healed WARNs, `-58.8%..-61.5% ch/s`, `smp-single` opt-in healthy ceiling lifted `100p -> 300p` at `19.89 TPS / 40.7 ms`).

---

## References

- Related ADRs:
  - `GoldLeaf/docs/adr/goldleaf-ADR-020-velocity-and-direction-aware-player-chunk-prioritization.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-033-per-region-predict-api-chunk-pacing-and-simultaneity-damping.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-038-tiered-ghost-residency-and-cpu-entity-collapse.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-040-full-lca-native-chunk-residency-and-zero-hydration-streaming.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-045-unified-zero-copy-chunk-residency-and-single-pass-native-wire-pipeline.md`
  - `GoldLeaf/docs/adr/goldleaf-ADR-046-region-local-extension-slots-tick-phase-bus-and-simulation-only-regionizer.md`
- Verified Source Seams & Patches:
  - `GoldLeaf/folia-server/minecraft-patches/features/0014-*`, `0023-*`, `0026-*`, `0030-*`, `0032-*`, `0039-*`, `0040-*`, `0044-*`, `0046-*`, `0047-*`, `0048-*`, `0049-*`, `0050-*` (`RegionizedPlayerChunkLoader.java`)
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GhostViewRingTracker.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GhostChunkInvalidationRegistry.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/DirectLcaVisualStreamer.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/scheduler/RegionChunkPacer.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/security/AdaptiveChunkGenBackpressure.java`
- Foundational OS & Systems Literature:
  - J. Weiner, Linux Kernel Page-Cache Workingset / Shadow Entries (`mm/workingset.c`, Linux `3.15+`; refault counters documented in [Linux `cgroup-v2`](https://docs.kernel.org/admin-guide/cgroup-v2.html)).
  - N. Megiddo & D. S. Modha, *"ARC: A Self-Tuning, Low Overhead Replacement Cache,"* *2nd USENIX FAST ('03)*, pp. 115–130, 2003 ([USENIX](https://www.usenix.org/conference/fast-03/arc-self-tuning-low-overhead-replacement-cache)), and S. Bansal & D. S. Modha, *"CAR: Clock with Adaptive Replacement,"* *3rd USENIX FAST ('04)*, 2004 ([USENIX](https://www.usenix.org/conference/fast-04/car-clock-adaptive-replacement)).
  - M. Young, A. Tevanian, R. Rashid, D. Golub, J. Eppinger, J. Chew, W. Bolosky, D. Black, & R. Baron, *"The Duality of Memory and Communication in the Implementation of a Multiprocessor Operating System,"* *11th ACM SOSP ('87)*, pp. 63–76, 1987, [DOI: 10.1145/41457.37507](https://doi.org/10.1145/41457.37507) (Mach External Pager interface).
  - G. L. Steele Jr., D. Lea, & C. H. Flood, *"Fast Splittable Pseudorandom Number Generators,"* *ACM OOPSLA '14*, pp. 453–472, 2014, [DOI: 10.1145/2660193.2660195](https://doi.org/10.1145/2660193.2660195) (SplitMix64 mixing).
