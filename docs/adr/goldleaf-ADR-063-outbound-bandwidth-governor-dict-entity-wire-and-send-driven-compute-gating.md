# goldleaf-ADR-063: Outbound Bandwidth Governor, Dictionary-Encoded Entity Wire Codec (`GL_ENT_V1`), and Send-Driven Compute Gating

- **Status:** Accepted
- **Date:** 2026-12-22
- **Applies to:** `:GoldLeaf:folia-server` (`PaperNetworkSpi`, `Connection`, `RegionizedPlayerChunkLoader`, `ServerEntity`, `ServerWaypointManager`, `OutboundBandwidthTelemetry`, `RegionBandwidthLimiter`, `RegionChunkPacer`, `RegionGracefulDegradationController`, `DefaultOffTickChunkPacketController`, `QuicksilverEntityFanOutSender`, `LcaNetWireEngine`, `SharedBroadcastPacketEncoder`, `GoldLeafConfig`)
- **Related ADRs:** `goldleaf-ADR-005`, `goldleaf-ADR-009`, `goldleaf-ADR-033`, `goldleaf-ADR-036`, `goldleaf-ADR-038`, `goldleaf-ADR-045`, `goldleaf-ADR-050`, `goldleaf-ADR-051`, `quicksilver-ADR-001`

---

## Context

Live `24c/48t` (`12`-settlement, `24 GiB`, `vd=8`, `sd=4`) mixed-survival benchmarks on `bamboo` (`M2-GC3n`, commit `7167904`) established that single-JVM GoldLeaf sustains `2,400p` healthy at `19.80 TPS / 15.67c`, `11/12` regions at `19.53-19.87 TPS` at `3,000p`, and `4,195/4,200` players with `0` errors and `0` Full GCs. Loopback TX telemetry (`tx_mbps` from `/proc/net/dev`) exposed the remaining network scaling wall for a `1 Gbps` (`~850-900 Mbps` usable TCP) uplink and multi-machine LAN clusters:

1. **Uncompressed Vanilla Entity Packet Floor:** Under vanilla `network-compression-threshold=256`, small (`8-30 B`) entity movement, head-rotation, arm-swing, and waypoint packets emit uncompressed, reaching `1,098 Mbps` at `1,200p` (`100p`/town) and `5,147 Mbps` at `3,000p` (`250p`/town) in packed-town stress profiles.
2. **Incomplete Wire Accounting:** `SharedBroadcastPacketEncoder` tracked wave bytes, while `Connection` outbound writes (`~944 Mbps` at `3,000p` for chunks, sounds, block edits, and chat) were invisible to `RegionGracefulDegradationController`, whose static per-region thresholds were uncoupled from real NIC/WAN or LAN capacity.
3. **Compute Blind to Outbound Send Capacity:** `RegionChunkPacer#computeRegionGenBudget`, `RegionizedPlayerChunkLoader`, `DefaultOffTickChunkPacketController`, and `ServerEntity#sendChanges` continued generating, reading, Anti-Xray-encoding, and serializing chunks and distant entity updates even when outbound bandwidth or per-player socket credit could not deliver them.
4. **Dual WAN/LAN Topology Requirements:** Clustered deployments behind Velocity or Quicksilver need independent headroom for inter-machine LAN traffic (chunk/entity handoffs, state replication, fan-out waves) alongside client-facing WAN capacity, and proxies can pass compact waves straight through to negotiated clients or expand them at the edge for vanilla clients.

---

## Decision

### 1. Lock-Free Global Telemetry + Per-Region Bandwidth Limiter (`OutboundBandwidthTelemetry`, `RegionBandwidthLimiter`)

