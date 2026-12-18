# goldleaf-ADR-036: Spatially-Aware Load-Balanced Placement, Live Lease Transfers, Crowd Offload & Declustered RAID Redundancy

- **Status:** Accepted (Implemented — Live Folia MSPT/P95/NVMe Heartbeats, `0x1E` Crowd Offload, `0x20` Auto-Rebalance & Cross-Seam Fencing Verified)
- **Date:** 2026-11-30 (Updated 2026-12-02)
- **Context:** GoldLeaf (`LeafCraftDev/GoldLeaf`), Quicksilver (`LeafCraftDev/Quicksilver`), `goldleaf-ADR-001` (Stage 4 Native Sharding), `goldleaf-ADR-034` (Disaggregated Sharded World Storage), `quicksilver-ADR-001` (Zero-Loading-Screen Seamless Proxy Routing), `leafshard-ADR-004`, `leafshard-ADR-005`, `S-002`, `S-004`, `S-005`.

---

## 1. Context & Problem Statement

`goldleaf-ADR-034` and `quicksilver-ADR-001` establish GoldLeaf's disaggregated storage and seamless proxy routing foundation: single-writer epoch-fenced region leases (`RegionShardFence` / `GoldLeafShardLeaseTable`), demand-driven local NVMe hydration (`0x19`/`0x1A` peer-first delta sync + `ColdRegionBlobStore` fallback), overlap-ring pinning, fail-closed LRU eviction, resident cross-shard player replicas (`CrossShardPlayerReplicaManager`), vanilla data parity (`BuiltInShardingDataContributors`, `BuiltInScoreboardSyncBridge`), and zero-loading-screen `ConnectedPlayer#connectSeamless` handoffs. While these **storage, visibility, and handoff primitives** are implemented and verified under crash-failover and rolling-upgrade E2E tests, six cluster-wide placement and operational gaps remain for multi-node (`N >= 3`) deployments:

1. **No Automated Primary Placement or Spatial Load Balancing:** Ownership of `32x32` `.lca` regions (each aligned `2x2` with `16x16` Folia sections) is assigned externally via `LSHD` `0x13` (`FRAME_LEASE_SYNC`). A naive load balancer that scatters regions across shards without spatial awareness turns compact territories into checkerboards, expanding the inter-shard seam perimeter from $O(\sqrt{K})$ to $O(K)$ and multiplying `0x10` dirty-voxel halo traffic, `0x18` subscriptions, player handoffs, and safety-ring NVMe duplication.
2. **No Live Lease-Transfer Choreography:** `GoldLeafShardLeaseTable` supports monotonic `leaseEpoch` advancement (`0x13`), but there is no deterministic live-transfer protocol to move an active hot region from an overloaded shard to a cooler neighbor without dropping in-flight block mutations, duplicating entity ticks, or exposing loading screens.
3. **Single-Shard Ceiling for Same-Area Crowds:** Spatial partitioning alone cannot scale past one shard's CPU and entity-tracker budget when hundreds of players congregate in the same `16x16` Folia section or `32x32` region (such as spawn hubs, PvP arenas, or live events).
4. **Global, Unscoped Overlap Pinning:** `ShardedColdStorageCoordinator#isPinnedOverlapRegion` pins a local `.lca` file if *any* active remote lease exists within `overlap-ring-regions`, without verifying that the local shard owns an adjacent region. In a 4+ node cluster, non-adjacent shards retain pinned copies of seams they do not border, inflating local NVMe consumption.
5. **Failover Load Concentration & Cold-Hydration Latency:** Without coordinated replica placement, losing a shard either dumps `100%` of its regions onto a single buddy node (a `+100%` load spike risking cascade failure) or forces surviving shards to hydrate cold `.lca` files from `ColdRegionBlobStore` on empty local NVMes during an active outage.
6. **Static Peer Wiring, Single-Proxy Bottleneck & Geo-Locale Misplacement:** Adding or removing a shard currently requires editing static peer lists in `config/goldleaf.yml` and `quicksilver.toml` across existing nodes, running a single `Quicksilver` instance leaves the ingress proxy as a scaling/availability bottleneck, and selecting shards without geographic `localeGroup` awareness can assign an `EU` or `APAC` player's unleased wilderness region to a distant `NA` shard (adding `80–160 ms` of trans-oceanic RTT).

---

## 2. Core Principle: Balanced Multi-Objective Placement & Decoupled Redundancy

Multi-node Minecraft sharding shall balance **six competing goals simultaneously** without sacrificing any single dimension:

| Sharding Goal | Primary Mechanism | Storage & Bandwidth Trade-Off | Preserved Guarantees |
|---|---|---|---|
| **Data Efficiency** | Neighbor-scoped `isPinnedOverlapRegion`, **Overlap-as-Replica**, **Offload-as-Replica**, and **Declustered RAID-1** (`RF = 2`) | Bounds hot+warm local NVMe overhead to $2\times$ ($0$ extra copies on borders and hot crowd sections); optional Reed-Solomon cold archive ($1.25\times$–$1.5\times$) | Single-writer `ColdRegionBlobStore` (`goldleaf-ADR-034`), fail-closed LRU eviction (`S-004`) |
| **Spatial Load Balance** | Compact contiguous territories with perimeter-penalized migration (`Cost = alpha * LoadImbalance + beta * SeamPerimeter`) | Keeps seam perimeter $O(\sqrt{K})$, minimizing `0x10` halo sync, `0x18` subscriptions, and player seam crossings | Folia region-thread locality and `0x1D` off-tick load telemetry (`S-005`) |
| **Smooth Live Lease Transfers** | 4-state **Pre-Warm Atomic Cutover** (`PRE_WARM` -> `QUIESCE` -> `EPOCH_CUTOVER` -> `HANDOFF_DRAIN`) | Short off-tick `0x19`/`0x1A` pre-warm plus bounded quiesce window (`lease-transfer-quiesce-timeout-ms`) | Zero loading screens (`quicksilver-ADR-001`), promote/demote-in-place (`0x1C`), zero duplicate ticks (`S-004`) |
| **Same-Area Crowd Scale** | **Shared-World Crowd Offload** (`0x1E` `FRAME_CROWD_OFFLOAD_SYNC`) with 3-plane traffic separation, FPS `Rewind with Defense-Cancel` (`0x12`), and 3-ring kinematic LOD | Linear $O(P)$ client/WAN bandwidth (`32 KiB/s` cap) + $O(K)$ switch PPS via star-aggregator batching; `0` extra NVMe copies via Offload-as-Replica | Shared world visibility, fair split-load combat (`0x12`), vanilla block consistency (`0x17`), vanilla data parity (`BuiltInShardingDataContributors`, `BuiltInScoreboardSyncBridge`) |
| **Balanced Crash-Failover Safety** | Weighted Rendezvous Hashing (HRW) declustered RAID-1 mirrors + automatic `epoch + 1` takeover | Spreads failover load $\approx \frac{1}{N-1}$ across survivors from warm local `.lca` mirrors; transparent `ColdRegionBlobStore` fallback | Monotonic epoch fencing (`GoldLeafShardLeaseTable`, `QuicksilverShardRouter`), `S-002`/`S-004`/`S-005` |
| **Zero-Touch Elastic & Multi-Proxy Scaling** | Multi-seed join (`sharding.join[]` + `cluster-secret` -> `0x1D`/`0x1F`), active-active `M >= 2` `Quicksilver` proxies, auto-derived `capacityWeight`, and geo-localized `localeGroup` affinity (`leafshard-ADR-005`) | Zero manual map splitting, file copying, or peer-list edits; `$O(1/N)$` HRW mirror remap; same-PoP routing keeps `0x10`/`0x1C` on local LAN | Authenticated membership (`S-004`), heterogeneous hardware support, zero-downtime shard/proxy scale-in (`0x14`/`0x15` & `TransferPacket`) |

Pure RAID striping on *primary* region ownership is unsuitable for Minecraft because scattering adjacent chunks across hosts destroys spatial locality and turns normal player movement into constant shard handoffs. Conversely, pure spatial clustering on *redundancy* concentrates failover load onto immediate neighbors, and spatial splitting alone cannot scale a single crowded `16x16` section.

GoldLeaf therefore separates placement into five cooperating roles:

| Tier | Placement Pattern | Storage Overhead | Primary Goal |
|---|---|---|---|
| **Primary (active write lease)** | Compact, load-balanced spatial territories (perimeter-penalized + Pre-Warm Atomic Cutover) | $1\times$ | Minimize seam perimeter, player handoffs, and `0x10`/`0x18` halo traffic |
| **Border safety rings (hot standby)** | **Overlap-as-Replica** (adjacent foreign shard) | **$0$ extra copies** | Reuse the neighbor's existing `0x18` safety-ring NVMe cache as the region's RAID-1 mirror |
| **Same-area crowd offload (hot overflow)** | **Shared-World Crowd Offload** + **Offload-as-Replica** | **$0$ extra copies** | Scale player-dense sections across multiple shards while reusing the offload shard's warm `.lca` copy as a RAID-1 mirror |
| **Interior regions (warm standby)** | **Declustered RAID-1** (Weighted Rendezvous Hashing) | $+1\times$ ($RF = 2$ total) | Spread failover load evenly ($\approx \frac{1}{N-1}$ per survivor) with warm local `.lca` copies |
| **Cold archive (optional NAS-less mode)** | **RAID-5 / RAID-6 Erasure Coding** (Reed-Solomon $(k, m)$) | $1.25\times$–$1.5\times$ | Optional peer-only durability replacing shared NFS/CephFS/S3 `cold-store-dir` for evicted cold blobs |

### 2.1 Unified Data-Plane Architecture (Single-Engine Invariant)

Because authoritative write-lease ownership is decoupled from player hosting and observation, a cross-region border seam, a same-region crowd-offload hotspot, a `PRE_WARM` live lease-transfer target, and an interior RAID-1 mirror are all topologically identical: each is a **non-writer subscriber to `(worldId, regionX, regionZ)`**. GoldLeaf and Quicksilver shall therefore use **one unified data-plane system per capability** rather than separate parallel engines for cross-region versus same-region views:

| Capability | Cross-Region / Cross-Server View | Same-Region / Crowd-Offload View | Single Unified System |
|---|---|---|---|
| **Cross-Server Player Visibility** | Player A in `r.0.0` (`shard-a`) sees Player B in `r.1.0` (`shard-b`) across a border seam | Player A (`shard-a` primary) and Player B (`shard-b` offload) stand in the same `r.0.0` section | `CrossShardPlayerReplicaManager` + `0x1C` (`24-byte` quantized kinematics, 3-ring LOD, `32 KiB/s` cap, promote/demote-in-place) |
| **World & Chunk Sync** | Neighbor shard caches border halo chunks and ingests border block edits | Offload shard caches the hot region and ingests live block edits (same path used by `PRE_WARM` targets and HRW mirrors) | `0x18` subscriptions + `0x19`/`0x1A` `.lca` delta sync + `0x10` coalesced dirty voxels + `LcaRegionStorageProvider` single-writer write fence |
| **Block Edits & Combat** | Player reaches across a region border to edit a block or attack a player on another shard | Player on an offload shard edits a block or attacks a player in the same section | `0x17` optimistic block intent (primary reconciles/rolls back) + `0x12` FPS `Rewind with Defense-Cancel` |
| **Player Transfers** | Walking across a spatial border seam | Crowd-offload spillover/drain-back or live lease-transfer `HANDOFF_DRAIN` | `0x14`/`0x15` inline player-state snapshot + `QuicksilverShardRouter` `ConnectedPlayer#connectSeamless` (`startConfigCount == 0`) |
| **Local NVMe Pinning & Failover Mirrors** | Border neighbor (`Overlap-as-Replica`) | Active offload shard (`Offload-as-Replica`) + interior HRW backup (`Declustered RAID-1`) | `ShardedColdStorageCoordinator#isPinnedOverlapRegion` + `ShardPlacementPolicy` + `0x13` (`epoch + 1`) takeover |

The data plane shall remain identical across all modes; only three control-plane policies vary by context:

1. **Routing Lookup (`QuicksilverShardRouter`):** Standard spatial regions resolve `(worldId, sectionX, sectionZ) -> 1 primaryShardId` via `0x13`; hot crowd sections attach an overflow list `[offloadShardIds]` to that same `0x13` lease via `0x1E`.
2. **Kinematics Fanout Mode (`0x1C`):** On a 2-shard border seam (`K = 2`), direct peer delivery and `STAR_AGGREGATOR` collapse to the same single hop; on a multi-shard hotspot (`K > 2`), the same `0x1C` codec routes through the Primary/aggregator (or `LAN_MULTICAST`) to hold switch PPS at $O(K)$.
3. **Handoff Trigger Condition (`0x14`):** Border crossings trigger on spatial deadband hysteresis (`32` blocks), whereas live lease transfers and crowd scale-down trigger explicitly on `0x13` (`EPOCH_CUTOVER`) or `0x1E` drain — both executing the exact same `0x14`/`0x15` handoff path. *(Current implementation boundary: explicit `Entity#teleportAsync` calls into remotely leased sections currently arrive locally and rely on post-arrival `ServerPlayer#doTick()` handoff; upfront `Entity#teleportAsync` remote-leased interception bypassing deadband hysteresis and local destination chunk loads is tracked in [`GoldLeaf/docs/ROADMAP.md`](../ROADMAP.md) Post-GA Track A.)*

---

## 3. Decision

### 3.1 Compact Spatial Primary Placement & Perimeter-Penalized Load Balancing

1. **Deterministic Placement Policy (`ShardPlacementPolicy`) & Low-Load Consolidation:**
   - Primary ownership maps `(worldId, regionX, regionZ)` (and its constituent Folia sections) to compact contiguous territories across the active shard membership set $S$.
   - Under low load (e.g., a single player or small group when `static-territories` is empty and no shard exceeds rebalancing thresholds), `QuicksilverShardRouter#selectConsolidatedLowLoadShard` and `GoldLeafShardEngine#ensureAndRenewLocalLeases` consolidate explored sections onto one unsaturated same-`localeGroup` primary shard so gameplay stays on 1 JVM with zero unnecessary cross-shard seams or handoffs, while idle healthy peers stay warm as RAID-1 `.lca` (`0x19`/`0x1A`) and `0x15` failover/warm-reboot replicas.
   - When multiple shards are active under load or configured with `static-territories`, initial placement uses deterministic `4x4` super-region E-HRW (`Appendix A.3.2`) or static territory rules, ensuring `QuicksilverShardRouter` and all GoldLeaf peers converge on identical assignments without an external consensus service.
2. **Perimeter-Penalized Dynamic Rebalancing:**
   - When dynamic rebalancing is enabled (`rebalance-enabled: true`), `ShardPlacementPolicy#selectRebalanceCandidate` evaluates a joint cost objective across locally owned boundary sections:
     $$\text{Cost} = \alpha \cdot \text{LoadImbalance}(\text{MSPT}, \text{players}) + \beta \cdot \text{SeamPerimeter}$$
   - Migrations shall only transfer **boundary sections** adjacent to the receiving shard's existing territory (preserving contiguity and keeping seam length $O(\sqrt{K})$), except when seeding an underloaded peer that currently owns `0` sections (selecting a peripheral edge section with minimal added perimeter) or splitting an isolated hotspot island.
   - **Anti-Thrash & Combat Guards:** A primary migration shall require:
     - Sustained load delta exceeding `rebalance-mspt-delta` for at least `rebalance-hold-sec`;
     - Respecting per-section `rebalance-cooldown-sec` and skipping `static-territories` pins;
     - Deferring sections with active cross-seam combat (`0x12`) or active player-handoff bursts (`0x14`), and executing the ownership + `.lca` delta transfer via `0x20` Pre-Warm Atomic Cutover (`§3.2`).
