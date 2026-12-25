# goldleaf-ADR-056: Generalized Kinematic Telemetry, Combat Rewind, and Local Voxel-Delta Context SPI (`KinematicTelemetryService`)

- **Status:** Accepted
- **Date:** 2026-12-20
- **Governing Context:** `GoldLeaf` (`:GoldLeaf:folia-api`, `:GoldLeaf:folia-server`, `:GoldLeaf:storage-daemon`), `api/anvil-api` (Java 17), `anvil-api-ADR-003`, `anvil-api-ADR-007`, `goldleaf-ADR-001`, `goldleaf-ADR-002`, `goldleaf-ADR-006`, `goldleaf-ADR-013`, `goldleaf-ADR-015`, `goldleaf-ADR-036`, `goldleaf-ADR-043`, `goldleaf-ADR-044`, `goldleaf-ADR-050`, `goldleaf-ADR-053`, `goldleaf-ADR-054`, `goldleaf-ADR-055`, `goldleaf-ADR-057`, `goldleaf-ADR-058`, `leafshard-ADR-004`, `leafshard-ADR-005`, `leafsleuth-ADR-002`, `leafsleuth-ADR-004`, `leafsleuth-ADR-005`, `GL-PATCH-001`, `REQ-GL-ARCH-002`, `S-001`, `S-002`, `S-004`, `S-005`, `S-007`, `F-001..F-003`, `Rule D-011`.

---

## Context

### 1. Fragmented Kinematics, Combat, and Collision Capture Across Existing Plugins

Anticheats, behavioral profilers, replay recorders, fuzzing/QA oracles, and combat-analytics plugins all observe the same underlying server signals: client packet arrival cadence, server-state acknowledgments, pre-physics actor kinematics, combat hit geometry, and recent local block mutations. Under standard Paper and Folia APIs, every consumer family implements an incompatible, high-overhead workaround:

1. **Per-Player World Duplication in Prediction Anticheats:** Modern prediction anticheats (`GrimAC`, `Polar`, `Intave`) intercept inbound and outbound Netty frames via `PacketEvents` or `ProtocolLib` and maintain a separate palette-compressed clone of surrounding chunks per connected player (`16..64 KiB` per chunk per player) to evaluate collision shapes off-tick with lag compensation. On a 100-player server, replicating chunk collision data in plugin heap wastes hundreds of megabytes of RAM, introduces Netty/classloader version coupling across Minecraft `26.x` updates, and breaks Folia region-thread isolation.
2. **Post-Physics Allocation Churn and Missing Network Context in Behavioral Profilers:** Plugins that stay on Bukkit events (for example `SleuthBehaviorListener` in `resource/LeafSleuth`) subscribe to `PlayerMoveEvent` and `EntityDamageByEntityEvent`. Those events fire after vanilla movement resolution, allocate `Location` and event objects on Folia region tick threads (conflicting with [`goldleaf-ADR-053`](goldleaf-ADR-053-static-memory-envelope-zero-full-gc-and-bounded-shard-capacity.md)'s zero-Full-GC stillness SLO), omit Netty monotonic packet arrival timestamps (`arrivalNanoTime`) needed to separate genuine sub-tick packet bursts from tick-batching jitter, omit client input flags and transaction/pong RTT correlation, and omit rewound victim hitbox geometry and post-hit knockback compliance.
3. **Duplicate Hitbox Rings and Unshared Capture Seams:** GoldLeaf already owns four closely related low-level seams: `ConnectionPacketRing` ([`goldleaf-ADR-050`](goldleaf-ADR-050-zero-alloc-connection-ring-and-vfs-extent-latched-lca-io.md)), `RegionAuditRing` (`24 B`/mutation, [`goldleaf-ADR-055`](goldleaf-ADR-055-causal-ast-attributed-audit-and-split-plane-sidecar-index.md)), `LevelChunkSection#sectionEpoch` ([`goldleaf-ADR-013`](goldleaf-ADR-013-vanilla-faithful-micro-optimization-boundary-and-section-epoch-reuse.md)), and `CrowdOffloadCoordinator`'s setback-fenced hitbox ring (`<= 350 ms` history, `<= 200 ms` clamped rewind, [`goldleaf-ADR-036`](goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md) / `leafshard-ADR-005`). Building separate capture rings for anticheat hooks, `LeafSleuth`, and PvP replay would violate [`goldleaf-ADR-036`](goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md)'s Unified Data-Plane Invariant.
4. **Volume Mismatch Against Always-On World Audit Planes:** `100` active players at `20 Hz` generate `2,000` frames/s (`172.8M` frames/day). Writing continuous kinematics unconditionally into [`goldleaf-ADR-054`](goldleaf-ADR-054-lossless-4d-spatiotemporal-pitr-and-surgical-restore.md) (`.lcp`) or [`goldleaf-ADR-055`](goldleaf-ADR-055-causal-ast-attributed-audit-and-split-plane-sidecar-index.md) (`LCAU`) would emit `4.1..8.3 GB/day` raw per `100` players (exceeding [`goldleaf-ADR-043`](goldleaf-ADR-043-always-on-host-storage-daemon-and-wal-raid-plane.md)'s `1.83 GB/day` raw world chunk-delta WAL across `100` survival regions) and destroy `5 min` intra-epoch coalescing. Continuous kinematics belong in a bounded Tier 0 in-RAM primitive ring, touching SSD storage only when an explicit trigger flushes a bounded clip directly off-tick to companion [`goldleaf-ADR-057`](goldleaf-ADR-057-lctk-spatiotemporal-kinematic-clip-format-and-virtual-replay.md) (`LCTK-ICD-1.0`) without Bukkit event chaining, while replay playback itself remains strictly a plugin responsibility.

### 2. Generalization-First Design Principle

Rather than introducing a single-purpose anticheat hook, a `LeafSleuth`-only bridge, or a player-only movement logger, this ADR specifies a **generalized, single-capture, multi-consumer runtime telemetry plane**:

1. **Consumer-Agnostic Single Capture:** One bounded per-actor primitive flight-recorder ring feeds real-time prediction/combat anticheats, statistical/behavioral profilers (`LeafSleuth` `MotorKinematicsProfiler`, `InteractionAndProbeForensics`, `RelativeCoordinateSpace`), PvP/minigame replay recorders (`LCTK`), automated QC/fuzzing oracles (`LeafFuzz`, `SyntheticPlayerService` in [`goldleaf-ADR-015`](goldleaf-ADR-015-region-safe-fake-player-and-bot-spi.md)), and custom gameplay or diagnostics plugins simultaneously.
2. **Actor-Generalized Tracking (Not Player-Hardcoded):** The ring and rewind contracts generalize across any enrolled `KinematicActor` (`PLAYER`, `LIVING_ENTITY`, `VEHICLE`, `PROJECTILE`, `CUSTOM_VIRTUAL`) using uniform `(actorSlotId, actorUuid, actorKind)` handles. Players enroll automatically while telemetry is active; non-player entities (mounts, bosses, vehicles, transient projectiles) enroll selectively under bounded policy caps.
3. **Platform-Neutral Off-Heap Core Contracts in `api/anvil-api`:** Pure Java 17 direct-readable off-heap `ByteBuffer` slab layouts, ring buffers, flyweight cursor views, combat-exchange structs, and voxel-delta records live in `api/anvil-api` (`io.github.dailystruggle.anvil.kinematics`) with zero Paper, Folia, or NMS dependencies so Paper/Spigot/Fabric/NeoForge/Velocity adapters and offline analyzers share one binary and zero-copy model (`ADR-113`, `ADR-115`, `anvil-api-ADR-003`, `anvil-api-ADR-007`).
4. **No Low-Revisitation LRU Caches (`Rule D-011`):** Random-access movement and chunk-boundary checks exhibit poor revisitation under scattered trajectories. Instead of adding LRU caches in front of world lookups, this design uses fixed-capacity power-of-two primitive ring buffers (`O(1)` index masking, zero eviction thrash) and direct epoch-stamped mutation rings (`RegionAuditRing` + `sectionEpoch`).

### 3. Positive Scope Boundaries

This ADR specifies:
- The platform-neutral Tier 0 kinematic frame, combat-exchange, non-combat velocity-impulse/teleport correlation, outbound `transactionSeq -> regionMutationSeq` watermark, setback-fenced hitbox ring, and voxel-delta data model in `api/anvil-api` (`io.github.dailystruggle.anvil.kinematics`).
- The Layer 1 upstream-candidate runtime SPI (`io.papermc.paper.telemetry.KinematicTelemetryService` and internal `PaperKinematicTelemetrySpi` hook surface) with `~0 ns` idle bypass when disabled or unsubscribed, immutable per-actor enrollment metadata (`clientProtocolVersion`, `clientFlags`, bounded plugin tags), and bounded auto-tracking of nearby hard-colliding vehicles.
- Layer 2 capture seams in `:GoldLeaf:folia-server` (Netty inbound decode timing + outbound `transactionSeq -> regionMutationSeq` watermark capture, primary-only Folia region tick capture, non-combat impulse and teleport correlation, unified setback-fenced hitbox rewind shared with `CrowdOffloadCoordinator`, non-allocating `LocalVoxelDeltaView` over `RegionAuditRing` + `sectionEpoch` + `EffectiveCollisionResolver`, and read-only off-tick `Tier 1` published base-terrain reads).
- Dual consumption lanes (synchronous read-only owning-region pull/hooks for real-time enforcement consumers and lock-free off-tick SPMC cursor drains for statistical, forensic, and plugin consumers) plus the consumer-agnostic `requestClip(ClipTriggerRequest)` trigger seam feeding companion [`goldleaf-ADR-057`](goldleaf-ADR-057-lctk-spatiotemporal-kinematic-clip-format-and-virtual-replay.md) so bounded `.lctk` clips flush directly from off-heap Tier 0 slabs without event chaining.

On-disk forensic/PvP clip encoding (`LCTK-ICD-1.0`), trigger-flushed archival via `S_storage`, bake-on-pin world bundling, and the plugin-owned replay playback boundary (keeping virtual spectator theaters, packet rendering, and playback UI outside GoldLeaf server core) are governed by companion [`goldleaf-ADR-057`](goldleaf-ADR-057-lctk-spatiotemporal-kinematic-clip-format-and-virtual-replay.md). Per-viewer fake-block wire overrides (`ViewerBlockOverlayService`) remain a separate future SPI; this ADR exposes only the read-only `EffectiveCollisionResolver` extension hook so both subsystems agree on effective block collision state when present.

---

## Decision

GoldLeaf standardizes a **Generalized Kinematic Telemetry, Combat Rewind, and Local Voxel-Delta Context SPI (`KinematicTelemetryService`)**, split into a pure Java 17 core model in `api/anvil-api`, a thin Layer 1 SPI in `:GoldLeaf:folia-api`, and a zero-allocation Layer 2 engine in `:GoldLeaf:folia-server`, governed by invariants **`KTELEM-01` through `KTELEM-09`**.

### 1. Normative Specifications and Invariants (`KTELEM-01..09`)

1. **`KTELEM-01` (Opt-In Default-Off Posture and `~0 ns` Idle Bypass):**
   - `telemetry.kinematics.enabled` shall default to `false` in `config/goldleaf.yml`.
   - All Netty decode, region tick, combat, and voxel-delta capture hooks shall gate on a single `volatile boolean kinematicsActive` flag that is `true` only when `telemetry.kinematics.enabled = true` AND at least one consumer, sync listener, off-tick cursor, or active clip trigger policy is registered.
   - When `kinematicsActive == false`, every hook shall execute a single `volatile` read (`~0 ns`, `0 B/tick` allocation, zero ring allocation per actor).
2. **`KTELEM-02` (Zero-Allocation Off-Heap Direct Slab Tier 0 Ring and Static Memory Envelope):**
   - Each enrolled actor shall own one pre-allocated, power-of-two `ActorKinematicRing` backed by pooled off-heap little-endian direct `ByteBuffer` slabs (`KinematicSlabPool`, organized into `64`-tick aligned slab blocks matching [`goldleaf-ADR-057`](goldleaf-ADR-057-lctk-spatiotemporal-kinematic-clip-format-and-virtual-replay.md)'s `64`-tick GOP boundary, capped by `telemetry.kinematics.slab-pool-max-mb`, default `32` MiB, bounded `[4, 512]` against [`goldleaf-ADR-053`](goldleaf-ADR-053-static-memory-envelope-zero-full-gc-and-bounded-shard-capacity.md) memory envelopes).
   - Coordinate storage shall be strictly non-redundant in one flat slab plane per actor (zero parallel duplicate coordinate rings): when `telemetry.kinematics.lossless-residuals = true` (default when enabled), each slot shall use `KinematicFrame80B` (`10 x long = 80 B`, storing exact IEEE-754 `double x, y, z` and `float yaw, pitch` directly -> `80 KiB/actor` at `ring-slots = 1024` = `51.2 s` at `20 Hz`, bounded to power-of-two values in `[128, 4096]`); when `lossless-residuals = false`, each slot shall use `KinematicFrame64B` (`8 x long = 64 B`, cache-line aligned `Q12` coordinates + 16-bit rotations -> `64 KiB/actor` at `1024` slots).
   - Appending frames on Netty event loops and Folia region tick threads shall perform `0` heap allocations, `0` Old-Gen array pinning, `0` lock acquisitions, and `0` blocking I/O (`S-005`, compliant with [`goldleaf-ADR-053`](goldleaf-ADR-053-static-memory-envelope-zero-full-gc-and-bounded-shard-capacity.md) zero-Full-GC stillness SLO). Flushing sealed `64`-tick off-heap slabs to [`goldleaf-ADR-057`](goldleaf-ADR-057-lctk-spatiotemporal-kinematic-clip-format-and-virtual-replay.md) shall execute one branchless off-tick bit-width compaction pass directly into pooled off-heap output slabs (`FileChannel#write(ByteBuffer[])` / `S_storage`, zero heap `byte[]` staging copies and zero Bukkit event chaining per `anvil-api-ADR-007`).
   - Non-player actor enrollment (`LIVING_ENTITY`, `VEHICLE`, `PROJECTILE`, `CUSTOM_VIRTUAL`) shall be hard-capped by `telemetry.kinematics.max-tracked-non-player-actors` (default `256`, bounded `[0, 4096]`); exceeding the cap or `slab-pool-max-mb` shall reject new non-player enrollments fail-closed with deterministic metric accounting (`kinematicActorCapRejectionsTotal`) and never evict active player rings (`S-004`). When `telemetry.kinematics.auto-track-hard-colliding-vehicles = true` (default when `enabled = true`), hard-colliding solid-floor entities (`Boat`/`ChestBoat`, `Shulker`, `AbstractMinecart`) entering `hard-colliding-vehicle-radius-blocks` (default `16`, bounded `[4, 48]`) of any tracked player shall auto-enroll within `max-tracked-non-player-actors` and auto-unenroll on departure or entity removal so prediction consumers observe solid-entity collision without unbounded mob-farm memory growth (`S-002`). All off-heap slab leases shall release to `KinematicSlabPool` on actor disconnect, entity removal, region unload, and server shutdown (`S-002`).
3. **`KTELEM-03` (Unified Setback-Fenced Hitbox Rewind, Combat Exchange, and Non-Combat Impulse/Teleport Correlation):**
   - Hitbox history shall be maintained by one unified per-actor primitive ring (`ActorHitboxRing`, `<= 350 ms` retention window / `16` primitive AABB samples, clamped rewind `<= 200 ms`, configurable `combat-rewind-max-ms` in `[0, 200]` matching [`goldleaf-ADR-036`](goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md) / `REQ-GL-SHARD-005`), shared between `CrowdOffloadCoordinator` and `KinematicTelemetryService` with zero duplicate per-player hitbox tables.
   - Any authoritative server teleport, movement setback, dimension change, or cross-shard handoff (`0x15`/`0x16`/`0x20`) shall set `FLAG_SETBACK_PURGE` on the kinematic frame and immediately purge the actor's `ActorHitboxRing` so stale pre-teleport geometry cannot be rewound (`S-001`, `S-004`).
   - Combat exchanges (melee swings/hits, ranged projectile hits, shield blocks, totem pops, knockback impulses) shall append fixed-width `80 B` primitive `CombatExchange80B` records into a bounded per-region or per-actor `CombatExchangeRing` (default `256` slots = `20 KiB`, power-of-two in `[64, 2048]`), capturing attacker/victim `actorSlotId`, monotonic `attackNanoTime`, attacker eye `(x, y, z, yaw, pitch)` at `Q12` (`1/4096` block) relative to the ring anchor, `attackStrengthScale`, hit flags (`CRIT`, `SPRINT`, `SWEEP`, `SHIELD_BLOCK`, `TOTEM_POP`, `RANGED`, `DEFENSE_CANCELLED`, `KILL`), interpolated victim AABB at `t - clampedRtt/2` (`Q12` relative offset + `Q12` half-width/height up to `16` blocks), computed 3D ray-to-AABB entry distance (`Q12` up to `4,096` blocks) and full-sphere (`0..180 deg`) angular miss offset, `regionMutationSeq` occlusion status, and `(kbVector, kbTransactionSeq)` for post-ack velocity compliance verification.
   - Non-combat server velocity impulses (explosions, wind charges, pistons, fishing rods, riptide, plugin `setVelocity`) and outbound server teleports (`ClientboundPlayerPositionPacket` `teleportId`) shall append fixed-width `40 B` primitive `ImpulseTeleport40B` records into a bounded, zero-allocation per-actor off-heap ring (`ActorImpulseTeleportRing`, default `64` slots = `2.5 KiB`/actor, power-of-two in `[32, 512]`) capturing exact IEEE-754 `(vx, vy, vz)` (or teleport `Q12` target + relative-axis mask), `outboundTransactionSeq`, `teleportId`, `impulseKind`, and `impulseSeq12` (correlating with `KinematicFrame80B`/`64B` `w8` without altering `80 B`/`64 B` frame alignment).
4. **`KTELEM-04` (Non-Allocating `O(1)`-Short-Circuited Local Voxel-Delta, Outbound Transaction Watermarks, and Off-Tick `Tier 1` Base-Terrain Reads):**
   - `KinematicTelemetryService` shall expose a non-allocating `LocalVoxelDeltaView` backed directly by `RegionAuditRing`'s recent-mutation tail ([`goldleaf-ADR-055`](goldleaf-ADR-055-causal-ast-attributed-audit-and-split-plane-sidecar-index.md), or a dedicated lightweight `RegionVoxelDeltaRing` when `history.actions.enabled = false` using the same `24 B` packed primitive layout, default `2,048` slots = `48 KiB`/region) and `LevelChunkSection#sectionEpoch` ([`goldleaf-ADR-013`](goldleaf-ADR-013-vanilla-faithful-micro-optimization-boundary-and-section-epoch-reuse.md)).
   - Hot-path queries shall address worlds by an opaque `int worldSlot` (resolved once on world load via `worldSlotFor(String worldId)`, zero per-tick `String` hashing or map lookups) and maintain a per-tick tail offset (`tick -> startSeq`) paired with a 64-bit `(chunkX, chunkZ)` spatial Bloom bitmask (`long chunkMask64`, zero allocation, `Rule D-011` compliant) per recent-tick bucket. Queries over `[minX..maxX, minY..maxY, minZ..maxZ]` compute the AABB's `queryChunkMask64` and test `(bucketChunkMask64 & queryChunkMask64) == 0L` first, short-circuiting clean movement queries in `O(1)` without scanning the full ring; only intersecting tick buckets scan their `[tickStartSeq, tickEndSeq)` slice via `VoxelDeltaVisitor#accept(long tick, long mutationSeq, int x, int y, int z, int oldStateId, int newStateId, int flags)` with `0` heap allocations and `0` synchronous chunk loads (`S-005`).
   - **Outbound `transactionSeq -> regionMutationSeq` Watermark:** Each tracked player shall own a bounded, zero-allocation per-player primitive ring (`OutboundTransactionWatermarkRing`, `16 B`/slot, default `256` slots = `4 KiB`/player, power-of-two in `[64, 1024]`) recording `(outboundTransactionSeq, pendingBlockInteractionSeq, regionMutationSeqAtSend, watermarkFlags)` at Netty outbound send time so consumers querying `LocalVoxelDeltaView` separate client-acknowledged block mutations (`mutationSeq <= ackedWatermark.regionMutationSeqAtSend`) from in-flight mutations and pending client-predicted block-interaction sequences.
   - **Off-Tick `Tier 1` Published Base-Terrain Reads:** `KinematicTelemetryService` shall expose read-only `getPublishedBlockState(int worldSlot, int x, int y, int z)` (returning `-1` if unloaded/unpublished; never triggering chunk loads) and reusable caller-allocated `readPublishedBlockBox(int worldSlot, int minX, int minY, int minZ, int maxX, int maxY, int maxZ, int[] outStateIds)` (volume capped fail-closed at `max-published-aabb-read-voxels = 4096`) backed by published immutable `Tier 1` section snapshots ([`goldleaf-ADR-002`](goldleaf-ADR-002-sub-tick-interrupt-scheduling-and-latency-tiered-routing.md), `LcaOffHeapSectionView`). Lane B async prediction consumers compose base geometry from `Tier 1` snapshots with `LocalVoxelDeltaView` (split via `OutboundTransactionWatermarkRing`) and `EffectiveCollisionResolver` without cloning chunks or traversing live mutable sections off-tick (`F-001..F-003`, `S-005`).
   - An optional read-only `EffectiveCollisionResolver` hook shall allow overlay providers (such as a future per-viewer fake-block service) to report viewer-scoped block overrides so anticheats and packet visuals observe identical collision geometry without duplicating world palettes.
5. **`KTELEM-05` (Dual-Lane Consumer Isolation: Sync Read-Only Pull vs. Lock-Free Off-Tick SPMC Drain):**
   - Synchronous hooks (`KinematicFrameObserver`, capped at `max-sync-observers = 4`, matching `ChunkTelemetryService`) shall run read-only on the owning region thread, pass primitive values or caller-allocated reusable flyweight views (`KinematicFrameCursor`, `RewoundAabbCursor` reading directly from off-heap slab offsets with zero per-call object allocation, never mutable NMS entities or `Location` objects), prohibit world/entity mutation from within the callback, and quarantine any throwing observer after a single `WARNING` log (`S-004`).
   - Asynchronous consumers (`KinematicStreamSubscription`, capped at `max-async-consumers = 8`) shall attach independent monotonic `long readCursor` cursors drained on caller-supplied or GoldLeaf off-tick workers via `drain(KinematicFrameCursor scratch, KinematicFrameVisitor visitor, int maxFrames)` with zero per-frame object allocation (never returning boxed lists or heap frame copies, `S-005`).
   - If a slow async consumer is lapped by the single-writer actor ring, the writer shall never block or spin-wait: it overwrites the oldest slot deterministically, advances the ring's `minAvailableSeq`, and the consumer's next `drain(...)` call records the exact count of skipped frames (`lastDroppedFrames() > 0`) while incrementing `kinematicConsumerDropsTotal` (`S-004`).
6. **`KTELEM-06` (Consumer-Agnostic Clip Trigger Seam and Coalescing Policy):**
   - `KinematicTelemetryService#requestClip(ClipTriggerRequest)` shall provide a uniform, rate-limited trigger surface accepting `(triggerKind, sourceConsumerId, anchorActorUuid, optionalExtraActors, spatialRadiusBlocks, preSeconds, postSeconds, fidelityMode, annotationTag)` so plugins can request server-native off-heap `.lctk` clip flushes without Bukkit event chaining.
   - Bounds shall validate fail-closed (`S-004`): `preSeconds` clamped to `[0, ringWindowSeconds]` (default `15`, max `120`), `postSeconds` in `[0, 120]` (default `15`), `spatialRadiusBlocks` in `[0, 128]` (default `32`), per-consumer trigger token bucket (`clip-triggers-per-minute-per-consumer`, default `30`), and global active clip cap (`max-concurrent-active-clips`, default `64`).
   - Overlapping trigger requests targeting the same actor or intersecting spatial arena within an active recording window shall coalesce into one shared multi-actor clip (appending additional `TRACK_ANNOTATION_MARKER` markers for each trigger rather than duplicating frames) and dispatch encoding strictly off-tick to [`goldleaf-ADR-057`](goldleaf-ADR-057-lctk-spatiotemporal-kinematic-clip-format-and-virtual-replay.md) (`S-005`). Replay playback of persisted clips remains outside server core (`goldleaf-ADR-057` `LCTK-07`).
7. **`KTELEM-07` (Multi-Node Sharding, Crowd-Offload, and Storage-Daemon Coherence):**
   - In sharded clusters (`sharding.enabled = true`, [`goldleaf-ADR-036`](goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md)), authoritative kinematic capture shall run strictly on the shard owning the actor's primary session / `RegionShardFence` `leaseEpoch` (never duplicating capture on Ring 1/Ring 2 crowd-offload or border-halo replicas).
   - Quantized base coordinates (`1/4096` block) and pose flags shall align bit-for-bit with `GoldLeafShardPeerTransport.QuantizedKinematic24B` (`0x1C`), reusing one coordinate quantization helper across sharding and telemetry.
   - Prior to `0x15`/`0x16` player handoff, `0x20` `EPOCH_CUTOVER`, or `ELASTIC-06` `beforeHibernate()`, the source shard shall flush any active in-flight clip fragment to `S_storage` ([`goldleaf-ADR-043`](goldleaf-ADR-043-always-on-host-storage-daemon-and-wal-raid-plane.md)) tagged with `(clipId, originNodeId, leaseEpoch)` and purge local hitbox history on handoff completion (`S-002`).
8. **`KTELEM-08` (Layer 1 / Layer 2 Separation and Platform-Neutral SDK Boundary):**
   - `api/anvil-api` (`io.github.dailystruggle.anvil.kinematics`, pure Java 17, MIT) shall host all platform-neutral off-heap slab layouts, bitfield constants, `KinematicSlabPool`, `ActorKinematicRing`, `ActorHitboxRing`, `CombatExchangeRing`, `OutboundTransactionWatermarkRing`, `ActorImpulseTeleportRing`, `VoxelDeltaRing`, and `KinematicStreamCursor` abstractions with zero Paper, Folia, Bukkit, or NMS imports (`ADR-115`).
   - `:GoldLeaf:folia-api` (`io.papermc.paper.telemetry.KinematicTelemetryService`) and `Paper-Layer-1-*` (`PaperKinematicTelemetrySpi`) shall remain free of GoldLeaf branding and `dev.leafcraft.goldleaf.*` imports (`GL-PATCH-001`, `REQ-GL-ARCH-002`), exposing `KinematicTelemetryService.get()` returning `null` when unavailable.
   - External plugins (including `LeafSleuth`) shall discover `KinematicTelemetryService.get()` reflectively or via compileOnly API dependency and fall back to standard Paper/Bukkit event hooks on servers without GoldLeaf.
9. **`KTELEM-09` (Immutable Per-Actor Client Protocol & Multi-Client Enrollment Metadata):**
   - Each enrolled actor shall carry an immutable enrollment-scoped `ActorMetadata` record (`actorSlotId`, `actorUuid`, `actorKind`, `clientProtocolVersion`, `clientFlags`, and bounded plugin-supplied tags capped at `<= 8` entries, `<= 64` chars per key/value, validated fail-closed `S-004`).
   - `clientFlags` bit assignments (`CLIENT_FLAG_BEDROCK_GEYSER = 1 << 0`, `CLIENT_FLAG_PROXY_REWRITTEN = 1 << 1`, `CLIENT_FLAG_VIAVERSION_TRANSLATED = 1 << 2`, `CLIENT_FLAG_SYNTHETIC_BOT = 1 << 3`) and `clientProtocolVersion` shall serve as the single authoritative source of truth shared across prediction anticheats, `LeafSleuth`, [`goldleaf-ADR-057`](goldleaf-ADR-057-lctk-spatiotemporal-kinematic-clip-format-and-virtual-replay.md) `LCTK` `ActorManifest` (`"LCAC"`), and external replay playback plugins checking viewer capabilities with `0` per-tick allocation.

---

### 2. Three-Tier Runtime Pipeline and Consumer Fan-Out

```text
+-----------------------------------------------------------------------------------+
|  Netty Event Loop (Connection decode & outbound send seams)                       |
|   - Inbound: arrivalNanoTime, packetSeq, ackedTransactionSeq, rttMicros           |
|   - Outbound: TransactionWatermark16B (txSeq -> regionMutationSeq, interactSeq)   |
|   - Writes directly into pre-allocated per-actor NettyTimingSlot & ring (0 alloc) |
+-----------------------------------------+-----------------------------------------+
                                          |
                                          v
+-----------------------------------------------------------------------------------+
|  Folia Region Tick Thread (Primary RegionShardFence owner, S-005 / F-001..F-003)  |
|   - Single volatile guard: if (!kinematicsActive) return (~0 ns idle)             |
|   - Captures pre-physics client pose/inputs + server physics context & residual   |
|   - Appends 80 B lossless (or 64 B quantized) -> off-heap ActorKinematicRing slab |
|   - Updates unified ActorHitboxRing (<= 350 ms, purged on setback/teleport)       |
|   - Appends 80 B combat record -> off-heap CombatExchangeRing                     |
|   - Appends 40 B non-combat impulse / teleport -> off-heap ActorImpulseTeleportRing|
|   - Auto-tracks nearby hard-colliding vehicles (boats/shulkers/minecarts, capped) |
|   - Shares RegionAuditRing / RegionVoxelDeltaRing + published Tier 1 snapshots    |
|                                                                                   |
|   [Lane A: Sync Read-Only Pull / Bounded Observers (max 4, throwing quarantined)] |
|     -> Prediction Anticheat Bridges (Grim/Polar-class)                            |
|     -> Real-Time Combat / Physics Validators                                      |
+-----------------------------------------+-----------------------------------------+
                                          | Lock-free SPMC monotonic readCursor
                                          v (0 tick-thread blocking, S-005)
+-----------------------------------------------------------------------------------+
|  Off-Tick Workers / Consumer Executors (Lane B: Async SPMC Drain, max 8)          |
|   -> LeafSleuth Native Adapter (MotorKinematicsProfiler, InteractionAndProbe,     |
|        RelativeCoordinateSpace, Wald SPRT Combat Features - 0 Bukkit event GC)    |
|   -> LCTK Clip Data Spooler (goldleaf-ADR-057, trigger-flushed -> S_storage)      |
|   -> LeafFuzz / SyntheticPlayerService Oracles & Diagnostics Exporters            |
+-----------------------------------------------------------------------------------+
```

---

### 3. Direct-Readable Off-Heap Slab Layouts (`api/anvil-api`, Zero Heap Objects)

All Tier 0 structures reside in pooled off-heap little-endian direct `ByteBuffer` slabs (`KinematicSlabPool`, partitioned into `64`-tick slab blocks matching `goldleaf-ADR-057` GOP boundaries) so HotSpot C2 compiles reads and writes into direct base+offset loads/stores with zero JVM heap object headers, zero Old-Gen pinning, zero GC card-marking overhead (`goldleaf-ADR-053`), and zero heap-to-direct staging copies when flushing clips (`anvil-api-ADR-007`).

#### 3.1 `KinematicFrame80B` (`10 x long = 80 B`, Default Single-Plane Lossless Layout When `lossless-residuals = true`)

Storing exact IEEE-754 coordinates directly in one flat record eliminates duplicate coordinate storage across parallel rings (`80 B` total vs. `96 B` split) and removes `Q12` anchor bounds for arbitrary world coordinates (`+/- 30,000,000` blocks). Quantized `Q12` values are derived branchlessly on the fly only when compacting a sealed `64`-tick slab into `LCTK` or emitting `0x1C` sharding frames.

| Word | Byte Offset | Bit Allocation | Semantics |
|---|---:|---|---|
| `w0` | `0..7` | `arrivalNanoTime: i64` | Monotonic `System.nanoTime()` captured on Netty packet decode (or region-tick timestamp for non-player actors). |
| `w1` | `8..15` | `serverTick: u40` (bits `0..39`), `actorSlotId: u16` (bits `40..55`), `actorKind: u3` (bits `56..58`), `frameFlags: u5` (bits `59..63`) | Region tick counter (`u40`), stable slot handle, actor kind (`0=PLAYER, 1=LIVING, 2=VEHICLE, 3=PROJECTILE, 4=VIRTUAL`), and frame flags (`LOSSLESS_NATIVE`, `SETBACK_PURGE`, `TELEPORT_ACK`, `VEHICLE_PASSENGER`, `WORLD_CHANGE`). |
| `w2` | `16..23` | `xBits: i64` | Exact `Double.doubleToRawLongBits(x)` (`L_inf = 0`). |
| `w3` | `24..31` | `yBits: i64` | Exact `Double.doubleToRawLongBits(y)` (`L_inf = 0`). |
| `w4` | `32..39` | `zBits: i64` | Exact `Double.doubleToRawLongBits(z)` (`L_inf = 0`). |
| `w5` | `40..47` | `yawBits: u32` (bits `0..31`), `pitchBits: u32` (bits `32..63`) | Exact `Float.floatToRawIntBits(yaw)` and `Float.floatToRawIntBits(pitch)` preserving exact mouse-sensitivity GCD extraction (`L_inf = 0`). |
| `w6` | `48..55` | `ackedTransactionSeq: u32` (bits `0..31`), `rttMicros: u20` (bits `32..51`), `rttJitterMicros: u12` (bits `52..63`) | Latest server-sent transaction/ping sequence acknowledged by the client prior to this move packet, plus instant RTT and EWMA jitter in microseconds. |
| `w7` | `56..63` | `inputAndPoseMask56: u56` (bits `0..55`), `headYawDelta8: i8` (bits `56..63`) | Client input bits (`W, A, S, D, JUMP, SNEAK, SPRINT, MAIN_USE, OFF_USE, SWING`), pose bits (`STANDING, CROUCH, SWIM, FALL_FLYING, SPIN_ATTACK, SLEEPING`), collision bits (`ON_GROUND, HORIZ_COLLISION, VERT_COLLISION, MINOR_HORIZ`), active item-use kind, and signed head-yaw offset. |
| `w8` | `64..71` | `physicsContextMask64: u64` | Authoritative server physics context (`IN_WATER, IN_LAVA, BUBBLE_COL, HONEY, SLIME, COBWEB, CLIMBABLE, SOUL_SAND, ICE_SLIPPERY, POWDER_SNOW, SLOW_FALL, LEVITATION, DOLPHINS_GRACE, DEPTH_STRIDER, ATTRIB_MODIFIED, IMPULSE_KIND:4, IMPULSE_SEQ:12`). |
| `w9` | `72..79` | `residualDx: i12`, `residualDy: i12`, `residualDz: i12`, `regionMutationSeqLow28: u28` | Signed server-vs-client movement residual (`1/1024` block units, saturating) plus lower 28 bits of the owning region's monotonic `regionMutationSeq` at capture time for voxel-delta correlation. |

#### 3.2 `KinematicFrame64B` (`8 x long = 64 B`, Compact Single-Plane Layout When `lossless-residuals = false`)

When operators disable exact IEEE-754 storage (`lossless-residuals = false`, e.g., replay-only servers), each ring slot packs into one cache-line-aligned `64 B` record:
- `w0..w1`: Identical to `KinematicFrame80B` (`arrivalNanoTime`, `serverTick: u40`, `actorSlotId`, `actorKind`, `frameFlags` with `LOSSLESS_NATIVE = 0`).
- `w2`: `qx: i32` (bits `0..31`) | `qz: i32` (bits `32..63`) at `Q12` (`1/4096` block = `0.244 mm`) relative to the ring's slab anchor (`+/- 524,288` blocks).
- `w3`: `qy: i24` (bits `0..23`, `Q12` `+/- 2,048` blocks) | `yawU16: u16` (bits `24..39`) | `pitchU16: u16` (bits `40..55`) | `headYawDelta8: i8` (bits `56..63`).
- `w4..w7`: Identical to `KinematicFrame80B` `w6..w9` (`ackedTransactionSeq/rtt`, `inputAndPoseMask56`, `physicsContextMask64`, `residualDx/Dy/Dz + regionMutationSeqLow28`).

#### 3.3 `CombatExchange80B` (`10 x long = 80 B`)

All spatial offsets and AABB dimensions use uniform `Q12` (`1/4096` block = `0.244 mm`) fixed-point units matching `KinematicFrame64B` and `QuantizedKinematic24B`, and `serverTick` harmonizes to `u40` (`c1[0..31] | (c9[56..63] << 32)`) matching `KinematicFrame80B`/`64B` bit-for-bit so both sub-millimeter melee reach checks and long-range `RANGED` (bow/crossbow/trident/wind-charge) exchanges encode without range or tick-width clipping:

- `c0`: `attackNanoTime: i64`
- `c1`: `serverTickLow32: u32` (bits `0..31`) | `attackerSlotId: u16` (bits `32..47`) | `victimSlotId: u16` (bits `48..63`)
- `c2`: `attackerEyeQx: i32` (bits `0..31`) | `attackerEyeQz: i32` (bits `32..63`) (`Q12` `1/4096` block relative to ring anchor -> `+/- 524,288` blocks, zero overflow across `512x512` region seams)
- `c3`: `attackerEyeQy: i24` (bits `0..23`, `Q12` `1/4096` block -> `[-2,048, +2,048)` blocks) | `regionMutationSeqLow40: u40` (bits `24..63`)
- `c4`: `attackerYawBits: u32` (bits `0..31`, IEEE-754 float) | `attackerPitchBits: u32` (bits `32..63`, IEEE-754 float)
- `c5`: `rewoundCenterDxQ12: i32` (bits `0..31`) | `rewoundCenterDzQ12: i32` (bits `32..63`) (`Q12` `1/4096` block relative to `attackerEye` -> `+/- 524,288` blocks, covering both melee and cross-chunk `RANGED` shots)
- `c6`: `rewoundCenterDyQ12: i24` (bits `0..23`, `Q12` `1/4096` block -> `[-2,048, +2,048)` blocks) | `rewoundHalfWidthQ12: u16` (bits `24..39`, `Q12` -> `[0, 16.0)` blocks, covering players and oversized boss AABBs) | `rewoundHeightQ12: u16` (bits `40..55`, `Q12` -> `[0, 16.0)` blocks) | `attackCooldownScaled: u8` (bits `56..63`, `0..255` mapping `attackStrengthScale`)
- `c7`: `rayEntryDistQ12: u24` (bits `0..23`, `Q12` `1/4096` block -> `[0, 4,096)` blocks, `0xFF_FFFF` sentinel for ray miss) | `angularMissMilliDeg: u20` (bits `24..43`, `0..180,000` millidegrees covering full `0..180 deg` without wrap) | `rewindAppliedMicros: u20` (bits `44..63`, `0..1,048,575 us`)
- `c8`: `combatFlags: u32` (`CRIT, SPRINT, SWEEP, SHIELD_BLOCK, TOTEM_POP, RANGED, DEFENSE_CANCELLED, OCCLUDED, KILL, HITBOX_PURGED_FALLBACK`) | `kbTransactionSeq: u32`
- `c9`: `kbVx: i16` (bits `0..15`) | `kbVy: i16` (bits `16..31`) | `kbVz: i16` (bits `32..47`) (`kb` impulse in `1/8000` block/tick protocol units) | `rangedProjectileKind: u8` (bits `48..55`, `0=MELEE/NONE`, `1=ARROW`, `2=TRIDENT`, `3=WIND_CHARGE`, `4=END_CRYSTAL`, `5=OTHER_PROJECTILE`) | `serverTickHigh8: u8` (bits `56..63`, upper 8 bits of `serverTick: u40`)

#### 3.4 `TransactionWatermark16B` (`2 x long = 16 B`, Per-Player Outbound `transactionSeq -> regionMutationSeq` Ring)

Recorded at Netty outbound send time inside `OutboundTransactionWatermarkRing` (default `256` slots = `4 KiB`/player) so anticheat consumers separate acknowledged vs. in-flight `LocalVoxelDeltaView` mutations and correlate client-predicted block-interaction sequences:

- `tw0`: `outboundTransactionSeq: u32` (bits `0..31`) | `pendingBlockInteractionSeq: u32` (bits `32..63`, latest client block-interaction sequence queued/acknowledged at send time)
- `tw1`: `regionMutationSeqAtSend: u48` (bits `0..47`, owning region's monotonic `regionMutationSeq` at Netty flush) | `watermarkFlags: u16` (bits `48..63`: `bit0=HAS_PENDING_INTERACTION`, `bit1=CHUNK_BATCH_FLUSH`, `bit2=TELEPORT_SENT`, `bit3=VELOCITY_SENT`, `bits 4..15=reserved 0` fail-closed)

#### 3.5 `ImpulseTeleport40B` (`5 x long = 40 B`, Per-Actor Non-Combat Velocity Impulse & Teleport Ring)

Complementing `CombatExchange80B#kbTransactionSeq` without altering `KinematicFrame80B`/`64B` alignment, `ActorImpulseTeleportRing` (default `64` slots = `2.5 KiB`/actor) records exact non-combat server impulses (explosions, wind charges, pistons, fishing rods, riptide, plugin `setVelocity`) and outbound teleports correlated to `outboundTransactionSeq` and `w8` `IMPULSE_SEQ:12`:

- `it0`: `issueNanoTime: i64` (monotonic `System.nanoTime()` when the impulse or teleport packet was queued)
- `it1`: `serverTick: u40` (bits `0..39`, harmonized with `KinematicFrame80B`/`64B` and `CombatExchange80B`) | `recordKind: u4` (bits `40..43`: `0=IMPULSE`, `1=TELEPORT`) | `impulseKind: u4` (bits `44..47`: `0=NONE`, `1=EXPLOSION`, `2=WIND_CHARGE`, `3=PISTON`, `4=FISHING_ROD`, `5=RIPTIDE`, `6=PLUGIN_SET_VELOCITY`, `7=OTHER`) | `impulseSeq12: u12` (bits `48..59`, links directly to `w8` `IMPULSE_SEQ:12`) | `flags4: u4` (bits `60..63`: `bit0=ADDITIVE_IMPULSE`, `bits 1..3=reserved 0`)
- `it2`: `outboundTransactionSeq: u32` (bits `0..31`, Netty transaction/ping sequence bracketing this outbound impulse or teleport) | `teleportId: u32` (bits `32..63`, `ClientboundPlayerPositionPacket` `teleportId` when `recordKind == TELEPORT`, `0` otherwise)
- `it3`: `vxBits: u32` (bits `0..31`, exact IEEE-754 `float` velocity X in blocks/tick for `IMPULSE`, or target `qx: i32` `Q12` relative to ring anchor for `TELEPORT`) | `vyBits: u32` (bits `32..63`, exact IEEE-754 `float` velocity Y for `IMPULSE`, or target `qy: i32` `Q12` for `TELEPORT`)
- `it4`: `vzBits: u32` (bits `0..31`, exact IEEE-754 `float` velocity Z for `IMPULSE`, or target `qz: i32` `Q12` for `TELEPORT`) | `sourceActorSlotId: u16` (bits `32..47`, `0xFFFF` if environmental/world) | `relativeAxisMask: u8` (bits `48..55`, vanilla `Relative` axis bitmask for `TELEPORT`) | `reserved8: u8` (bits `56..63`, must be `0` fail-closed)

---

### 4. Generalized Layer 1 Public Service Contract (`folia-api`)

`io.papermc.paper.telemetry.KinematicTelemetryService` follows the exact discovery and lifecycle conventions of `ChunkTelemetryService` (`goldleaf-ADR-006`) and `io.papermc.paper.history.WorldHistoryService` (`goldleaf-ADR-054`/`055`):

```java
package io.papermc.paper.telemetry;

public interface KinematicTelemetryService {
    boolean isKinematicTelemetryEnabled();
    boolean isKinematicTelemetryActive();

    // Actor and world handle resolution (cached once by caller; 0 hot-path map lookups)
    int actorSlotFor(UUID actorUuid); // -1 if untracked
    int worldSlotFor(String worldId); // -1 if unloaded
    boolean enrollNonPlayerActor(UUID entityUuid, ActorKind kind);
    void unenrollActor(UUID actorUuid);

    // Immutable per-actor client protocol & multi-client metadata (KTELEM-09)
    @Nullable ActorMetadata actorMetadata(int actorSlotId);
    boolean setActorTag(UUID actorUuid, String key, String value); // <= 8 tags/actor, <= 64 chars

    // Lane A: Zero-alloc synchronous read-only access (owning region thread)
    // Cursors are caller-allocated reusable flyweights.
    boolean readLatestFrame(int actorSlotId, KinematicFrameCursor out);
    boolean readFrameAtTick(int actorSlotId, long serverTick, KinematicFrameCursor out);
    boolean readTransactionWatermark(int actorSlotId, int transactionSeq, TransactionWatermarkCursor out);
    boolean readLatestAckedWatermark(int actorSlotId, TransactionWatermarkCursor out);
    int forEachImpulseOrTeleport(int actorSlotId, int sinceTransactionSeq,
                                 ImpulseTeleportCursor scratch, ImpulseTeleportVisitor visitor);
    boolean queryRewoundHitbox(int actorSlotId, long targetNanoTime, int maxRewindMs, RewoundAabbCursor out);
    int forEachRecentVoxelDelta(int worldSlot, int minX, int minY, int minZ,
                                int maxX, int maxY, int maxZ, long sinceMutationSeq,
                                VoxelDeltaVisitor visitor);

    // Off-tick Tier 1 published immutable base-terrain reads (S-005, F-001..F-003, 0 chunk clones)
    // Composable with LocalVoxelDeltaView + TransactionWatermark + EffectiveCollisionResolver.
    int getPublishedBlockState(int worldSlot, int x, int y, int z); // -1 if unloaded/unpublished
    int readPublishedBlockBox(int worldSlot, int minX, int minY, int minZ,
                              int maxX, int maxY, int maxZ, int[] outStateIds);

    boolean registerSyncObserver(KinematicFrameObserver observer);
    boolean unregisterSyncObserver(KinematicFrameObserver observer);

    // Lane B: Lock-free off-tick SPMC zero-alloc flyweight drain (LeafSleuth, analytics, replay)
    // Subscription exposes: int drain(KinematicFrameCursor scratch, KinematicFrameVisitor visitor, int maxFrames)
    // and long lastDroppedFrames() (zero boxed lists or per-frame heap objects).
    @Nullable KinematicStreamSubscription openAsyncStream(String consumerId, StreamFilter filter);

    // Effective collision overlay hook (optional viewer-scoped block overrides)
    void registerEffectiveCollisionResolver(EffectiveCollisionResolver resolver);
    void unregisterEffectiveCollisionResolver(EffectiveCollisionResolver resolver);

    // Unified consumer-agnostic clip data trigger seam (feeds goldleaf-ADR-057 LCTK data plane)
    CompletableFuture<ClipTriggerResult> requestClip(ClipTriggerRequest request);

    static @Nullable KinematicTelemetryService get() { ... }
    static void register(@Nullable KinematicTelemetryService service) { ... }
}
```

#### Consumer Integration Examples (Zero Core Coupling)
- **Anticheat Bridge (Grim/Polar-class):** Reads `actorMetadata(slot)` once on join (`clientProtocolVersion`, `CLIENT_FLAG_BEDROCK_GEYSER` / `PROXY_REWRITTEN`), registers one lightweight `KinematicFrameObserver` (or pulls off-tick via Lane B), reads `ackedTransactionSeq` + `readLatestAckedWatermark(...)` to partition acknowledged vs. in-flight mutations across `getPublishedBlockState`/`readPublishedBlockBox` (`Tier 1` base terrain) + `forEachRecentVoxelDelta(...)` + `EffectiveCollisionResolver`, reads `forEachImpulseOrTeleport(...)` and `queryRewoundHitbox(...)` (including auto-tracked nearby boats/shulkers/minecarts) without allocating per-player chunk copies, and invokes `requestClip(...)` when a violation level crosses threshold.
- **`LeafSleuth` Native Adapter:** Calls `KinematicTelemetryService.get()` on startup; if non-null, opens one `KinematicStreamSubscription` off-tick to feed `MotorKinematicsProfiler`, `InteractionAndProbeForensics`, `RelativeCoordinateSpace`, and a new Combat Kinematics feature vector (aim-to-rewound-AABB angular residual, GCD compliance under target tracking, post-hit knockback-ack residual, attack-cooldown phase coherence) with `0` `PlayerMoveEvent` GC churn, and calls `requestClip(...)` when Wald SPRT / `ModeratorInvestigationCase` escalates. If `null` (stock Paper/Folia), falls back to `SleuthBehaviorListener`.
- **External PvP / Replay Playback Plugins (`goldleaf-ADR-057`):** Enroll match combatants (and optionally transient projectiles), invoke `requestClip(...)` on duel start/end or kill triggers so GoldLeaf writes the zero-copy `.lctk` data file off-tick without event chaining, and own all in-game playback UX, virtual spectator theaters, and packet-only rendering inside `[0x7000_0000, 0x7FFF_FFFE]`.

---

### 5. Configuration Surface (`config/goldleaf.yml`)

```yaml
telemetry:
  kinematics:
    enabled: false                          # KTELEM-01: default off (~0 ns volatile guard)
    ring-slots: 1024                        # Power-of-two in [128, 4096] (1024 = 51.2 s @ 20 Hz, 64-tick slabs)
    lossless-residuals: true                # true => single-plane 80 B exact IEEE-754 frame; false => 64 B Q12 frame
    slab-pool-max-mb: 32                    # Hard off-heap direct ByteBuffer pool cap in [4, 512] MiB (ADR-053)
    combat-ring-slots: 256                  # Power-of-two in [64, 2048]
    combat-rewind-max-ms: 200               # Clamped to [0, 200] (aligned with REQ-GL-SHARD-005)
    transaction-watermark-ring-slots: 256   # Power-of-two in [64, 1024]; per-player outbound txSeq -> regionMutationSeq ring
    impulse-ring-slots: 64                  # Power-of-two in [32, 512]; per-actor non-combat impulse & teleport ring
    voxel-delta-ring-slots: 2048            # Used when history.actions.enabled = false; [512, 16384]
    max-published-aabb-read-voxels: 4096    # Bounded [64, 16384]; cap on off-tick Tier 1 readPublishedBlockBox slice
    max-tracked-non-player-actors: 256      # Bounded [0, 4096]; players always prioritized
    auto-track-hard-colliding-vehicles: true # Default true when enabled; auto-enrolls nearby boats/shulkers/minecarts within cap
    hard-colliding-vehicle-radius-blocks: 16 # Bounded [4, 48]; proximity radius for auto-enrolled solid-floor vehicles
    max-sync-observers: 4                   # Bounded [1, 8]
    max-async-consumers: 8                  # Bounded [1, 16]
    clip-triggers-per-minute-per-consumer: 30 # Bounded [1, 600]
    max-concurrent-active-clips: 64         # Bounded [1, 512]
```

Fail-closed validation bounds (`S-004`): `ring-slots`, `combat-ring-slots`, `transaction-watermark-ring-slots`, `impulse-ring-slots`, and `voxel-delta-ring-slots` shall be powers of two within their declared bounds; `slab-pool-max-mb` shall lie in `[4, 512]`; `combat-rewind-max-ms` shall lie in `[0, 200]`; `max-published-aabb-read-voxels` shall lie in `[64, 16384]`; `hard-colliding-vehicle-radius-blocks` shall lie in `[4, 48]`; non-player actor, observer, consumer, trigger-rate, and concurrent-clip caps shall reject out-of-range values at config parse with `IllegalArgumentException`.

---

### 6. Rule D-005 4-Part Implementation Blueprint

This ADR is the formal `Rule D-005` cross-module design proposal prior to implementation.

#### Part 1: Affected Modules and Classes

| Module | Target Class / File | Classification | Responsibility |
|---|---|---|---|
| `api/anvil-api` | `KinematicSlabPool`, `KinematicFrame80B`, `KinematicFrame64B`, `CombatExchange80B`, `TransactionWatermark16B`, `ImpulseTeleport40B`, `ActorKinematicRing`, `ActorHitboxRing`, `CombatExchangeRing`, `OutboundTransactionWatermarkRing`, `ActorImpulseTeleportRing`, `VoxelDeltaRing`, `KinematicStreamCursor` | Proposed Addition | Pure Java 17 pooled off-heap direct `ByteBuffer` Tier 0 ring structures (`64`-tick aligned slabs, zero Old-Gen pinning), zero-alloc flyweight SPMC monotonic cursor drain with exact lap-drop accounting, single-plane lossless/quantized layouts, outbound `transactionSeq -> regionMutationSeq` watermarks, non-combat impulse/teleport correlation, `O(1)` 64-bit chunk spatial mask voxel-delta buckets, and setback-fenced hitbox interpolation (`KTELEM-02..04`, `KTELEM-08`). |
| `:GoldLeaf:folia-api` | `io.papermc.paper.telemetry.KinematicTelemetryService` (+ `ActorMetadata`, cursor, filter, and trigger records) | Proposed Addition | Layer 1 upstream-candidate public SPI with `get()`/`register()` discovery, free of GoldLeaf branding (`GL-PATCH-001`, `REQ-GL-ARCH-002`, `KTELEM-08`, `KTELEM-09`). |
| `:GoldLeaf:folia-server` | `PaperKinematicTelemetrySpi`, `GoldLeafKinematicTelemetryService`, `NettyKinematicTimingHook`, `LocalVoxelDeltaService`, `PublishedTier1BlockReader`, `HardCollidingVehicleTracker`, `ClipTriggerCoalescer` | Proposed Addition | Layer 1 internal hook bridge + Layer 2 runtime managing actor slot lifecycles and `ActorMetadata`, Netty inbound `arrivalNanoTime`/RTT + outbound `transactionSeq -> regionMutationSeq` watermark capture, primary-only region tick capture, non-combat velocity impulse & teleport capture, bounded nearby boat/shulker/minecart auto-enrollment, unified hitbox rewind, `LocalVoxelDeltaView` + off-tick `Tier 1` published base-terrain reads, throwing-observer quarantine, and off-tick clip trigger coalescing (`KTELEM-01..09`). |
| `:GoldLeaf:folia-server` | `CrowdOffloadCoordinator`, `RegionAuditRing`, `GoldLeafConfig`, `TelemetryAndServicesBootstrapRegistrar`, Netty/Region patch seams | Existing Targets | Unify `CrowdOffloadCoordinator`'s hitbox ring onto `ActorHitboxRing` (zero duplicate hitbox buffers), expose non-allocating recent-tail read view on `RegionAuditRing`, parse `telemetry.kinematics.*` with fail-closed bounds, wire `volatile`-gated Netty/tick seams, and ensure deterministic `S-002` teardown on disconnect/unload/shutdown. |
| `:resource:LeafSleuth:sleuth-paper` *(optional downstream)* | `GoldLeafKinematicSleuthAdapter` | Proposed Future Consumer | Optional native adapter subscribing to `KinematicTelemetryService.get()` off-tick when present, falling back to `SleuthBehaviorListener` on stock Paper/Folia. |

#### Part 2: Before and After Architecture Summary
- **Before:** Anticheats intercept Netty packets externally and clone per-player chunk collision palettes in plugin heap; `LeafSleuth` reads post-physics Bukkit `PlayerMoveEvent`/`EntityDamageByEntityEvent` with tick-thread GC churn and no packet arrival `nanoTime`, transaction-ack RTT, or hitbox rewind; `CrowdOffloadCoordinator` owns a sharding-private hitbox ring; plugins cannot capture lossless kinematic clip data without Bukkit event chaining.
- **After:** A single opt-in, zero-allocation Tier 0 off-heap direct-slab telemetry plane (`api/anvil-api` + `folia-api` + `folia-server`) captures Netty packet timing, RTT/transaction acks, outbound `transactionSeq -> regionMutationSeq` watermarks, pre-physics kinematics, server physics context/residuals, unified setback-fenced hitbox rewind, combat exchanges, non-combat velocity impulses/teleports, immutable `ActorMetadata`, bounded nearby hard-colliding vehicles, `O(1)`-short-circuited local voxel-delta views, and off-tick `Tier 1` published base-terrain reads once per actor/region and serves anticheats, `LeafSleuth`, server-native `LCTK` clip data flushes, and external replay playback plugins over isolated sync-pull and async-SPMC flyweight lanes with `~0 ns` idle overhead.

#### Part 3: Governing Requirements and Safety Invariants
- **Requirement ID:** `REQ-GL-OPS-010` (`ACTIVE` in [`REQUIREMENTS.md`](../REQUIREMENTS.md) and [`TRACEABILITY.md`](../TRACEABILITY.md)).
- **Governing ADRs:** `goldleaf-ADR-001`, `goldleaf-ADR-002`, `goldleaf-ADR-006`, `goldleaf-ADR-013`, `goldleaf-ADR-036`, `goldleaf-ADR-043`, `goldleaf-ADR-050`, `goldleaf-ADR-053`, `goldleaf-ADR-055`, `goldleaf-ADR-057`, `goldleaf-ADR-058`.
- **Safety and Threading Invariants:**
  - `S-001`: Setback/teleport/handoff purges `ActorHitboxRing` immediately so stale positions cannot generate unsafe or ghost combat hits.
  - `S-002`: Every actor ring, cursor subscription, observer handle, and active clip spool buffer releases deterministically on disconnect, entity removal, region unload, and shutdown.
  - `S-004`: Fail-closed config validation, strict non-player actor caps, throwing sync-observer quarantine with `WARNING`, deterministic SPMC lap-drop counters, and rate-limited clip triggers.
  - `S-005`: Zero blocking I/O, disk access, lock contention, or synchronous chunk loads on Netty event loops or Folia region tick threads.
  - `S-007`: Configurable operator messages for telemetry/clip data status, disabled notices, and trigger-cap rejections.
  - `F-001..F-003`: Synchronous reads/observers execute on the owning Folia region thread; off-thread reads use published immutable tick-end windows only.

#### Part 4: Risks, Trade-Offs, and Mitigations

| Risk / Failure Mode | Severity | Concrete Mitigation |
|---|---|---|
| **Misbehaving sync observer stalling a Folia region tick thread** | High | Cap sync observers (`<= 4`), prohibit mutations in contract, track per-observer duration in diagnostics, and quarantine any throwing observer after a single `WARNING` (`KTELEM-05`, `S-004`). |
| **Memory growth under high non-player entity counts (mob farms, arrow storms)** | High | Auto-enroll players and (when `auto-track-hard-colliding-vehicles = true`) nearby hard-colliding vehicles (`Boat`/`Shulker`/`Minecart` within `hard-colliding-vehicle-radius-blocks`), gate all other non-player actors behind explicit `enrollNonPlayerActor`, and bound total non-player actors under `max-tracked-non-player-actors` (`256` default) and `slab-pool-max-mb` (never evicting player rings; fail-closed rejection on cap, `KTELEM-02`, `goldleaf-ADR-053`). |
| **Torn reads between writer tick thread and off-tick SPMC consumer** | High | Use single-writer monotonic seqlock/versioned `VarHandle` acquire/release slot publication (`slotSeq` before/after payload write); readers verify `seqBefore == seqAfter` and retry or report lap-drop without blocking the writer (`KTELEM-05`). |
| **False-positive anticheat flags caused by viewer-only fake blocks** | Medium | Expose `EffectiveCollisionResolver` hook so future per-viewer block overlay providers supply exact effective states to `LocalVoxelDeltaView` consumers (`KTELEM-04`). |
| **Rebase maintenance on Netty and `ServerPlayer` movement patch seams** | Medium | Confine Layer 1 NMS hooks to minimal `PaperKinematicTelemetrySpi` delegate calls (`GL-PATCH-001`), keeping all ring logic in Layer 2 and `api/anvil-api`. |

---

## Invariants & Requirements

| Req ID | Invariant (`shall` / `shall not`) | Locked Default / Bound | Verification Test(s) |
|---|---|---|---|
| `REQ-GL-OPS-010` | Opt-in generalized `KinematicTelemetryService` shall default disabled (`~0 ns` volatile idle bypass), allocate `0 B/tick` on active Netty/region capture into bounded power-of-two pooled off-heap direct `ByteBuffer` rings (`KinematicSlabPool`, `64`-tick aligned slabs, single-plane `KinematicFrame80B` lossless or `KinematicFrame64B` quantized with zero duplicate coordinate rings, hard-capped non-player enrollment including bounded `auto-track-hard-colliding-vehicles`, deterministic `S-002` teardown), unify setback-fenced hitbox rewind (`<= 350 ms` history, `<= 200 ms` clamped rewind, immediate purge on teleport/setback/handoff) with `CrowdOffloadCoordinator` alongside `CombatExchange80B` and per-actor `ImpulseTeleport40B` non-combat velocity/teleport correlation rings, provide non-allocating `O(1)`-short-circuited `LocalVoxelDeltaView` (`int worldSlot` + per-tick tail offset + 64-bit chunk spatial Bloom bitmask over `RegionAuditRing`/`VoxelDeltaRing` + `sectionEpoch`), per-player outbound `TransactionWatermark16B` (`transactionSeq -> regionMutationSeq` + pending block-interaction seq) rings, and off-tick read-only `Tier 1` published base-terrain reads (`getPublishedBlockState` / `readPublishedBlockBox`, zero chunk cloning, `F-001..F-003`, `S-005`), expose immutable per-actor `ActorMetadata` (`clientProtocolVersion`, `clientFlags`, bounded plugin tags), isolate read-only sync observers (`<= 4`, reusable flyweights, throwing quarantined) from lock-free SPMC off-tick flyweight drains (`<= 8`, exact lap-drop accounting), coalesce consumer-agnostic `requestClip` data triggers off-tick to `goldleaf-ADR-057`'s zero-copy `.lctk` archive plane (keeping replay playback itself in external plugins), and maintain pure-Java 17 platform-neutral core models in `api/anvil-api` behind a Layer 1 `folia-api` SPI (`KTELEM-01..09`). | `telemetry.kinematics.enabled = false`, `ring-slots = 1024` (`[128, 4096]`), `lossless-residuals = true`, `slab-pool-max-mb = 32` (`[4, 512]`), `combat-rewind-max-ms = 200` (`[0, 200]`), `transaction-watermark-ring-slots = 256` (`[64, 1024]`), `impulse-ring-slots = 64` (`[32, 512]`), `max-published-aabb-read-voxels = 4096` (`[64, 16384]`), `max-tracked-non-player-actors = 256` (`[0, 4096]`), `auto-track-hard-colliding-vehicles = true`, `hard-colliding-vehicle-radius-blocks = 16` (`[4, 48]`), `max-sync-observers = 4`, `max-async-consumers = 8`, `clip-triggers-per-minute-per-consumer = 30`, `max-concurrent-active-clips = 64` | `ActorKinematicRingZeroAllocTest`, `OutboundTransactionWatermarkAndImpulseTest`, `UnifiedHitboxRewindFencingTest`, `LocalVoxelDeltaViewTest`, `PublishedTier1BlockReaderTest`, `GoldLeafKinematicTelemetryServiceTest`, `ClipTriggerCoalescerTest` |

---

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Expose an Anticheat-Only Hook or `LeafSleuth`-Specific Private API** | Forces separate capture rings for anticheats, behavioral profilers, PvP replay, and fuzzers; duplicates memory and violates `goldleaf-ADR-036`'s Unified Data-Plane Invariant. |
| **Keep Plugins on Bukkit `PlayerMoveEvent` / `EntityDamageByEntityEvent` or `PacketEvents` Netty Injection** | Bukkit events allocate heap objects on region tick threads and lack packet `arrivalNanoTime`, RTT/ack correlation, and hitbox rewind; external Netty injection forces every anticheat to clone chunk collision palettes per player and breaks across MC `26.x` updates. |
| **Write Continuous `20 Hz` Kinematics Directly into `ADR-054` (`.lcp`) or `ADR-055` (`LCAU`)** | Emits `4.1..8.3 GB/day` raw per 100 players, floods `RegionAuditRing` with non-world-mutating frames, destroys `5 min` coalescing, and turns sub-microsecond RAM anticheat lookups into disk/archive reads. |
| **Add an LRU Collision-Block Cache per Player Inside GoldLeaf** | Violates `Rule D-011`: high-velocity / random player trajectories exhibit low revisitation locality and thrash bounded LRU caches; reading recent mutations directly from `RegionAuditRing` + `sectionEpoch` eliminates duplication structurally. |

---

## Consequences

- **Positive:**
  - Replaces per-player chunk cloning in prediction anticheats and Bukkit event GC churn in `LeafSleuth` with one bounded, zero-allocation Tier 0 off-heap direct-slab ring (`~6.4..8.0 MiB` off-heap for `100` active players at `51.2 s` retention, `0 B` Old-Gen pinning, `0 B/day` SSD wear while untriggered).
  - Generalizes across players, opted-in entities, anticheats, behavioral classifiers, replay recorders, and fuzzing oracles from one pure-Java 17 `api/anvil-api` core model and Layer 1 `folia-api` SPI.
  - Eliminates duplicate hitbox rewind rings by unifying `CrowdOffloadCoordinator` and `KinematicTelemetryService` onto `ActorHitboxRing`.
- **Negative / Trade-offs:**
  - Introduces small Layer 1 `PaperKinematicTelemetrySpi` patch seams in Netty receive decode, `ServerPlayer` movement/combat handling, and entity lifecycle cleanup that must be maintained across upstream Paper/Folia rebases.
  - Enabling `lossless-residuals = true` with `4096` ring slots reserves up to `~320 KiB` per active player in pooled off-heap direct slabs (bounded by `slab-pool-max-mb` and accounted against `goldleaf-ADR-053` memory envelopes).
  - Third-party anticheats still require a thin adapter targeting `KinematicTelemetryService` (with fallback to packet listeners on non-GoldLeaf servers) to adopt the native zero-clone path.

---

## Verification & Acceptance Plan (For Future Implementation)

Implementation of `goldleaf-ADR-056` shall satisfy all four verification gates (`REQ-GL-OPS-010`) before promotion from `Proposed` to `Accepted`:

1. **`Gate 1` Deterministic Unit, Concurrency, and Zero-Alloc Tests:**
   - `ActorKinematicRingZeroAllocTest` (`api/anvil-api`): Verifies bit-exact `KinematicFrame80B` (lossless) and `KinematicFrame64B` (quantized) reads/writes on pooled off-heap direct `ByteBuffer` slabs across extreme world coordinates (`+/- 30,000,000`), `0` steady-state heap allocations on append/flyweight drain, `0` leaked off-heap slab leases (`S-002`), SPMC torn-read rejection under concurrent writer stress, and exact `lastDroppedFrames()` accounting when a slow reader is lapped.
   - `OutboundTransactionWatermarkAndImpulseTest` (`api/anvil-api` + `:GoldLeaf:folia-server`): Verifies zero-allocation `TransactionWatermark16B` capture at Netty outbound send time (separating acknowledged vs. in-flight `LocalVoxelDeltaView` mutations and preserving `pendingBlockInteractionSeq`) and bit-exact `ImpulseTeleport40B` round-trip across explosions, wind charges, pistons, fishing rods, riptide, plugin `setVelocity`, and outbound `teleportId` correlation (`u40` tick parity, `impulseSeq12` correlation with `w8`, `0` change to `KinematicFrame80B`/`64B` alignment).
   - `UnifiedHitboxRewindFencingTest` (`:GoldLeaf:folia-server`): Verifies `<= 350 ms` retention, `<= 200 ms` clamped rewind interpolation parity with `CrowdOffloadCoordinator`, immediate `ActorHitboxRing` purge on teleport/setback/`0x15` handoff, and `CombatExchange80B` `u40` tick parity, ray-to-AABB math, and range bounds (region-seam eye coordinates, `> 100`-block `RANGED` hits, oversized boss AABBs, and `180 deg` angular miss values).
   - `LocalVoxelDeltaViewTest` (`:GoldLeaf:folia-server`): Verifies `0`-allocation AABB delta queries over both `RegionAuditRing` and standalone `VoxelDeltaRing`, `O(1)` 64-bit chunk spatial bitmask short-circuiting when no matching chunks mutated, `int worldSlot` resolution, `sectionEpoch` correlation, off-thread `Tier 1` snapshot isolation (`S-005`), and `EffectiveCollisionResolver` override precedence.
   - `PublishedTier1BlockReaderTest` (`:GoldLeaf:folia-server`): Verifies off-tick `getPublishedBlockState` (`-1` on unloaded/unpublished sections, `0` synchronous chunk loads per `S-005`) and reusable caller-allocated `readPublishedBlockBox` (fail-closed above `max-published-aabb-read-voxels`, `0` heap allocations), plus exact composition parity with `LocalVoxelDeltaView` + `OutboundTransactionWatermarkRing` + `EffectiveCollisionResolver` on Lane B prediction threads (`F-001..F-003`).
   - `GoldLeafKinematicTelemetryServiceTest` (`:GoldLeaf:folia-server`): Verifies `~0 ns` volatile bypass when disabled or unsubscribed, fail-closed config bounds (`S-004`), immutable `ActorMetadata` (`clientProtocolVersion`, `CLIENT_FLAG_BEDROCK_GEYSER` / `PROXY_REWRITTEN`, bounded `<= 8` plugin tags), bounded `auto-track-hard-colliding-vehicles` enrollment/unenrollment of nearby boats, shulkers, and minecarts within `max-tracked-non-player-actors` (never evicting player rings), throwing sync-observer quarantine, and deterministic `S-002` cleanup on disconnect/unload/shutdown.
   - `ClipTriggerCoalescerTest` (`:GoldLeaf:folia-server`): Verifies overlap coalescing of concurrent triggers on the same actor/arena into one shared clip with preserved markers, per-consumer rate limiting, and global concurrent-clip bounds.
2. **`Gate 10` Microbenchmark & Memory Envelope Gate:**
   - Warmed C2 benchmark verifying `< 50 ns/frame` capture latency on region tick threads, `0` young-gen bytes allocated per frame in steady state, and zero regression on `goldleaf-ADR-053` zero-Full-GC stillness metrics.

---

## References

- Y. Bernier, *"Latency Compensating Methods in Client/Server In-Game Protocol Design and Optimization,"* Valve Corporation, *Game Developers Conference (GDC)*, 2001. [Valve Developer Community](https://developer.valvesoftware.com/wiki/Latency_Compensating_Methods_in_Client/Server_In-game_Protocol_Design_and_Optimization)
- M. Thompson, D. Farley, M. Barker, P. Gee, & A. Stewart, *"LMAX Disruptor: High Performance Alternative to Bounded Queues for Exchanging Data Between Concurrent Threads,"* May 2011. [LMAX Disruptor Technical Paper](https://lmax-exchange.github.io/disruptor/disruptor.html)
- A. Wald, *"Sequential Tests of Statistical Hypotheses,"* *The Annals of Mathematical Statistics*, 16(2):117-186, 1945. [DOI: 10.1214/aoms/1177731118](https://doi.org/10.1214/aoms/1177731118)
- Companion GoldLeaf ADRs: [`goldleaf-ADR-006`](goldleaf-ADR-006-native-chunk-telemetry-and-execution-mask-spi.md), [`goldleaf-ADR-013`](goldleaf-ADR-013-vanilla-faithful-micro-optimization-boundary-and-section-epoch-reuse.md), [`goldleaf-ADR-036`](goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md), [`goldleaf-ADR-050`](goldleaf-ADR-050-zero-alloc-connection-ring-and-vfs-extent-latched-lca-io.md), [`goldleaf-ADR-053`](goldleaf-ADR-053-static-memory-envelope-zero-full-gc-and-bounded-shard-capacity.md), [`goldleaf-ADR-054`](goldleaf-ADR-054-lossless-4d-spatiotemporal-pitr-and-surgical-restore.md), [`goldleaf-ADR-055`](goldleaf-ADR-055-causal-ast-attributed-audit-and-split-plane-sidecar-index.md), [`goldleaf-ADR-057`](goldleaf-ADR-057-lctk-spatiotemporal-kinematic-clip-format-and-virtual-replay.md).
- Internal monorepo references: `api/anvil-api/docs/adr/anvil-api-ADR-003-offheap-direct-section-storage.md`, `api/anvil-api/docs/adr/anvil-api-ADR-007-zero-copy-offheap-io-and-prioritized-dynamic-dictionaries.md`, `resource/LeafShard/docs/adr/leafshard-ADR-004-brokerless-lshd-control-ring-proxy-direct-kinematics-and-dictionary-lcas-sync.md`, `resource/LeafShard/docs/adr/leafshard-ADR-005-geo-locale-lease-affinity-and-fps-rewind-combat-arbitration.md`, `resource/LeafSleuth/docs/adr/leafsleuth-ADR-002-four-pillar-bayesian-stylometric-and-behavioral-profiling.md`, `resource/LeafSleuth/sleuth-common/src/main/java/net/leaf/sleuth/common/behavior/MotorKinematicsProfiler.java`, `resource/LeafSleuth/sleuth-paper/src/main/java/net/leaf/sleuth/paper/SleuthBehaviorListener.java`.