- **Traffic Classes (strict priority):**
  - `CLASS_0_CONTROL`: keepalive, login/configuration, teleport/position acks, combat damage/hurt, `<= 24b` block updates, inventory/containers. Protected by `network.uplink-control-reserve-pct` (default `15%`) and never rate-limited or dropped.
  - `CLASS_1_INTERACTIVE`: chunk packets, `<= 24b` entity state, local sounds. Governed by per-player fair-share token buckets (`network.per-player-max-kbps`, `0` = auto fair-share from active budget / weighted players).
  - `CLASS_2_COSMETIC`: distant (`> 24b`) entity movement/look/velocity/swings, distant waypoints, distant ambient updates. Elastically shed via `BroadcastLodController` and `RegionGracefulDegradationController`.
  - `CLASS_3_LAN_REPLICATION`: shard-to-proxy fan-out waves and inter-shard state migration, tracked separately against `network.lan-budget-mbps` (`0` = disabled) so inter-machine replication retains explicit LAN headroom.
- **Folia Thread-Ownership Model (`F-001..F-003`):**
  - `OutboundBandwidthTelemetry` is strictly append-only `LongAdder` byte counters plus an immutable `UplinkSnapshot` refreshed at most every `250 ms` via non-blocking `AtomicBoolean#compareAndSet`. Zero locks or cross-region write serialization occur on tick or Netty EventLoop threads.
  - Each Folia region owns its own `RegionBandwidthLimiter` inside `RegionChunkPacer`, enforcing per-region fair-share limits and per-player token buckets strictly on the owning region `TickThread`.
- **Proxy Negotiation (`OP_UPLINK_HINT`):**
  - Extend `QuicksilverEntityFanOutSender` (`quicksilver:entity_fanout` control channel) with `OP_UPLINK_HINT` (`0x07`, `18`-byte big-endian payload every `250 ms`: `version`, `op`, `wanTxKbps`, `wanBudgetKbps`, `lanTxKbps`, `negotiatedClientRatioPpm`).
  - Stale hints expire after `2,000 ms` back to local `goldleaf.yml` ceilings (`S-004`). When active, `OutboundBandwidthTelemetry` governs WAN headroom from proxy-reported external WAN TX instead of double-counting `O(1)` LAN fan-out traffic.

### 2. Send-Driven Compute Gating (Hold Off Unsendable Work)

- Expose lock-free `globalSendHeadroom` (`[0.0, 1.0]`, ramping linearly from `1.0` at `<= 65%` effective WAN/LAN load to `0.0` at `>= 98%`) and per-player chunk-send credit (`PaperNetworkSpi#hasChunkSendCredit`) backed by the region's `RegionBandwidthLimiter` + Netty `channel.isWritable()`:
  1. **Chunk Generation & Loading (`RegionChunkPacer`, `RegionizedPlayerChunkLoader`):** Multiply `combinedScale = msptScale * slabScale * sendHeadroomScale` in `computeRegionGenBudget`. When a player's chunk-send token bucket is empty or their channel is unwritable, defer chunk send dequeues beyond `simDistance + 1` (zero synchronous loads per `S-005`; zero extra tickets acquired per `S-002`).
  2. **Off-Tick Chunk Wire Encoding (`DefaultOffTickChunkPacketController`):** Check per-player send credit before capturing `ChunkWireLease` or allocating `PooledByteBuf` wire slices; leave deferred chunks in `sendQueue` until credit refills (`S-002`).
  3. **Entity Packet Pre-Send Short-Circuit (`ServerEntity#sendChanges`):** Skip allocating/serializing cosmetic movement/head-rotation packets when `BroadcastLodController` confirms all viewers are off-stride this tick.
  4. **Degradation Coupling (`RegionGracefulDegradationController`, `ServerWaypointManager`):** Drive `netTier` from `UplinkSnapshot` (falling back to per-region byte thresholds when `uplink-budget-mbps == 0` and no proxy hint is active) and couple `chunkLoaderStride`, `idleMobTargetStride`, and `ServerWaypointManager` crowd flush stride to `max(cpuTier, netTier)` while preserving `100%` lossless `<= 24b` combat, mining, building, and redstone (`S-001`).