3. **Peer Liveness, Geo-Locale & Load Telemetry (`LSHD` `0x1D` — `FRAME_SHARD_HEARTBEAT_LOAD`):**
   - Adds `FRAME_SHARD_HEARTBEAT_LOAD` (`0x1D`) to `GoldLeafShardPeerTransport` carrying `(nodeId, localeGroup, mcEndpoint, lshdEndpoint, membershipEpoch, msptMeanMicros, msptP95Micros, activePlayers, localRegionsOwned, nvmeFreeMb, capacityWeight, timestampMillis)` with CRC-32C and `cluster-secret` HMAC-SHA256 validation (`S-004`; exact binary layout in `Appendix A.1.2`).
   - Each shard computes a composite load score adapted from `leafshard-ADR-005` (`msptMean + 0.35 * msptP95 + 0.25 * activePlayers`, plus a `+100.0` saturation penalty once `activePlayers >= softPlayerCap` or `msptMean >= msptSoftCeiling`) and broadcasts `0x1D` off-tick on the peer transport scheduler (`S-005`) at `heartbeat-interval-ms` (default `2,000 ms`) to all peers and all active `Quicksilver` proxies in `0x1F`.

### 3.2 Live Lease-Transfer Choreography (Pre-Warm Atomic Cutover)

When perimeter-penalized rebalancing (`§3.1`) or an operator initiates a live lease transfer of a region (or constituent `16x16` Folia sections) from `sourceShard` to `targetShard`, both peers and `QuicksilverShardRouter` shall execute a deterministic 4-state **Pre-Warm Atomic Cutover** protocol over `LSHD` v1 frames (`0x18`/`0x19`/`0x1A`/`0x15`/`0x13`/`0x14` coordinated by the `0x20` control handshake in `Appendix A.1.5`) without displaying a client loading screen (`startConfigCount == 0`):

1. **`PRE_WARM` (Off-Tick Hydration & Replica Priming):**
   - `sourceShard` continues ticking the region authoritatively while `targetShard` registers an active `0x18` region subscription (`FRAME_REGION_SUBSCRIPTION`) and pulls the latest `.lca` chunk manifest and changed-chunk deltas via `0x19`/`0x1A` strictly off-tick (`S-005`).
   - `sourceShard` streams resident player kinematics (`0x1C`) and pre-warm player-state snapshots (`0x15` via `PlayerStateDictionaryCodec`, verified by CRC-32C and `0x16` ARQ) so `targetShard` primes `CrossShardPlayerReplicaManager` entries in advance.
   - If `targetShard` does not confirm pre-warm completion within `lease-transfer-prewarm-timeout-ms` (default `10,000 ms`), the transfer shall abort cleanly with zero impact on `sourceShard`.
2. **`QUIESCE` (Bounded Mutation Freeze & State Flush):**
   - On the region's Folia tick thread, `sourceShard` pauses new local block mutations and entity spawns in the transferring section(s), flushes all remaining `0x10` dirty-voxel batches and pending `0x11` scheduled block/fluid ticks to `targetShard`, and captures final authoritative player + companion snapshots (`BuiltInShardingDataContributors` advancements, stats, unmounted tamed/leashed companions, plus registered plugin `ShardStateContributor` payloads) over `0x15`.
   - `QUIESCE` shall be strictly bounded by `lease-transfer-quiesce-timeout-ms` (default `1,500 ms`).
3. **`EPOCH_CUTOVER` (Atomic Single-Writer Fence Flip):**
   - Once `targetShard` acknowledges the quiesced delta and final snapshots, `targetShard` and `sourceShard` commit `leaseEpoch = previousEpoch + 1` via `0x13` (`FRAME_LEASE_SYNC`) to all peers and `QuicksilverShardRouter`.
   - `GoldLeafShardLeaseTable` (`RegionShardFence`) flips single-writer ownership atomically: `LcaRegionStorageProvider` on `sourceShard` immediately ceases disk/cold-store writes for the transferred section(s), while `targetShard` becomes the sole authoritative writer (`S-004`).
4. **`HANDOFF_DRAIN` (Zero-Loading-Screen Player Migration):**
   - `sourceShard` emits `0x14` (`FRAME_PLAYER_HANDOFF`) to `QuicksilverShardRouter` for every player inside the transferred section(s). `QuicksilverShardRouter` executes `ConnectedPlayer#connectSeamless` (`quicksilver-ADR-001`), while `CrossShardPlayerReplicaManager` promotes each player's pre-warmed replica on `targetShard` and demotes the origin instance in place (`0x1C`), preserving zero despawn/respawn flicker.
   - Origin-side companion entities and temporary transfer buffers shall be discarded only after disconnect confirmation (`S-002`, `BuiltInShardingDataContributors`).

#### Abort, Rollback & Crash-Safety Rules (Fail-Closed `S-004`)

- **Abort Before `EPOCH_CUTOVER`:** If `PRE_WARM` or `QUIESCE` exceeds its timeout, or if `targetShard` drops `0x1D` heartbeats before `0x13` (`epoch + 1`) is committed, `sourceShard` shall immediately unquiesce the section at its original `leaseEpoch`, discard pending handoff buffers, release temporary `0x18` transfer state (`S-002`), and resume normal ticking with zero lost mutations and zero duplicate entity ticks.
- **Crash After `EPOCH_CUTOVER`:** Once `0x13` (`epoch + 1`) is broadcast, `targetShard` is the sole authoritative owner. Any stale `0x13` frame or write attempt from `sourceShard` carrying `leaseEpoch <= previousEpoch` shall be rejected fail-closed by `GoldLeafShardLeaseTable`, `LcaRegionStorageProvider`, and `QuicksilverShardRouter`. If `sourceShard` crashes mid-`HANDOFF_DRAIN`, `QuicksilverShardRouter` routes remaining players directly to `targetShard` via the already-committed `0x13` lease table.

#### Read-Only Halo Continuous Movement & Seamless Transfer UX

To ensure the read-only regionfile halo supports **view, continuous movement, and transfer** end-to-end across fenced Folia regions without invisible walls, stalls, or loading-screen flashes:

- **Non-Blocking Halo Chunk Queues & Immediate Cross-Region Send (`RegionizedPlayerChunkLoader`):** `loadingQueue` and `generatingQueue` defer still-hydrating chunks in fenced remote-leased halo sections so local chunks directly ahead of a moving player never head-of-line stall. Already-loaded `FULL` cross-seam halo chunks are transmitted immediately via `PlayerChunkSender.sendChunk` on the player's tick thread (preventing stalls in `queueTickTaskQueue` when a fenced remote section has no active ticking region), while `postProcessGeneration`, `moonrise$addReceivedChunk`, and `onChunkWatch` remain dispatched on `queueTickTaskQueue` (`F-001`).
- **Halo-Aware Movement, Silent Chunk Preservation & `F-001`-Safe Region Entry (`CollisionUtil`, `ServerLevel`, `ServerGamePacketListenerImpl`, `Entity`, `RegionizedPlayerChunkLoader`, `ThreadedRegionizer`):** `CollisionUtil#getCollisionsForBlocksOrWorldBorder` and `ServerLevel#areChunksLoadedForMove` permit walking or flying across a fenced shard seam into loaded read-only halo chunks while keeping genuinely unloaded chunks and non-seam async `TickThread` violations fail-closed (`S-004`). Crossing from a local Folia region into a loaded halo section transfers the player onto the halo section's local Folia region thread using `Entity.TELEPORT_FLAG_SILENT_HALO_TRANSFER` (`F-001`, zero client setback), preserving client-held chunks across the transition (skipping `ClientboundForgetLevelChunkPacket` wipes and redundant view/simulation-distance packets while keeping server-side chunk tracking and tickets balanced per `S-002`). `ThreadedRegionizer.ThreadedRegionSection` tracks adjacent non-empty sections via an idempotent 64-bit `nonEmptyNeighbourBits` mask so dynamic lease fence transitions never corrupt neighbor counts.
- **Read-Only Halo Simulation Fence (`CollectingNeighborUpdater`, `Level`, `ServerLevel`, `ServerChunkCache`, `NaturalSpawner`):** Cross-seam neighbor updates, `Level#setBlock` mutations targeting remote-leased halo sections, `Level#getEntities` cross-seam AABB queries, `ServerLevel#tickFluid`/`tickBlock`, and `NaturalSpawner#spawnCategoryForPosition` random-walked spawns (`TickThread.isTickThreadFor(level, pos)`) are fenced against read-only halo chunks so normal-world fluids and mobs near a border cannot trigger Folia `TickThread` crashes.
- **Client-Invisible Seamless Player Operations (`PlayerList`, `ServerGamePacketListenerImpl`, `PrepareSpawnTask`, `ServerPlayer`, `GoldLeafCommands`, `BuiltInShardingDataContributors`):**
  - On `wasCrossShardHandoff`, `ServerGamePacketListenerImpl#markSeamlessCrossShardJoin` clears `clientLoadedTimeoutTimer = 0` (eliminating the vanilla `60`-tick / `3.0 s` `ServerboundPlayerLoadedPacket` input blackout) and opens a `1,000 ms` seamless movement tolerance window; `PlayerList#placeNewPlayer` skips the absolute `ClientboundPlayerPositionPacket` setback (preserving in-flight position and velocity), suppresses redundant login-burst packets (`UpdateRecipes`, `RecipeBook`, `SetHeldSlot`), suppresses spurious vanilla `"joined/left the game"` chat messages, and carries `/goldleaf hud` state via `goldleaf:hud`.
  - Initial sharded logins allocate `LocalPlayer` `entityId` from a high non-colliding range (`[0x4000_0000, 0x6FFF_FFFF]`) and embed `GoldLeafClientEntityId` plus transient movement/pose flags (`GoldLeafSprinting`, `GoldLeafShiftKeyDown`, `GoldLeafSwimming`, `GoldLeafFallFlying`) in `0x15` snapshots (including `/goldleaf shard drain`), restored in `PrepareSpawnTask#spawn` before `placeNewPlayer` so `SPEED_MODIFIER_SPRINTING` (FOV), flight-sprint, and self-targeted entity packets continue uninterrupted across shards.
  - `0x14` handoff emission is gated on `0x16` (`FRAME_PLAYER_STATE_ACK`) with a non-blocking `150 ms` fallback flush (`S-005`), rejecting late periodic `0x15` checkpoints during active handoffs and enforcing monotonic `transferId` per `sourceShardId`. `PLAYER_STATE_FRAGMENT_MTU_BYTES` is capped at `1,024 B` so every IPv4/IPv6 UDP datagram stays within the `1,280 B` WireGuard/Tailscale/IPv6 minimum MTU.
- **Proxy View-Stitching, `ReceivingLevelScreen` Safety & Global Tab List (`Quicksilver` `DimensionInfo`, `ClientPlaySessionHandler`, `BackendPlaySessionHandler`, `QuicksilverChunkFanOutStore`, `QuicksilverGlobalTabListManager`, `ServerCommand`):**
  - `DimensionInfo` implements value equality (`equals`/`hashCode`) so same-dimension seamless transfers emit `0` `RespawnPacket`s.
  - `ClientPlaySessionHandler` tracks `awaitingLevelChunksLoadStart` so `BackendPlaySessionHandler` suppresses `LEVEL_CHUNKS_LOAD_START` (`0x27` event `13`) only when the client is not on `ReceivingLevelScreen`, deduplicates unchanged `SetChunkCacheRadius` (`0x61`), `SetSimulationDistance` (`0x71`), and `SetChunkCacheCenter` (`0x60`) packets, and emits a batched `RemoveEntities` (`0x4E`) cleanup for stale non-player entities from the previous shard.
  - `QuicksilverChunkFanOutStore` combines wire-payload hashing (`computeBufHash64`) with deterministic one-shot coordinate overlap suppression (`armSeamlessOverlapSuppression`) and circular view-center eviction (`evictOutsideView` on `0x60` + `release` pruning, `S-002`) so unchanged overlap chunks never re-mesh on shard swap and unloaded chunks reload cleanly upon return.
  - `QuicksilverGlobalTabListManager` maintains a unified per-`server-group` tab list across primary, offload, and remote shards while suppressing conflicting backend `RemovePlayerInfoPacket` flicker; `ServerCommand` blocks manual `/server <shard>` jumps between managed shards in the same `server-group` so players cannot trigger non-seamless lease bounce-backs.
- **Cluster-Wide Rotating World Clock, Weather & Sleep Sync (`0x23` `FRAME_WORLD_CLOCK_SYNC`):**
  - `GoldLeafShardEngine` and `ShardingProductionHooks` synchronize `dayTicks`, `raining`, and `thundering` across all shards in the same `server-group` via HMAC-SHA256-authenticated `0x23` frames with rotating authority: any shard executing `/time`, `/weather`, natural weather transitions (`WeatherData#setRaining`/`setThundering`), or sleep night-skip (`ServerClockManager#modifyClock`) claims authority and broadcasts `0x23` immediately, while followers apply updates on Folia's global tick thread (`F-001`, loop-guarded) and wake sleeping players on night-skip.

### 3.3 Same-Area High-Player-Count Scaling (Shared-World Crowd Offload)

When a single `16x16` Folia section (or `32x32` region) concentrates more players than one shard can tick cleanly (such as spawn hubs, PvP arenas, or live events), GoldLeaf shall scale the same coordinates horizontally via **Shared-World Crowd Offload** rather than fragmenting players into isolated instances:

```mermaid
graph LR
  QS[QuicksilverShardRouter] -->|0x13 Primary route| P[Primary Shard]
  QS -->|0x1E Overflow route| O[Crowd-Offload Shard]
  P -->|0x10 Halo + 0x19/0x1A Delta| O
  O -->|0x17 Block + 0x12 Combat| P
  P <-->|0x1C Bounded Replicas| O
  P -->|0x19/0x1A Interior Mirror| B[HRW Backup Shard]
  P -->|Off-tick Write-Back| CS[ColdRegionBlobStore]
  P -.->|0x1D Load Heartbeat| QS
  O -.->|0x1D Load Heartbeat| QS
  B -.->|0x1D Load Heartbeat| QS
```

1. **Primary vs. Offload Responsibilities:**
   - **Primary Shard (Single Authoritative Writer):** Retains sole `.lca` disk and `ColdRegionBlobStore` write ownership (`LcaRegionStorageProvider`, `S-004`), authoritative block/redstone/fluid simulation, scheduled ticks (`0x11`), combat arbitration (`0x12`), and shared-state scoreboard/plugin synchronization (`0x1B`).
   - **Offload Shard(s) (1..`max-offload-shards-per-section`):** Host overflow players at the exact same world coordinates `(worldId, x, y, z)`. Each offload shard ticks its local players' movement, chunk streaming, and client packet encoding; subscribes to the primary via `0x18` to ingest `0x10` dirty-voxel updates; forwards block break/place intents via `0x17` (with authoritative sequence reconciliation and optimistic rollback on concurrent conflict) and combat hits via `0x12`; and materializes nearby remote players via `CrossShardPlayerReplicaManager` (`0x1C`).
   - **Bounded $O(P^2)$ Entity-Tracker Fanout:** Both primary and offload shards shall enforce `CrossShardPlayerReplicaManager`'s `view-distance-blocks` and `max-visible-shadow-players` caps with distance-prioritized selection so dense plazas (e.g., `300+` players in one section) never saturate `0x1C` UDP bandwidth or client entity-tracker packets.
