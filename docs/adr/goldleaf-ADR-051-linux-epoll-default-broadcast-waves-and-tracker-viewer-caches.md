# goldleaf-ADR-051: Linux `epoll` Default Transport, Tuned Opt-In `io_uring`, Tick-Coalesced Broadcast Waves, and Per-Chunk Tracker Viewer Caches

- **Status:** Accepted (Implemented)
- **Date:** 2026-12-13
- **Governing Context:** `GoldLeaf` (`:GoldLeaf:folia-server`), `goldleaf-ADR-001`, `goldleaf-ADR-009`, `goldleaf-ADR-013`, `goldleaf-ADR-019`, `goldleaf-ADR-021`, `goldleaf-ADR-025`, `goldleaf-ADR-039`, `ADR-115`, `S-001..S-005`, `F-001..F-003`.

---

## Context

Crowded-hub and high-population survival profiling (`SCORECARD.md` Metrics 1–3: `256+` players, `2,400+` tracked entities, dense hubs and border crossings) revealed four coupled CPU, syscall, and allocation bottlenecks in `goldleaf-ADR-009`'s entity-tracker and Netty broadcast path that were optimized incrementally across patches `0051`, `0052`, `0053`, `0055`, and `paper-patches/0017`:

1. **Linux `io_uring` Transport Default vs. Tuned Opt-In (`0051`):**
   - Stock Paper/Folia `26.3` selected Netty `io_uring` by default whenever `IoUring.isAvailable()`, using Netty's small default submission/completion rings that suffer completion-queue overflow and higher CPU variance on older Linux kernels or bursty Minecraft packet fan-out.
   - Switching Linux hosts to **Netty `epoll` by default** while providing an explicit opt-in **`-DPaper.enableIoUring=true`** path configured with `DEFAULT_IO_URING_RING_SIZE = 2048` and `DEFAULT_IO_URING_CQ_SIZE = 32768` (plus clean fallback to `ringSize`-only on kernels without `IORING_SETUP_CQSIZE`) eliminates surprise kernel/CQ regressions while preserving high-throughput `io_uring` tuning for verified Linux kernels.
2. **Per-Packet Cross-Thread Netty Wakeups & Shared Broadcast Serialization (`0051`, `0052`, `EventLoopBroadcastWave`, `SharedBroadcastPacketEncoder`):**
   - Even with `SharedBroadcastPacketEncoder` (`goldleaf-ADR-009`), dispatching individual entity-movement/metadata packets to each `EventLoop` per entity incurred `O(entities * eventLoops)` cross-thread task submissions and `writeAndFlush` syscalls every tick, while the initial threshold (`entity-tracker-shared-broadcast-threshold = 8`) missed medium crowds (`4..7` viewers).
   - Framing eligible entity packets once per tick into a reusable read-only slab and coalescing per-EventLoop delivery inside `PaperNetworkSpi#beginTrackerTickBroadcastBatch()` / `endTrackerTickBroadcastBatch()` via immutable `EventLoopBroadcastWave` tasks (with group-exclude bulk `ByteBuf#writeBytes` runs and per-viewer unshared `refCnt == 1` buffers for in-place `CipherEncoder` safety) collapses tick-to-Netty wakeups to `O(eventLoops)` per tick.
3. **Redundant Per-Entity `isChunkTracked`, `isTickThreadFor`, and `CraftPlayer#canSee` Checks (`0052`, `0053`, `paper-patches/0017`, `TrackerChunkViewerCache`):**
   - In `ChunkMap.TrackedEntity#moonrise$tick`, every entity in a chunk re-ran `ChunkMap#isChunkTracked` (`LongOpenHashSet#contains`), `TickThread#isTickThreadFor`, `getSendViewDistance`, and `CraftPlayer#canSee` (which unconditionally allocated/probed `invertedVisibilityEntities`) for every nearby viewer.
   - Caching tick-scoped flat viewer snapshots per chunk in Layer 1 `TrackerChunkViewerCache` (owned by `RegionizedWorldData`, cleared in `finally`, reset in `resetForPool()`), storing an epoch-invalidated `isChunkTracked` bitset on `NearbyPlayers.TrackedChunk` (`0053`, invalidated on every `sentChunks` add/remove), and adding non-allocating `CraftPlayer#goldleaf$hasInvertedVisibility()` / `goldleaf$canSeeByUuid(UUID, boolean)` (`paper-patches/0017`) eliminates redundant per-entity viewer lookups with 100% vanilla visibility parity.