### 3. Zero-Decompression Dictionary-Encoded Entity Wire Codec (`GL_ENT_V1`)

- Negotiated via `LcaNetWireEngine`'s existing configuration handshake (`CAP_DICT_ENTITY_WAVE_V1 = 1 << 7`, channel `leafanvil:gl_ent_v1`), preserving standard vanilla fallback for unnegotiated clients (`S-004`).
- **Format Contract (zero zlib/zstd compress/decompress, cacheable as-is, `O(1)` random access):**
  - Region-confined entity dictionary (`EntityWaveDictionary`, cleared on untrack/quit/region-split per `S-002`): maps `u16` dense slot (`0..65534`) to `(entityId, uuidMsb, uuidLsb, entityTypeId)`. Dictionary upsert/remove frames (`OP_DICT_UPSERT = 0x01`, `OP_DICT_REMOVE = 0x02`) emit only on spawn/untrack.
  - Tick wave frame (`OP_WAVE_TABLE = 0x03`):
    - Header (`12` bytes): `[u8 op=0x03][u8 version=1][u16 recordCount][u32 tickId][u32 crc32cOrZero]`
    - Fixed-stride records (`12` bytes/entity): `[u16 dictSlot][u8 flags][u8 actionBits][s16 dx][s16 dy][s16 dz][u8 yaw][u8 pitch]` (where `flags` encodes `HAS_POS`, `HAS_ROT`, `HAS_HEAD_YAW`, `ON_GROUND`, `SWING_MAIN`, `SWING_OFF`, `HURT`, `WAYPOINT_POS`; `actionBits` carries quantized `headYaw` when `HAS_HEAD_YAW` is set).
  - Replaces `55-80` bytes across 4 separate vanilla packets (`MoveEntity`, `RotateHead`, `SwingAnimation`, `TrackedWaypoint`) with `12` bytes (`~5x-7x` wire reduction) while staying directly readable in memory for zero-copy multi-viewer fan-out, caching, proxy pass-through/edge expansion, and future SoA entity-slab backing.
- **Admission Weighting:** Negotiated clients (`GL_ENT_V1` or proxy edge-expanded) count at `network.negotiated-client-uplink-weight` (default `0.20`) in fair-share uplink budgeting.

---

## Consequences

- **Positive:**
  - Caps outbound WAN and LAN traffic deterministically within configured or proxy-negotiated NIC budgets without starving keepalives, logins, or close-range (`<= 24b`) combat.
  - Stops wasting CPU, direct RAM, and G1 allocation rate generating/encoding chunks or serializing entity packets that cannot leave the NIC.
  - Gives negotiated companion clients and Velocity/Quicksilver proxies a `5x-7x` zero-decompression entity wire path with `O(1)` random access and direct cacheability.
- **Negative / Trade-offs:**
  - Under extreme uplink saturation on unnegotiated vanilla clients, fast-flying explorers see slower horizon chunk streaming beyond `simDistance + 1` until send credit refills.
  - `GL_ENT_V1` requires a companion client mod or proxy edge translator to consume `leafanvil:gl_ent_v1`; unnegotiated vanilla clients remain unaffected on standard framing.

## Addendum: GL_ENT_V3 64K Non-Thrashing Dictionary, 2-Pass Cubic-Cell SoA Waves, and Ring-2 Sync Fix

1. **64K Frequency-Guarded Orderless Atomic Entity Dictionary (`OrderlessAtomicEntityDict`, 65,536 slots, 2-way associative):**
   - Mirrors `LcaOrderlessDictWireTable` (`leafanvil-ADR-003`): maps every entity across all Folia regions via `mixEntityId(entityId)` to `slot16` (`0..65535`, `< 0.25` load factor at `16,000` active entities). Per-slot hit counters require a colliding newcomer to beat the colder resident's repetition count before eviction; hot residents remain pinned and steady-state dictionary overhead stays at `0 B`.
   - Newly inserted entries travel inline inside their owning `32x32x32` cell block inside `OP_WAVE_CUBIC`. Client desyncs request missing `slot16` entries via `OP_DICT_SYNC_REQ` and receive `OP_DICT_SYNC_RESP` directly from `GLOBAL_DICT`.
