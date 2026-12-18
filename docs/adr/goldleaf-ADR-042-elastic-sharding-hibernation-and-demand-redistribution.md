# goldleaf-ADR-042 — Elastic Sharding, Zero-Idle Hibernation, Proxy-Automated Wake, and 3-Axis Demand Redistribution

**Status:** Proposed
**Date:** 2026-12-11
**Governing Context:** `GoldLeaf` (`:GoldLeaf:folia-server`), `Quicksilver` (`Quicksilver/proxy`), `GoldLeaf/scripts/goldleaf-wake.py`, `goldleaf-ADR-016`, `goldleaf-ADR-034`, `goldleaf-ADR-036`, `goldleaf-ADR-037`, `goldleaf-ADR-043`, `quicksilver-ADR-001`, `leafshard-ADR-005`, `S-002`, `S-004`, `S-005`.

---

## Context

`GoldLeaf` and `Quicksilver` already provide native multi-node sharding (`goldleaf-ADR-034`, `goldleaf-ADR-036`, `quicksilver-ADR-001`) and turnkey two-tier zero-idle hibernation (`GoldLeaf/scripts/goldleaf-wake.py`, `HibernationLifecycleSpi`, `goldleaf-ADR-016`, `goldleaf-ADR-037`), but they operate without a shared elastic control plane:

1. **Native Sharding & Zero-Loading-Screen Handoffs:**
   - `GoldLeafShardPeerTransport` defines authenticated `LSHD` v1 (`0x4C534844`) peer frames `0x10..0x24`, node flags `NODE_FLAG_DRAINING (1 << 0)` and `NODE_FLAG_EMPTY_DISK_BOOTSTRAP (1 << 1)`, and member states `MEMBER_STATE_ACTIVE (0)`, `MEMBER_STATE_DRAINING (1)`, and `MEMBER_STATE_SUSPECT (2)`. Its non-blocking UDP `DatagramChannel` (`GoldLeafShardPeerTransport#openUdp`) remains bound across unprivileged CRIU checkpoint/restore cycles.
   - `GoldLeafShardEngine` implements `0x1D` (`FRAME_SHARD_HEARTBEAT_LOAD`) broadcasts with monotonic `frameSeq`, `0x1F` (`FRAME_CLUSTER_MEMBERSHIP_SYNC`) merge, `0x20` Pre-Warm Atomic Cutover (`GoldLeafShardEngine#startPreWarmLeaseTransfer`), `GoldLeafShardEngine#drainShardForWarmReboot`, `GoldLeafShardEngine#evaluateLoadRebalancing`, and `0x1E` Shared-World Crowd Offload (`CrowdOffloadCoordinator`).
   - `QuicksilverLshdCodec` mirrors `0x13`, `0x14`, `0x1D`, `0x1E`, and `0x1F` and validates decoded shard states strictly within `[0, 2]`. `QuicksilverShardRouter` ingests `0x1D` heartbeats (enforcing `clockSkewMaxMs` and strictly increasing per-origin `frameSeq`), merges `0x1F` gossip via equal-epoch LWW tie-breaking (`incoming.state() > existing.state()`), evicts silent shards to `MEMBER_STATE_SUSPECT` in `QuicksilverShardRouter#sweepSuspectShards`, and resolves initial login targets in `QuicksilverShardRouter#resolveServerForSection` invoked from `AuthSessionHandler#connectToInitialServer`.
2. **Turnkey Two-Tier Zero-Idle Hibernation:**
   - `GoldLeaf/scripts/goldleaf-wake.py` provides `0.0 MiB` resting JVM RAM via Tier 2 (`criu` + rootless `pasta` with monotonic time-namespace freeze and repeatable `--udp-port` forwarding) and Tier 1 (`aot` via `GoldLeaf/scripts/goldleaf-launch.py` + JDK 25 Leyden `-XX:AOTCache`).
   - `ProtocolAwareWakeProxy` answers Minecraft Server List Ping (`next_state == 1`) and legacy `0xFE` pings from cache and wakes only on inbound TCP Login (`next_state == 2`) or Transfer (`next_state == 3`) connections.

Codebase inspection and empirical benchmarking (`E2` on `GoldLeaf 26.3` / `CRIU 4.3.1` / `Samsung SSD 9100 PRO NVMe` and `E4` discrete-event autoscaler simulation) surfaced **eight concrete integration gaps and defects** that this ADR resolves:

1. **Coupled Compute/Storage Membership & No First-Class Dormant State:** `QuicksilverShardRouter` and `GoldLeafShardEngine` model only `ACTIVE (0)`, `DRAINING (1)`, and `SUSPECT (2)`. Hibernating a shard to `0.0 MiB` stops `0x1D` heartbeats; after `shardEvictTimeoutMs` (`10,000 ms`), `QuicksilverShardRouter#sweepSuspectShards` marks it `MEMBER_STATE_SUSPECT`, triggering spurious `0x13` failover and catastrophic RAID rebuild churn (`260–334 GB/day` in `E4` baseline runs). Decoupling elastic compute (`S_compute`) from always-on host storage (`S_storage`, specified in paired `goldleaf-ADR-043`) eliminates sleep/wake RAID remapping completely.
2. **TCP-Login-Only Wake, Double-Proxy Overhead & CRIU UDP Port Collision:** Behind `Quicksilver`, players connect to the proxy rather than each backend host. Keeping `ProtocolAwareWakeProxy`'s TCP listener in the data path under `Quicksilver` introduces an unnecessary second TCP splice hop on every Minecraft packet, and binding the shard's `lshdPort` in `goldleaf-wake.py` while sleeping triggers `EADDRINUSE` during CRIU restore because `GoldLeafShardPeerTransport` preserves its bound UDP socket inside the checkpoint image.
3. **Missing Live Telemetry & Player-Capture Wiring Across Four Call Sites:** In `ShardingProductionHooks#runHeartbeatTick`, `GoldLeaf` currently passes hardcoded zeroes `(0, 0, activePlayers, 0L)` to `GoldLeafShardEngine#broadcastHeartbeat`, passes `0.0D` MSPT to `evaluateCrowdOffloadForSection(...)`, and passes `null` for `ResidentPlayersProvider` to `evaluateLoadRebalancing(null)`, `evaluateAllLocalLocaleMigrations(null)`, and `evaluateStaticTerritoryFailback(null)`.
4. **Pre-Existing `HibernationLifecycleSpi#prepare` Non-Aborting Failure Path:** In `HibernationLifecycleSpi#prepare` (`GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/lifecycle/HibernationLifecycleSpi.java:198–268`), a throwing `beforeHibernate()` hook is caught and logged, GC still runs, state transitions to `State.PREPARED`, and `prepare(...)` still returns `PrepareResult(true, "hook_failures=...", ...)`. A throwing sharding quiesce hook therefore cannot abort a CRIU dump or roll back earlier hooks until `HibernationLifecycleSpi#prepare` is fixed to abort fail-closed with LIFO rollback.
5. **Pre-Existing RCON Tick-Thread GC Skip Bug (Verified in `E2`):** Every `E2` run of RCON `goldleaf hibernate prepare` returned `gc=false gcMs=0`. In Folia, RCON and console commands execute on the Global Region Tick Thread (`TickThread.isTickThread() == true`), causing `HibernationLifecycleSpi#prepare` (`S-005` guard at lines `237–242`) to refuse synchronous GC compaction. Invoking `HibernationLifecycleSpi.Registry.global().prepare(...)` from an off-tick quiesce poller fixes this directly.
6. **Multi-Proxy Race Conditions & Mid-`DRAINING` Login Drops:** `Quicksilver` supports multi-proxy deployments (`0x1F` `ProxyMemberRecord[]`). Without single-writer autoscaler arbitration, two proxies independently wake different standby shards for the same spike and issue conflicting drains (`24` duplicate wakes and `24` conflicting drains in `E4`'s `multi_proxy_race` baseline). Additionally, a player logging in while the last active shard is in `MEMBER_STATE_DRAINING` (`1 -> 0`) sees `active == 0 && hibernated == 0`, producing `50/50` spurious disconnects in `E4`'s `mid_drain_storm` baseline.
7. **Scalar Autoscaling Misclassifies Minecraft Load:** Treating high MSPT or high player counts as a single scalar triggers futile `0x20` spatial splits when load is actually concentrated inside a single crowded `16x16` section (requiring `0x1E` Shared-World Crowd Offload) or triggers unnecessary live migrations when MSPT is healthy and steering new joins suffices. Furthermore, `GoldLeafShardPeerTransport#decodeShardHeartbeatLoad` currently throws `IOException("Unexpected trailing bytes")` after `serverGroup`, requiring a versioned length-prefixed TLV trailer for 3-axis telemetry.
8. **Unbounded CRIU Checkpoint SSD Write Wear & High Idle-Park RAM Floor:** `goldleaf-wake.py` currently runs uncompressed `criu dump` (`605.4 MiB/dump` in `E2`) with no daily SSD dump cap or minimum awake dwell time. Meanwhile, `E2` proved that GC-shrunk idle-park retains **`600–793 MiB` PSS** per sleeping shard even after explicit off-tick GC and `ZGC -XX:+ZUncommit`, whereas CRIU `--compress --compress-block 256K --decompress-threads 4` shrinks dumps **`3.29x`** to **`183.8 MiB`** while waking **`47.8 ms` faster** (`398.6 ms` vs `446.4 ms`).

---

## Empirical Design Evidence (`E2` & `E4`)

Every threshold, fallback policy, and compression flag in this ADR is locked to direct hardware measurements (`E2`) and discrete-event simulation (`E4`) executed on **AMD Ryzen 9 3900X (12C/24T)**, **62 GiB RAM**, **Samsung SSD 9100 PRO 2TB NVMe (`btrfs`)**, **OpenJDK 25.0.5.1**, **CRIU 4.3.1** (`unshare -Urnimpf --mount-proc`), and **`folia-bundler-26.3.local-SNAPSHOT.jar`**.

### `E2` — Resting Memory Floor, CRIU `--compress` Matrix & Tier 1 Leyden AOT

| Mode / Configuration | Checkpoint Disk Size | Dump Time | CRIU Restore / Boot | Total Wake-to-RCON | Resting RAM (PSS / tmpfs) | SSD Write / Cycle |
|---|---:|---:|---:|---:|---:|---:|
| Idle-Park `G1-2G` (warm / off-tick `GC.run`) | `0 B` | `0 ms` | `0 ms` | `~0 ms` | **`599.9–723.7 MiB` PSS** | `0 B` |
| Idle-Park `ZGC-4G` (`ZUncommitDelay=3` + `GC.run`) | `0 B` | `0 ms` | `0 ms` | `~0 ms` | **`792.8 MiB` PSS** | `0 B` |
| CRIU `nvme-uncompressed` (prior default) | `605.4 MiB` | `430.0 ms` | `407.2 ms` | `446.4 ms` | `0.0 MiB` | `605.7 MiB` |
| **CRIU `nvme-compress-256k-t4` (Adopted Default)** | **`183.8 MiB` (`-69.6%`)** | `1,213.8 ms` | **`364.7 ms`** | **`398.6 ms`** | **`0.0 MiB`** | **`184.1 MiB`** |
| CRIU `nvme-compress-256k-acc4-t4` (`--compress-acceleration 4`) | `193.8 MiB` (`-68.0%`) | `1,168.8 ms` | `341.6 ms` | `364.0 ms` | `0.0 MiB` | `194.2 MiB` |
| **CRIU `tmpfs-compress-256k-t4` (Opt-In Zero-Wear)** | `183.8 MiB` (RAM) | `1,280.5 ms` | **`305.6 ms`** | **`353.1 ms`** | **`183.8 MiB` tmpfs** | **`0 B`** |
| **Tier 1 Leyden AOT `/stop` (Budget Fallback, 3-run range)** | `189.3 MiB` (static RO) | `613–816 ms` (`/stop`) | `2.76–3.01 s` (`Done!`) | **`3,230–3,530 ms`** | **`0.0 MiB`** | **`0 B`** |

Key `E2` conclusions:
- **CRIU `--compress --compress-block 256K --decompress-threads 4`** strictly dominates uncompressed CRIU on both SSD endurance (`3.29x` fewer bytes) and wake latency (`-47.8 ms`). At `max-criu-dumps-per-day = 6`, maximum CRIU wear is **`1.08 GB/day/host`** (`0.40 TB/yr`, `< 0.07%/yr` of a `600 TBW` TLC SSD).
- **GC-shrunk idle-park is strictly dominated and rejected:** `tmpfs`-backed CRIU `--compress` uses **`3.3–4.3x` less RAM** (`183.8 MiB` vs `600–793 MiB` PSS) at `0 B` SSD wear and `353 ms` wake, while **Tier 1 Leyden AOT `/stop`** delivers `0.0 MiB` resting RAM at `0 B` SSD wear and `~3.4 s` wake (invisible during `1 -> N` scale-out and well inside Minecraft's `30 s` login timeout on `0 -> 1`).

### `E4` — 3-Axis Elastic Autoscaler Discrete-Event Simulation (`4` Shards, `2` Proxies)

Grounded in `E2` timings (`399 ms` CRIU wake, `1.21 s` dump, `184 MiB` image; `3,390 ms` AOT wake, `0.71 s` stop, `0 B` dump; `0.45 s` `RYOW` quiesce):

| Scenario | Policy | CRIU / AOT Cycles | CRIU SSD / RAID Rebuild | MSPT p95 | False `0x20` / `0x1E` | Thrash Loops | Spurious Drops (Recovered) | Dup Wakes / Conflicting Drains | Cold Login p50 / p95 |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| `diurnal_24h` | Scalar Draft | `40 / 0` | `7.19 GB / 260.0 GB` | `41.5 ms` | `1 / 0` | `34` | `0` | `0 / 0` | `399 / 399 ms` |
| | **This ADR** | **`6 / 0`** | **`1.08 GB / 0.0 GB`** | **`38.8 ms`** | **`0 / 1`** | **`0`** | `0` | `0 / 0` | `399 / 399 ms` |
| `crowd_hotspot` (`40p`, 1 sec) | Scalar Draft | `2 / 0` | `0.36 GB / 13.0 GB` | `46.0 ms` | `3 / 0` | `0` | `0` | `0 / 0` | `399 / 399 ms` |
| | **This ADR** | `3 / 0` | `0.54 GB / 0.0 GB` | **`36.4 ms`** | **`0 / 1`** | `0` | `0` | `0 / 0` | `399 / 399 ms` |
| `flapping_solo` (`51` cycles/6h) | Scalar Draft | `51 / 0` | `9.16 GB / 334.0 GB` | `8.5 ms` | `0 / 0` | `0` | `0` | `0 / 0` | `399 / 399 ms` |
| | **This ADR** | **`12 / 39`** | **`2.16 GB / 0.0 GB`** | `8.5 ms` | `0 / 0` | `0` | `0` | `0 / 0` | `1,390 / 3,390 ms` |
| `mid_drain_storm` (`50` hits) | Scalar Draft | `50 / 0` | `8.98 GB / 200.0 GB` | `—` | `0 / 0` | `0` | `50 (0)` | `0 / 0` | dropped |
| | **This ADR** | `6 / 19` | `1.08 GB / 0.0 GB` | `—` | `0 / 0` | `0` | **`0 (25 cancel + 25 queue)`** | `0 / 0` | `1,259 / 3,750 ms` |
| `multi_proxy_race` (`2` proxies) | Scalar Draft | `48 / 0` | `8.62 GB / 314.5 GB` | `34.5 ms` | `0 / 0` | `46` | `0` | `24 / 24` | `399 / 399 ms` |
| | **This ADR** | `6 / 18` | `1.08 GB / 0.0 GB` | `34.5 ms` | `0 / 0` | `23`* | `0` | **`0 / 0`** | `399 / 399 ms` |
| `capacity_healthy_mspt` (`34p`) | Scalar Draft | `2 / 0` | `0.36 GB / 13.0 GB` | `14.5 ms` | `0 / 0` (`1` unnec `0x20`) | `0` | `0` | `0 / 0` | `399 / 399 ms` |
| | **This ADR** | `2 / 0` | `0.36 GB / 0.0 GB` | `16.7 ms` | `0 / 0` (**`29` steers, `0` moves**) | `0` | `0` | `0 / 0` | `399 / 399 ms` |

*\*`multi_proxy_race` injects a forced `600 s` square wave (`360 s` low > `180 s` cooldown); single-writer leader arbitration eliminated `100%` of duplicate wakes (`24 -> 0`) and conflicting drains (`24 -> 0`) and cut wasted shard-hours by `23%` (`8.31 -> 6.41`).*

Sensitivity sweeps (`E4-B` / `E4-C`) further established:
- **`scale-in-players-headroom = 0.60`** paired with **`scale-in-cooldown-sec = 180`** and **`min-awake-sec = 180`** yields **`0` sawtooth thrash loops** and `6` diurnal dumps (`46.17` shard-hours vs `96.0` always-on), whereas packing to `0.85` headroom with `60–120 s` cooldown destabilizes into `24` thrash loops.
- **`idle-cluster-hibernate-sec = 300`** (`600` for flap-prone solo hosts) combined with **`max-criu-dumps-per-day = 6`** caps worst-case per-host CRIU wear at `1.08 GB/day` while locality-aware wake alternates across warm RAID-1 mirror hosts (`2 x 6 = 12` fast CRIU cycles before AOT fallback engages).

---

## Decision

`GoldLeaf`, `Quicksilver`, and `GoldLeaf/scripts/goldleaf-wake.py` shall integrate through a **split elastic compute control plane** that preserves `goldleaf-ADR-036`'s unified data plane (`0x10..0x24`, `ConnectedPlayer#connectSeamless`, `startConfigCount == 0`), decouples elastic compute membership (`S_compute`) from the always-on host storage plane (`S_storage`, `goldleaf-ADR-043`), automates `0 <-> 1 <-> N` wake and hibernation from `Quicksilver`, and enforces eight normative invariants (`ELASTIC-01..08`).

### 1. Normative Specifications & Invariants (`ELASTIC-01..08`)

1. **`ELASTIC-01` (Compute / Storage Membership Separation):** Compute membership (`S_compute`: `ACTIVE | DRAINING | HIBERNATED | SUSPECT`) and host storage membership (`S_storage`: `STORAGE_ONLINE | STORAGE_DEGRADED | STORAGE_OFFLINE`, defined in `goldleaf-ADR-043`) shall be maintained as separate state machines. Transitioning a compute JVM between `ACTIVE`, `DRAINING`, and `HIBERNATED` shall never alter `S_storage` or trigger RAID-1 (`0x19`/`0x1A`) or erasure-coded (`0x21`) remapping.
2. **`ELASTIC-02` (Storage-Plane Durability Floor):** Automatic scale-in durability floors (`RF >= 2` or Reed-Solomon `(k, m)`) shall evaluate against `S_storage` whenever `goldleaf-ADR-043` host storage daemons are online, permitting full `N -> 1` and `0 -> 1` compute elasticity on NAS-less clusters at zero durability loss. When a `serverGroup` advertises `NODE_FLAG_PEER_ONLY_STORAGE` **without** decoupled `S_storage` peers (legacy JVM-coupled mode), automatic scale-in while `aggregatePlayers > 0` shall enforce `effectiveMinActiveShards = Math.max(minActiveShards, 2)` and cold wake shall wake a minimum pair (`0 -> 2`, starting with the last-known lease owner + mirror host) before routing.
3. **`ELASTIC-03` (Proxy-Automated Wake & Single-Writer Multi-Proxy Arbitration):**
   - `Quicksilver` proxies shall automate `0 -> 1`, `1 -> N`, `N -> 1`, and `1 -> 0` by default.
   - Across `M >= 2` proxies in `0x1F`, the `ACTIVE` (non-`DRAINING`, non-`SUSPECT`) proxy with the lexicographically smallest `proxyId` shall act as the deterministic **Autoscaler Leader** owning `1 -> N`, `N -> 1`, `1 -> 0`, and `0x25` directives (zero Redis or external broker required).
   - **Any** ingress proxy receiving a player login for a `serverGroup` with `0` `ACTIVE` shards shall execute an idempotent coalesced off-EventLoop `0 -> 1` wake (`POST /v1/wake`) directly against the deterministic target host daemon; the daemon shall serialize all `/v1/wake` and `/v1/hibernate` operations under a single state-machine mutex.
   - **Mid-`DRAINING` Login Recovery:** If a login arrives while `active == 0 && draining >= 1`, the proxy shall emit `0x25 (ELASTIC_OP_CANCEL_DRAIN)` if the shard is still in Quiesce Stage, or queue `POST /v1/wake` against the daemon mutex if the shard has entered Commit/Dump Stage so wake executes immediately after the dump finishes (`0` spurious disconnects).
4. **`ELASTIC-04` (Bounded CRIU SSD Endurance & Deterministic Budget Fallback):**
   - Tier 2 CRIU checkpoints shall default to `--compress --compress-block 256K --decompress-threads 4` (`184 MiB` dump, `399 ms` wake).
   - Every host daemon shall track a rolling `24 h` SSD checkpoint counter bounded by `max-criu-dumps-per-day` (default `6`, `<= 1.08 GB/day/host` on NVMe; exempt when `checkpoint-dir` resides on `tmpfs`).
   - When the daily SSD dump budget is exhausted, `/v1/hibernate` shall automatically fall back to **Tier 1 Leyden AOT `/stop`** (`0.0 MiB` resting RAM, `0 B` checkpoint SSD write, `~3.4 s` wake). Operators on RAM-abundant hosts may opt into `tmpfs`-backed CRIU `--compress` (`184 MiB` RAM, `0 B` SSD write, `353 ms` wake). GC-shrunk idle-park shall not be used as an elastic standby mode.
5. **`ELASTIC-05` (3-Axis Load Classification, Island-First Splitting & Locality-Aware Wake):**
   - `QuicksilverElasticScaler` shall classify scale-out pressure across three orthogonal axes using `0x1D` TLV telemetry:
     1. **Spatial / Multi-Region CPU Pressure:** `msptP95 >= scale-out-mspt-p95` across `activeSectionCount >= 2` (not dominated by one section) -> wake standby shard (`1 -> N`) and redistribute via `0x20` Pre-Warm Atomic Cutover, preferring **disconnected active islands** (`addedSeamPerimeter == 0`) before perimeter-penalized boundary splits (`ShardPlacementPolicy#selectRebalanceCandidate`).
     2. **Single-Section Crowd Pressure:** `maxSectionPlayers >= crowd-player-threshold` (default `24`) or `maxSectionMsptMicros / msptP95Micros >= 0.65` -> wake standby shard (`1 -> N`) and attach via `0x1E` Shared-World Crowd Offload (`0` futile spatial splits).
     3. **Healthy-MSPT Capacity / Heap Pressure:** (`activePlayers / softPlayerCap >= scale-out-players-ratio` or `heapUsedPct >= scale-out-heap-pct`) while `msptP95 < scale-out-mspt-p95` -> wake standby shard (`1 -> N`) and steer new unleased logins/explorers first (`0` live moves), invoking `0x20` only if pressure persists beyond `scale-out-hold-sec`.
   - **Locality-Aware Wake Selection:** Wake target ranking shall filter by matching `localeGroup`, then prioritize dormant hosts whose `S_storage` daemon already holds a warm local RAID-1 replica for the target region(s) (spawn region on `0 -> 1`; candidate island/crowd section on `1 -> N`), breaking ties by highest `capacityWeightMilli`, lowest `24 h` dump count (wear leveling), and most free NVMe.
   - **Predictive Headroom & Asymmetric Anti-Thrash:** Scale-in shall require `min-awake-sec` (`180 s`), `scale-in-cooldown-sec` (`180 s`), and projected post-pack receiver load `<= scale-in-players-headroom` (`0.60 * scale-out-players-ratio * softPlayerCap`) and `<= scale-in-mspt-headroom` (`0.65 * scale-out-mspt-p95`), draining `0`-player / `0`-region shards first and deferring shards with active `0x12` combat freeze (`leafshard-ADR-005`).
6. **`ELASTIC-06` (Fail-Closed Two-Stage `RYOW` Quiesce & `HibernationLifecycleSpi` Abort/Rollback):**
   - `HibernationLifecycleSpi#prepare` shall abort fail-closed and invoke LIFO rollback (`afterWake()`) on already-executed hooks whenever **any** hook's `beforeHibernate()` throws, skipping GC and returning `PrepareResult(false, ...)` without entering `State.PREPARED` (`S-004`).
   - `ShardingProductionHooks`'s off-tick poller shall handle `<workdir>/.goldleaf-quiesce-req.json` by invoking `HibernationLifecycleSpi.Registry.global().prepare(...)` off-tick (`TickThread.isTickThread() == false`, `S-005`), ensuring all registered hooks and pre-dump GC compaction actually execute.
   - `goldleaf-wake.py` shall never invoke `criu dump` or `/stop` unless `<workdir>/.goldleaf-quiesce-ack.json` (read under `.goldleaf-elastic.lock`) confirms `status == "QUIESCE_COMPLETE"` for the matching `nonce` with `onlinePlayers == 0 && localLeases == 0 && dirtyRegions == 0`.
7. **`ELASTIC-07` (Protocol Compatibility, Severity-Rank `0x1F` Merge & Monotonic `frameSeq`):**
   - `0x1F` equal-epoch LWW merge shall order shard states by explicit severity rank (`ACTIVE=0 < DRAINING=1 < HIBERNATED=2 < SUSPECT=3`), never by raw wire ordinal.
   - `0x1D` shall append 3-axis telemetry in a backward-compatible, versioned length-prefixed TLV trailer immediately after `serverGroup` (always writing `serverGroup` when the TLV trailer is present).
   - `frameSeq` monotonicity across CRIU time-namespace freeze/restore and AOT cold boot shall be enforced via `<workdir>/.goldleaf-elastic-seq` serialized under `<workdir>/.goldleaf-elastic.lock` (`fcntl.flock` / off-tick `FileChannel#lock`), and newly woken shards shall burst **`3` `0x1D ACTIVE` rejoin datagrams spaced `100 ms` apart** so a single dropped UDP packet never stalls a `"hold"` wake.
8. **`ELASTIC-08` (SSRF Security Boundary, Clean Proxy Topology & Complete Telemetry Wiring):**
   - Control HTTP endpoints shall be statically pinned in `[elastic.shard-control-endpoints]` inside `quicksilver.toml` and shall **never** be learned dynamically from `0x1D` UDP frames (SSRF boundary). Every HTTP request shall carry constant-time HMAC-SHA256, `X-GoldLeaf-Timestamp` (`<= clockSkewMaxMs`), and bounded-TTL `X-GoldLeaf-Nonce`.
   - When managed behind `Quicksilver` (`--quicksilver-managed`), `goldleaf-wake.py` shall disable `ProtocolAwareWakeProxy`'s TCP splice listener so `Quicksilver` connects directly to the shard's Minecraft port with zero double-proxying.
   - `ShardingProductionHooks#runHeartbeatTick` shall wire live Folia region MSPT mean/p95, section max MSPT/players, heap %, off-tick `nvmeFreeMb`, and a shared `ResidentPlayersProvider` into **all four** call sites (`broadcastHeartbeat`, `evaluateLoadRebalancing`, `evaluateCrowdOffloadForSection`, `evaluateAllLocalLocaleMigrations` / `evaluateStaticTerritoryFailback`).

---

### 2. System Architecture Overview

```mermaid
graph LR
  Client[MC Client] -->|SLP 0 MiB / Login| QS[Quicksilver Proxy Fleet]
  QS --> Router[QuicksilverShardRouter]
  QS --> Scaler[QuicksilverElasticScaler<br/>Leader: min proxyId]
  QS --> Cmd[/qs shard CLI]
  Cmd --> Scaler
  Router <-->|0x13/0x14/0x1D TLV/0x1E/0x1F| GL[GoldLeaf Compute JVM<br/>S_compute: 0 <-> 1 <-> N]
  Scaler -->|0x25 Drain / Move / Cancel UDP| GL
  GL -->|0x20 Cutover / 0x1E Crowd / 0x15 State| GL2[Peer GoldLeaf JVM]
  GL <-->|Lock-Fenced Local Promotion & WAL Push| SD[Always-On Storage Daemon<br/>goldleaf-ADR-043 / S_storage]
  SD <-->|0x19/0x1A WAL / 0x21 EC / 0x22 LAN| SD2[Peer Storage Daemon<br/>Online While JVM Sleeps]
  Scaler -->|HMAC HTTP /v1/wake & /v1/hibernate| GW[goldleaf-wake.py<br/>Supervisor Mutex]
  GW -->|0x1D Standby Beacon Ephemeral UDP| Router
  GW -->|CRIU --compress / AOT / .goldleaf-quiesce-req| GL
```

Responsibilities remain strictly separated across four planes:
- **`Quicksilver` Proxy Fleet (`Quicksilver/proxy`):** Answers SLP at `0.0 MiB` backend JVM RAM, tracks `S_compute` and `S_storage` membership via `0x1D`/`0x1F`, runs any-proxy coalesced off-EventLoop `0 -> 1` wakes and mid-`DRAINING` recovery, runs single-writer leader `1 <-> N` / `1 -> 0` 3-axis autoscaling, and exposes `/qs shard`.
- **`GoldLeaf` Compute JVM (`:GoldLeaf:folia-server`):** Publishes live 3-axis `0x1D` telemetry, executes authenticated `0x25` directives, enforces the off-tick `HibernationLifecycleSpi` two-stage `RYOW` barrier, and hands off active `.lca` ownership to/from the local storage daemon (`goldleaf-ADR-043`).
- **Standby Supervisor (`GoldLeaf/scripts/goldleaf-wake.py`):** Per-host CRIU (`--compress --compress-block 256K --decompress-threads 4`) / Tier 1 AOT supervisor owning the serialized wake/hibernate mutex, `24 h` CRIU SSD dump budget, authenticated HTTP `--control-port`, `pasta --udp-port` forwarding, and ephemeral-port `0x1D` standby beacons (with `ProtocolAwareWakeProxy` disabled under `--quicksilver-managed`).
- **Always-On Host Storage Daemon (`:GoldLeaf:storage-daemon`, `goldleaf-ADR-043`):** `34–48 MiB` PSS Java 25 daemon owning `S_storage` (`0x19`/`0x1A` single-segment WAL, `0x21` EC, `0x22` playerdata) continuously across compute sleep/wake cycles.

---

### 3. LSHD v1 Wire-Protocol Extensions

All extensions preserve `LSHD` v1 (`0x4C534844`) `A.1.1` envelopes (`HMAC-SHA256` 16-byte truncated tag + `CRC-32C` + `clockSkewMaxMs` + strictly monotonic `frameSeq`, `S-004`).

#### 3.1 Dormant Compute State & Node Flags (`0x1D` and `0x1F`)

| Constant | Value | Frame(s) | Semantics |
|---|---:|---|---|
| `MEMBER_STATE_HIBERNATED` | `3` | `0x1F` (`ShardMemberRecord.state`) | Compute JVM is intentionally dormant at `0.0 MiB` RAM (or `184 MiB` `tmpfs` CRIU image) while `goldleaf-wake.py` is alive and wakeable. `ProxyMemberRecord.state` remains strictly `[0, 2]`. |
| `NODE_FLAG_HIBERNATED` | `1 << 2` (`0x04`) | `0x1D` (`nodeFlags`) | Set on standby beacons emitted by `goldleaf-wake.py` while asleep and on the final quiesced `0x1D` frame emitted by `GoldLeaf` prior to CRIU dump / AOT stop. |
| `NODE_FLAG_PEER_ONLY_STORAGE` | `1 << 3` (`0x08`) | `0x1D` (`nodeFlags`) | Set when shared `cold-store-dir` NAS/S3 is absent and durability relies on peer RAID-1 / erasure replicas. |
| `NODE_FLAG_STORAGE_DAEMON_ONLINE` | `1 << 4` (`0x10`) | `0x1D` (`nodeFlags`) | Set when the local `goldleaf-ADR-043` always-on storage daemon is healthy (`STORAGE_ONLINE`), permitting `N -> 1` and `0 -> 1` compute scaling without dropping RAID redundancy (`ELASTIC-02`). |

**Normative `0x1F` State & Merge Rules (`ELASTIC-07`):**
1. `QuicksilverLshdCodec` and `GoldLeafShardPeerTransport` shall validate `ShardMemberRecord.state` in `[0, 3]` fail-closed (`S-004`) and `ProxyMemberRecord.state` in `[0, 2]`.
2. Equal-epoch `(membershipEpoch, lastHeartbeatMillis)` LWW tie-breaking shall compare explicit severity rank: `rank(ACTIVE)=0 < rank(DRAINING)=1 < rank(HIBERNATED)=2 < rank(SUSPECT)=3`, ensuring `SUSPECT` always dominates `HIBERNATED`.
3. `QuicksilverShardRouter#onShardHeartbeat` shall keep `state = MEMBER_STATE_HIBERNATED` while `NODE_FLAG_HIBERNATED` beacons arrive (default `3,000 ms`); if beacons stop for `>= shardEvictTimeoutMs`, `QuicksilverShardRouter#sweepSuspectShards` shall transition `HIBERNATED -> SUSPECT`.
4. Placement, rebalancing, crowd offload, and login routing shall exclude all compute states `!= MEMBER_STATE_ACTIVE`; crash failover (`0x13` `epoch + 1`) shall trigger strictly on `MEMBER_STATE_SUSPECT`.

#### 3.2 `0x1D` Backward-Compatible TLV Telemetry Trailer (3-Axis Load Balancing)

In `GoldLeafShardPeerTransport#decodeShardHeartbeatLoad`, legacy peers stop reading immediately after `serverGroup` and throw `IOException` on unexpected trailing bytes. To support rolling upgrades without breaking existing frames:
- Encoders with `elastic-telemetry-tlv = true` (default `true` on upgraded nodes, toggleable `false` during mixed-version rolling upgrades) shall **always** write `serverGroup` (including `"default"`), followed by a versioned length-prefixed TLV trailer:

| Order | Type | Field | Constraints / Semantics |
|---|---|---|---|
| 1 | `uint8` | `tlvMagic` | Fixed `0xE1` marker identifying an elastic telemetry trailer |
| 2 | `uint8` | `extVersion` | Currently `1` (`>= 1`) |
| 3 | `uint16` | `extLen` | Exact byte length of payload fields (`14` bytes for `v1`; decoder skips unknown trailing bytes inside `extLen` on future `v2+` and rejects truncated/excess outer bytes fail-closed, `S-004`) |
| 4 | `int32` | `maxSectionPlayers` | Highest player count in any single `16x16` section on this shard (`>= 0`) |
| 5 | `int32` | `maxSectionMsptMicros` | Highest single-section p95 tick time in microseconds (`>= 0`) |
| 6 | `uint16` | `activeSectionCount` | Number of active ticked sections (`>= 0`) |
| 7 | `uint8` | `heapUsedPct` | Current JVM used-heap percentage (`0..100`, `0` on standby beacons) |
| 8 | `uint8` | `storageDaemonState` | `0 = NONE/LEGACY`, `1 = STORAGE_ONLINE`, `2 = STORAGE_DEGRADED`, `3 = STORAGE_OFFLINE` (`goldleaf-ADR-043`) |

`QuicksilverLshdCodec` and `GoldLeafShardPeerTransport` shall accept both legacy `0x1D` frames (defaulting TLV fields to `0`) and `v1` TLV frames seamlessly.

#### 3.3 `0x25` — `FRAME_ELASTIC_CONTROL` (Authenticated Live Shard Directives)

Transmitted from the `Quicksilver` Autoscaler Leader (or any proxy for `ELASTIC_OP_CANCEL_DRAIN` during mid-drain login recovery) to a live `GoldLeaf` shard under `A.1.1` HMAC-SHA256 + CRC-32C:

| Order | Type | Field | Constraints / Semantics |
|---|---|---|---|
| 1 | `int64, int64` | `requestId` | `UUID` (`msb`, `lsb`) for idempotent deduplication and audit logging |
| 2 | `UTF` | `originProxyId` | Sender `Quicksilver` proxy ID (`<= 64` chars, non-blank) |
| 3 | `UTF` | `targetNodeId` | Intended receiving `GoldLeaf` shard ID (`<= 64` chars; mismatch rejected fail-closed) |
| 4 | `int64` | `frameSeq` | Strictly monotonic per-`(originProxyId, 0x25)` sequence (`> 0`) |
| 5 | `uint8` | `elasticOp` | `0x01 = ELASTIC_OP_DRAIN_SHARD`, `0x02 = ELASTIC_OP_MOVE_REGION`, `0x03 = ELASTIC_OP_CANCEL_DRAIN`, `0x04 = ELASTIC_OP_ATTACH_CROWD_OFFLOAD` |
| 6 | `UTF` | `preferredTargetShardId` | Destination shard ID (`""` = auto-select for `DRAIN_SHARD`; required for `MOVE_REGION` and `ATTACH_CROWD_OFFLOAD`) |
| 7 | `UTF` | `worldId` | World ID for `MOVE_REGION` / `ATTACH_CROWD_OFFLOAD` (`""` otherwise) |
| 8 | `int32` | `sectionX` | Folia `16x16` section X (`0` otherwise) |
| 9 | `int32` | `sectionZ` | Folia `16x16` section Z (`0` otherwise) |
| 10 | `UTF` | `reason` | Human-readable operator/autoscaler reason (`<= 128` chars) |
| 11 | `int64` | `timestampMillis` | Sender UTC wall-clock milliseconds (`|now - ts| <= clockSkewMaxMs`) |

**Receiver Contract (`GoldLeafShardEngine`):**
- Reject unauthenticated frames, skewed timestamps, replayed `frameSeq`, unknown `elasticOp`, or `targetNodeId != localNodeId` fail-closed with a `WARNING` log (`S-004`).
- Dispatch execution off the LSHD UDP I/O thread onto the sharding off-tick executor (`S-005`):
  - `ELASTIC_OP_DRAIN_SHARD (0x01)` -> `GoldLeafShardEngine#drainShardForWarmReboot` with `preferredTargetShardId` and live `ResidentPlayersProvider`.
  - `ELASTIC_OP_MOVE_REGION (0x02)` -> `initiateRegionMove(worldId, sectionX, sectionZ, preferredTargetShardId, playersProvider)` delegating to `GoldLeafShardEngine#startPreWarmLeaseTransfer`.
  - `ELASTIC_OP_CANCEL_DRAIN (0x03)` -> `undrainAndResync()` if the shard has not yet entered Commit Stage of hibernation (otherwise logs and ignores safely so the daemon mutex queues the subsequent wake).
  - `ELASTIC_OP_ATTACH_CROWD_OFFLOAD (0x04)` -> attaches `preferredTargetShardId` to `(worldId, sectionX, sectionZ)` via `CrowdOffloadCoordinator` (`0x1E`) for single-section crowd relief (`ELASTIC-05`).

---

### 4. Standby Supervisor Control Plane (`GoldLeaf/scripts/goldleaf-wake.py`)

`goldleaf-wake.py` shall expose a dedicated TCP HTTP/JSON control server (`--control-port <port>`, fail-closed startup if `--cluster-secret` / `GOLDLEAF_CLUSTER_SECRET` is empty, `S-004`), pass repeatable `--udp-port <lshd_port>` to `build_pasta_namespace_cmd`, and support `--quicksilver-managed` (disabling `ProtocolAwareWakeProxy`'s TCP listener so `Quicksilver` talks straight to the shard's Minecraft port with zero double-proxying, `ELASTIC-08`).

#### 4.1 Request Authentication & Replay Defense (`S-004`)
- `X-GoldLeaf-Timestamp`: UTC epoch ms; HTTP `401` if `|now_ms - ts| > clock_skew_max_ms` (default `30,000 ms`).
- `X-GoldLeaf-Nonce`: random hex nonce (`>= 16` chars); bounded TTL set (`2 * clock_skew_max_ms`) rejects replays with HTTP `401`.
- `X-GoldLeaf-Signature`: lowercase hex `HMAC-SHA256(cluster_secret, f"{METHOD}\n{PATH}\n{TIMESTAMP}\n{NONCE}\n{BODY_SHA256_HEX}")`, verified via `hmac.compare_digest`.

#### 4.2 Serialized State-Machine Mutex, CRIU Compression & Daily SSD Dump Budget (`ELASTIC-03`, `ELASTIC-04`)
- A single per-daemon state-machine lock (`lifecycle_lock`) shall serialize all `/v1/wake` and `/v1/hibernate` transitions:
  - Concurrent `/v1/wake` requests coalesce onto the in-flight transition.
  - A `/v1/wake` arriving while `/v1/hibernate` is mid-dump waits behind `lifecycle_lock` and immediately restores/restarts the JVM as soon as the dump completes, eliminating mid-drain login races (`ELASTIC-03`).
- **Tier 2 CRIU Command Defaults (Proven by `E2`):**
  - `criu dump`: pass `--compress --compress-block 256K` (optional `--compress-acceleration 4` via `--criu-compress-accel`).
  - `criu restore`: pass `--decompress-threads 4` (configurable via `--criu-decompress-threads`, default `min(4, os.cpu_count())`).
- **Rolling `24 h` SSD Dump Budget (`--max-criu-dumps-per-day`, default `6`):**
  - Persisted in `<workdir>/.goldleaf-criu-budget.json` under `.goldleaf-elastic.lock`.
  - When `checkpoint-dir` resides on `tmpfs` (`statfs.f_type == 0x01021994`), dumps write `0 B` to SSD and do not consume the SSD budget (`--criu-tmpfs-dir`).
  - When `dumps_last_24h >= max_criu_dumps_per_day` on a disk-backed checkpoint directory, `/v1/hibernate` automatically executes **Tier 1 Leyden AOT `/stop`** (`0.0 MiB` RAM, `0 B` SSD dump) and reports `"backend": "aot_budget_fallback"`.

#### 4.3 Control Endpoints

| Endpoint | Behavior | Response Payload |
|---|---|---|
| `GET /v1/status` | Non-mutating health, storage-daemon status, and CRIU budget probe | `{nodeId, serverGroup, localeGroup, backend, state, restingRssMib, criuDumps24h, maxCriuDumpsPerDay, tmpfsCheckpoint, storageDaemonState, wakeCount, hibernateCount, lastStandbyFrameSeq, mcEndpoint, lshdEndpoint}` |
| `POST /v1/wake` | Serialized under `lifecycle_lock`. Stops `0x1D` standby beacons, acquires `<workdir>/.goldleaf-elastic.lock`, atomically persists `lastStandbyFrameSeq` to `<workdir>/.goldleaf-elastic-seq` (`tmp` + `fsync` + `os.replace` + dir `fsync`), releases lock, and executes CRIU restore (`--decompress-threads 4`) or Tier 1 AOT launch. Returns HTTP `200` (or `503` fail-closed on failure). | `{status: "awake" \| "already_awake", backend, wakeMs, lastStandbyFrameSeq}` |
| `POST /v1/hibernate` | Serialized under `lifecycle_lock`. Accepts `{verifyZeroPlayers: true, force: false}`. Generates `quiesceNonce`, writes `<workdir>/.goldleaf-quiesce-req.json` under `.goldleaf-elastic.lock`, and awaits `<workdir>/.goldleaf-quiesce-ack.json` matching `quiesceNonce` with `status == "QUIESCE_COMPLETE"` (`onlinePlayers == 0 && localLeases == 0 && dirtyRegions == 0`). Fails closed without dumping (`409 Conflict` on failed postcondition; `504 Gateway Timeout` on timeout, deleting stale req sentinel, `S-004`). Selects Tier 2 compressed CRIU or Tier 1 AOT `/stop` per budget, then resumes `0x1D` standby beacons seeded above `receipt.lastFrameSeq`. | `{status: "hibernated" \| "already_hibernated", backend, dumpMs, checkpointMib, criuDumps24h, shrinkDeltaMib, restingRssMib}` |

#### 4.4 Ephemeral-Port `0x1D` Standby Beacons & Lock-Serialized `frameSeq` Monotonicity (`ELASTIC-07`)
- `goldleaf-wake.py` binds an ephemeral UDP port (`0.0.0.0:0`) and **never** binds `lshdPort`, preventing CRIU `EADDRINUSE`.
- Standby beacons emit `nodeFlags = NODE_FLAG_HIBERNATED` plus `NODE_FLAG_PEER_ONLY_STORAGE` / `NODE_FLAG_STORAGE_DAEMON_ONLINE` and the `v1` TLV trailer (`storageDaemonState` probed from the local `goldleaf-ADR-043` storage daemon).
- `<workdir>/.goldleaf-elastic.lock` (`fcntl.flock` in Python; off-tick `FileChannel#lock()` in Java, `S-005`) serializes `.goldleaf-elastic-seq` and `.goldleaf-quiesce-{req,ack}.json` across Tier 2 CRIU and Tier 1 AOT boots so `heartbeatFrameSeq` advances to `Math.max(persistedSeq + 1L, Math.max(prev + 1L, nowMs))` independent of wall-clock or NTP drift.

---

### 5. Two-Stage `RYOW` Quiesce Barrier, `HibernationLifecycleSpi` Fix & Wake Resync (`GoldLeaf`)

#### 5.1 Fixing `HibernationLifecycleSpi#prepare` (Fail-Closed Abort + LIFO Rollback, `ELASTIC-06`)
In `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/lifecycle/HibernationLifecycleSpi.java`:
- `Registry#prepare(onlinePlayersSupplier, force, runGc)` shall track executed hooks in order. If **any** hook's `beforeHibernate()` throws, `prepare(...)` shall:
  1. Log at `WARNING` with exception (`S-004`) and stop invoking remaining hooks.
  2. Invoke `afterWake()` in **reverse (LIFO)** order on hooks that already completed `beforeHibernate()` (catching and logging any rollback exception individually so every prior hook gets its rollback attempt).
  3. **Skip** GC compaction, keep `state = State.ACTIVE` (never entering `State.PREPARED`), and return `PrepareResult(false, "hook_failed=" + failedIds, ...)`.
- `GoldLeafCommands#handleHibernate` (`prepare` subcommand) shall dispatch `registry.prepare(...)` off the Global Region Tick Thread onto an async daemon executor (`S-005`) when invoked from RCON/console so manual `/goldleaf hibernate prepare` also executes pre-dump GC compaction (`gc=true`).

#### 5.2 `ShardingHibernationHook` Two-Stage `RYOW` Barrier (`S-002`, `S-004`, `S-005`)
Registered by `ShardingBootstrapRegistrar#register` (and unregistered cleanly in `shutdown`):
1. **Off-Tick Trigger (`ShardingProductionHooks`):** Background executor polls `<workdir>/.goldleaf-quiesce-req.json` (under `.goldleaf-elastic.lock`), records the active `quiesceNonce`, and invokes `HibernationLifecycleSpi.Registry.global().prepare(onlinePlayersSupplier, req.force(), true)` off-tick (`TickThread.isTickThread() == false`). Running the full `HibernationLifecycleSpi` registry guarantees **all** registered lifecycle hooks and the pre-dump GC shrink finish before the `QUIESCE_COMPLETE` receipt is written.
2. **Quiesce Stage (Admission Freeze & Active Drain):**
   - Assert `!TickThread.isTickThread()` (`S-005`).
   - Set `draining = true` on `GoldLeafShardEngine` (rejecting new lease claims, incoming `0x20` transfers, `0x1E` crowd admissions, and non-bypass player joins) and broadcast immediate `0x1D` with `NODE_FLAG_DRAINING`.
   - If healthy `ACTIVE` peers exist and local leases/players remain, evacuate via `GoldLeafShardEngine#drainShardForWarmReboot` (`0x20` + `0x14`/`0x15`, `startConfigCount == 0`); if transitioning `1 -> 0` (or `2 -> 0`), assert `onlinePlayers == 0` and release empty leases cleanly.
   - Verify postcondition `onlinePlayers == 0 && localLeases == 0 && outboundTransfers.isEmpty()`; on violation, throw `IllegalStateException` to trigger `HibernationLifecycleSpi#prepare` fail-closed abort + rollback.
3. **Commit Stage (Pause Hooks, Flush Storage, Handoff to Storage Daemon, Receipt):**
   - Call `ShardingProductionHooks#pauseForHibernation()` so no concurrent tick can mutate engine state or emit a stale `0x1D ACTIVE`.
   - Run synchronous off-tick `ShardedColdStorageCoordinator#flushDirtyRegions`, flush local `.lca` / playerdata writers, and release local `.lca` write locks back to the local `goldleaf-ADR-043` storage daemon (`STORAGE-03`, `S-005`).
   - Re-assert `RYOW` postcondition `onlinePlayers == 0 && localLeases == 0 && dirtyRegions == 0`; on violation, throw to abort + rollback.
   - Emit one final `0x1D` carrying `NODE_FLAG_HIBERNATED`.
   - After `HibernationLifecycleSpi#prepare` completes pre-dump GC shrink and returns `ok == true`, the off-tick poller acquires `.goldleaf-elastic.lock` and atomically writes `<workdir>/.goldleaf-quiesce-ack.json` (`{nonce, status: "QUIESCE_COMPLETE", onlinePlayers: 0, localLeases: 0, dirtyRegions: 0, lastFrameSeq, gcMs, heapAfterMib}`). If `prepare` returns `ok == false`, the poller writes `status: "QUIESCE_FAILED"` with reason and `ShardingHibernationHook#afterWake()` restores `draining = false`, resumes `ShardingProductionHooks`, and broadcasts `0x1D ACTIVE`.

#### 5.3 `afterWake()` Resync, `3x` Rejoin Burst & Complete Live Telemetry Wiring (`ELASTIC-07`, `ELASTIC-08`)
- On CRIU wake (`goldleaf-wake.py` writes resume sentinel) and Tier 1 AOT boot (`ShardingBootstrapRegistrar#register`), `GoldLeafShardEngine#undrainAndResync()` acquires `.goldleaf-elastic.lock` off-tick, reads `.goldleaf-elastic-seq`, clears `draining = false`, resets pre-sleep peer/self-fence/rebalance timestamps to `clockMs.getAsLong()`, advances `heartbeatFrameSeq`, resumes `ShardingProductionHooks`, and bursts **`3` authenticated `0x1D ACTIVE` rejoin datagrams spaced `100 ms` apart** to all `Quicksilver` seeds.
- `ShardingProductionHooks#runHeartbeatTick` computes live Folia region `msptMeanMicros`, `msptP95Micros`, `maxSectionPlayers`, `maxSectionMsptMicros`, `activeSectionCount`, `heapUsedPct`, and cached off-tick `nvmeFreeMb` (`FileStore#getUsableSpace()`), and supplies both the live MSPT snapshot and a shared `ResidentPlayersProvider` (reusing `GoldLeafCommands#capturePlayerDrainSnapshot`) to **all four** calls: `broadcastHeartbeat`, `evaluateLoadRebalancing`, `evaluateCrowdOffloadForSection`, and `evaluateAllLocalLocaleMigrations` / `evaluateStaticTerritoryFailback`.

---

### 6. Proxy-Automated `0 <-> 1 <-> N` Autoscaler & 3-Axis Load Balancing (`Quicksilver`)

`QuicksilverElasticScaler` (proposed addition in `Quicksilver/proxy/src/main/java/dev/leafcraft/quicksilver/`) executes on a dedicated daemon `ScheduledExecutorService` strictly isolated from Netty I/O EventLoops (`S-005`).

#### 6.1 `QuicksilverConfig` Elastic Schema (`quicksilver.toml`)

Backward-compatible (`elastic.enabled = false` default), fail-closed bounds validation (`S-004`):

```toml
[elastic]
enabled = false
# "hold" (coalesced off-EventLoop wait up to wake-timeout-ms) or "fast-reject"
cold-wake-mode = "hold"
wake-timeout-ms = 8000
min-active-shards = 1
enforce-peer-storage-rf2-floor = true

# 3-Axis Scale-Out Triggers (evidence-locked via E4)
scale-out-mspt-p95 = 35.0
scale-out-emergency-mspt-p95 = 45.0
scale-out-players-ratio = 0.75
scale-out-emergency-players-ratio = 0.90
scale-out-heap-pct = 85
crowd-player-threshold = 24
crowd-section-mspt-share = 0.65
scale-out-hold-sec = 15
scale-out-emergency-hold-sec = 3

# Predictive Scale-In & Anti-Thrash (evidence-locked via E4-B/C)
scale-in-players-headroom = 0.60
scale-in-mspt-headroom = 0.65
min-awake-sec = 180
scale-in-cooldown-sec = 180
idle-cluster-hibernate-sec = 300

control-http-timeout-ms = 6000
standby-beacon-interval-ms = 3000
telemetry-tlv-enabled = true

[elastic.shard-control-endpoints]
# Statically pinned SSRF boundary: nodeId = "host:controlPort"
shard-1 = "192.168.2.2:25595"
shard-2 = "192.168.4.2:25595"
```

Fail-closed validation bounds when `elastic.enabled = true`:
- `cluster-secret` non-blank; `cold-wake-mode` in `{"hold", "fast-reject"}`; `wake-timeout-ms` in `[500, 25000]`.
- `0.10 <= scale-in-players-headroom <= 0.75`, `0.10 <= scale-in-mspt-headroom <= 0.80`, `scale-out-players-ratio` in `(0.0, 1.0]`, `scale-out-mspt-p95 < scale-out-emergency-mspt-p95`.
- `min-active-shards >= 0`, `scale-out-emergency-hold-sec >= 1`, `scale-out-hold-sec >= scale-out-emergency-hold-sec`, `min-awake-sec >= 30`, `scale-in-cooldown-sec >= 30`, `idle-cluster-hibernate-sec >= 0`.

#### 6.2 `0 <-> 1 <-> N` Transition & Recovery Matrix

| Transition | Authority | Trigger Condition | Choreography & Invariants |
|---|---|---|---|
| **`0 -> 1` (Cold Wake)** | Any ingress proxy | Login arrives when `active == 0 && hibernated >= 1` | Off-EventLoop coalesced `POST /v1/wake` (`inFlightWakes.computeIfAbsent(...)`, `S-002`, `S-005`). Picks same-`localeGroup` dormant host holding warm local replica for spawn/target region (`ELASTIC-05`). In legacy JVM-coupled `NODE_FLAG_PEER_ONLY_STORAGE` mode (no `NODE_FLAG_STORAGE_DAEMON_ONLINE`), wakes minimum pair (`0 -> 2`, `ELASTIC-02`). `"hold"` awaits `0x1D ACTIVE` bounded by `.orTimeout(wakeTimeoutMs)` then hops back to `mcConnection.eventLoop()` checking `!mcConnection.isClosed()`; `"fast-reject"` fires wake asynchronously and disconnects cleanly via `ConnectedPlayer#disconnect0`. |
| **Mid-`DRAINING` Recovery** | Any ingress proxy | Login arrives when `active == 0 && draining >= 1` | Emits `0x25 (ELASTIC_OP_CANCEL_DRAIN)` to abort Quiesce Stage; if Commit/Dump Stage has started, falls through to `POST /v1/wake` serialized behind the daemon's `lifecycle_lock` (`ELASTIC-03`). |
| **`1 -> N` (3-Axis Scale-Out)** | Leader proxy (`min(proxyId)`) | Sustained (`>= scale-out-hold-sec`, or `>= 3 s` emergency) pressure on Spatial CPU, Single-Section Crowd, or Capacity/Heap axis | Wakes locality-ranked same-`localeGroup` dormant shard (`ELASTIC-05`). Once `0x1D ACTIVE` arrives: Spatial axis triggers island-first `0x20` (`addedSeamPerimeter == 0` -> `selectRebalanceCandidate`); Crowd axis emits `0x25 (ELASTIC_OP_ATTACH_CROWD_OFFLOAD)` (`0x1E`); Healthy-MSPT Capacity axis steers new unleased logins first (`0` live moves). |
| **`N -> 1` (Scale-In Pack)** | Leader proxy (`min(proxyId)`) | `active > effectiveMinActiveShards`, donor awake `>= min-awake-sec`, cooldown `>= scale-in-cooldown-sec`, and projected receiver load `<= 0.60x` players & `<= 0.65x` MSPT | Picks donor (`activePlayers` asc, `localRegionsOwned` asc, no `0x12` combat freeze) and healthiest receiver. Emits `0x25 (ELASTIC_OP_DRAIN_SHARD, target=receiver)`, awaits `activePlayers == 0 && localRegionsOwned == 0`, then calls `POST /v1/hibernate` (`CRIU --compress` or AOT fallback per daily SSD budget). |
| **`1 -> 0` / `2 -> 0` (Cluster Sleep)** | Leader proxy (`min(proxyId)`) | `aggregatePlayers == 0` for `>= idle-cluster-hibernate-sec` | Sequentially drains empty leases and calls `POST /v1/hibernate` on each remaining `ACTIVE` shard (`RYOW` `.lca` flush barrier). Every compute JVM rests at `0.0 MiB` RAM while `Quicksilver` and `goldleaf-ADR-043` storage daemons stay online. |

#### 6.3 Operator Inspection & Override CLI (`Quicksilver` & `GoldLeaf`)
- **Quicksilver Brigadier Command (`QuicksilverShardCommand`, registered in `VelocityServer`):**
  - `/qs shard status [serverGroup]` — shows `nodeId`, `S_compute` state, `S_storage` state, `localeGroup`, `players`, `msptMean/p95`, `maxSecPlayers`, `heapPct`, `regions`, `backend`, `criuDumps24h`, `restingRssMib`, and current Autoscaler Leader `proxyId`.
  - `/qs shard wake <nodeId>` — triggers coalesced `POST /v1/wake` and reports wake latency + backend.
  - `/qs shard hibernate <nodeId> [--force]` — drains (if needed) and calls `POST /v1/hibernate` (logs `WARNING` audit record on `--force` floor override, `S-004`).
  - `/qs shard drain <nodeId> [targetNodeId]` — emits `0x25 (ELASTIC_OP_DRAIN_SHARD)`.
  - `/qs shard scale <targetCount> [serverGroup] [--force]` — adjusts active count respecting `ELASTIC-02`.
  - `/qs shard pack [targetNodeId] [serverGroup]` — consolidates via `0x20` (`startConfigCount == 0`) and hibernates emptied peers.
  - `/qs shard move <world> <rx> <rz> <targetNodeId>` — wakes `targetNodeId` if `HIBERNATED` and emits `0x25 (ELASTIC_OP_MOVE_REGION)`.
- **GoldLeaf Admin Command (`GoldLeafCommands#handleShard`):**
  - Adds `/goldleaf shard undrain` (`undrainAndResync`) and `/goldleaf shard move <world> <rx> <rz> <targetNodeId>` (`initiateRegionMove`).

---

### 7. Rule D-005 4-Part Implementation Blueprint

This ADR serves as the formal `Rule D-005` cross-module design proposal for review prior to implementation.

#### Part 1 — Affected Modules, Classes, and Scripts

| Module / Area | Target File / Class | Classification | Responsibility |
|---|---|---|---|
| `:GoldLeaf:folia-server` | `HibernationLifecycleSpi` | Existing Target | Fix `Registry#prepare` to abort fail-closed and LIFO-rollback (`afterWake`) on any `beforeHibernate` exception, skipping GC and never entering `State.PREPARED` (`ELASTIC-06`). |
| `:GoldLeaf:folia-server` | `GoldLeafShardPeerTransport` | Existing Target | Add `MEMBER_STATE_HIBERNATED = 3`, `NODE_FLAG_HIBERNATED`, `NODE_FLAG_PEER_ONLY_STORAGE`, `NODE_FLAG_STORAGE_DAEMON_ONLINE`, backward-compatible `0x1D` TLV telemetry trailer (`0xE1` v1), and `0x25` (`FRAME_ELASTIC_CONTROL`, ops `0x01..0x04`). |
| `:GoldLeaf:folia-server` | `GoldLeafShardEngine` | Existing Target | Exclude non-`ACTIVE` compute states from placement/rebalancing; run failover strictly on `SUSPECT`; severity-rank `0x1F` merge; island-first spatial split preference; handle `0x25` directives; add `undrainAndResync()` (lock-serialized `.goldleaf-elastic-seq` + `3x` `0x1D ACTIVE` burst) and `initiateRegionMove(...)`. |
| `:GoldLeaf:folia-server` | `ShardPlacementPolicy` | Existing Target | Add disconnected-island (`addedSeamPerimeter == 0`) priority before perimeter-penalized boundary splits in `selectRebalanceCandidate` (`ELASTIC-05`). |
| `:GoldLeaf:folia-server` | `ShardingProductionHooks` | Existing Target | Wire live MSPT mean/p95, section max MSPT/players, heap %, off-tick `nvmeFreeMb`, and shared `ResidentPlayersProvider` into all 4 call sites in `runHeartbeatTick`; poll `.goldleaf-quiesce-req.json` off-tick invoking `HibernationLifecycleSpi.Registry.global().prepare(...)`; add `pauseForHibernation()` / `resumeFromHibernation()`. |
| `:GoldLeaf:folia-server` | `ShardingHibernationHook` (`dev.leafcraft.goldleaf.sharding`) | Proposed Addition | Built-in `HibernationLifecycleSpi` enforcing the two-stage `RYOW` barrier, `.lca` flush & local storage-daemon lock handoff, `0x1D HIBERNATED` emission, rollback, and `afterWake` resync. |
| `:GoldLeaf:folia-server` | `ShardingBootstrapRegistrar` | Existing Target | Register/unregister `ShardingHibernationHook`, seed `heartbeatFrameSeq` from `.goldleaf-elastic-seq` on Tier 1 AOT boot (`S-002`). |
| `:GoldLeaf:folia-server` | `GoldLeafCommands` | Existing Target | Dispatch `/goldleaf hibernate prepare` off-tick (fixing RCON `gc=false`); add `/goldleaf shard undrain` and `/goldleaf shard move`. |
| `Quicksilver/proxy` | `QuicksilverLshdCodec` | Existing Target | Mirror `MEMBER_STATE_HIBERNATED = 3`, new node flags, `0x1D` TLV trailer, and `0x25` (`0x01..0x04`) codec with strict `[0, 3]` shard state validation. |
| `Quicksilver/proxy` | `QuicksilverConfig` | Existing Target | Add `[elastic]` TOML block with `E4`-locked defaults and fail-closed validation (`elastic.enabled = false` default). |
| `Quicksilver/proxy` | `QuicksilverShardRouter` | Existing Target | Track `HIBERNATED` beacons + `S_storage` state, severity-rank `0x1F` merge, deterministic `min(proxyId)` Autoscaler Leader query, `sendElasticControl(...)`, and non-blocking `wakeAndResolveServerForSection(...)` with mid-`DRAINING` recovery. |
| `Quicksilver/proxy` | `QuicksilverElasticScaler` (`dev.leafcraft.quicksilver`) | Proposed Addition | Off-EventLoop 3-axis autoscaler (`0 <-> 1 <-> N`), locality-aware wake selector, coalesced HMAC HTTP client, `S_storage` / legacy `RF >= 2` floor guard, and `/qs shard` orchestration. |
| `Quicksilver/proxy` | `QuicksilverShardCommand` (`dev.leafcraft.quicksilver`) | Proposed Addition | Brigadier `/qs shard` command tree (`status`, `wake`, `hibernate`, `drain`, `scale`, `pack`, `move`) registered in `VelocityServer`. |
| `Quicksilver/proxy` | `AuthSessionHandler` & `VelocityServer` | Existing Target | Wire non-blocking `0 -> 1` cold wake (`hold` vs `fast-reject`) and mid-`DRAINING` recovery in `AuthSessionHandler#connectToInitialServer`; register `QuicksilverElasticScaler` + `QuicksilverShardCommand`. |
| `GoldLeaf/scripts` & `packaging` | `GoldLeaf/scripts/goldleaf-wake.py`, `GoldLeaf/packaging/Containerfile` | Existing Target | Add `--control-port`, `--cluster-secret`, `--quicksilver-seed`, `--quicksilver-managed`, `--max-criu-dumps-per-day`, `--criu-tmpfs-dir`, CRIU `--compress --compress-block 256K --decompress-threads 4`, `lifecycle_lock` wake/hibernate mutex, HMAC HTTP `/v1/{status,wake,hibernate}`, ephemeral-port `0x1D` standby beacons, and `Containerfile` defaults. |

#### Part 2 — Before / After Architecture Summary
- **Before:** Shards emit `0` MSPT and pass `null` player capture across four calls in `ShardingProductionHooks#runHeartbeatTick`; `HibernationLifecycleSpi#prepare` swallows hook failures and skips GC under RCON; hibernated shards trip `SUSPECT` failover and RAID rebuild churn; `goldleaf-wake.py` writes uncompressed `605 MiB` CRIU dumps with no SSD cap and wakes only on direct TCP login; multi-proxy setups lack autoscaler arbitration and drop mid-drain logins.
- **After:** Dormant compute JVMs advertise `MEMBER_STATE_HIBERNATED` (`0.0 MiB` RAM) independently of `S_storage` (`goldleaf-ADR-043`); `Quicksilver` automates `0 <-> 1 <-> N` across 3 load axes with single-writer `min(proxyId)` leadership, mid-`DRAINING` recovery, locality-aware wakes, and predictive `0.60x`/`0.65x` anti-thrash headroom; `goldleaf-wake.py` runs `3.29x` smaller LZ4-compressed CRIU checkpoints (`399 ms` wake) capped at `6` dumps/day with automatic Tier 1 AOT fallback (`0 B` SSD); and `GoldLeaf` enforces an off-tick, fail-closed, LIFO-rolling-back `HibernationLifecycleSpi` `RYOW` barrier.

#### Part 3 — Governing ADRs & Safety Invariants
- **Governing ADRs:** `goldleaf-ADR-016`, `goldleaf-ADR-034`, `goldleaf-ADR-036`, `goldleaf-ADR-037`, `goldleaf-ADR-043`, `quicksilver-ADR-001`, `leafshard-ADR-005`.
- **Safety Invariants:**
  - `S-002`: Every coalesced wake future, `HibernationLifecycleSpi` registration, HTTP client resource, and `0x18`/`0x20` transfer handle shall be released on all success, timeout, disconnect, and abort paths.
  - `S-004`: Fail-closed validation on `0x1D` TLV, `0x25` frames, HTTP HMAC/nonces/timestamps, config bounds, `HibernationLifecycleSpi#prepare` hook failures (`409 Conflict` + LIFO rollback), and failed cold wakes (`ConnectedPlayer#disconnect0`).
  - `S-005`: Zero blocking HTTP, disk `.lca` flush, file-lock, or GC compaction calls on Folia region tick threads or Netty I/O EventLoops.

#### Part 4 — Risks, Trade-Offs, and Mitigations

| Risk / Failure Mode | Severity | Concrete Mitigation |
|---|---|---|
| **Netty EventLoop stall during `0 -> 1` wake** | High | Run `/v1/wake` and `0x1D ACTIVE` waits on `QuicksilverElasticScaler`'s daemon executor, coalesce per `(serverGroup, nodeId)`, bound via `.orTimeout(wakeTimeoutMs)` (`<= 25 s`), verify `!mcConnection.isClosed()` on EventLoop return, and support `"fast-reject"`. |
| **TOCTOU mutation/login race or skipped GC during quiesce** | High | Fix `HibernationLifecycleSpi#prepare` to abort + LIFO-rollback on any hook exception; trigger `Registry.global().prepare(...)` off-tick via `.goldleaf-quiesce-req.json` so GC runs (`gc=true`); require matching-nonce `QUIESCE_COMPLETE` receipt before dump (`409`/`504` fail-closed). |
| **Mid-`DRAINING` `1 -> 0` login disconnect** | High | Send `0x25 (ELASTIC_OP_CANCEL_DRAIN)` during Quiesce Stage and serialize `POST /v1/wake` behind `goldleaf-wake.py`'s `lifecycle_lock` during Commit/Dump Stage (`0/50` drops in `E4`). |
| **Multi-proxy duplicate wakes / conflicting drains** | High | Deterministic `min(proxyId)` leader over `0x1F` `ACTIVE` proxies owns `1 <-> N`, `1 -> 0`, and `0x25` (`0/24` duplicates/conflicts in `E4`); any proxy handles coalesced `0 -> 1`. |
| **CRIU `EADDRINUSE` & double TCP proxying** | High | Dedicated HTTP `--control-port`, ephemeral UDP source port (`0.0.0.0:0`) for `0x1D` standby beacons, and `--quicksilver-managed` disabling `ProtocolAwareWakeProxy`. |
| **SSD wear from CRIU checkpoint flapping** | Medium | Default CRIU `--compress --compress-block 256K` (`184 MiB`, `3.29x` smaller), `min-awake-sec = 180`, `max-criu-dumps-per-day = 6` (`<= 1.08 GB/day/host`) with Tier 1 AOT `/stop` fallback (`0 B` SSD), and opt-in `tmpfs` CRIU (`0 B` SSD, `353 ms`). |
| **Scale-out/scale-in oscillation or futile crowd splits** | Medium | 3-axis load classification (`0x1E` for single-section crowd, steering for healthy-MSPT capacity, island-first `0x20` for spatial CPU) + `0.60x`/`0.65x` predictive headroom + `180 s` cooldown (`0` thrash loops in `E4`). |
| **Stale `frameSeq` across CRIU time-ns / NTP drift or dropped rejoin UDP** | Medium | Lock-serialized `.goldleaf-elastic-seq` under `.goldleaf-elastic.lock` + `3x` `0x1D ACTIVE` rejoin burst (`100 ms` spacing). |

---

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **GC-Shrunk Idle Park as CRIU Budget Fallback** | `E2` proved idle-parked `GoldLeaf 26.3` retains **`600–793 MiB` PSS** per sleeping shard even after off-tick `GC.run` and `ZGC -XX:+ZUncommit`. Strictly dominated by Tier 1 Leyden AOT `/stop` (`0.0 MiB` RAM, `0 B` SSD, `~3.4 s`) for RAM savings and by `tmpfs`-backed CRIU `--compress` (`183.8 MiB` RAM, `0 B` SSD, `353 ms`) for zero-SSD-wear fast wakes. |
| **Uncompressed CRIU Checkpoints** | `E2` proved `--compress --compress-block 256K --decompress-threads 4` is both **`3.29x` smaller** (`183.8` vs `605.4 MiB`) and **`47.8 ms` faster** to restore (`398.6` vs `446.4 ms`). |
| **Scalar-Only Autoscaling (No `0x1D` TLV Extension)** | `E4` demonstrated scalar MSPT triggers futile `0x20` spatial splits during single-section crowd spikes (`46.0` vs `36.4 ms` p95) and unnecessary live moves under healthy-MSPT capacity spikes. |
| **Unified LSHD UDP Control Plane / Dynamic Control URLs in `0x1D`** | Binding `lshdPort` in `goldleaf-wake.py` fails CRIU restore with `EADDRINUSE`, and advertising HTTP control URLs in UDP frames weakens the SSRF trust boundary. |
| **External Redis / ZooKeeper for Multi-Proxy Leader Election** | Adds an external stateful dependency when `0x1F` already converges `ProxyMemberRecord[]` across all proxies (`min(proxyId)` achieves deterministic single-writer leadership with zero extra infrastructure). |
| **Repurpose `MEMBER_STATE_SUSPECT` for Sleeping Shards** | Conflates planned hibernation with unplanned crashes, triggering failover and RAID rebuild storms (`260–334 GB/day` in `E4`). |

---

## Consequences

- **Positive:**
  - Delivers proxy-automated `0 <-> 1 <-> N` elastic compute at `0.0 MiB` dormant JVM RAM (`399 ms` compressed CRIU wake / `353 ms` `tmpfs` CRIU / `~3.4 s` AOT fallback) with `startConfigCount == 0` live redistribution.
  - Eliminates sleep/wake RAID rebuilds (`0 B` via `goldleaf-ADR-043` `S_storage` separation), caps CRIU SSD wear (`<= 1.08 GB/day/host`), eliminates multi-proxy races (`0` duplicate wakes/drains), and prevents mid-`DRAINING` login drops (`0/50` in `E4`).
  - Fixes two verified pre-existing hibernation defects (`HibernationLifecycleSpi#prepare` non-aborting hook failures and RCON tick-thread `gc=false` skip) and all four missing telemetry/capture sites in `ShardingProductionHooks#runHeartbeatTick`.
- **Negative / Trade-offs:**
  - Introduces statically configured HTTP `--control-port` entries in `[elastic.shard-control-endpoints]` and requires NTP-synchronized clocks within `clockSkewMaxMs` across `Quicksilver`, `GoldLeaf`, and `goldleaf-wake.py`.
  - Under sustained pathological solo-player flapping (`> 6` cycles/day per host), hitting `max-criu-dumps-per-day` raises p95 cold-login latency from `399 ms` to `~3.4 s` (Tier 1 AOT fallback) unless operators raise `idle-cluster-hibernate-sec` to `600 s` or enable `tmpfs`-backed CRIU.
  - Tier 2 CRIU remains Linux-specific; non-Linux hosts use Tier 1 Leyden AOT with identical elastic protocol semantics.

---

## Verification & Acceptance Plan (For Future Implementation)

Implementation of `goldleaf-ADR-042` shall satisfy all four verification gates (`ADR-094`, `docs/dev/VERIFICATION_GATES.md`) before promotion from `Proposed` to `Accepted`:

1. **`Gate 1` Deterministic Unit Tests (1-to-1 Invariant Traceability):**
   - **`:GoldLeaf:folia-server` (`HibernationLifecycleTest` + `ElasticHibernationShardingTest`, proposed addition):**
     - `ELASTIC-06`: `HibernationLifecycleSpi#prepare` aborts, skips GC, keeps `State.ACTIVE`, and LIFO-rolls back prior hooks when any hook throws; off-tick quiesce poller runs GC (`gc=true`) and writes atomic `QUIESCE_COMPLETE` / `QUIESCE_FAILED` receipts.
     - `ELASTIC-07` / `ELASTIC-08`: `0x1D` TLV v1 + legacy roundtrip and fail-closed trailing-byte validation; `0x25` (`0x01..0x04`) HMAC/CRC-32C/replay/target-mismatch rejection; severity-rank `0x1F` merge (`SUSPECT > HIBERNATED > DRAINING > ACTIVE`); `undrainAndResync` `.goldleaf-elastic-seq` monotonicity + `3x` rejoin burst; live MSPT + `ResidentPlayersProvider` across all 4 `ShardingProductionHooks#runHeartbeatTick` call sites.
     - `ELASTIC-05`: `ShardPlacementPolicy#selectRebalanceCandidate` prefers disconnected active islands (`addedSeamPerimeter == 0`) over seam-creating splits.
   - **`Quicksilver/proxy` (`QuicksilverElasticScalerTest`, proposed addition):**
     - `ELASTIC-01` / `ELASTIC-02`: `S_compute` hibernation never triggers `SUSPECT` failover; `S_storage` `STORAGE_ONLINE` allows `N -> 1` and `0 -> 1`, while legacy `NODE_FLAG_PEER_ONLY_STORAGE` enforces `effectiveMinActiveShards >= 2` and `0 -> 2` pair wake.
     - `ELASTIC-03`: Multi-proxy `min(proxyId)` leadership failover; any-proxy coalesced `0 -> 1` off-EventLoop `"hold"` and `"fast-reject"`; mid-`DRAINING` `ELASTIC_OP_CANCEL_DRAIN` and post-dump wake recovery.
     - `ELASTIC-05`: 3-axis load classification (Spatial `0x20`, Crowd `0x1E`, Capacity login steering), locality-aware warm-replica wake ranking, predictive `0.60x`/`0.65x` headroom, and `min-awake-sec`/`scale-in-cooldown-sec` hysteresis.
   - **`GoldLeaf/scripts/test_goldleaf_wake.py`:**
     - `ELASTIC-03` / `ELASTIC-04` / `ELASTIC-07` / `ELASTIC-08`: HMAC-SHA256 + nonce replay `401`; `lifecycle_lock` wake-after-dump serialization; `--compress --compress-block 256K --decompress-threads 4` invocation; `max-criu-dumps-per-day` rolling counter and automatic Tier 1 AOT fallback (`tmpfs` exemption); `--quicksilver-managed` disabling `ProtocolAwareWakeProxy`; ephemeral UDP standby beacons + `.goldleaf-elastic-seq` lock monotonicity.
2. **`Gate 2..4` Static, Diff, and Build Gates:**
   - `repo_ast_offload(action="critique_diff")` returns `CLEAR`; `python3 scripts/agent-gate.py --finalize` passes on affected modules; `./GoldLeaf/gradlew -p GoldLeaf :folia-server:test` and `./Quicksilver/gradlew -p Quicksilver :velocity-proxy:test` pass with `0` failures.
3. **Live Multi-Machine Acceptance Script (`devstack/` / `scripts/`):**
   - Run `2` `Quicksilver` proxies + `2` `GoldLeaf` hosts (`192.168.2.2` and `192.168.4.2`) with `goldleaf-wake.py --quicksilver-managed` and `goldleaf-ADR-043` storage daemons:
     1. Confirm `0.0 MiB` resting JVM RAM on both hosts while `Quicksilver` answers SLP pings and storage daemons remain `STORAGE_ONLINE`.
     2. Connect first player -> assert `0 -> 1` compressed CRIU wake (`< 500 ms`), `0 B` RAID rebuild, and successful join.
     3. Inject single-section crowd vs multi-region CPU load -> assert `0x1E` crowd offload vs island-first `0x20` cutover (`startConfigCount == 0`).
     4. Trigger `2 -> 1` scale-in and `1 -> 0` sleep (plus a mid-`DRAINING` login collision) -> assert `0` spurious disconnects, `gc=true` on quiesce, and `0.0 MiB` resting JVM RAM with `0` post-`Done` log anomalies.

---

## References

- [`goldleaf-ADR-016`](goldleaf-ADR-016-boot-shutdown-telemetry-leyden-aot-and-plugin-warmup.md) — Boot/Shutdown Telemetry, Leyden AOT Direct-Classpath Launch, and Bounded Plugin I/O Warmup
- [`goldleaf-ADR-034`](goldleaf-ADR-034-disaggregated-sharded-storage-and-player-state-handoff.md) — Disaggregated Sharded World Storage & Authoritative Player-State Handoff
- [`goldleaf-ADR-036`](goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md) — Spatially-Aware Load-Balanced Placement, Live Lease Transfers, Crowd Offload & Declustered RAID Redundancy
- [`goldleaf-ADR-037`](goldleaf-ADR-037-selective-ram-reduction-and-tail-latency-architecture.md) — Selective Active-RAM Reduction and Tail-Latency Architecture
- [`goldleaf-ADR-043`](goldleaf-ADR-043-always-on-host-storage-daemon-and-wal-raid-plane.md) — Always-On Host Storage Daemon, Single-Segment Chunk-Delta WAL, and Decoupled LAN RAID Plane
- `quicksilver-ADR-001` (`Quicksilver/docs/adr/quicksilver-ADR-001-seamless-in-play-velocity-fork.md`) — Seamless In-Play Velocity Fork (`ConnectedPlayer#connectSeamless`)
- `leafshard-ADR-005` (`resource/LeafShard/docs/adr/leafshard-ADR-005-geo-locale-lease-affinity-and-fps-rewind-combat-arbitration.md`) — Geo-Locale Region Lease Affinity & Combat Arbitration
- Verified Source Files:
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/lifecycle/HibernationLifecycleSpi.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/GoldLeafShardPeerTransport.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/GoldLeafShardEngine.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/ShardPlacementPolicy.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/ShardingProductionHooks.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/ShardingBootstrapRegistrar.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/ShardedColdStorageCoordinator.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/diagnostics/GoldLeafCommands.java`
  - `GoldLeaf/scripts/goldleaf-wake.py`
  - `Quicksilver/proxy/src/main/java/dev/leafcraft/quicksilver/QuicksilverLshdCodec.java`
  - `Quicksilver/proxy/src/main/java/dev/leafcraft/quicksilver/QuicksilverShardRouter.java`
  - `Quicksilver/proxy/src/main/java/dev/leafcraft/quicksilver/QuicksilverConfig.java`
  - `Quicksilver/proxy/src/main/java/com/velocitypowered/proxy/connection/client/AuthSessionHandler.java`
  - `Quicksilver/proxy/src/main/java/com/velocitypowered/proxy/VelocityServer.java`

- **External Literature & Specifications:**
  - M. Holland & G. A. Gibson, *"Parity Declustering for Continuous Operation in Redundant Disk Arrays,"* *ASPLOS V*, pp. 23–35, 1992 ([CMU PDL PDF](https://www.pdl.cmu.edu/PDL-FTP/Declustering/ASPLOS.pdf)).
  - G. Castagnoli, S. Bräuer, & M. Herrmann, *"Optimization of Cyclic Redundancy-Check Codes with 24 and 32 Parity Bits,"* *IEEE Trans. Communications*, 41(6):883–892, 1993, [DOI: 10.1109/26.231911](https://doi.org/10.1109/26.231911) (CRC-32C framing, [RFC 3385](https://www.rfc-editor.org/info/rfc3385) / [RFC 3720](https://www.rfc-editor.org/info/rfc3720)).
  - Y. Collet, [`lz4/lz4`](https://github.com/lz4/lz4) (BSD-2-Clause; LZ4 compression).