2. **Overflow Routing & Membership Contract (`LSHD` `0x1E` — `FRAME_CROWD_OFFLOAD_SYNC`):**
   - **Trigger & Same-PoP Spillover:** When a primary section exceeds `sharding.crowd-offload.player-threshold` or sustained `sharding.crowd-offload.mspt-threshold` for at least `sharding.crowd-offload.hold-sec`, the primary selects `1..K` healthy offload shards from `0x1D` load telemetry — **preferring same-PoP / locale-sticky peers that are already adjacent border neighbors or the region's designated HRW backup shard** so offload shards start with already-warm local `.lca` files and keep high-rate `0x10`/`0x1C` traffic on local LAN rather than crossing WAN.
   - **Wire Frame (`0x1E`) & Lease-Coupled Renewal:** Primary broadcasts `FRAME_CROWD_OFFLOAD_SYNC` (`0x1E`) carrying `(worldId, sectionX, sectionZ, primaryShardId, leaseEpoch, offloadShardIds[], maxPlayersPerOffload, expiresAtMillis)` with CRC-32C validation (`S-004`) to all peers and `QuicksilverShardRouter`. `ShardingProductionHooks#runHeartbeatTick` evaluates `GoldLeafShardEngine#evaluateCrowdOffloadForSection` across locally leased sections and refreshes active `0x1E` `expiresAtMillis` whenever the primary `0x13` lease renews.
   - **Proxy Overflow Routing:** `QuicksilverShardRouter` routes incoming logins and seam crossings targeting `(worldId, sectionX, sectionZ)` to `primaryShardId` while below capacity (filling local-PoP shards first), and spreads overflow players across `offloadShardIds[]` (weighted by `0x1D` headroom) via `ConnectedPlayer#connectSeamless` (`startConfigCount == 0`). `QuicksilverShardRouter` shall reject `0x1E` frames whose `leaseEpoch` does not match the active `0x13` primary lease (`S-004`).
   - **Scale-Down Hysteresis:** When combined section occupancy drops below `sharding.crowd-offload.release-threshold` for `sharding.crowd-offload.cooldown-sec`, primary emits an updated `0x1E` removing the draining offload shard from new routing, then drains remaining overflow players back to `primaryShardId` via `0x14`/`0x15` with promote/demote-in-place (`0x1C`).
3. **Three-Plane Arbitration & Infrastructure Protection (Computers, Switches, WAN):**
   To prevent split-load hotspots from overwhelming shard CPUs, ToR switches, or WAN links, crowd-offload traffic shall be separated into three independent planes (adapting the proven netcode and bandwidth ceilings from `leafshard-ADR-004` and `leafshard-ADR-005`):
   - **Event Plane (`0x12` Combat, `0x17` Block Intents, Containers) — FPS `Rewind with Defense-Cancel`:**
     - Event-driven, compact frames (`~60–100 B`), never continuously streamed over WAN.
     - *Attacker-Shard Clamped Hitbox Rewind (Pre-Filter):* Each shard shall maintain a bounded per-player ring buffer (`16` samples / `combat-history-window-ms`, default `350 ms`) of remote positions, purged immediately on any authoritative kinematic setback so attackers cannot hit pre-setback ghost positions. On an attack, the attacker's shard rewinds the target's interpolated hitbox by $\Delta t = \min(\lfloor \text{RTT}/2 \rfloor + \text{interpDelay},\, \text{combat-rewind-max-ms})$ (capped at `200 ms`), validates reach, ray-AABB intersection, and causal `regionMutationSeq` line-of-sight locally, and **shall emit `0x12` only for pre-verified hits**.
     - *Victim/Primary-Shard Deterministic Ordering with Defense-Cancel:* The authoritative shard sorts concurrent `0x12` hit intents by `(fireEpochMs ASC, attackerOneWayLatencyMs ASC, attackerUuid ASC)` and cancels hits invalidated by the victim's live defensive state (raised shield, totem pop, newly placed occluding block via `regionMutationSeq`, death, or `500 ms` hurt-time invulnerability).
   - **World-State Plane (`0x10` Dirty Voxels, `0x11` Scheduled Ticks) — Coalesced & LCA-Encoded:**
     - Bulk world mutations (explosions, fluid flow, redstone) shall be coalesced over `world-delta-coalesce-ticks` (`1–2` ticks / `50–100 ms`) into one-way `Primary -> Offload` `0x10` chunk-section deltas; interactive or supporting block edits attach an immediate `4-byte` causal micro-delta to preserve movement/combat causality.
     - `0x10` payloads shall be encoded off-tick (`S-005`) using the existing `.lca` wire dictionary stack — `LcaOrderlessDictWireTable` (`ODCT`, `4,096` content-addressed slots with per-peer `512 B` `KnownSlotBitSet`), `LcaRemoteStreamCodec` (`LCAS` / `SectionWireSlice`), `LcaNetWireEngine` (`LCD2`), and `GoldLeafPrioritizedLcaDictionary` — with **zero Zlib/`Deflate` and zero static or offline-trained chunk dictionaries** (`anvil-api-ADR-006`).
   - **Cosmetic Kinematics Plane (`0x1C`) — 3-Ring LOD, Byte Cap & Star/Aggregator Batching:**
     - All `0x1C` packing, CRC-32C, and serialization shall run off-tick (`S-005`) using fixed `24-byte` quantized structs (`1/4096` block fixed-point coordinates + `int8` angles).
     - *3-Ring Interest LOD + Hard Per-Observer Byte Budget (`per-observer-max-bytes-per-sec`, default `32,768 B/s`):*
       1. **Ring 1 (Combat / Party / Nearest `<= ring1-max-live-replicas`, default `40`, tapered first by local same-shard players):** `20 Hz` kinematics and full resident `ServerPlayer` replicas in `CrossShardPlayerReplicaManager`.
       2. **Ring 2 (Mid-range crowd up to `ring2-max-decimated-players`, default `120`):** `2–4 Hz` decimated position updates (`ring2-update-hz`, relying on client interpolation without full server-side entity ticks).
       3. **Ring 3 (Beyond horizon or exceeding `per-observer-max-bytes-per-sec`):** Culled with hysteresis to eliminate spawn/despawn flicker, turning $O(P^2)$ crowd fanout into **$O(P)$ linear bandwidth**.
     - *Switch PPS & Microburst Protection:* Under the default `STAR_AGGREGATOR` topology, each offload shard shall send `1` MTU-packed (`<= 1,200 B`) `0x1C` datagram per tick to the Primary (or `QuicksilverShardRouter` aggregator), which merges and fans out `1` aggregated stream back to each offload shard — reducing switch PPS from $O(K^2)$ to **$O(K)$ full MTU frames**. Bare-metal VLAN clusters MAY opt into `LAN_MULTICAST` so the switch replicates `0x10`/`0x1C` once in ASIC. Offload shards shall stagger `0x1C` flush offsets across the `50 ms` tick window (`shardIndex * (50ms / K)`) to prevent synchronized ToR switch microburst tail-drops, while `0x18` subscription bitmaps and `max-proximate-peer-shards` (default `4`) cap peer fanout.

   | Infrastructure Layer | Failure Mode in Naive Split-Load | ADR-036 Mitigation | Scaling Bound |
   |---|---|---|---|
   | **Computers (CPU / GC)** | Tick-thread entity tracker & invalid combat spam ($O(P^2)$) | Stage-1 attacker-side rewind pre-filter + Ring 1 replica cap (`<= 40`) + `1–2 tick` `0x10` coalescing + off-tick `24-byte` structs | $O(P)$ per shard |
   | **Switches (LAN PPS)** | All-to-all $K \times K$ small UDP packets + tick-boundary microbursts | MTU-packed (`1,200 B`) `STAR_AGGREGATOR` (or `LAN_MULTICAST`) + staggered tick-phase pacing + `0x18` subscription filtering | $O(K)$ packets/tick |
   | **WAN (Client & Inter-DC)** | Crowd broadcast storm ($O(P^2)$) + poor small-frame compression | 3-ring LOD (`20 Hz` / `2–4 Hz` / culled) + `32 KiB/s` per-observer cap + same-PoP spillover + `.lca` `ODCT`/`LCD2` wire encoding | $O(P)$ capped bytes/s |

### 3.4 Neighbor-Scoped Overlap Pinning, Overlap-as-Replica & Offload-as-Replica

1. **Scoped Pinning in `ShardedColdStorageCoordinator#isPinnedOverlapRegion`:**
   - `isPinnedOverlapRegion(worldId, regionX, regionZ)` shall no longer pin a region merely because *some* remote lease exists nearby globally.
   - Instead, a non-owning shard `thisNodeId` shall pin `(worldId, regionX, regionZ)` against local NVMe LRU eviction **if and only if** at least one of the following holds:
     1. **Active Subscription:** `shardEngine.isSubscribedToRegion(worldId, regionX, regionZ)` is `true` (`0x18`);
     2. **Local-Border Adjacency:** `(worldId, regionX, regionZ)` is remotely leased AND lies within `overlap-ring-regions` (Chebyshev distance $\le R_{\text{overlap}}$) of at least one region where `hasActiveLocalLeaseForRegion` is `true` for `thisNodeId`;
     3. **Active Crowd-Offload Member:** `thisNodeId` is listed in an unexpired `0x1E` (`FRAME_CROWD_OFFLOAD_SYNC`) roster for any section in `(worldId, regionX, regionZ)`;
     4. **Designated Backup Mirror:** `ShardPlacementPolicy#isDesignatedBackup(worldId, regionX, regionZ, thisNodeId)` returns `true`.
2. **Overlap-as-Replica Rule (Zero Extra Border Duplication):**
   - For any **border region** (a region whose primary shard is adjacent to one or more distinct shards within `overlap-ring-regions`), `ShardPlacementPolicy` shall select its designated RAID-1 mirror from its **adjacent neighbor shard(s)** (choosing the neighbor with the highest spare-capacity-weighted Rendezvous score).
   - Because that neighbor already maintains the region on local NVMe for `0x18` halo updates and seamless seam crossings, the safety ring simultaneously serves as the region's hot failover mirror with **`0` extra NVMe copies** and **`0` extra sync streams**.
3. **Offload-as-Replica Rule (Zero Extra Crowd Duplication):**
   - When `sharding.placement.offload-as-replica: true` and a region has one or more active crowd-offload shards (`0x1E`), `ShardPlacementPolicy` shall designate the highest-ranked active offload shard as that region's RAID-1 mirror.
   - Because active offload shards already maintain hot `.lca` copies via `0x18`/`0x19`/`0x1A` without writing to `ColdRegionBlobStore` (`S-004`), they absorb primary crash failover immediately with **`0` extra NVMe duplication** and no separate interior backup copy while crowd offload is active.

### 3.5 Declustered RAID-1 Mirroring for Interior Regions

1. **Weighted Rendezvous Hashing (HRW) for Interior Backups:**
   - For **interior regions** (regions with no foreign shard within `overlap-ring-regions`), `ShardPlacementPolicy` selects `replication-factor - 1` designated backup shards (default `replication-factor = 2`, i.e., `1` primary + `1` backup) from the remaining healthy shards $S \setminus \{\text{primary}\}$ using Exponential Weighted Rendezvous Hashing (E-HRW; exact hash encoding and tie-breaker in `Appendix A.3.1`):
     $$\text{score}(s, \text{worldId}, rx, rz) = \frac{-w_s}{\ln(u(s, \text{worldId}, rx, rz))}$$
     where $w_s > 0$ reflects shard $s$'s spare CPU and NVMe capacity weight and $u \in (0, 1]$ is derived uniformly from `SHA-256`.
   - Changing cluster membership (node join/leave) remaps only $O(1/N)$ of interior backup assignments, minimizing background copy churn.
2. **Off-Tick Chunk-Hash Delta Replication (`0x19` / `0x1A`):**
   - Designated interior backups periodically pull `(chunkIndex, contentHash64)` manifests (`0x19`) and changed-chunk deltas (`0x1A`, CRC-32C verified per `S-004`) strictly from the region's primary on off-tick background threads (`S-005`).
   - Inbound mirror updates are applied via `LcaRegionStorageProvider#applyInboundOverlapChunkDelta`, which updates local NVMe **without** marking the backup shard as an authoritative cold-store writer (`S-004`, preserving single-writer cold-origin semantics).
3. **Bounded Local NVMe Footprint:**
   - Across an $N$-node cluster, total hot+warm local NVMe usage is bounded to `RF = 2` (plus at most the thin 1-region seam where a border region touches multiple neighbors), independent of $N$.

### 3.6 Balanced Automatic Crash Failover & Re-Replication

1. **Failover Trigger:**
   - When a shard fails to emit `0x1D` heartbeats for `heartbeat-miss-threshold` intervals (default `3`, e.g., `6,000 ms`) and its active section leases exceed `lease-ttl-ms`, `auto-failover-enabled: true` allows deterministic distributed promotion.
2. **Declustered Takeover (`0x13`):**
   - Each surviving shard promotes (`leaseEpoch = previousEpoch + 1`, broadcast via `0x13` to all peers and `QuicksilverShardRouter`) **only** the expired sections belonging to regions where it is the designated RAID-1 backup (active offload shard via Offload-as-Replica, adjacent neighbor mirror for border regions, or Rendezvous mirror for interior regions).
   - **Load Distribution:** Losing 1 shard in an $N$-node cluster adds only $\approx \frac{1}{N-1}$ of its interior load to each surviving shard (`+33%` at $N=4$, `+14%` at $N=8$), avoiding 1:1 buddy-pair cascade overloads.
   - **Warm-NVMe Fast Recovery:** Promoted shards serve players immediately from their already-warm, delta-synced local `.lca` files. If a backup's local file is missing or incomplete, `ShardedColdStorageCoordinator#hydrateIfMissingLocally` falls back transparently to `ColdRegionBlobStore` (`goldleaf-ADR-034`).
   - **Split-Brain Fencing (`S-004`):** Any delayed or rebooted `0x13` lease announcement from the failed shard carrying `leaseEpoch <= activeEpoch` is rejected fail-closed by `GoldLeafShardLeaseTable` and `QuicksilverShardRouter`.
3. **Post-Failover Re-Replication:**
   - Once the failed shard is evicted from active membership $S$, `ShardPlacementPolicy` deterministically selects a new backup shard for each promoted region, which warms its local copy off-tick via `0x19`/`0x1A` delta sync to restore `RF = 2`.
4. **Continuous Online Player-State Checkpointing (`0x15`):**
   - `ShardingProductionHooks` checkpoints every online player's live NBT (position, rotation, inventory, health, XP) and `GoldLeafShardStateService` contributions (including `goldleaf:hud`) every `3 s` (`F-001` region-thread capture, `S-005` off-tick `0x15` send) to the player's region designated RAID-1 backup shard(s) (with healthy-peer fallback).
   - On unexpected crash or `SIGKILL`, `QuicksilverShardRouter#onBackendDisconnected` evacuates leases (`epoch + 1`) and redirects players to the surviving shard, where `PrepareSpawnTask` restores the fresh `0x15` checkpoint without racing UDP `0x13` evacuation (`RPO <= 3 s` for online sessions).
   - **NAS-Less Offline Playerdata Replication (`0x22` `FRAME_PLAYER_DATA_BACKUP`):** For clusters without `shared-playerdata-dir`, `PlayerDataStorage.PeerBackupHook` (wired by `ShardingBootstrapRegistrar`) replicates saved `playerdata/<uuid>.dat` files off-tick (`S-005`) to peer shards over HMAC-SHA256-authenticated `0x22` frames and transparently hydrates local `.dat` files from surviving peers on login if the local file is missing after a prolonged outage or disk wipe.
5. **Automatic Static-Territory Fail-Back:**
   - When `static-territories` is configured, `GoldLeafShardEngine#evaluateStaticTerritoryFailback` automatically returns temporarily promoted leases to their configured `primaryShard` via `0x20` Pre-Warm Atomic Cutover once that shard recovers, reports `ACTIVE` (`!draining`), and maintains fresh `0x1D` heartbeats.