2. **2-Pass Cubic-Cell SoA Prep (`O(M_dirty)`) and Viewer-Cell Batched Send (`O(cells + N)`):**
   - Pass 1 buckets dirty entities by `32x32x32` cubic cell in flat primitive arrays and encodes each active cell once into a reused `cellSlab`, adding `CELL_ABS_POS` (`8 B`: `slot16 + x15|y15|z15|flags3` at `1/1024`-block precision) to replace `41 B` `ClientboundEntityPositionSyncPacket` (`-80%`, no delta drift), alongside `ROT_ACT_ONLY` (`4 B`), `POS_TINY` (`6 B`), `POS_ROT` (`8 B`), `POS_FULL` (`12 B`), and `VEL_DELTA` (`6 B`).
   - Pass 2 groups negotiated viewers by their `32x32x32` viewer cell, gathers only entity cells within cubic range (`|dcx|,|dcy|,|dcz| <= 2`) with cell-level LOD stride (`2`/`4` on outer cells under `CROWD_LOD`), pre-frames one `OP_WAVE_CUBIC` per viewer cell into `framedSlab` using `dataLength = 0` or RFC 1950/1951 stored-block Zlib (`Deflater.NO_COMPRESSION`), and fans out zero-copy slices through `EventLoopBucket` (preserving `online-mode=true` batch `CipherEncoder`).
3. **Vanilla Ring-2 Position Sync Stride (`BroadcastLodController#ring2PosStride`):**
   - Replaces `stride = 2` (`41 B / 2 = 20.5 B/tick`, `+57.5%` wire amplification over `13 B` `MoveEntity`) with `ring2PosStride()` = `4` (moderate, `10.2 B/tick`), `6` (severe, `6.8 B/tick`), and `8` (uplink-severe, `5.1 B/tick`) while preserving `ring2Stride()` (`2`/`4`) for stateless packets.
4. **Weighted Fair Priority Proportions and RAM-Pull Holdback:**
   - `RegionBandwidthLimiter` prioritizes control/local movement first and allocates a bounded proportional share (`15%-65%` scaling with `globalSendHeadroom`, with an `8 KiB/s` non-starving floor) to outer-ring (`dist > sim + 1`) chunks.
   - `RegionizedPlayerChunkLoader` checks `PaperNetworkSpi.hasChunkSendCredit(player)` on `loadQueue`, `genQueue`, and `sendQueue` for outer chunks (`dist > lastTickDistance + 1`), preventing the server from pulling distant chunks from disk or generating them into RAM faster than the player's weighted outbound share can transmit them while keeping outer chunks making steady forward progress.

## Addendum: GL_ENT_V4 Empirical Wire Lanes, 16K Orderless Body Dictionary, Compact Waypoints, and O(1) Target Registration

1. **MC 26.3 `VecDelta.Stepped` Support and Empirical Lane Tightening (`DictEntityWaveCodec`):**
   - Live packet capture (`120,000` MC 26.3 Play packets across a `200p` settlement) showed `97.4%` of `ClientboundMoveEntityPacket` payloads use `VecDelta.Stepped` (`stepCount=1`), `87.8%` have `dy == 0` with `96.0%` fitting in signed 12-bit deltas, and `12.1%` of `ClientboundSetEntityMotionPacket` payloads carry zero velocity.
   - `TickWaveBuilder#recordPacket` sums `VecDelta.Stepped.DeltaStep` deltas into the entity's SoA record and routes `dy == 0` moves into `POS_FLAT_XZ` (`5 B`: `slot16 + dx12|dz12`), `ClientboundEntityPositionSyncPacket` into `CELL_ABS_POS` (`7 B`: `slot16 + x13|y11|z13|flags3` at `3.9 mm` XZ / `15.6 mm` Y precision), zero velocities into `VEL_ZERO` (`2 B`: `slot16`), and non-zero velocities into `VEL_Q6` (`5 B`: `slot16 + vx8|vy8|vz8` at `1/64` b/tick).