4. **Repeated `seenBy` Crowd Traversal & Unchanged-Crowd Broadcast Cache (`0055`):**
   - Entities sharing an unchanged verified chunk crowd still rebuilt viewer lists and re-checked crowd membership on every broadcast. Extending `ChunkMap.VersionedSeenBySet` with `goldleaf$broadcastCache`, `goldleaf$markVerifiedChunk(...)`, `goldleaf$clearVerifiedChunk()`, and `goldleaf$getVerifiedChunkIfCurrent()` (invalidated atomically on every `add`, `remove`, `clear`, `removeIf`, and `Iterator#remove`) lets `SharedBroadcastPacketEncoder` emit group-exclude wave runs in `O(1)` when the crowd has not changed.

---

## Decision

GoldLeaf standardizes its Linux network transport selection, tick-coalesced entity broadcast wave engine, and per-chunk tracker visibility caches as a coupled Layer 1 + Layer 2 architecture (superseding `goldleaf-ADR-009` §2.2's `io_uring`-first transport preference and lowering the default shared broadcast threshold from `8` to `2`):

1. **Linux `epoll` Default & Tuned Opt-In `io_uring` (`0051`):**
   - `EventLoopGroupHolder#remote` **shall** select `EPOLL` by default on Linux when native transport is allowed, selecting `IO_URING` only when `-DPaper.enableIoUring=true` and `-DPaper.disableIoUring` is not set (`isIoUringOptedIn()`).
   - `EventLoopGroupHolder#createIoUringIoHandlerFactory()` **shall** configure `DEFAULT_IO_URING_RING_SIZE = 2048` (`io.netty.iouring.ringSize`) and `DEFAULT_IO_URING_CQ_SIZE = 32768` (`io.netty.iouring.cqSize`), falling back to `ringSize`-only when `IoUringIoHandlerConfig#setCqSize` throws `UnsupportedOperationException` on older kernels (`S-004`).
2. **Tick-Coalesced Entity Broadcast Waves (`0051`, `0052`, `PaperNetworkSpi`, `SharedBroadcastPacketEncoder`, `EventLoopBroadcastWave`):**
   - `PaperNetworkSpi` exposes Layer 1 `beginTrackerTickBroadcastBatch()` and `endTrackerTickBroadcastBatch()` bracketed around `ChunkMap#newTrackerTick()` in `try/finally` (`S-002`, `S-004`).
   - `GoldLeafConfig.Network#entityTrackerSharedBroadcastThreshold` defaults to **`2`** (`0` disables, else `>= 2`; validated fail-closed).
   - `SharedBroadcastPacketEncoder` pre-frames eligible entity packets once into a per-tick read-only slab and submits immutable `EventLoopBroadcastWave` tasks (supporting both group-exclude bulk runs and individual viewer delivery lists in strict ascending FIFO order) to each touched Netty `EventLoop`. Each viewer receives an unshared direct `ByteBuf` (`refCnt == 1`) so downstream in-place `CipherEncoder` AES-CFB8 encryption never aliases shared memory (`S-001`), and all buffers are released in `finally` on inactive channels or exceptions (`S-002`). Connections with per-player packet interceptors always bypass shared framing (`S-004`).
3. **Layer 1 `TrackerChunkViewerCache`, Cached `TrackedChunk` Bitset & Fast `CraftPlayer` Visibility (`0052`, `0053`, `paper-patches/0017`):**
   - `TrackerChunkViewerCache` (Layer 1 `io.papermc.paper.spi`, zero `dev.leafcraft.goldleaf.*` imports) builds tick-scoped flat `ChunkViewerSnapshot`s per chunk, computes viewer AABBs and `minViewDistBlocks` for `O(1)` unchanged-crowd skips, clears all `ServerPlayer` / `ServerPlayerConnection` references in `clear()` inside `newTrackerTick()`'s `finally` block, and resets cleanly in `resetForPool()` (`S-002`, `F-001`).
   - `NearbyPlayers.TrackedChunk` (`0053`) caches per-chunk `isChunkTracked` bitsets keyed by `(updateCount, goldleaf$sentChunksEpoch, playerCount)`, invalidated on every `RegionizedPlayerChunkLoader` `sentChunks` add/remove (`goldleaf$markSentChunksChanged`) and cleared when `VIEW_DISTANCE` empties (`goldleaf$invalidateTrackedCache`, `S-002`).
   - `CraftPlayer` (`paper-patches/0017`) exposes `goldleaf$hasInvertedVisibility()` and `goldleaf$canSeeByUuid(UUID, boolean)` for zero-allocation vanish checks while preserving `SPIGOT-7312` self-visibility and exact `canSee(Entity)` parity.
4. **Mutation-Versioned `VersionedSeenBySet` Broadcast Cache (`0055`):**
   - `ChunkMap.VersionedSeenBySet` clears `goldleaf$broadcastCache` and `goldleaf$verifiedChunk` on every mutating operation (`add`, `remove`, `clear`, `removeIf`, `Iterator#remove`) via `goldleaf$onMutated()`. This prevents stale crowd broadcasts and retained chunk references after teardown (`S-001`, `S-002`).

---

## Invariants & Requirements

| Req ID | Invariant (`shall` / `shall not`) | Locked Default / Bound | Verification Test(s) |
|---|---|---|---|
| `REQ-GL-NET-009` | Linux native transport defaults to `epoll` with opt-in tuned `io_uring` (`ringSize = 2048`, `cqSize = 32768`, old-kernel fallback); tracker ticks bracket `PaperNetworkSpi#beginTrackerTickBroadcastBatch` / `endTrackerTickBroadcastBatch` in `finally`; `EventLoopBroadcastWave` emits unshared `refCnt == 1` per-viewer buffers in strict FIFO with `S-002` cleanup; `TrackerChunkViewerCache`, `TrackedChunk` bitset, `VersionedSeenBySet` verified chunk cache, and `CraftPlayer` inverted-visibility fast paths preserve exact vanilla visibility and clear all player/chunk references at tick end and pool reset. | `entityTrackerSharedBroadcastThreshold = 2`; `DEFAULT_IO_URING_RING_SIZE = 2048`; `DEFAULT_IO_URING_CQ_SIZE = 32768`; `Paper.enableIoUring` opt-in | `BroadcastPacketEncoderTest`, `TrackerChunkViewerCacheTest`, `ConnectionIoUringDisconnectTest` |

## Invariants & Prohibitions

- **GOAL-GL-051-1 (Linux `epoll` Default & Tuned Opt-In `io_uring`):** `EventLoopGroupHolder` selects `epoll` by default on Linux and restricts `io_uring` to explicit `-DPaper.enableIoUring=true` with `ringSize = 2048` / `cqSize = 32768` and `UnsupportedOperationException` fallback on kernels without `IORING_SETUP_CQSIZE`.
- **GOAL-GL-051-2 (Tick-Coalesced Per-EventLoop Broadcast Waves):** `PaperNetworkSpi#beginTrackerTickBroadcastBatch()` and `PaperNetworkSpi#endTrackerTickBroadcastBatch()` bracket tracker ticks so `SharedBroadcastPacketEncoder` coalesces pre-framed packets into immutable `EventLoopBroadcastWave` runs with unshared per-viewer buffers (`S-001`, `S-002`).
- **GOAL-GL-051-3 (Zero-Leak Per-Chunk Viewer & Verified-Crowd Caches):** `TrackerChunkViewerCache#clear()` and `TrackerChunkViewerCache#resetForPool()` clear all `ServerPlayer`/`ServerPlayerConnection` references; `TrackedChunk` invalidates its cached `isChunkTracked` bitset on every `sentChunks` mutation and chunk empty; `VersionedSeenBySet` invalidates `goldleaf$broadcastCache` and `goldleaf$verifiedChunk` on every set mutation.
- **PROHIBIT-GL-051-1 (Strict Layer 1 SPI Isolation):** `TrackerChunkViewerCache` and `PaperNetworkSpi` in `io.papermc.paper.spi` shall never import `dev.leafcraft.goldleaf.*` internals (`GL-PATCH-001`). [forbid-pattern: import dev.leafcraft.goldleaf in GoldLeaf/folia-server/src/main/java/io/papermc/paper/spi/**]
- **PROHIBIT-GL-051-2 (No Defensive `seenBy` `ArrayList` Churn on Broadcast Paths):** `dev.leafcraft.goldleaf.network` broadcast encoders shall not reintroduce `new ArrayList<>(seenBy)` defensive copies on per-tick entity broadcast paths. [forbid-pattern: new ArrayList<>(seenBy) in GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/**]

```adr-contract
contract_version: 1
scope:
  - "GoldLeaf/folia-server/src/main/java/io/papermc/paper/spi/**"
  - "GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/**"
  - "GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/config/**"
  - "GoldLeaf/folia-server/minecraft-patches/features/**"
  - "GoldLeaf/folia-server/paper-patches/features/**"
require:
  - symbol: "PaperNetworkSpi#beginTrackerTickBroadcastBatch() -> void"
  - symbol: "PaperNetworkSpi#endTrackerTickBroadcastBatch() -> void"
  - symbol: "EventLoopBroadcastWave#run() -> void"
  - symbol: "TrackerChunkViewerCache#clear() -> void"
  - symbol: "TrackerChunkViewerCache#resetForPool() -> void"
  - symbol: "SharedBroadcastPacketEncoder#createDefault() -> SharedBroadcastPacketEncoder"
  - symbol: "GoldLeaf/folia-server/minecraft-patches/features/0050-GoldLeaf-tickless-scheduling-broadcast-waves-and-hot.patch#DEFAULT_IO_URING_RING_SIZE"
  - symbol: "GoldLeaf/folia-server/minecraft-patches/features/0050-GoldLeaf-tickless-scheduling-broadcast-waves-and-hot.patch#DEFAULT_IO_URING_CQ_SIZE"
  - symbol: "GoldLeaf/folia-server/minecraft-patches/features/0050-GoldLeaf-tickless-scheduling-broadcast-waves-and-hot.patch#goldleaf$isTrackedCacheValid"
  - symbol: "GoldLeaf/folia-server/minecraft-patches/features/0050-GoldLeaf-tickless-scheduling-broadcast-waves-and-hot.patch#goldleaf$markVerifiedChunk"
  - symbol: "GoldLeaf/folia-server/paper-patches/features/0015-GoldLeaf-fast-inverted-visibility-check-on-CraftPlay.patch#goldleaf$hasInvertedVisibility"
  - test_binding:
      goal: "GOAL-GL-051-2"
      tests: ["BroadcastPacketEncoderTest", "TrackerChunkViewerCacheTest", "ConnectionIoUringDisconnectTest"]
forbid:
  - import:
      from: "GoldLeaf/folia-server/src/main/java/io/papermc/paper/spi/**"
      to: ["dev.leafcraft.goldleaf.*"]
  - pattern:
      in: "GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/**"
      pattern: "new ArrayList<>(seenBy)"
```

---

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Keep Netty `io_uring` as Linux default without opt-in** | Default Netty ring/CQ sizes and older Linux kernel behavior caused higher tail latency and CQ pressure than `epoll`; making `epoll` default while shipping tuned opt-in `io_uring` (`2048`/`32768`) gives safe defaults and an explicit high-end path. |
| **Share a single retained `ByteBuf` slice across encrypted viewers** | Netty's in-place `CipherEncoder` AES-CFB8 mutates buffer contents during write; aliasing a shared buffer across multiple encrypted connections corrupts cipherstreams (`S-001`). Giving each viewer an unshared `refCnt == 1` buffer inside `EventLoopBroadcastWave` eliminates aliasing while keeping single-pass packet serialization. |
| **Cache `ServerPlayer` references across ticks inside `TrackedChunk`** | Risks memory retention across disconnects and region splits (`S-002`, `F-001`). Storing only primitive epoch/bitset state in `TrackedChunk` and clearing `TrackerChunkViewerCache` in `newTrackerTick()`'s `finally` block guarantees zero cross-tick player retention. |

---

## Consequences

- **Positive:**
  - Eliminates `O(entities * eventLoops)` Netty wakeups and redundant per-entity `isChunkTracked`/`canSee` checks on crowded hubs and high-population SMPs (`SCORECARD.md` Metrics 1–3).
  - Stabilizes Linux default networking on `epoll` while keeping a tuned, kernel-fallback-safe `io_uring` opt-in.
  - Keeps Layer 1 tracker viewer caching (`TrackerChunkViewerCache`, `0052`, `0053`, `0055`, `paper-patches/0017`) cleanly structured for upstream Paper/Moonrise extraction (`UPSTREAM_CANDIDATES.md` `P-04`, `P-10`, `P-12`).
- **Negative / Trade-offs:**
  - Requires strict `finally` bracketing of `beginTrackerTickBroadcastBatch`/`endTrackerTickBroadcastBatch` and `TrackerChunkViewerCache#clear()`, plus exact `sentChunks` invalidation hooks on every `RegionizedPlayerChunkLoader` add/remove path.

---

## References

- `GoldLeaf/folia-server/minecraft-patches/features/0050-GoldLeaf-tickless-scheduling-broadcast-waves-and-hot.patch`
- `GoldLeaf/folia-server/minecraft-patches/features/0051-GoldLeaf-hotspot-access-pattern-optimizations-O-1-or.patch`
- `GoldLeaf/folia-server/paper-patches/features/0015-GoldLeaf-fast-inverted-visibility-check-on-CraftPlay.patch`
- `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/EventLoopBroadcastWave.java`
- `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/SharedBroadcastPacketEncoder.java`
- `GoldLeaf/folia-server/src/main/java/io/papermc/paper/spi/TrackerChunkViewerCache.java`
- `GoldLeaf/folia-server/src/main/java/io/papermc/paper/spi/PaperNetworkSpi.java`
- `GoldLeaf/docs/UPSTREAM_CANDIDATES.md` (`P-04`, `P-10`, `P-12`)
- Related ADRs: `goldleaf-ADR-001`, `goldleaf-ADR-009`, `goldleaf-ADR-013`, `goldleaf-ADR-021`, `goldleaf-ADR-039`
- External Literature, Specifications & Libraries:
  - Linux manual page [`epoll(7)`](https://www.kernel.org/doc/man-pages/online/pages/man7/epoll.7.html).
  - J. Axboe, *"Efficient IO with `io_uring`,"* Linux Kernel `5.1+`, 2019 ([kernel.dk/io_uring.pdf](https://kernel.dk/io_uring.pdf)).
  - [`netty/netty`](https://github.com/netty/netty) (Apache-2.0; native Linux `epoll` and `io_uring` transports).

---

## Amendment: `BroadcastLodController` Tier-A `O(1)` Ring-1 Fast-Pass & Threshold Alignment (2026-12-13)

- **Empirical Trigger (`bamboo` `v7` `400p` JFR + Suite 2/3 A/B):** With `broadcast-lod-enabled = true` and `broadcast-lod-enter-viewers = 128`, `SharedBroadcastPacketEncoder#tryBroadcastFastPath` routed all cosmetic movement/rotation/motion packets into `O(N²)` `tryBroadcastWithLod` ahead of Tier A `O(1)` `tryBroadcastVerifiedGroup`, consuming `32.0%` (`313/979` samples) of the region tick and `2.8×` more Netty IO (`574` vs `204` samples) even when MSPT was `8 ms` (`1,200p` 8-region) or all viewers lay inside Ring 1 (`<= 24b`, zero drops). Disabling LOD on the exact same `b_s2_4c8t_goldleaf` world restored `400p` from `25.18–29.60 ms` to `17.53 ms` (`0.81c`) and `600p` from `50.81 ms` to `35.00 ms` (`1.72c`).
- **Architectural Refinement (`BroadcastLodController`, `SharedBroadcastPacketEncoder`, `GoldLeafConfig`, `S-001`, `S-002`):**
  1. Expose `BroadcastLodController#ring1RadiusSq()` and `ring2RadiusSq()` and compute each verified chunk crowd's horizontal viewer AABB (`minViewerX..maxViewerZ`) once per tick inside `WaveViewerGroup` (reset in `clearRefs()`, zero retained player refs, `S-002`).
  2. In `SharedBroadcastPacketEncoder#tryBroadcastFastPath`, when `lodActive` and a verified full-chunk crowd guarantees zero decimated viewers and zero Ring-2 position-sync splits (either `group.isWithinHorizontalRadiusSq(ex, ez, combatPinned ? ring2RadiusSq : ring1RadiusSq)` or a stateless packet on a `ring2Due && ring3Due` tick), bypass `tryBroadcastWithLod` and dispatch via `O(1)` Tier A `tryBroadcastResolvedGroup` (`S-001`).
  3. Raise default `network.broadcast-lod-enter-viewers` from `128` to `512` and `network.broadcast-lod-exit-viewers` from `96` to `384` (keeping `broadcast-lod-enabled = true` and `broadcast-lod-enter-mspt = 30.0`), keeping unpressured `150p–400p` crowds at lossless `20 Hz` on Tier A while engaging `CROWD_LOD` under genuine MSPT pressure or `512+` spread crowds.
  4. Verified by `BroadcastLodControllerTest`, `BroadcastPacketEncoderTest`, and live `bamboo` Suite 2/3 benchmarks.

---

## Amendment (2026-12-22): Full Region-Tick Broadcast Wave Batching, Survival Packet Eligibility, `O(delta_P)` Tracker Cache, and Waypoint Fast-Path (`0086`)

Live `bamboo` `CCD0` (`8c/8G`) mixed-survival JFR profiles (`jfr_dispersed_1200p.jfr`, `jfr_single_700p.jfr`) identified four remaining hot paths:

1. **Per-Viewer Serialization of Survival Action Packets:** `ClientboundSetEquipmentPacket` (`52` Netty IO JFR samples in `1200p` dispersed, `17` in `700p` single), `ClientboundAnimatePacket`, `ClientboundSwingAnimationPacket`, `ClientboundHurtAnimationPacket`, `ClientboundDamageEventPacket`, and `ClientboundUpdateAttributesPacket` bypassed `SharedBroadcastPacketEncoder#isEligiblePacket`, forcing `300x-500x` Netty `PacketEncoder.encode` calls per event. Furthermore, these packets fire inside `MinecraftServer#tickServer()` (`PLAYER_PACKET_PROCESSING` and `ENTITY_SCHEDULER_TICK`) and `level.tick()` outside `ChunkMap#newTrackerTick()`, where `batch.depth == 0` triggered per-packet Netty pipeline re-walks and uncoalesced `prependerCtx.writeAndFlush()` bursts that starved login/configuration handshakes.
2. **Full `O(P)` `isChunkTracked` Re-Probing on `VIEW_DISTANCE` Deltas:** Any player entering or leaving `NearbyPlayers.TrackedChunk` invalidated `goldleaf$isTrackedCacheValid`, forcing `O(P)` `LongOpenHashSet.contains` probes across all viewers.
3. **`ServerWaypointManager` Cross-Region No-Op Scheduling and Sub-Block Dirty Churn:** `flushDirtyForRegion` scheduled `O(N_other * N_dirty)` cross-region `EntityScheduler` tasks for `Entity` transmitters that `createConnectionWithMap`/`updateConnectionWithMap` immediately rejected on `!TickThread.isTickThreadFor(e)`, and `ServerChunkCache#move` marked `paper$waypointDirty = true` on every sub-block movement and head rotation.
4. **Disconnecting-Player Untrack Overhead:** `ChunkMap#removeEntity` iterated `getLocalEntities()` instead of `trackerEntities` and `ServerEntity#removePairing` queued `ClientboundRemoveEntitiesPacket` to already-disconnected sockets.

**Decisions (`0086`, `PaperNetworkSpi`, `NetworkBootstrapRegistrar`, `SharedBroadcastPacketEncoder`, `TrackerChunkViewerCache`):**
- Expand `SharedBroadcastPacketEncoder#isEligiblePacket` to include the 6 viewer-independent survival action packets while keeping them `PACKET_CRITICAL` in `BroadcastLodController` and retaining per-channel `ConnectionInterceptorGuard` fallback (`S-004`).
- Wrap `PLAYER_PACKET_PROCESSING` through `tickChildren` inside `MinecraftServer#tickServer()` with `PaperNetworkSpi.beginTrackerTickBroadcastBatch()`, `refreshLocalPlayersForBroadcastBatch(localPlayers)`, and `endTrackerTickBroadcastBatch()` in `finally` (flushing after `tickChildren`'s `resumeFlushing()` to preserve `MC-308621` FIFO ordering, while flushing nested `newTrackerTick()` deferred jobs and clearing tracker-scoped groups on inner exit, `S-002`).
- Add `NearbyPlayers.TrackedChunk#goldleaf$canDeltaAdvanceAllTracked()` and probe only `GOLDLEAF_DELTA_ENTER` viewers in `TrackerChunkViewerCache#getOrBuild` when `cachedAllTracked == true` and `sentChunksEpoch` is unchanged (`S-001`, `S-004`).
- Separate `ServerPlayer.paper$waypointDirty` (block change) from `paper$waypointRxDirty` (chunk change or `>= 2.0b` move), add identity-guarded dense-slot lookup in `ServerWaypointManager.ReceiverConnections` with direct `ServerPlayer.paper$waypointConnections` cache (cleared on `removePlayer`/`breakAllConnections`, `S-002`), and skip no-op cross-region `EntityScheduler` scheduling for `Entity` transmitters.
- Iterate `worldData.trackerEntities.getRawDataUnchecked()` in `ChunkMap#removeEntity` and skip sending `ClientboundRemoveEntitiesPacket` in `ServerEntity#removePairing` when the player is already disconnected (`S-002`).

**Verification:** `:patchStaticAudit` PASS (`2269` hunks), `:folia-server:checkstyleMain` PASS, `ConnectionPacketRingTestSuite` + `GoldLeafThreadingTestSuite` PASS (`63` test classes), `critique_diff` `CLEAR`, and live `bamboo` `CCD0` (`8c/8G`) re-run (`m2gc3l3_dispersed_vd8_sd4.json`, `m2gc3l3_single_vd8_sd4.json`): `smp-dispersed` `1,000p` healthy (`998/1000`, `19.93 TPS`, `42.4 ms`, `5.92c`, `1.0 ms` p50 RTT) and cleared `1,600p` (`1,581/1,600`, `7,163.9 MiB` HWM); `smp-single` lifted healthy ceiling `300p -> 500p` (`500/500`, `19.91 TPS`, `47.9 ms`, `3.42c`, `0.5 ms` p50 RTT) and cleared `700p` (`700/700`, `0.5 ms` p50 RTT) with `0` errors, `0` timeouts, `0` Full GCs, and `0` watchdogs.

---

## Amendment (2026-12-22): Crowd Waypoint Coalescing, Encode-Once Waypoint Broadcast, Monotonic `sentChunksAdded`, and Spatial Grid Wiring (`0087`)

Live `bamboo` `CCD0` (`8c/8G`) `M2-GC3l3` JFR profiles showed `ServerWaypointManager` (`522` samples in `1200p` dispersed, `230` in `700p` single) and `ChunkMap$TrackedEntity.goldleaf$tickWithSnapshot` (`600` samples in `1200p`, `249` in `700p`) as the top two remaining region-thread hotspots.

**Decisions (`0087`, `PaperNetworkSpi`, `BroadcastPacketEncoder`, `SharedBroadcastPacketEncoder`, `NetworkBootstrapRegistrar`, `TrackerChunkViewerCache`):**
- Add `ClientboundTrackedWaypointPacket` to `SharedBroadcastPacketEncoder#isEligiblePacket` (`PACKET_CRITICAL` in `BroadcastLodController`, per-channel `ConnectionInterceptorGuard` fallback preserved) and expose `PaperNetworkSpi#tryBroadcastToPlayers(Entity, ServerPlayer[], int, Packet)` backed by `SharedBroadcastPacketEncoder#tryBroadcastToPlayers` (encode once into `batch.framedSlab` / `EventLoopBroadcastWave` with per-channel fallback).
- In `ServerWaypointManager#flushDirtyForRegion`, coalesce steady-state player movement flushes for dense crowds (`localCount >= 64` with no dirty non-player waypoints) at `stride = Math.min(5, (localCount >> 6) + 1)` ticks (`10 Hz` `64-127p` down to `4 Hz` `256+p`), retaining dirty flags across skipped ticks while keeping joins, quits, untracks, and non-player waypoints immediate; broadcast standard `EntityBlockConnection` moves (`distManhattan <= 16`) via a single shared `ClientboundTrackedWaypointPacket` through `PaperNetworkSpi.tryBroadcastToPlayers`.
- Add monotonic `NearbyPlayers.TrackedChunk#goldleaf$markSentChunksAdded()` (no-op when `cachedAllTracked == true`, called on `RegionizedPlayerChunkLoader` `sentChunks.add` sites; unloads still unconditionally call `goldleaf$markSentChunksChanged()`), add `TrackerChunkViewerCache#ensureAllTrackedOrDeltaAdvance`, and wire the `32x32` 2D spatial grid fast path into `ChunkMap$TrackedEntity#goldleaf$tickWithSnapshot` (`S-001`, `S-002`, `F-001`).

**Verification:** `:patchStaticAudit` PASS (`2282` hunks, `0` errors, `0` warnings), `:folia-server:checkstyleMain` PASS, `ConnectionPacketRingTestSuite` + `GoldLeafThreadingTestSuite` PASS (`63` test classes), `critique_diff` `CLEAR`, and live `bamboo` `CCD0` (`8c/8G`) re-run (`m2gc3m_dispersed_vd8_sd4.json`, `m2gc3m_single_vd8_sd4.json`): `ServerWaypointManager` samples dropped `-61.1%` (`522 -> 203` at `1200p`) and `-68.7%` (`230 -> 72` at `700p`); `smp-dispersed` hit `1,000/1,000` at `20.00 TPS / 40.29 ms / 5.55c` (`180` healthy survival players/core), `1,199/1,200` at `18.49 TPS / 52.97 ms`, and cleared `1,600p` (`1,598/1,600`, `7,220.4 MiB` HWM); `smp-single` hit `500/500` at `20.00 TPS / 41.87 ms / 3.09c`, `600/600` at `18.70 TPS / 53.11 ms`, and cleared `700p` (`700/700`, `13.13 TPS / 75.92 ms`) with `0` errors, `0` timeouts, `0` Full GCs, and `0` watchdogs.

---

## Amendment (2026-12-22): Thread-Confined Wave State, `O(N_region)` Waypoints, and Uplink-Aware Broadcast LOD (`0088`)

Live `bamboo` `24c/48t` (`12` settlements, `1,200p-4,200p`) testing exposed three multi-region issues:

1. **Cross-Region `ChannelBroadcastState` Wave Slot Race (`4,200p` AIOOBE):** Storing mutable per-tick `waveEpoch`, `eventLoopSlot`, and `localViewerId` directly on connection-lifetime `ChannelBroadcastState` allowed concurrent region ticks touching a transitioning connection to corrupt another bucket's `localViewerId`, raising `ArrayIndexOutOfBoundsException` in `EventLoopBroadcastWave#run` (`Index 16 out of bounds for length 12`) and `EventLoopBucket#appendDeliveryForPacket` (`Index 64 out of bounds for length 64`).
2. **`O(N_world)` Cross-Region Waypoint Scheduling:** `ServerWaypointManager#untrackWaypoint`, `#trackWaypoint`, `#updateWaypoint`, `#remakeConnections`, and `#addPlayer` scanned all `3,000` global players/waypoints and scheduled `~2,750` foreign-region `EntityScheduler` lambdas per death/quit (`201` JFR samples).
3. **Dense-Town Combat Pinning and Uplink Telemetry:** `BroadcastLodController#isCombatOrVehiclePinned` expanded lossless Ring 1 to `64b` for any entity that swung within `100` ticks, preventing `CROWD_LOD` from pacing `250`-player towns (`4.5-5.1 Gbps` loopback TX at `3,000p`).

**Decisions (`0088`, `SharedBroadcastPacketEncoder`, `BroadcastLodController`, `GoldLeafConfig`):**
- Remove `waveEpoch`, `eventLoopSlot`, and `localViewerId` from `ChannelBroadcastState` (replacing with an immutable `stateHash`) and store per-tick `(eventLoopSlot, localViewerId)` mappings strictly thread-confined in `TrackerBatchState`'s open-addressed `(waveKeys, waveValues)` table (cleared on batch/slice reset, `S-002`). Unify `workerSliceMode` onto `getOrRegisterWaveViewer`, snapshot `groupPackedScratch` in `registerOrDeduplicateResolvedGroup`, and add fail-fast bounds checks in `EventLoopBucket#appendDeliveryForPacket`.
- Add `ReceiverConnections.lastRegionId` pruning on region change (`S-002`) plus a `nonPlayerWaypoints` set in `ServerWaypointManager`, confining `Entity` transmitter operations and `addPlayer` to current-region `localPlayers` (`O(N_region)`, zero foreign `EntityScheduler` lambdas).
- Add `GoldLeafConfig.Network#broadcastLodCombatPinRadius` (default `24`, preserving lossless `20 Hz` close combat without pinning `64b` towns) and `network.uplink-budget-mbps` (default `0`, engaging `CROWD_LOD` at `75%` / `severeLoad` at `90%` with `60%` exit from `SharedBroadcastPacketEncoder#totalWaveOutboundBytes()`, decimating distant `> 24b` `ClientboundSwingAnimationPacket` / `ClientboundAnimatePacket` under `severeLoad`).

**Verification:** `BroadcastPacketEncoderTest#concurrentRegionBatchesSharingChannelBroadcastStateNeverCorruptWaveViewerIds` (reproduced `EventLoopBroadcastWave.run:228` AIOOBE before fix, passes after), `BroadcastLodControllerTest#uplinkBudgetHysteresisCombatPinRadiusAndSevereSwingDecimation`, `:patchStaticAudit` PASS (`2294` hunks), `:folia-server:checkstyleMain` PASS, `critique_diff` `CLEAR`, and live `bamboo` `24c/48t` re-run (`m2gc3n_24c_12s_vd8_sd4.json`, `dispersed_24c_latest.log`: `0` AIOOBEs, `0` exceptions, `4,195/4,200` alive through `4,200p`).