6. **Partition & Long-GC Dual-Writer Fencing (`S-004`, Multi-PoP / `M >= 2` Automatic Failover):**
   - **Hazard:** Because `GoldLeaf` is intentionally consensus-free (no external Raft/etcd/ZooKeeper), `0x13` epoch fencing alone protects crash-stop (`SIGKILL`) failover and manual/warm drain (`auto-failover-enabled: false`), but leaves a dual-writer window under `auto-failover-enabled: true` if a primary suffers a JVM GC pause exceeding `lease-ttl-ms` or an asymmetric network partition (still reachable by one proxy or `ColdRegionBlobStore`, but unable to exchange `0x1D`/`0x13` with its backup). In that window, the backup can legitimately promote `epoch + 1` while the partitioned primary has not yet observed `epoch + 1`, risking stale `.lca` overwrites in `ColdRegionBlobStore` or split-served item duplication across `M >= 2` proxies.
   - **Storage-Boundary Epoch Fence (`ColdRegionBlobStore` + `ShardedColdStorageCoordinator`):** `ColdRegionBlobStore#uploadRegionAtomic` shall enforce a monotonic `leaseEpoch` fence (e.g., an atomic `.epoch` sidecar lock in `FileSystemColdRegionBlobStore`, or conditional write/ETag on object stores), and `ShardedColdStorageCoordinator#flushDirtyRegions()` shall verify active local lease ownership and `leaseEpoch` before uploading, aborting fail-closed if `leaseEpoch < storedEpoch` so a zombie JVM waking after a long GC pause can never clobber a newer `epoch + 1` `.lca` blob.
   - **Primary Self-Fencing (`GoldLeafShardEngine` + `ShardingProductionHooks`):** When `auto-failover-enabled: true` and the cluster has `>= 3` active voters (counting active `0x1F` `Quicksilver` proxies plus `GoldLeaf` shards — e.g., a 2-shard + 1-proxy cluster already provides `3` voters so losing `1` shard preserves `2/3` quorum), a primary shall require fresh inbound `0x1D`/`0x1F` traffic from a strict majority (`> N / 2`) within `selfFenceTimeoutMs < lease-ttl-ms` (default `0.75 * lease-ttl-ms`). If quorum is lost or a GC pause stalls the heartbeat loop past `selfFenceTimeoutMs`, the shard shall transition to `SELF_FENCED` (read-only), stop renewing local leases in `ensureAndRenewLocalLeases`, halt cold-store uploads, and pause local gameplay mutations until quorum and `0x13`/`0x1F` epoch reconciliation recover.

### 3.7 Optional NAS-Less Cold Archive Tier: Reed-Solomon Erasure Coding (RAID-5 / RAID-6)

- Deployments with a shared POSIX/NFS/CephFS/S3 `cold-store-dir` continue using `FileSystemColdRegionBlobStore` (`goldleaf-ADR-034`) unchanged.
- For shared-nothing deployments without external NAS/object storage, `ErasureCodedPeerBlobStore` distributes **cold, evicted `.lca` blobs** using Reed-Solomon $(k, m)$ erasure coding (e.g., $k=4$ data + $m=2$ parity shards across $\ge 6$ nodes, $1.5\times$ disk overhead, surviving up to $m=2$ simultaneous node/drive failures) over authenticated `0x21` (`FRAME_EC_BLOB_OP`) peer RPCs, and `healDegradedBlobs` / `healBlobIfDegraded` (wired into `ShardingProductionHooks#runBackupMirrorSyncTick`) reconstructs missing parity/data stripes onto replacement E-HRW candidate peers after prolonged node outages.
- **Hard Boundary:** Erasure coding shall **never** be used on hot playable regions or primary failover paths; live failover always promotes whole-region RAID-1 mirrors or reads whole-region cold blobs off-tick (`S-005`).

### 3.8 Zero-Touch Elastic Scaling ("More Computers = More Players")

To make horizontal capacity scaling a single operational step for server administrators — start `Quicksilver` once (or `M >= 2` instances for HA/edge PoPs), then start or stop identical `GoldLeaf` hosts as player count changes — GoldLeaf and Quicksilver shall support dynamic cluster join, empty-disk bootstrap, and automatic hardware weighting:

1. **Dynamic Multi-Seed Node Join (`LSHD` `0x1D` + `0x1F` `FRAME_CLUSTER_MEMBERSHIP_SYNC`):**
   - Operators shall be able to join a new `GoldLeaf` host to an active cluster by setting only `sharding.enabled: true`, `sharding.join` (one or more `Quicksilver` `host:port` seed endpoints, or a DNS/SRV name), and `sharding.cluster-secret: "<shared-key>"` (leaving `sharding.node-id` at `"auto"` to auto-generate and persist a stable host ID on first boot, and optionally setting `sharding.locale-group` for multi-PoP deployments).
   - On startup, the joining shard sends an authenticated `0x1D` (`FRAME_SHARD_HEARTBEAT_LOAD`) registration frame to its configured `Quicksilver` seed(s) off-tick (`S-005`). `QuicksilverShardRouter` shall authenticate `cluster-secret` fail-closed (`S-004`), register the shard dynamically as a backend without editing `quicksilver.toml` or restarting the proxy, increment `membershipEpoch`, and broadcast `FRAME_CLUSTER_MEMBERSHIP_SYNC` (`0x1F`, carrying `(membershipEpoch, activeShards[], activeProxies[])` with CRC-32C and secret authentication) to all shards and peer proxies.
   - Existing shards shall ingest `0x1F` (rejecting stale `membershipEpoch` values fail-closed per `S-004`) and add the new shard or proxy to `GoldLeafShardPeerTransport` with **zero config edits and zero restarts**.
2. **Zero-Touch Empty-Disk Bootstrap & Zero-Downtime Scale-In:**
   - A newly joined shard shall boot cleanly with an empty local `world/` directory. It automatically pulls only the `.lca` regions it is assigned or mirrors via `0x19`/`0x1A` peer delta sync (or `ColdRegionBlobStore`), absorbs wide-world exploration via Pre-Warm Atomic Cutover (`§3.2`), absorbs crowded hubs via Shared-World Crowd Offload (`§3.3`), and takes its proportional share of declustered RAID-1 mirrors (`§3.5`).
   - Stopping a shard (`stop` / `SIGTERM`) shall execute graceful `ShardedColdStorageCoordinator#close()` durability flush, transfer or drain active leases (`0x13`), and migrate connected players seamlessly via `0x14`/`0x15` (`startConfigCount == 0`) before deregistering from cluster membership.
3. **Heterogeneous Hardware Auto-Weighting:**
   - When `sharding.placement.capacity-weight` is `0` (`auto`), each shard shall auto-derive a positive `capacityWeight` from available CPU cores, JVM heap headroom, and free local NVMe space, publishing live `msptMeanMicros`, `msptP95Micros`, `activePlayers`, and `nvmeFreeMb` in `0x1D`. Mixed hardware clusters (e.g., combining modest machines with larger dedicated hosts) shall receive proportional primary, crowd-offload, and RAID-1 backup load automatically.
4. **Optional Zero-NAS Peer-Only Mode:**
   - Small or self-hosted clusters without a shared NFS/CephFS/S3 `cold-store-dir` MAY operate in peer-only storage mode (declustered RAID-1 for hot/warm `.lca` + optional `ErasureCodedPeerBlobStore` cold archive from `§3.7` + peer-served playerdata fallback), confining all disk state to each machine's local NVMe.
5. **Explicit Scaling Boundaries:**
   - **Single-Section Block / Redstone Ceiling:** Shared-World Crowd Offload scales *players* horizontally across multiple machines in the same `16x16` section, while authoritative block, redstone, and fluid simulation for that single `16x16` section remains on its `1` Primary shard to preserve vanilla block consistency and single-writer `.lca` safety. Multi-section redstone districts continue to scale horizontally by splitting across shards at section boundaries.
   - **Client Rendering in Massive Plazas:** The 3-ring kinematic LOD (`Ring 1` `<= 40` live replicas at `20 Hz`, `Ring 2` `<= 120` decimated at `2–4 Hz`, `Ring 3` culled under the `32 KiB/s` budget) bounds server CPU, switch PPS, and WAN traffic to $O(P)$; each client renders the nearest/highest-affinity subset rather than rendering 500+ simultaneous players.
   - **Third-Party Plugin Local RAM State:** Vanilla player and world state (`BuiltInShardingDataContributors`, `BuiltInScoreboardSyncBridge`) follows players automatically across machines; third-party plugins storing custom player state solely in local JVM memory shall integrate with `ShardStateContributor` / `ShardStateService` (or external shared storage) to migrate seamlessly across shards.

### 3.9 Multi-Proxy Balancing (`M >= 2` `Quicksilver` Instances) & Geo-Localized Server Affinity

Because every `Quicksilver` proxy holds only soft-state in-memory mirrors of `0x13` leases, `0x1D` shard loads, `0x1E` crowd-offload rosters, and `0x1F` membership — and never owns `.lca` files or authoritative write leases — operators shall be able to run `M >= 2` active-active `Quicksilver` proxies (both within one datacenter and across continental edge PoPs such as `na-east`, `eu-central`, `cn-east`, `apac`) without Redis, etcd, or external state brokers (`quicksilver-ADR-001`, `leafshard-ADR-004`, `leafshard-ADR-005`):

1. **Active-Active Ingress Distribution & Zero-Redis `0x1F` Proxy Convergence:**
   - **Single-DC / LAN:** Front `M` `Quicksilver` instances behind an L4 TCP load balancer (HAProxy with `PROXY` protocol v2, NGINX stream, Envoy, or BGP ECMP/IPVS) or DNS Round-Robin / SRV records. Once connected, a player's TCP socket remains pinned to its ingress proxy, and all seamless shard switches (`ConnectedPlayer#connectSeamless`) execute locally inside that proxy.
   - **Multi-Region Edge PoPs:** Route players via GeoDNS / Anycast to their nearest regional `Quicksilver` proxy advertising its normalized lowercase `localeGroup` (e.g., `"na-east"`, `"eu-central"`, `"cn-east"`, defaulting to `"global"`).
   - **Proxy-to-Proxy Gossip (`0x1F`):** Peer `Quicksilver` proxies share `cluster-secret` and gossip `0x1F` (`membershipEpoch`, `activeShards[]`, `activeProxies[]`, global player count, and duplicate-UUID kick notices) directly over `LSHD` v1 UDP. `GoldLeaf` shards broadcast `0x13`, `0x1D`, and `0x1E` to all active proxies in `0x1F` so every proxy converges on an identical routing table.
2. **Multi-Proxy `0x14` Player Handoff Delivery (Owner-Proxy Tagging):**
   - On backend login, each `Quicksilver` proxy shall tag its `proxyId` and `localeGroup` in forwarded connection metadata so `GoldLeafShardEngine` knows both which proxy owns player `P`'s TCP socket and `P`'s geographic PoP.
   - When emitting `0x14` (`FRAME_PLAYER_HANDOFF`) for player `P`, `GoldLeafShardEngine` shall unicast `0x14` directly to `P`'s tagged owning proxy in $O(1)$. If an owning proxy tag is unavailable (e.g., legacy or mid-failover), `GoldLeafShardEngine` MAY fan out `0x14` to all active proxies in `0x1F` (`M <= 8`), where only the proxy holding `server.getPlayer(uuid)` invokes `ConnectedPlayer#connectSeamless` and all other proxies ignore it in $O(1)$.
3. **Zero-Downtime Proxy Scale-In & Upgrade:**
   - Removing or upgrading a `Quicksilver` proxy shall support both L4 health-check drain (stop accepting new logins while existing sessions finish) and active client migration via Minecraft `1.20.5+` native `TransferPacket` to another healthy `Quicksilver` proxy in the same `localeGroup`.
4. **Geo-Localized Two-Regime Co-Location & Spillover (`leafshard-ADR-005`):**
   - **Co-Location Regime (Below Soft Cap):** When `QuicksilverShardRouter` routes a player into a region whose existing primary shard is alive and unsaturated (`activePlayers < softPlayerCap` and `msptMean < msptSoftCeiling`), it shall co-locate the player onto that shard so movement, combat, dropped items, and containers execute natively on one JVM with zero cross-shard network traffic.
   - **Localized Unleased & Spillover Regime:** When a player enters an unleased wilderness region or saturates an existing primary shard, `QuicksilverShardRouter` shall select the lowest composite-load unsaturated shard matching the ingress proxy's `localeGroup` first — preventing an `EU` or `APAC` explorer from claiming a lease on a distant `NA` shard — and shall spill across `localeGroup` boundaries only when all local-PoP shards are saturated. For Shared-World Crowd Offload (`0x1E`), `QuicksilverShardRouter` shall prefer same-`localeGroup` offload shards so high-rate `0x10`/`0x1C` traffic stays on local LAN rather than crossing WAN.