2. **16K Content-Addressed Orderless Body Dictionary (`OrderlessBodyDict`, 16,384 slots):**
   - Captures repeating post-entityId payload bodies of `ClientboundUpdateAttributesPacket` (`27` unique bodies in `3,331` packets), `ClientboundSetEquipmentPacket` (`52` unique bodies in `6,836` packets), and `ClientboundSetEntityDataPacket` (`520` unique bodies in `5,488` packets) into `4 B` `BODY_REF` records (`[slot16:2][bodySlot14|kind2:2]`).
   - Uses frequency-guarded 2-way associative replacement, inline first-appearance definitions inside the owning cell block (`0 B` steady-state overhead once warmed), and `OP_BODY_DICT_SYNC_REQ` (`0x08`) / `OP_BODY_DICT_SYNC_RESP` (`0x09`) for client desync recovery.
3. **Region-Wide Compact Waypoints (`OP_WAYPOINT_WAVE`, `0x07`):**
   - `SharedBroadcastPacketEncoder#tryBroadcastToPlayers` intercepts `ClientboundTrackedWaypointPacket` (`48.7 B` vanilla with `22 B` constant icon/header and `16 B` UUID) for negotiated clients and emits one region-anchored `OP_WAYPOINT_WAVE` (`18 B` header + `6 B` per waypoint: `[slot16:2][relBlockX16:2][relBlockZ16:2]`, `-88%` wire bytes).
4. **O(1) Viewer Registration and Per-Epoch `SeenByBroadcastCache` Negotiation State:**
   - `TickWaveBuilder#registerTarget` replaces linear array deduplication with `ReferenceOpenHashSet` (`O(1)`).
   - `SharedBroadcastPacketEncoder#tryBroadcastDictEntityWaveFromSeenBy` caches per-tick negotiation verdicts on `SeenByBroadcastCache` (`dictResolvedBatchEpoch`) so entities that emit multiple packets in one tick scan viewers only once.

## Addendum: M2-GC3s Progressive Density Cohort Budgeting, Stationary Suppression, and Ambient Broadcast Capping

1. **Density-Driven Cohort Striding and Adaptive Cubic Range (`DictEntityWaveCodec.TickWaveBuilder`):**
   - `prepareEntityCells(tickId, localCrowdSize, uplinkHeadroom, loadTier)` and `buildCubicWaveForViewerCell(...)` keep calm regions (`<= 48..64` local viewers, `loadTier == 0`, `uplinkHeadroom >= 0.80`) at `stride = 1` (`20 Hz` lossless).
   - Under dense crowds or uplink saturation, non-combat background updates step through deterministic cohorts (`inCellStride` `1 -> 2 -> 3 -> 4`, adjacent cell extra stride `1 -> 2`, outer `dist == 2` cell culled at `> 160` viewers or `loadTier >= 2`), while `FLAG_HURT`, `FLAG_SWING_MAIN/OFF`, and newly inserted dictionary entries stay pinned at `stride = 1` (`S-001`).
   - `OP_WAYPOINT_WAVE` rotates dirty waypoints through density-scaled cohorts (`stride` `1 -> 2 -> 4 -> 6`).
2. **Stationary and Jitter Suppression (`CELL_ABS_POS`):**
   - A region-thread-confined cache (`lastAbsPosWord`, bounded to `4,096` entries per region per `S-002` and `F-001`) skips redundant `CELL_ABS_POS` records when quantized position deltas remain within the density-scaled tolerance (`0` units when calm, `2..12` Q8 units under load) and age is below `100` ticks (`5 s` forced keyframe).
3. **Dense Ambient Broadcast Capping (`PaperNetworkSpi`, `ServerLevel`, `PlayerList`, `BroadcastLodController`):**
   - `ServerLevel#destroyBlockProgress` replaces its global `server.getPlayerList().getPlayers()` loop with a `TickThread`-guarded `NearbyPlayers.NearbyMapType.GENERAL_REALLY_SMALL` query and shares one packet instance across recipients.
   - Both `ServerLevel#destroyBlockProgress` and ambient `ClientboundSoundPacket` broadcasts (`range <= 32.0`) in `PlayerList#broadcast` consult `PaperNetworkSpi#ambientBroadcastMaxRecipients` and `PaperNetworkSpi#ambientBroadcastRadiusScale`, keeping listeners within `8` blocks lossless while progressively capping dense crowds (`> 32 -> 96 -> 160` nearby players or constrained uplink headroom).
   - `BroadcastLodController` tightens unpinned `ring1Radius` under `uplinkSevere` pressure while keeping `combatPinRadius` at full `24` blocks.

### 7. Standalone `goldleaf-net` Channel & Per-Client Predictive Rate Limiting (`T0..T3`)

- **Canonical Channel (`goldleaf:ent_v4`):** `DictEntityWaveCodec` advertises `goldleaf:ent_v4` as the canonical channel for the standalone MIT universal Fabric/NeoForge client mod (`GoldLeaf/goldleaf-net/`, `31 KiB`, zero mixins) while keeping `leafanvil:gl_ent_v1` as a per-connection compatibility alias during migration.
- **Region-Local Predictive Per-Client QoS (`network.predictive-per-client-qos: true`, work-conserving):**
  - Strictly confined to the owning Folia region `TickThread` inside `RegionBandwidthLimiter` (`F-001`, cleared on `removePlayer`/`clear` per `S-002`). Inactive when `uplink-budget-mbps == 0 && per-player-max-kbps == 0`, and stays at `TIER_0_FULL` when spare NIC headroom is `>= 0.95` without an explicit `per-player-max-kbps` cap.
  - Compares each player's projected outbound burn (`max(observedEntityEwmaBps, nearbyActiveEntities * expectedBytesPerSec(isGlEntV4))`) against equal per-player byte budget `B_player = min(perPlayerMaxBps, usableUplinkBps / activePlayers)` with `250 ms` hysteresis, mapping into `4` discrete tiers (`T0..T3`) cached on `ChannelBroadcastState#qosTier` so shared pre-framed wire slabs remain `O(1)`.
  - Deducts observed per-player entity EWMA bytes from chunk credit (`8 KiB/s` inner-chunk floor) and isolates `T0` `goldleaf-net` viewers from vanilla-driven global uplink saturation while keeping close combat (`<= 12b`) and `CLASS_0_CONTROL` at `20 Hz` across all tiers (`S-001`).
  - **Empirical separation of 1:1 codec efficiency vs. equal-budget QoS reallocation:** On `120,000` identical uncapped `20 Hz` live MC `26.3` packets, `GL_ENT_V4` is **`4.5x` smaller (`-78.0%`)** on entity + waypoint wire with zero decompression. Under an equal `per-player-max-kbps=400` (`50 KiB/s`) ceiling (`60` `goldleaf-net` vs. `60` Vanilla bots, `25%` explorers, `60/60` alive, `0` errors), `goldleaf-net` stays `T0` (`6.78 KiB/p/s` entity+waypoint vs. `26.44+ KiB/p/s` for `T3`-throttled Vanilla, **`3.9x` smaller**) and uses the freed per-player byte budget to stream **`4.41x` more vanilla-format chunks** (`120.1` vs. `27.2 ch/s`, `12.58` vs. `2.51 KiB/p/s` chunks+light; `21.64` vs. `32.44 KiB/p/s` total RX where `58%` of `goldleaf-net` RX is the extra chunk throughput).