5. **Cooldown-Gated Majority-Locale Lease Migration with Combat Freeze (`leafshard-ADR-005`):**
   - `GoldLeafShardEngine` shall track active player `localeGroup` occupancy per leased region (derived from the owning `Quicksilver` proxy's `localeGroup` tag).
   - When a shared base or guild town shifts prime-time occupancy across continents (e.g., `eu-central` to `na-east`), `ShardPlacementPolicy` shall trigger a live **Pre-Warm Atomic Cutover (`§3.2`)** from current shard $S_{\text{cur}}$ (locale $L_{\text{cur}}$) to the lowest composite-load shard in dominant locale $L_{\text{dom}} \neq L_{\text{cur}}$ **only when all four anti-thrash guards hold**:
     1. The region lease is not statically pinned.
     2. No cross-shard combat (`0x12`) has occurred in the region within `locale-migration-combat-freeze-ms` (default `10,000 ms`).
     3. Either zero players from $L_{\text{cur}}$ remain (`ownerLocaleCount == 0 && dominantCount > 0`), or $L_{\text{dom}}$ holds at least `locale-migration-majority-ratio` (default `0.75`) of active players in the region.
     4. Dominance of $L_{\text{dom}}$ has persisted continuously for at least `locale-migration-cooldown-sec` (default `60 s`).

### 3.10 Deployment Scaling Tiers & Multi-Realm Server Groups

GoldLeaf separates **hot replicated serving** from **cold erasure-coded archiving** and **activity-driven load balancing**, scaling smoothly from a single host to multi-machine clusters:

| Cluster Size | Hot / Playable World & Online Players | Cold / Evicted `.lca` Archive | Activity Balancing |
|---|---|---|---|
| **1 machine** | Standalone (`1x`, no remote failover) | Local NVMe `.lca` | Folia multithreaded regions |
| **2 machines** | **RAID-1** (`RF = 2`, active primary + warm `.lca` & `3 s` `0x15` backup) | `RF = 2` local NVMe (or optional `cold-store-dir`) | Low-load consolidates on 1 host; `§3.1.2` `0x20` rebalances when MSPT or player load rises |
| **3+ machines** | **Hot Declustered RAID-1** (`RF = 2` on NVMe via Overlap/Offload/E-HRW for instant crash promotion with zero parity-reconstruction lag) | **Optional Cold RAID-5 / RAID-6** (`§3.7` Reed-Solomon `(k, m)`, e.g. `(2, 1)` on 3 hosts or `(4, 2)` on 6+ hosts, `1.5x` overhead, NAS-less) | `§3.1.2` perimeter-penalized spatial rebalancing + `§3.3` `0x1E` crowd offload for dense hubs |

- **Multi-Realm Server Groups (e.g., `survival` vs. `factions` vs. `skyblock`):** Independent game modes run as isolated sharding pools rather than sharing one lease table. Each realm configures `sharding.server-group` (default `"default"`, appended as a backward-compatible trailing UTF field on `0x1D`) and scopes `QuicksilverShardRouter` leases, `0x1E` crowd-offload rosters, failover evacuation, `0x14` handoffs, and `QuicksilverGlobalTabListManager` rosters strictly per `server-group`, ensuring `.lca` RAID-1 mirrors, `0x13` region leases, and `0x20` load rebalancing stay isolated per game mode while players move between realms via `/server` or portals.

---

## 4. Configuration Surface (`config/goldleaf.yml`)

### 4.1 Minimal Operator Preset ("Auto" Mode)

For standard elastic clusters, an administrator shall only need to enable sharding and point each `GoldLeaf` host at `Quicksilver` with a shared secret; all `sharding.placement` and `sharding.crowd-offload` parameters default to production-safe values:

```yaml
sharding:
  enabled: true
  join:
    - "10.0.0.10:25577"            # One or more Quicksilver LSHD seed endpoints (or DNS/SRV)
  cluster-secret: "my-cluster-key" # Shared secret authenticating 0x1D/0x1F membership frames
  locale-group: "global"           # Optional PoP tag (e.g. "na-east", "eu-central", "cn-east")
```

### 4.2 Full Tuning Surface

All settings below live under `sharding`, `sharding.placement`, and `sharding.crowd-offload` and shall remain dormant no-ops when `sharding.enabled: false` (`S-004` backward compatibility):

```yaml
sharding:
  enabled: false
  node-id: "auto"                       # "auto" generates & persists a stable node ID on first boot
  locale-group: "global"                # Normalized lowercase PoP identifier (e.g. "na-east", "eu-central")
  join: []                              # Optional Quicksilver LSHD seed list (host:port) for zero-touch join
  cluster-secret: ""                    # Required when join is non-empty; authenticates 0x1D/0x1F fail-closed
  placement:
    policy: "SPATIAL_DECLUSTERED_RAID1" # NONE | STATIC | SPATIAL_DECLUSTERED_RAID1
    capacity-weight: 0                  # 0 = auto-derive from CPU cores, heap, and free NVMe
    replication-factor: 2               # 1 = primary only, 2 = primary + 1 mirror (overlap/offload/HRW)
    overlap-as-replica: true            # Reuse border neighbor safety-ring copy as RAID-1 mirror
    offload-as-replica: true            # Reuse active crowd-offload shard copy as RAID-1 mirror
    heartbeat-interval-ms: 2000         # LSHD 0x1D heartbeat/load broadcast interval
    heartbeat-miss-threshold: 3         # Missed heartbeats before peer is marked suspect
    auto-failover-enabled: false        # Opt-in automatic epoch+1 takeover on expired leases
    rebalance-enabled: false            # Opt-in perimeter-penalized dynamic primary rebalancing
    rebalance-mspt-delta: 12.0          # Minimum MSPT difference to consider boundary migration
    rebalance-hold-sec: 30              # Sustained imbalance window before migrating a boundary region
    rebalance-cooldown-sec: 120         # Minimum cooldown per region between migrations
    seam-perimeter-weight: 1.5          # Penalty weight discouraging fragmented territories
    lease-transfer-prewarm-timeout-ms: 10000 # Max PRE_WARM window before fail-closed abort
    lease-transfer-quiesce-timeout-ms: 1500  # Max QUIESCE mutation-freeze window before rollback
    locale-migration-enabled: true      # Cooldown-gated majority-locale lease migration (leafshard-ADR-005)
    locale-migration-majority-ratio: 0.75 # Minimum dominant-locale player share (0.50..1.00)
    locale-migration-cooldown-sec: 60   # Continuous dominance window before migrating primary locale
    locale-migration-combat-freeze-ms: 10000 # Freeze locale migration after recent 0x12 combat in region
  crowd-offload:
    enabled: false                      # Opt-in same-area Shared-World Crowd Offload (LSHD 0x1E)
    player-threshold: 80                # Section player count triggering crowd offload scale-up
    release-threshold: 55               # Combined occupancy below which offload shards drain down
    mspt-threshold: 35.0                # Sustained MSPT threshold triggering crowd offload scale-up
    hold-sec: 15                        # Sustained pressure window before adding an offload shard
    cooldown-sec: 60                    # Sustained low-load window before draining an offload shard
    max-offload-shards-per-section: 4   # Upper bound on concurrent offload shards per hot section
    same-pop-preferred: true            # Prefer same-PoP offload shards to keep 0x10/0x1C on LAN
    kinematics-topology: "STAR_AGGREGATOR" # STAR_AGGREGATOR | LAN_MULTICAST
    max-proximate-peer-shards: 4        # Cap on high-rate peer fanout per hot section
    ring1-max-live-replicas: 40         # Max 20 Hz resident ServerPlayer replicas (tapered by local players)
    ring2-max-decimated-players: 120    # Max mid-range decimated players before Ring 3 culling
    ring2-update-hz: 4                  # Decimated update rate (2-4 Hz) for Ring 2 crowd players
    per-observer-max-bytes-per-sec: 32768 # Hard 32 KiB/s per-observer kinematics/halo bandwidth cap
    world-delta-coalesce-ticks: 2       # 1-2 tick coalescing window for bulk 0x10 world deltas
    combat-rewind-max-ms: 200           # Hard clamp on Stage-1 attacker-shard hitbox rewind (0x12)
    combat-history-window-ms: 350       # Per-player remote hitbox ring-buffer retention window
    lca-wire-dict-enabled: true         # Dynamic .lca ODCT/LCD2 wire dictionary encoding (no static Deflate assets)
```

---

## 5. Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Pure RAID-0 / RAID-1 striping on primary leases** | Destroys Minecraft spatial locality; adjacent chunks land on different hosts, causing extreme seam perimeter, player handoff thrash, and `0x10` halo bandwidth amplification. |
| **1:1 buddy-pair mirroring (`shard-a <-> shard-b`)** | Failure of one shard dumps `100%` of its workload onto a single survivor (`200%` total load), triggering cascade OOM/MSPT crashes under peak player counts. |
| **Global unscoped overlap pinning (current `isPinnedOverlapRegion`)** | Non-adjacent shards pin remote seams they do not border; NVMe duplication grows with cluster size instead of staying bounded at $RF = 2$. |
| **Section-level spatial splits only (no crowd offload)** | Splitting a `32x32` region into four `16x16` Folia sections caps concurrency at `1` shard per `16x16` section; a crowded spawn plaza or PvP arena inside one section still bottlenecks a single shard. |
| **Phased / instanced crowd layers** | Routing overflow players into isolated world layers eliminates `0x1C` replica traffic but fragments player visibility and social interaction, violating shared-world Minecraft UX. |
| **All-to-all $O(K^2)$ mesh fanout among offload shards** | Sending individual per-shard `0x1C` UDP frames between every pair of offload shards at tick boundaries creates $O(K^2)$ switch PPS storms and ToR microburst tail-drops; `STAR_AGGREGATOR` (or `LAN_MULTICAST`) with staggered send offsets bounds switch traffic to $O(K)$ full MTU frames. |
| **Separate parallel engines for cross-region seams vs. same-region crowd offload** | Forking separate visibility, world-sync, combat, or handoff pipelines for border views versus same-region crowd views doubles maintenance and defect surface and introduces transition glitches when players cross from a normal border into a crowded hub; unifying both on one non-writer subscriber data plane keeps the engine cohesive. |
| **Raw un-rewound cross-shard combat forwarding** | Forwarding every raw swing to the primary/victim shard wastes CPU/WAN bandwidth and penalizes legitimate `80–150 ms` PvP hits; attacker-side clamped rewind pre-filtering (`<= 200 ms`) plus victim-side Defense-Cancel preserves fairness without extra round trips. |
| **Drain-first live lease migration** | Waiting for players to naturally leave or log out before flushing to `ColdRegionBlobStore` and transferring `0x13` reacts too slowly to sudden MSPT spikes compared to Pre-Warm Atomic Cutover. |
| **RAID-5 / RAID-6 erasure coding on live playable regions** | Reconstructing live `.lca` files from $k$ peer parity fragments over UDP during a crash adds severe tail latency and cross-node read amplification when the cluster is already stressed. |
| **Mandatory external consensus store (etcd / ZooKeeper)** | Adds operational complexity and a new failure domain; deterministic HRW + epoch-fenced `0x13` leases + `0x1D`/`0x1E`/`0x1F` telemetry suffice for lease convergence, crowd offload, dynamic membership, and failover. |
| **Static-only peer lists in `goldleaf.yml` and `quicksilver.toml`** | Requiring operators to edit config files and restart existing nodes whenever a machine is added or removed breaks elastic "more computers = more players" operations; multi-seed `0x1D`/`0x1F` join through `Quicksilver` preserves zero-dependency simplicity while eliminating manual wiring. |
| **Redis-backed multi-proxy state bridge (`M >= 2` proxies)** | Adds an external broker failure domain and serialization overhead solely to mirror small lease, load, and membership tables; active-active `Quicksilver` proxies gossiping `0x1F` directly over authenticated `LSHD` v1 UDP with owner-proxy `0x14` tagging keep the entire cluster zero-Redis (`leafshard-ADR-004`). |
| **Locale-agnostic global lowest-MSPT shard assignment** | Assigning unleased wilderness regions or crowd overflow to whichever global shard has the lowest MSPT adds `80–160 ms` of trans-oceanic RTT for `EU`/`APAC`/`CN` players; PoP `localeGroup` affinity + combat-frozen 75%-majority migration (`leafshard-ADR-005`) keeps gameplay local without oscillating on mixed-locale duels. |

---

## 6. Consequences

- **Positive:**
  - Minimizes inter-shard seam length ($O(\sqrt{K})$) and eliminates redundant NVMe duplication on both border regions (**Overlap-as-Replica**) and hot crowd sections (**Offload-as-Replica**).
  - Enables smooth, zero-loading-screen live lease transfers (`Pre-Warm Atomic Cutover`) with bounded quiesce latency and fail-closed rollback on timeout or peer loss.
  - Scales same-area player hotspots beyond single-shard capacity via **Shared-World Crowd Offload** while preserving shared visibility, fair split-load combat (`Rewind with Defense-Cancel` on `0x12`), vanilla block consistency (`0x17`), and vanilla data parity (`BuiltInShardingDataContributors`, `BuiltInScoreboardSyncBridge`).
  - Protects shard CPUs, switches, and WAN links simultaneously: 3-ring kinematic LOD + `32 KiB/s` per-observer cap bounds client/WAN traffic to $O(P)$, while `STAR_AGGREGATOR` batching + staggered flush offsets bound switch traffic to $O(K)$ MTU packets/tick.
  - Enforces a single unified data plane across cross-region seams, same-region crowd offload, `PRE_WARM` live transfers, and RAID-1 mirrors, so hardening one pipeline (`0x10`/`0x12`/`0x14`/`0x15`/`0x17`/`0x18`/`0x19`/`0x1A`/`0x1C`) strengthens all five sharding capabilities with zero duplicated engines.
  - Fixes the $O(N)$ overlap-pinning leak in `ShardedColdStorageCoordinator#isPinnedOverlapRegion` for 4+ node clusters.
  - Bounds hot+warm local NVMe storage overhead to $RF = 2$ while distributing crash-failover load evenly ($\frac{1}{N-1}$ per surviving shard) with warm local `.lca` files ready on disk.
  - Preserves zero-external-dependency operation for small clusters while keeping the `ColdRegionBlobStore` SPI open for optional NAS-less Reed-Solomon cold archiving.
  - Simplifies horizontal scaling to a 3-key config preset (`enabled`, `join`, `cluster-secret`) with dynamic `0x1D`/`0x1F` node discovery, empty-disk bootstrap, auto-weighted heterogeneous hardware, and zero-downtime scale-in.
  - Eliminates single-proxy bottlenecks and trans-oceanic RTT penalties via active-active `M >= 2` `Quicksilver` proxies (`quicksilver-ADR-001`), zero-Redis `0x1F` gossip, owner-proxy `0x14` unicast delivery, and `leafshard-ADR-005` `localeGroup` affinity + combat-frozen majority-locale lease migration.
- **Negative / Trade-offs:**
  - Rapid concurrent block editing from multiple crowd-offload shards in the same coordinates can trigger `0x17` optimistic rollback on conflict; crowd offload is optimized for player-dense hubs, arenas, and events while preserving authoritative vanilla block consistency.
  - Authoritative block/redstone/fluid simulation for a single `16x16` section remains bounded to its `1` Primary shard even when players are offloaded across multiple hosts, and third-party plugins with local-RAM-only player state must implement `ShardStateContributor` / `ShardStateService` to migrate cleanly.
  - Bulk `0x10` world mutations in crowd-offload mode incur a `1–2 tick` (`50–100 ms`) coalescing delay on offload shards (excluding immediate `4-byte` causal micro-deltas), and Ring 2 mid-range players (`40–120`) render at `2–4 Hz` interpolated motion while Ring 3 distant players are culled under the `32 KiB/s` budget.
  - Interior backup regions incur periodic off-tick `0x19`/`0x1A` delta-sync network traffic (mitigated by content-hash deduplication — `0 B` for unchanged chunks — and `cold-upload-max-mbps` pacing).
  - Distributed automatic failover (`auto-failover-enabled: true`) requires synchronized clocks or bounded lease-TTL skew (`lease-ttl-ms` > `heartbeat-miss-threshold * heartbeat-interval-ms`) to avoid premature takeover during transient GC pauses. Under `M >= 2` proxies or multi-PoP asymmetric partitions, `0x13` epoch fencing alone is insufficient against a partitioned/GC-paused primary writing stale data; production deployments enabling `auto-failover-enabled: true` at that scale require the `§3.6.6` storage-boundary `leaseEpoch` fence and primary self-fencing.

---

## 7. Invariants & Verification Plan

- **Unified Data-Plane Invariant (Single System per Capability):** GoldLeaf and Quicksilver shall not introduce parallel engines, duplicate `LSHD` codecs, or forked visibility/world-sync/combat/handoff pipelines for cross-region border seams versus same-region crowd offload, live lease transfers, or RAID-1 mirrors. Every non-owning observer (`Overlap-as-Replica`, `Offload-as-Replica`, `PRE_WARM` target, or HRW interior mirror) shall share the exact same `0x18`/`0x19`/`0x1A`/`0x10` world-sync pipeline, `LcaRegionStorageProvider` single-writer write fence, `0x17`/`0x12` block-intent and `Rewind with Defense-Cancel` combat pipeline, `CrossShardPlayerReplicaManager` + `0x1C` 3-ring LOD visibility pipeline, and `0x14`/`0x15` + `ConnectedPlayer#connectSeamless` handoff path; mode-specific behavior shall remain strictly limited to control-plane policy (`0x13`/`0x1E` routing lookup, `0x1C` fanout topology selection, and `0x14` handoff trigger condition).
- **`S-002` (Resource Teardown):** All heartbeat (`0x1D`), crowd-offload (`0x1E`), live lease-transfer, and re-replication background tasks shall register under `ShardingBootstrapRegistrar` and terminate idempotently on shutdown; aborted live transfers shall release all temporary `0x18` subscriptions and player-handoff buffers.
- **`S-004` (Fail-Closed Validation & Fencing):** Invalid `sharding.placement` or `sharding.crowd-offload` bounds (including `release-threshold >= player-threshold`, `combat-rewind-max-ms > 200`, `ring1-max-live-replicas > ring2-max-decimated-players`, `locale-migration-majority-ratio <= 0.50 || > 1.00`, negative `capacity-weight`, non-empty `join` without a non-empty `cluster-secret`, or non-positive timeouts/byte caps) shall fail startup closed; backup and offload shards shall never write to `ColdRegionBlobStore`; stale `0x13` lease epochs, stale `0x1F` `membershipEpoch` updates, unauthenticated `0x1D`/`0x1F` join frames, and epoch-mismatched `0x1E` crowd-offload frames shall be rejected fail-closed; malformed `0x1D`/`0x1E`/`0x1F` frames shall fail CRC-32C validation with `WARNING` logs.
- **`S-005` (Zero Tick-Thread Blocking I/O):** Heartbeat emission, placement evaluation, `PRE_WARM` `.lca` hydration, `0x19`/`0x1A` mirror delta sync, `0x10` `.lca` `ODCT`/`LCD2` wire encoding, `0x1C` `24-byte` struct packing/aggregation, and failover hydration shall execute strictly off-tick.
- **Verification Gates (when implemented):**
  - **Gate 1 Unit Tests:**
    - `ShardPlacementPolicyTest`: determinism, perimeter-penalty preference over checkerboard splits, Overlap-as-Replica neighbor selection, Offload-as-Replica mirror designation, same-PoP (`localeGroup`) preference and two-regime co-location/spillover, combat-frozen 75%-majority locale lease migration (`leafshard-ADR-005`), Weighted Rendezvous declustering uniformity across $N = 4, 8$ shards, and $O(1/N)$ churn on node loss.
    - `GoldLeafShardedStorageTest`: neighbor-scoped `isPinnedOverlapRegion` (verifying non-adjacent shards do *not* pin foreign seams, while adjacent neighbors, active `0x1E` crowd-offload shards, and designated interior backups *do*), plus Pre-Warm Atomic Cutover abort/rollback and post-cutover stale-epoch write rejection.
    - `GoldLeafShardEngineTest` / `CrossShardPlayerReplicaTest`: Stage-1 clamped hitbox rewind (`<= 200 ms`, setback ring purge) and Stage-2 deterministic `0x12` Defense-Cancel ordering (shield, totem, occluding `regionMutationSeq`, hurt-time), 3-ring LOD + `32 KiB/s` per-observer byte cap enforcement, `1–2 tick` `0x10` coalescing + `.lca` `ODCT`/`LCD2` wire encoding, `STAR_AGGREGATOR` `0x1C` MTU batching with staggered flush offsets, and unified-pipeline parity verifying cross-region seam observers and same-region crowd-offload observers execute the identical `CrossShardPlayerReplicaManager`, `0x1C`, `0x17`, `0x12`, and `0x10` paths.
    - `QuicksilverShardRouterTest`: `0x1D` load-heartbeat ingestion and authenticated dynamic node join, `0x1F` multi-proxy membership convergence and stale-`membershipEpoch` / bad-`cluster-secret` rejection, owner-proxy `0x14` unicast delivery and all-proxy fanout fallback, `0x1E` crowd-offload overflow routing (same-`localeGroup` first) and epoch-mismatch rejection, scale-down drain routing, and seamless `0x13`/`0x14` live lease-transfer handoff.
  - **Live Multi-Node E2E Harnesses (`devstack/`):**
    - **Live Lease Transfer E2E:** Active hot region migrates `shard-a -> shard-b` via Pre-Warm Atomic Cutover under live player movement and block edits with `startConfigCount == 0`, zero dropped edits, and zero duplicate entity ticks.
    - **Same-Area Crowd Offload E2E:** Multiple headless bots gather in the same `16x16` section across primary + offload shard via `0x1E`, verifying `0x17` block edits, `0x12` combat, bounded `0x1C` replica visibility, and hysteresis drain-back.
    - **4-Node Declustered Failover E2E:** `SIGKILL` on 1 shard in a 4-node GoldLeaf + Quicksilver cluster distributes its interior regions across all 3 surviving shards from warm local NVMe mirrors with `0` cold-store misses for synced regions.
    - **Zero-Touch Elastic Scale-Out / Scale-In & Multi-Proxy E2E:** Boot `M = 2` `Quicksilver` proxies (simulating `na-east` and `eu-central` `localeGroup`s) and join a new `GoldLeaf` shard with an empty `world/` directory using only `join` + `cluster-secret` (zero edits to existing nodes or `quicksilver.toml`), verifying `0x1F` multi-proxy convergence, owner-proxy `0x14` handoff delivery, same-PoP wilderness lease placement, combat-frozen majority-locale migration, and zero-loading-screen player evacuation on graceful `stop`.
- **Recorded Unit & Live Verification Results (`2026-12-01` – `2026-12-02`):**

  | Suite / Harness | Scope Verified | Result |
  |---|---|---|
  | `GoldLeaf` `GoldLeafTestSuite` (`:folia-server:test`) | `440+` Gate 1 unit tests: `ShardPlacementPolicyTest`, `GoldLeafShardedStorageTest`, `GoldLeafWarmRebootTest`, `GoldLeafMembershipAndLocaleTest`, `GoldLeafCrowdOffloadTest`, `ReedSolomonCodecTest`, `ErasureCodedPeerBlobStoreTest` (incl. `healDegradedBlobs`), `GoldLeafAdr036ExtensionsTest` (`0x1E` TTL renewal, `0x16`-gated `0x14`/`0x15`, `0x22` playerdata failover, rotating `0x23` clock/weather, Ring 2 maintenance tick, transient sprint/pose NBT) | **PASS** (`0` failures) |
  | `Quicksilver` `dev.leafcraft.quicksilver.*` + `checkstyleMain`/`checkstyleTest` | `QuicksilverLshdCodecTest`, `QuicksilverShardRouterTest`, `QuicksilverAdr036ExtensionsTest` (`goldleaf:proxy_tag` HMAC, `server-group` isolation, `QuicksilverGlobalTabListManager`, `DimensionInfo` equality, `LEVEL_CHUNKS_LOAD_START` safety, `0x61`/`0x71`/`0x60` dedup, `QuicksilverChunkFanOutStore` wire-hash + one-shot overlap + `release`/`evictOutsideView`) | **PASS** (`0` failures, `0` checkstyle warnings) |
  | `devstack/test-cross-machine-bots.py --crowd-offload` (`fedora` + `bamboo`) | `4`-bot `goldleaf:proxy_tag` login, `0x1E` scale-up (`offloads=[shard-bamboo]`), `startConfigCount=0`, `/setblock`, natural mob spawning enabled, hysteresis drain-back (`offloads=[]`) | **PASS** |
  | `devstack/test-quicksilver-goldleaf-43214-stress.sh` | 4-shard NAS-less cascading `SIGKILL` + disk wipe (`4 -> 3 -> 2 -> 1 -> 4`) verifying lease consolidation, survivor continuity, and scale-back recovery | **PASS** |
  | `devstack/test-goldleaf-perception-symmetry.py` (`1`-shard vs `fedora` + `bamboo`) | Packet-transcript symmetry: `join_games=1`, `start_configs=0`, `respawns=(0 vs 0)`, `dup_chunk_resends=(0 vs 0)`, `saw_other=(True vs True)`, `disconnect=None` | **PASS** |
  | `devstack/test-goldleaf-chaos-suite.py` (`fedora` + `bamboo`) | 240 malformed/spoofed LSHD UDP frames, 4-bot rapid seam ping-pong, live remote shard `SIGKILL` + recovery (back-to-back runs) | **PASS** |
  | `devstack/test-goldleaf-inventory-survival-e2e.py` (`fedora` + `bamboo`) | `0x22` peer playerdata backup (`1,089 B` on `bamboo`), local `world/players/data/<uuid>.dat` wipe on `fedora`, exact reconnect hydration (`has_xp_17=True`, `has_diamond_sword=True`) | **PASS** |
  | `devstack/test-goldleaf-soak.py --duration-sec 90 --bots 4` (`fedora` + `bamboo`) | Continuous 4-bot seam soak: `0` disconnects, `0` loading screens, `0` fatal errors, flat FDs (`proxy=308`, `fedora=185`, `bamboo=195`) | **PASS** |
  | `devstack/test-quicksilver-server-switch-regression.py` (`fedora` + `bamboo`) | Intra-realm `/server shard-bamboo` guard + `ReceivingLevelScreen` (`GameEvent(13)` + spawn chunk) non-stall check | **PASS** |
  | `devstack/test-goldleaf-seam-return-and-fov-e2e.py` (`fedora` + `bamboo`) | Bidirectional creative flight-sprint `X=450 -> 750 -> 528 -> 450`: `held_west_of_512=136`, `missing_west_of_512=0`, `missing_total=0`, `minecraft:sprinting` preserved both ways, `overlaps_total=0`, `setbacks=0`, `respawns=0`, `radius_delta=0`, `simdist_delta=0`; live bidirectional `/weather` & `/time set` (`0x23`) verified | **PASS** |

---

## 8. References

- `GoldLeaf/docs/adr/goldleaf-ADR-001-folia-26x-thin-spi-fork-and-world-engine-plan.md`
- `GoldLeaf/docs/adr/goldleaf-ADR-034-disaggregated-sharded-storage-and-player-state-handoff.md`
- `Quicksilver/docs/adr/quicksilver-ADR-001-seamless-in-play-velocity-fork.md`
- `resource/LeafShard/docs/adr/leafshard-ADR-004-brokerless-lshd-control-ring-proxy-direct-kinematics-and-dictionary-lcas-sync.md`
- `resource/LeafShard/docs/adr/leafshard-ADR-005-geo-locale-lease-affinity-and-fps-rewind-combat-arbitration.md`
- `api/anvil-api/docs/adr/anvil-api-ADR-006-factored-layer2-pure-id-palettes-and-local-gray-bitplanes.md`
- `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/stream/LcaOrderlessDictWireTable.java`
- `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/network/LcaNetWireEngine.java`
- `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/GoldLeafPrioritizedLcaDictionary.java`
- `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/ShardedColdStorageCoordinator.java`
- `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/LcaRegionStorageProvider.java`
- `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/GoldLeafShardLeaseTable.java`
- `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/GoldLeafShardPeerTransport.java`
- `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/CrossShardPlayerReplicaManager.java`
- `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/BuiltInShardingDataContributors.java`
- `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/BuiltInScoreboardSyncBridge.java`
- `Quicksilver/proxy/src/main/java/dev/leafcraft/quicksilver/QuicksilverShardRouter.java`

---

## Appendix A: Wire Protocol, Configuration & Algorithm Addendum

This addendum supplies the normative wire layouts, configuration keys, and deterministic algorithms required to derive an interoperable implementation across `GoldLeaf` (`GoldLeafShardPeerTransport`, `GoldLeafShardEngine`, `ShardedColdStorageCoordinator`, `CrossShardPlayerReplicaManager`) and `Quicksilver` (`QuicksilverConfig`, `QuicksilverLshdCodec`, `QuicksilverShardRouter`).

### A.1 `LSHD` v1 Binary Wire Specifications & Authentication

All `LSHD` v1 frames begin with the existing 6-byte big-endian header (`DataOutputStream` encoding, `MAX_UDP_DATAGRAM_BYTES = 65_507`):

| Offset | Type | Field | Value |
|---|---|---|---|
| `0` | `int32` | `magic` | `0x4C534844` (`"LSHD"`) |
| `4` | `uint8` | `version` | `1` (`PEER_FRAME_VERSION`) |
| `5` | `uint8` | `frameType` | Opcode (`0x10`..`0x23`) |

Strings use Java modified UTF-8 (`DataOutputStream#writeUTF`) and integers are big-endian.

#### A.1.1 Authenticated Control-Plane Envelope & Anti-Replay (`S-004`)

Control-plane and replication frames `0x1D`, `0x1E`, `0x1F`, `0x20`, `0x21`, `0x22`, and `0x23` shall wrap their serialized `bodyBytes` in a uniform authenticated envelope:

```text
[6B LSHD header] [int32 crc32c] [byte[16] hmacTag] [int32 bodyLen] [byte[bodyLen] bodyBytes]
```

- **Integrity (`crc32c`):** IEEE Castagnoli CRC-32C computed over `bodyBytes` (`GoldLeafShardPeerTransport#computeCrc32c`).
- **Authentication (`hmacTag`):** First `16 bytes` (128-bit truncated) of `HMAC-SHA256(key = UTF8(clusterSecret), data = header[0..5] || bodyBytes)`.
  - When `cluster-secret` is non-empty, receivers shall verify `hmacTag` in constant time (`MessageDigest.isEqual`) before parsing `bodyBytes`, rejecting mismatches fail-closed with a `WARNING` log (`S-004`).
  - When `cluster-secret` is empty (permitted only in static-peer / loopback deployments where `join` is empty), senders shall write `16` zero bytes and receivers with an empty `cluster-secret` shall accept zero tags; a receiver with a non-empty `cluster-secret` shall reject zero tags fail-closed.
- **Anti-Replay:** Every authenticated frame carries `long timestampMillis` and (for `0x1D`/`0x1F`) a monotonic per-origin `long frameSeq`. Receivers shall reject any frame where `|System.currentTimeMillis() - timestampMillis| > clockSkewMaxMs` (default `30,000 ms`) or where `frameSeq <= lastAcceptedSeq[originId]` for the same `(originId, frameType)` (`S-004`).

#### A.1.2 `0x1D` — `FRAME_SHARD_HEARTBEAT_LOAD`

Sent off-tick (`S-005`) by each `GoldLeaf` shard every `heartbeat-interval-ms` to all active peers and `Quicksilver` proxies (and to `sharding.join[]` seeds during bootstrap). Uses the `A.1.1` envelope.

| Order | Type | Field | Constraints / Semantics |
|---|---|---|---|
| 1 | `UTF` | `nodeId` | Non-blank stable shard identifier (`<= 64` chars) |
| 2 | `UTF` | `localeGroup` | Normalized lowercase PoP tag (`<= 32` chars, default `"global"`) |
| 3 | `UTF` | `mcHost` | Advertised Minecraft TCP host for dynamic `Quicksilver` registration |
| 4 | `uint16` | `mcPort` | Advertised Minecraft TCP port (`1..65535`) |
| 5 | `UTF` | `lshdHost` | Advertised LSHD UDP host for peer mesh transport |
| 6 | `uint16` | `lshdPort` | Advertised LSHD UDP port (`1..65535`) |
| 7 | `int64` | `membershipEpoch` | Sender's latest known `0x1F` epoch (`>= 0`) |
| 8 | `int64` | `frameSeq` | Strictly monotonic per-sender sequence (`> 0`) |
| 9 | `int32` | `msptMeanMicros` | Rolling mean MSPT in microseconds (`>= 0`) |
| 10 | `int32` | `msptP95Micros` | Rolling p95 MSPT in microseconds (`>= 0`) |
| 11 | `int32` | `activePlayers` | Current local non-replica player count (`>= 0`) |
| 12 | `int32` | `localRegionsOwned` | Active primary `.lca` regions owned by this shard (`>= 0`) |
| 13 | `int64` | `nvmeFreeMb` | Free local NVMe capacity in MiB (`>= 0`) |
| 14 | `int32` | `capacityWeightMilli` | Fixed-point `round(capacityWeight * 1000)` (`250..16000`) |
| 15 | `int32` | `softPlayerCap` | Configured `sharding.placement.soft-player-cap` (`> 0`) |
| 16 | `int32` | `msptSoftCeilingMicros` | Configured `mspt-soft-ceiling * 1000` (`> 0`) |
| 17 | `uint8` | `nodeFlags` | `bit0 = DRAINING`, `bit1 = EMPTY_DISK_BOOTSTRAP` |
| 18 | `int64` | `timestampMillis` | Sender UTC wall-clock milliseconds |
| 19 | `UTF` (optional trailer) | `serverGroup` | Normalized lowercase multi-realm pool ID (`<= 32` chars; defaults to `"default"` if absent for wire compatibility) |

#### A.1.3 `0x1E` — `FRAME_CROWD_OFFLOAD_SYNC`

Broadcast by a section's primary shard to all peers and `Quicksilver` proxies when crowd offload scales up, refreshes, or drains. Uses the `A.1.1` envelope.

| Order | Type | Field | Constraints / Semantics |
|---|---|---|---|
| 1 | `UTF` | `worldId` | Non-blank world identifier |
| 2 | `int32` | `sectionX` | Folia `16x16` section X coordinate |
| 3 | `int32` | `sectionZ` | Folia `16x16` section Z coordinate |
| 4 | `UTF` | `primaryShardId` | Authoritative primary shard ID |
| 5 | `int64` | `leaseEpoch` | Must match active `0x13` lease epoch; mismatch rejected fail-closed (`S-004`) |
| 6 | `int32` | `maxPlayersPerOffload` | Overflow player cap per offload shard (`> 0`) |
| 7 | `int64` | `expiresAtMillis` | Roster lease expiration UTC milliseconds |
| 8 | `uint8` | `offloadCount` | `0..max-offload-shards-per-section` (`0` clears active offload roster) |
| 9 | `UTF[offloadCount]` | `offloadShardIds` | Ordered list of active offload shard IDs |
| 10 | `uint8` | `topologyMode` | `0 = STAR_AGGREGATOR`, `1 = LAN_MULTICAST` |
| 11 | `UTF` | `multicastGroup` | IPv4/IPv6 multicast address when `topologyMode == 1`, else `""` |
| 12 | `uint16` | `multicastPort` | Multicast UDP port when `topologyMode == 1`, else `0` |
| 13 | `int64` | `timestampMillis` | Sender UTC wall-clock milliseconds |

#### A.1.4 `0x1F` — `FRAME_CLUSTER_MEMBERSHIP_SYNC`

Broadcast by `Quicksilver` proxies to all shards and peer proxies on membership change and every `membership-gossip-interval-ms`. Uses the `A.1.1` envelope.

| Order | Type | Field | Constraints / Semantics |
|---|---|---|---|
| 1 | `UTF` | `originProxyId` | Sender proxy ID (`<= 64` chars) |
| 2 | `int64` | `membershipEpoch` | Monotonic cluster membership epoch (`>= 1`) |
| 3 | `int64` | `frameSeq` | Strictly monotonic per-proxy gossip sequence (`> 0`) |
| 4 | `int32` | `globalPlayerCount` | Sum of active players across known proxies (`>= 0`) |
| 5 | `int64` | `timestampMillis` | Sender UTC wall-clock milliseconds |
| 6 | `uint16` | `shardCount` | Number of `ShardMemberRecord` entries (`0..512`) |
| 7 | `ShardMemberRecord[]` | `activeShards` | Each: `(UTF nodeId, UTF localeGroup, UTF mcHost, uint16 mcPort, UTF lshdHost, uint16 lshdPort, int32 capacityWeightMilli, uint8 state [0=ACTIVE, 1=DRAINING, 2=SUSPECT], int64 lastHeartbeatMillis)` |
| 8 | `uint16` | `proxyCount` | Number of `ProxyMemberRecord` entries (`0..64`) |
| 9 | `ProxyMemberRecord[]` | `activeProxies` | Each: `(UTF proxyId, UTF localeGroup, UTF lshdHost, uint16 lshdPort, UTF publicHost, uint16 publicPort, int32 activePlayers, uint8 state [0=ACTIVE, 1=DRAINING, 2=SUSPECT], int64 lastHeartbeatMillis)` |
| 10 | `uint16` | `kickCount` | Number of `DuplicateKickNotice` entries (`0..128`) |
| 11 | `DuplicateKickNotice[]` | `duplicateKicks` | Each: `(int64 uuidMsb, int64 uuidLsb, UTF winningProxyId, int64 loginEpochMs)` |

#### A.1.5 `0x20` — `FRAME_LEASE_TRANSFER_CTRL` (Live Lease-Transfer Handshake)

Coordinates the 4-state `Pre-Warm Atomic Cutover` (`§3.2`) between `sourceShard` and `targetShard`. Uses the `A.1.1` envelope.

| Order | Type | Field | Constraints / Semantics |
|---|---|---|---|
| 1 | `int64, int64` | `transferId` | `UUID` (`msb`, `lsb`) uniquely identifying the live-transfer attempt |
| 2 | `UTF` | `worldId` | Non-blank world identifier |
| 3 | `int32` | `sectionX` | Folia `16x16` section X coordinate |
| 4 | `int32` | `sectionZ` | Folia `16x16` section Z coordinate |
| 5 | `UTF` | `sourceShardId` | Current primary shard ID |
| 6 | `UTF` | `targetShardId` | Candidate receiving shard ID |
| 7 | `int64` | `currentLeaseEpoch` | Active `0x13` epoch being transferred |
| 8 | `uint8` | `phaseOp` | `0x01 = PRE_WARM_REQ`, `0x02 = PRE_WARM_READY`, `0x03 = QUIESCE_FLUSH_DONE`, `0x04 = QUIESCE_ACK`, `0x05 = TRANSFER_ABORT` |
| 9 | `int64` | `finalVoxelSeq` | Highest `0x10` mutation sequence flushed during `QUIESCE` (`0` for non-quiesce ops) |
| 10 | `int32` | `expectedPlayerCount` | Number of `0x15` final player snapshots expected (`>= 0`) |
| 11 | `UTF` | `reason` | Non-empty diagnostic reason on `TRANSFER_ABORT`, else `""` |
| 12 | `int64` | `timestampMillis` | Sender UTC wall-clock milliseconds |

**Handshake Sequence & `QUIESCE` Mutation Policy:**
1. `sourceShard` sends `0x20 (PRE_WARM_REQ)` -> `targetShard` subscribes (`0x18`), hydrates `.lca` deltas (`0x19`/`0x1A`), primes replicas (`0x1C`/`0x15`), and replies `0x20 (PRE_WARM_READY)`.
2. `sourceShard` enters `QUIESCE` (`<= lease-transfer-quiesce-timeout-ms`). While quiesced, inbound player block/entity mutation packets on `sourceShard` shall be **buffered in a bounded per-section queue (`<= 256` events)**; overflow rejects the action cleanly with user feedback (never silent drop, `S-004`). Once all `0x10` voxels, `0x11` ticks, and `0x15` snapshots are flushed, `sourceShard` sends `0x20 (QUIESCE_FLUSH_DONE)`.
3. `targetShard` verifies `finalVoxelSeq` and all `expectedPlayerCount` `0x15` ACKs (`0x16`), then replies `0x20 (QUIESCE_ACK)`.
4. Upon `QUIESCE_ACK`, `targetShard` and `sourceShard` broadcast `0x13` (`leaseEpoch = currentLeaseEpoch + 1`). `sourceShard` discards buffered `QUIESCE` actions (clients re-interact after seamless handoff, guaranteeing zero duplicate execution) and drains players via `0x14`.
5. On timeout or `0x20 (TRANSFER_ABORT)` prior to `0x13 (epoch + 1)`, `sourceShard` unquiesces immediately, replays buffered `QUIESCE` actions in FIFO order, and releases temporary transfer state (`S-002`).

#### A.1.6 Backward-Compatible Extensions to Existing `0x10`, `0x12`, and `0x1C` Frames

To preserve full wire compatibility with existing `LSHD` v1 frames (`GoldLeafShardPeerTransport`), extensions use sentinel fields or trailing versioned blocks:

- **`0x10` (`FRAME_HALO_VOXEL_BATCH` v1.1 Envelope):**
  - Existing v1 writes `(UTF worldId, int64 regionId, int32 count >= 0, ...)`.
  - When `count == -1` (`0xFFFFFFFF`), the remainder of the frame carries the v1.1 extended payload:
    `[uint8 flags (bit0=LCA_WIRE_ENCODED, bit1=HAS_CAUSAL_MICRO_DELTAS)] [int64 regionMutationSeq] [int32 crc32c] [int32 payloadLen] [byte[payloadLen] payload] [uint16 microDeltaCount] [uint32[microDeltaCount] causalMicroDeltas]`.
  - When `bit0 (LCA_WIRE_ENCODED)` is set, `payload` carries an `LcaOrderlessDictWireTable` (`ODCT`) / `LcaNetWireEngine` (`LCD2`) encoded `SectionWireSlice` batch keyed by `GoldLeafPrioritizedLcaDictionary` (no Zlib/`Deflate` and no static dictionary asset); when `bit0` is clear, `payload` carries raw uncompressed v1 voxel entries as a fallback.
  - Each `4-byte` `causalMicroDelta` packs `(chunkOffsetX:4, chunkOffsetZ:4, localX:4, localZ:4, localY:10, solidFlag:1, reserved:5)` to preserve immediate movement/combat line-of-sight causality alongside `1–2 tick` coalesced bulk `payload`.
- **`0x12` (`FRAME_COMBAT_ARBITRATION` v1.1 Trailer):**
  - Existing v1 ends after `boolean approved`.
  - When `in.available() >= 22`, a trailing v1.1 rewind block follows:
    `[uint8 extVersion (= 1)] [int64 fireEpochMs] [int32 attackerOneWayLatencyMs] [int64 regionMutationSeq] [uint8 combatFlags (bit0=PRE_VERIFIED_REWIND, bit1=DEFENSE_CANCELLED)]`.
  - Frames without the trailer decode with `extVersion = 0` and fall back to legacy non-rewound arbitration.
- **`0x1C` (`FRAME_PLAYER_KINEMATICS` v1.1 Quantized & Aggregated Envelope):**
  - Existing v1 `bodyBytes` starts with `(UTF originShardId, UTF worldId, int16 entryCount >= 1, ...)`.
  - When `entryCount == -1` (`0xFFFF`), the body carries the v1.1 quantized layout:
    `[uint8 subMode (0=DIRECT_QUANTIZED, 1=STAR_AGGREGATED, 2=LAN_MULTICAST)] [int64 tickSeq] [int32 regionOriginX] [int32 regionOriginZ] [uint16 identityCount] [IdentityEntry[identityCount]: (int32 playerSlotId, int64 uuidMsb, int64 uuidLsb, UTF playerName)] [uint16 sampleCount] [QuantizedKinematic24B[sampleCount]]`.
  - Each `QuantizedKinematic24B` entry is **exactly `24` bytes**:
    - `int32 playerSlotId` (`4 B`, mapped via `IdentityEntry`)
    - `int32 qx` (`4 B`, `round((x - (regionOriginX << 9)) * 4096.0)`)
    - `int32 qy` (`4 B`, `round(y * 4096.0)`)
    - `int32 qz` (`4 B`, `round((z - (regionOriginZ << 9)) * 4096.0)`)
    - `int8 yRot` (`1 B`, `floor(yRot * 256 / 360)`)
    - `int8 xRot` (`1 B`, `floor(xRot * 256 / 360)`)
    - `int8 yHeadRot` (`1 B`, `floor(yHeadRot * 256 / 360)`)
    - `uint8 flags` (`1 B`: `bit0=ON_GROUND`, `bit1=SNEAKING`, `bit2=SPRINTING`, `bit3=REMOVED`, `bit4=PROMOTE_IN_PLACE`, `bit5=DEMOTE_IN_PLACE`, `bit6=RING2_DECIMATED`, `bit7=SETBACK_PURGE`)
    - `int16 qvx`, `int16 qvz` (`4 B`, horizontal velocity in `1/4096` blocks/tick clamped to `[-8, +8)` for Ring 2 interpolation).

#### A.1.7 `0x22` (`FRAME_PLAYER_DATA_BACKUP`) & `0x23` (`FRAME_WORLD_CLOCK_SYNC`)

Both frames use the `A.1.1` authenticated envelope (`CRC-32C` + `HMAC-SHA256`):

- **`0x22` — `FRAME_PLAYER_DATA_BACKUP` (NAS-Less Offline Playerdata Replication):**
  - Replicates and fetches `playerdata/<uuid>.dat` blobs across peers (`op`: `PUT`, `GET_REQ`, `GET_RESP`) with `(UUID playerId, int64 modifiedMillis, int32 crc32c, byte[] datBytes)` so offline player inventories/XP survive prolonged shard loss without `shared-playerdata-dir`.
- **`0x23` — `FRAME_WORLD_CLOCK_SYNC` (Rotating-Authority World Clock & Weather Sync):**
  - Broadcasts `(UTF worldId, UTF serverGroup, UTF originShardId, int64 authorityEpoch, int64 dayTicks, boolean raining, boolean thundering, int64 timestampMillis)` on heartbeat and immediately on `/time`, `/weather`, natural weather transitions, or sleep night-skip. Followers accept frames with `authorityEpoch >= localEpoch` (tie-breaking on `originShardId`) and apply updates on Folia's global tick thread (`F-001`).
- **`0x15` (`FRAME_PLAYER_STATE_SNAPSHOT`) Wire MTU & Transient Tags:**
  - `PLAYER_STATE_FRAGMENT_MTU_BYTES = 1_024` (max `512` fragments = `524,288 B` compressed NBT) keeps every UDP datagram under the `1,280 B` WireGuard/Tailscale/IPv6 minimum MTU. Snapshots carry `GoldLeafClientEntityId`, `GoldLeafSprinting`, `GoldLeafShiftKeyDown`, `GoldLeafSwimming`, and `GoldLeafFallFlying` alongside vanilla NBT and `GoldLeafShardStateService` contributions.

### A.2 Configuration Surface Additions (`goldleaf.yml` & `quicksilver.toml`)

#### A.2.1 Additional `config/goldleaf.yml` Keys

Add the following keys to `§4.2` under `sharding`, `sharding.placement`, and `sharding.crowd-offload`:

```yaml
sharding:
  server-group: "default"               # Normalized lowercase multi-realm pool ID isolating leases, 0x1D/0x1E & tab list
  mc-advertise-host: ""                 # Optional override for 0x1D mcHost (defaults to local non-loopback IP)
  mc-advertise-port: 0                  # 0 = use server.properties server-port
  lshd-advertise-host: ""               # Optional override for 0x1D lshdHost
  lshd-advertise-port: 0                # 0 = use bound LSHD UDP port
  clock-skew-max-ms: 30000              # Max tolerated timestamp skew on authenticated 0x1D/0x1E/0x1F/0x20 frames
  placement:
    soft-player-cap: 100                # Active player count triggering +100.0 saturation penalty (leafshard-ADR-005)
    mspt-soft-ceiling: 40.0             # Mean MSPT (ms) triggering +100.0 saturation penalty
    static-territories: []              # Optional [{ world, min-region-x, max-region-x, min-region-z, max-region-z, primary-shard }]
  crowd-offload:
    multicast-group: "239.255.76.83"    # Used only when kinematics-topology == "LAN_MULTICAST"
    multicast-port: 25586               # Used only when kinematics-topology == "LAN_MULTICAST"
```

#### A.2.2 `quicksilver.toml` Configuration Surface (`QuicksilverConfig`)

Extend `QuicksilverConfig` with the following keys (defaulting cleanly when `enabled = false`):

```toml
[quicksilver]
enabled = false
proxy-id = "auto"                       # "auto" generates & persists a stable proxy ID on first boot
locale-group = "global"                 # Normalized lowercase PoP tag (e.g. "na-east", "eu-central")
bind-host = "0.0.0.0"
bind-port = 25585
public-address = ""                     # Optional "host:port" advertised for Minecraft 1.20.5+ TransferPacket drain
cluster-secret = ""                     # Required when dynamic shard join or peer-proxies is used (S-004)
peer-proxies = []                       # Optional list of peer Quicksilver LSHD UDP endpoints ("host:port")
soft-player-cap = 100                   # Must be > 0; aligns with GoldLeaf saturation penalty
mspt-soft-ceiling = 40.0                # Must be > 0.0; aligns with GoldLeaf saturation penalty
clock-skew-max-ms = 30000               # Anti-replay wall-clock tolerance for 0x1D/0x1E/0x1F (must be > 0)
membership-gossip-interval-ms = 2000    # 0x1F periodic gossip cadence (must be > 0)
shard-evict-timeout-ms = 10000          # Timeout before a silent shard is marked SUSPECT/evicted (must be > gossip interval)
global-tab-list-enabled = true          # Proxy-owned unified per-server-group player tab list (QuicksilverGlobalTabListManager)
```

Fail-closed validation (`S-004`): `QuicksilverConfig` shall reject non-positive `soft-player-cap`, `mspt-soft-ceiling`, `clock-skew-max-ms`, `membership-gossip-interval-ms`, or `shard-evict-timeout-ms <= membership-gossip-interval-ms`, and shall fail startup closed if `peer-proxies` is non-empty while `cluster-secret` is blank.

### A.3 Deterministic Placement, E-HRW & Auto-Weight Algorithms

All GoldLeaf shards and Quicksilver proxies shall execute the exact algorithms below so independent computations converge identically without external consensus.

#### A.3.1 Exponential Weighted Rendezvous Hashing (E-HRW)

Given `(worldId, rx, rz)` and candidate shard `s` with positive weight `w_s = capacityWeightMilli / 1000.0`:

1. Compute `digest = SHA-256(UTF8("GL-HRW-v1\0") || UTF8(worldId) || 0x00 || int32be(rx) || int32be(rz) || 0x00 || UTF8(s))`.
2. Extract the first 8 bytes of `digest` as big-endian unsigned 64-bit integer `h64`.
3. Map `h64` to strictly positive uniform `u in (0, 1]` using IEEE-754 exact 53-bit precision:
   $$u = \frac{(\text{h64} \ggg 11) + 1.0}{2^{53}}$$
4. Compute score:
   $$\text{score}(s) = \frac{-w_s}{\ln(u)}$$
5. Rank candidates by `score(s)` descending; break exact ties by `Long.compareUnsigned(h64A, h64B)` descending, then `shardId` UTF-16 lexicographical order ascending.

Because `score(s)` follows an exponential distribution with rate $1/w_s$, selection probability is strictly proportional to $w_s / \sum_j w_j$ regardless of weight heterogeneity.

#### A.3.2 Initial Spatial Partitioner (Unleased Regions)

When resolving primary ownership for `(worldId, rx, rz)`:
1. **Static Territory Match:** If `static-territories` contains a matching bounding box for `(worldId, rx, rz)` and the named shard is `ACTIVE`, assign that shard.
2. **Existing Lease:** If an unexpired `0x13` lease exists, keep its current `ownerShardId`.
3. **Coarse-Grid Super-Region E-HRW (`4x4` `.lca` regions = `128x128` chunks):**
   - Compute `superX = Math.floorDiv(rx, 4)` and `superZ = Math.floorDiv(rz, 4)`.
   - Filter candidate `ACTIVE` shards to those matching the requesting proxy's `localeGroup` that are unsaturated (`activePlayers < softPlayerCap && msptMean < msptSoftCeiling`); if none exist, fall back to all unsaturated `ACTIVE` shards globally, then all `ACTIVE` shards globally.
   - Select the winning shard via `E-HRW(worldId, superX, superZ, shardId)` from `A.3.1`. Grouping `4x4` regions guarantees compact contiguous territories ($O(\sqrt{K})$ seam perimeter) with zero manual seed-point configuration.

#### A.3.3 Automatic `capacityWeight` Formula (`capacity-weight: 0`)

Evaluated on boot and refreshed every `60 s` off-tick (`S-005`):

```text
cpuFactor  = max(1, availableProcessors) / 4.0
heapFactor = max(1.0, maxHeapBytes / 1073741824.0) / 8.0
nvmeFactor = clamp(nvmeFreeMb / 51200.0, 0.25, 4.0)
capacityWeight = clamp(0.55 * cpuFactor + 0.35 * heapFactor + 0.10 * nvmeFactor, 0.25, 16.0)
capacityWeightMilli = round(capacityWeight * 1000.0)   // range [250, 16000]
```

### A.4 Multi-Proxy `0x1F` Equal-Epoch Conflict Resolution

When `M >= 2` active-active `Quicksilver` proxies concurrently accept shard joins or evictions and emit divergent `0x1F` frames with the same `membershipEpoch`:

1. **Stale Rejection:** Any `0x1F` with `incoming.membershipEpoch < localMembershipEpoch` is rejected fail-closed (`S-004`).
2. **Strict Advance (`incoming.membershipEpoch > localMembershipEpoch`):** Adopt `incoming.membershipEpoch` and merge `activeShards[]` and `activeProxies[]` by retaining the entry with the greater `lastHeartbeatMillis` per `nodeId`/`proxyId` (dropping entries absent from the newer epoch only once their `lastHeartbeatMillis` is older than `shard-evict-timeout-ms`).
3. **Equal-Epoch LWW-Element-Set Merge (`incoming.membershipEpoch == localMembershipEpoch`):**
   - Union `activeShards[]` and `activeProxies[]` keyed by `nodeId`/`proxyId`.
   - For conflicting records of the same member, choose the winner by `(lastHeartbeatMillis DESC, stateOrdinal DESC [SUSPECT > DRAINING > ACTIVE], originProxyId ASC)`.
   - If the merged set differs from the proxy's pre-merge roster, the proxy schedules a convergence broadcast after a deterministic jitter (`50 ms` for the lexicographically smallest `proxyId`, `250 ms` for others) that increments `membershipEpoch = localMembershipEpoch + 1` and broadcasts the converged `0x1F`.

### A.5 Owner-Proxy Tagging Wire Channel (`goldleaf:proxy_tag`)

During the Minecraft `Login` phase — immediately after Velocity Modern Forwarding succeeds and before `LoginSuccess` — `Quicksilver` shall send a login plugin message on channel `goldleaf:proxy_tag` (and `GoldLeaf` shall acknowledge it with an empty response):

| Order | Type | Field | Notes |
|---|---|---|---|
| 1 | `uint8` | `version` | `1` |
| 2 | `UTF` | `proxyId` | Owning `Quicksilver` proxy ID (`<= 64` chars) |
| 3 | `UTF` | `localeGroup` | Normalized lowercase PoP tag (`<= 32` chars) |
| 4 | `int64` | `timestampMillis` | Proxy UTC wall-clock milliseconds |
| 5 | `byte[16]` | `hmacTag` | First 16 bytes of `HMAC-SHA256(UTF8(clusterSecret), version \|\| UTF8(proxyId) \|\| UTF8(localeGroup) \|\| uuidMsb \|\| uuidLsb \|\| int64be(timestampMillis))` |

- `GoldLeafShardEngine` shall verify `hmacTag` and `|now - timestampMillis| <= clockSkewMaxMs` fail-closed when `cluster-secret` is configured (`S-004`), binding `playerUuid -> (proxyId, localeGroup)` for $O(1)$ `0x14` unicast delivery and `§3.9.5` majority-locale occupancy tracking.
- If a legacy proxy does not send `goldleaf:proxy_tag`, `GoldLeafShardEngine` binds `proxyId = null, localeGroup = "global"` and uses the `§3.9.2` all-proxy `0x14` fanout fallback.

### A.6 Ring 2 Virtual Replicas & `.lca` Wire Encoding (`0x10` v1.1)

- **Ring 2 Decimated Players (`CrossShardPlayerReplicaManager`):** Ring 2 players (`40..120`) shall be rendered as **packet-only lightweight virtual entities** (emitting `ClientboundPlayerInfoUpdatePacket`, `ClientboundAddEntityPacket`, `ClientboundMoveEntityPacket` / `ClientboundTeleportEntityPacket`, and `ClientboundRemoveEntitiesPacket` directly to observing clients at `ring2-update-hz`, using `qvx`/`qvz` from `0x1C` for smooth client interpolation) without spawning a `ServerPlayer` in `ServerLevel` or running server-side entity ticks. Promoting `Ring 2 -> Ring 1` upgrades the replica in place reusing the exact same client `entityId` (zero flicker); demoting `Ring 1 -> Ring 2` detaches the `ServerPlayer` from `ServerLevel` tick lists while keeping the client `entityId` alive.
- **`.lca` Wire Encoding (`LcaOrderlessDictWireTable` / `LcaNetWireEngine`):** `0x10` v1.1 bulk world-delta payloads (`bit0 = LCA_WIRE_ENCODED`) shall reuse `.lca`'s existing dynamic dictionary encoding (`LcaOrderlessDictWireTable` `ODCT` `4,096`-slot content-addressed table with per-peer `512 B` `KnownSlotBitSet`, `LcaNetWireEngine` `LCD2`, and `GoldLeafPrioritizedLcaDictionary`). In accordance with `anvil-api-ADR-006`, `0x10` shall **never** use Zlib/`Deflate` or bundle static/offline-trained chunk dictionary blobs. If a peer receives an `ODCT` `refWord16` for a slot missing from its local table or fails `CRC-32C` / slice decoding, it shall reject the frame fail-closed with a `WARNING` log, reset its `KnownSlotBitSet` for that peer, and issue a `0x18` re-sync rather than silently corrupting chunk data (`S-004`).

### A.7 Incremental Implementation Order & Status Matrix

| Milestone / Capability | Status | Verification Evidence |
|---|---|---|
| **Milestone 1 (Core Placement, Telemetry & Declustered RAID-1):** `ShardPlacementPolicy` (`A.3.1`–`A.3.3`, Overlap/Offload-as-Replica, declustered RAID-1), neighbor-scoped `isPinnedOverlapRegion` (`§3.4.1`), `0x1D` heartbeats (`A.1.2`), off-tick `0x19`/`0x1A` mirror sync, `epoch + 1` crash failover (`§3.6`), `3 s` `0x15` online player checkpointing | **Implemented & Live-Verified** | `ShardPlacementPolicyTest`, `GoldLeafShardedStorageTest`, `GoldLeafWarmRebootTest`, live `fedora` + `bamboo` `SIGKILL` failover (`delta = (0.0, 0.0, 0.0)`) |
| **Milestone 2 (Zero-Touch Join, Multi-Proxy Gossip & Geo-Locale):** `QuicksilverConfig` (`A.2.2`), authenticated `0x1F` membership gossip + `A.4` LWW equal-epoch merge, dynamic `0x1D -> 0x1F` registration, Two-Regime geo-locale routing & combat-frozen 75%-majority migration (`§3.9.4`–`§3.9.5`) | **Implemented & Live-Verified** | `GoldLeafMembershipAndLocaleTest`, `QuicksilverShardRouterTest`, `devstack/test-quicksilver-goldleaf-adr036-e2e.sh` |
| **Milestone 3 (Live Lease Transfers, Halo Movement & Dynamic Rebalancing):** `0x20` Pre-Warm Atomic Cutover (`§3.2`, `/goldleaf shard drain`), low-load single-shard consolidation, `§3.1.2` perimeter-penalized load rebalancing, automatic `static-territories` fail-back, halo-aware Folia continuous movement (`TELEPORT_FLAG_SILENT_HALO_TRANSFER`), zero-flash seamless UX (`LEVEL_CHUNKS_LOAD_START` suppression + `goldleaf:hud`) | **Implemented & Live-Verified** | `GoldLeafWarmRebootTest`, `ShardPlacementPolicyTest`, `BuiltInShardingDataTest`, `devstack/test-cross-machine-bots.py` (`--split-seam` 7/7 continuous tick-by-tick flight + `--dynamic` 2/2) |
| **Milestone 4 (Crowd Offload & 3-Plane Netcode):** `0x1E` roster sync, lease-coupled TTL renewal & hysteresis (`A.1.3`), `0x10`/`0x12`/`0x1C` v1.1 codecs (`A.1.6`), `Rewind with Defense-Cancel`, 3-ring LOD (`32 KiB/s` cap) + packet-only Ring 2 NMS virtual entities wired into `CrossShardPlayerReplicaManager#runMaintenanceTick` with same-`entityId` Ring 1↔2 promotion (`A.6`), `STAR_AGGREGATOR` relay, `Offload-as-Replica` (`§3.4.3`), `Quicksilver` overflow routing | **Implemented & Live-Verified** | `GoldLeafCrowdOffloadTest`, `GoldLeafAdr036ExtensionsTest`, `QuicksilverLshdCodecTest`, `QuicksilverShardRouterTest`, live `fedora` + `bamboo` `devstack/test-cross-machine-bots.py --crowd-offload` (scale-up + hysteresis drain-back) |
| **Milestone 5a (NAS-Less RAID-5/6 Cold Archive & Stripe Healing):** `ReedSolomonCodec` ($\text{GF}(2^8)$ systematic Cauchy), `ErasureCodedPeerBlobStore` (`§3.7`) + `healDegradedBlobs` background stripe healing onto replacement peers, authenticated `0x21` (`FRAME_EC_BLOB_OP`) chunked peer RPC, `sharding.storage.cold-store-mode: ERASURE_CODED_PEER` | **Implemented (Gate 1 Unit-Tested)** | `ReedSolomonCodecTest`, `ErasureCodedPeerBlobStoreTest` (RAID-5 `(2,1)` single-node loss, RAID-6 `(4,2)` dual-node loss, corrupt-fragment CRC-32C rejection, RAID-5 stripe healing before second failure), `GoldLeafTestSuite` |
| **Milestone 5b (Proxy Tagging, Global Tab List & Multi-Realm Server Groups):** `goldleaf:proxy_tag` HMAC login channel (`A.5`) + O(1) `0x14` unicast, proxy-owned global tab list (`QuicksilverGlobalTabListManager`), explicit multi-realm `server-group` namespace in `GoldLeaf` & `QuicksilverShardRouter` (`§3.10`), intra-realm `/server` guard | **Implemented & Live-Verified** | `GoldLeafAdr036ExtensionsTest`, `QuicksilverAdr036ExtensionsTest`, live `fedora` + `bamboo` `--crowd-offload` & `test-quicksilver-server-switch-regression.py` |
| **Milestone 5c (Seamless Player Operations, NAS-Less Playerdata & Resilience Hardening):** `DimensionInfo` equality (`0` bogus `RespawnPacket`s), `awaitingLevelChunksLoadStart` tracking, `0x61`/`0x71`/`0x60` dedup, one-shot overlap + `evictOutsideView` chunk-view stitching, immediate cross-region halo chunk send & silent halo chunk preservation, zero-blackout/zero-setback seamless join, constant `LocalPlayer` `entityId` + transient sprint/pose FOV sync, `0x16`-ACK-gated `0x14`/`0x15` (`1,024 B` MTU), rotating `0x23` world-clock/weather/sleep sync, `0x22` NAS-less offline playerdata backup/recovery, `ThreadedRegionizer` 64-bit neighbor mask & `NaturalSpawner` region guard | **Implemented & Live-Verified** | `GoldLeafTestSuite`, `Quicksilver` test suite, live `fedora` + `bamboo` `test-goldleaf-seam-return-and-fov-e2e.py`, `test-goldleaf-perception-symmetry.py`, `test-goldleaf-inventory-survival-e2e.py`, `test-goldleaf-chaos-suite.py`, `test-goldleaf-soak.py`, `test-quicksilver-goldleaf-43214-stress.sh` (`4->3->2->1->4`) |
| **Milestone 5d & Deferred Extensions:** `ColdRegionBlobStore` monotonic `leaseEpoch` fence & primary self-fencing (`§3.6.6`), multi-proxy asymmetric partition chaos tests, full human-client cross-seam interaction sweep (chests/containers, projectiles, mounts, Nether/End portals) | **Deferred (Specified, Not Yet Implemented)** | Tracked as follow-on work behind existing `ColdRegionBlobStore`, `GoldLeafShardEngine`, and `Quicksilver` seams |


---

## References

- Related ADRs: [`goldleaf-ADR-001`](goldleaf-ADR-001-folia-26x-thin-spi-fork-and-world-engine-plan.md), [`goldleaf-ADR-034`](goldleaf-ADR-034-disaggregated-sharded-storage-and-player-state-handoff.md), [`goldleaf-ADR-042`](goldleaf-ADR-042-elastic-sharding-hibernation-and-demand-redistribution.md), [`goldleaf-ADR-043`](goldleaf-ADR-043-always-on-host-storage-daemon-and-wal-raid-plane.md)
- External Literature & Standards:
  - D. G. Thaler & C. V. Ravishankar, *"Using Name-Based Mappings to Increase Hit Rates,"* *IEEE/ACM Transactions on Networking*, 6(1):1–14, Feb. 1998, [DOI: 10.1109/90.663936](https://doi.org/10.1109/90.663936) ([PDF](https://www.microsoft.com/en-us/research/wp-content/uploads/2017/02/HRW98.pdf)) (Highest Random Weight / Rendezvous Hashing foundation for E-HRW).
  - M. Holland & G. A. Gibson, *"Parity Declustering for Continuous Operation in Redundant Disk Arrays,"* *5th ACM ASPLOS*, pp. 23–35, 1992 ([CMU PDL PDF](https://www.pdl.cmu.edu/PDL-FTP/Declustering/ASPLOS.pdf)) (declustered RAID failover load distribution).
  - I. S. Reed & G. Solomon, *"Polynomial Codes Over Certain Finite Fields,"* *Journal of the Society for Industrial and Applied Mathematics*, 8(2):300–304, 1960, [DOI: 10.1137/0108018](https://doi.org/10.1137/0108018) (`ReedSolomonCodec` erasure coding).
  - G. Castagnoli, S. Bräuer, & M. Herrmann, *"Optimization of Cyclic Redundancy-Check Codes with 24 and 32 Parity Bits,"* *IEEE Trans. Communications*, 41(6):883–892, 1993, [DOI: 10.1109/26.231911](https://doi.org/10.1109/26.231911) (CRC-32C integrity checks, [RFC 3385](https://www.rfc-editor.org/info/rfc3385) / [RFC 3720](https://www.rfc-editor.org/info/rfc3720)).
