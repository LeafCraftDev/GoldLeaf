# goldleaf-ADR-059: Multi-Axis Capability-Weighted Compact Sharding, Telemetry-Driven Redundancy, and Storage-Balanced RAID-6

- **Status:** Proposed
- **Date:** 2026-12-19
- **Governing Context:** `GoldLeaf` (`:GoldLeaf:folia-server`, `:GoldLeaf:storage-daemon`), `Quicksilver` (`dev.leafcraft.quicksilver`), `goldleaf-ADR-006`, `goldleaf-ADR-034`, `goldleaf-ADR-036`, `goldleaf-ADR-042`, `goldleaf-ADR-043`, `goldleaf-ADR-053`, `ADR-115`, `Rule D-011`, `Rule D-012`, `S-002`, `S-004`, `S-005`, `F-001..F-003`.

---

## Context

GoldLeaf's native sharding stack (`goldleaf-ADR-034`, `goldleaf-ADR-036`, `goldleaf-ADR-042`, `goldleaf-ADR-043`) provides epoch-fenced region leases (`0x13`), pre-warm atomic lease transfer (`0x20`), same-section crowd offload (`0x1E`), hot declustered RAID-1 mirroring (`0x19`/`0x1A`), and Reed-Solomon RAID-5/6 cold erasure coding (`0x21`). Inspecting the live implementation across `:GoldLeaf:folia-server`, `:GoldLeaf:storage-daemon`, and `Quicksilver` exposes four structural gaps that prevent RAID-6 and current placement heuristics from balancing server compute, memory, disk storage, and territory geometry evenly across scales:

1. **RAID-6 rebuild conditions target durability only, not server balance efficiency:**
   - `ErasureCodedPeerBlobStore#healBlobIfDegraded` (`:GoldLeaf:folia-server`) probes E-HRW targets and triggers a full-blob reconstruction and re-upload whenever fewer than `k + m` latest-generation fragments exist. It ranks targets using compute-heavy `capacityWeightMilli` (`0.55 * cpu + 0.35 * heap + 0.10 * nvme`) and executes without a rebuild bandwidth token bucket.
   - `LanStorageReplicationService#healDegradedBlobs` (`:GoldLeaf:storage-daemon`) gates healing behind `storage-heal-grace-sec` offline transition and `replica-write-max-mbps` pacing (`STORAGE-06`), yet `currentStorageMembers()` (`L390-401`) and `PeerStorageState#toMember()` (`L95-102`) hardcode `DaemonStoragePlacement.DEFAULT_CAPACITY_WEIGHT_MILLI` (`1_000`) for every peer even though `0x26` `StorageHeartbeat` already carries `nvmeFreeMb`, `walBacklogBytes`, `replicaRegionCount`, and `ecFragmentCount`.
   - Neither path rebalances cold EC fragments when a host joins or when disk utilization skews across heterogeneous drives.
2. **Hash-random initial territories and single-axis MSPT rebalancing fail to produce squarer, balanced splits:**
   - `ShardPlacementPolicy#selectPrimaryForRegion` and `QuicksilverShardRouter#selectPrimaryForUnleasedRegion` hash `4x4` super-regions (`SUPER_REGION_SIZE = 4`) via E-HRW. Adjacent super-regions land on pseudorandom shards rather than forming compact, squarer contiguous areas.
   - `ShardPlacementPolicy#selectRebalanceCandidate` evaluates candidates only when raw `localMsptMean - peer.msptMean() >= rebalanceMsptDelta` (`12.0 ms`). It does not normalize load by `capacityWeightMilli`, does not incorporate per-section `ChunkTickTelemetry` (`goldleaf-ADR-006`) or `ChunkActivityCounters` (`redstoneUpdates`, `hopperTransfers`, `pistonMoves`, `blockGrowths`, `entityTicks`), ignores heap and NVMe axes, and scores geometry using only immediate 1-hop 4-neighbor seam edges (`localNeighbors - targetNeighbors`), permitting elongated strips and donor territory splits.
3. **Static low-load consolidation and uniform hot redundancy:**
   - `QuicksilverShardRouter#selectConsolidatedLowLoadShard` consolidates low-load players onto a single shard without distinguishing a dedicated single-realm cluster (where four always-on machines can split players and data 4 ways proactively) from a multi-realm cluster (`server-group`, `goldleaf-ADR-036` section 3.10) or elastic hibernation cluster (`goldleaf-ADR-042`), where packing idle realms frees hosts for sibling realms (`skyblock`, `factions`, `smp`) or sleep.
   - Hot RAID-1 applies uniform `RF = 2` across all active regions regardless of measured player density, tick load, or chunk mutation rate, rather than automatically elevating redundancy for heavily active regions wherever they occur.
4. **Network envelope ambiguity for consumer/prosumer uplinks (`1 Gbps WAN` + `2.5 Gbps LAN`):**
   - Operators running 4+ machines on `1 Gbps` WAN and `2.5 Gbps` LAN lack explicit wire-budget sizing and default pacing bounds separating client WAN egress, inter-shard seam/mirror LAN traffic, live `0x20` rebalancing, and RAID-6 rebuilds.

### Positive Scope Boundaries

This ADR specifies:
- Decoupled compute (`S_compute`) and storage (`S_storage`) capability vectors and a scale-invariant 5-axis convex pressure score `P(s)` for player routing and dynamic rebalancing across any cluster size `N`.
- An off-tick, epoch-stamped immutable per-section telemetry aggregator backed by existing `ChunkTickTelemetry` and `ChunkActivityCounters` (`goldleaf-ADR-006`).
- Coordinate-agnostic compact spatial partitioning (capability-weighted Laguerre-Voronoi initial placement plus Lloyd-compactness dynamic boundary rebalancing with an 8-neighbor local articulation guard and organic hotspot-boundary avoidance).
- Topology-aware low-load consolidation (`AUTO | PROACTIVE_BALANCE | CONSOLIDATE`) and coordinate-agnostic telemetry-driven hotspot redundancy escalation (`RF = 2 -> RF_hot`).
- Storage-weighted `S_storage` placement, headroom-ranked RAID-6 heal replacement, token-bucket pacing in `ErasureCodedPeerBlobStore`, opt-in paced cold-EC skew rebalancing, backward-compatible `0x1D` / `0x26` wire extensions, and analytical `1 Gbps WAN` / `2.5 Gbps LAN` tuning presets.

Hot playable regions remain served via declustered RAID-1 (`RF >= 2`) rather than live Reed-Solomon decoding (`goldleaf-ADR-036` section 3.7), and no external consensus service (Raft/etcd/ZooKeeper) is introduced.

---

## Decision

GoldLeaf (`:GoldLeaf:folia-server`, `:GoldLeaf:storage-daemon`) and `Quicksilver` shall adopt **Multi-Axis Capability-Weighted Compact Sharding and Storage-Balanced RAID** governed by invariants **`BAL-01` through `BAL-08`**.

### 1. Normative Invariants (`BAL-01..08`)

1. **`BAL-01` (Decoupled Compute vs. Storage Capability Vectors):**
   - Each node shall advertise separate compute-plane weights (`capacityWeightMilli`, `softPlayerCap`, `msptSoftCeilingMicros`, usable heap) on `0x1D` (`S_compute`) and storage-plane capacity (`nvmeTotalMb`, `nvmeFreeMb`, `storageWeightMilli`) on `0x26` (`S_storage`).
   - Target share for node $s$ on axis $a$ shall equal $\tau_{s,a} = W_{s,a} / \sum_{j \in S} W_{j,a}$. Four equal hosts converge to `25%` each on player load, tick load, memory, and storage; heterogeneous hosts converge proportionally to their per-axis capability vectors.
   - `S_storage` placement shall remain strictly independent of `S_compute` hibernation or wake (`ELASTIC-01`, `STORAGE-02`, `0 B` RAID remapping on sleep/wake).
2. **`BAL-02` (Epoch-Stamped Immutable Per-Section Telemetry Snapshot, `S-005`, `Rule D-011`):**
   - An off-tick `SectionTelemetryAggregator` shall subscribe to `ChunkTickTelemetry` (`RegionTickTelemetryListener`, `goldleaf-ADR-006`) and periodically sample `ChunkActivityCounters` (`redstoneUpdates`, `hopperTransfers`, `pistonMoves`, `blockGrowths`, `entityTicks`), resident player counts, and `0x1A` dirty-chunk write rates per `16x16` Folia section.
   - Aggregated exponentially smoothed section weights $c(\sigma)$ and region heat scores $H(r)$ shall be published via an immutable `SectionTelemetrySnapshot(long snapshotEpoch, long capturedAtMs, Map<SectionKey, SectionLoadSample>, Map<RegionCoordKey, RegionHeatSample>)` swapped through a single `AtomicReference`.
   - Rebalance and routing evaluators shall read one immutable snapshot per pass (`snapshotEpoch`-consistent view across all candidate sections) with zero tick-thread blocking I/O (`S-005`) and zero bounded LRU caches (`Rule D-011`).
3. **`BAL-03` (Scale-Invariant Convex Multi-Axis Pressure `P(s)`):**
   - Every active shard $s$ shall be scored across 5 capability-normalized axes (`CPU MSPT`, `Players/Net`, `Post-GC Heap`, `Chunk Activity Density`, `NVMe/WAL Storage`) using a convex $L_2 + L_\infty$ blend so any single axis nearing saturation dominates routing and rebalancing regardless of cluster size $N$.
4. **`BAL-04` (Coordinate-Agnostic Compact Spatial Partitioning & Squareness):**
   - Initial placement for unleased regions shall treat all world coordinates symmetrically (zero hardcoded spawn or `(0, 0)` coordinates) using a deterministic **Capability-Weighted Laguerre-Voronoi (Power Diagram)** partitioner (`Aurenhammer 1987`), whose cells are guaranteed convex polygons with shared straight boundaries shifted by power weights $r_s^2$ to match capability share $\tau_s$.
   - Dynamic rebalancing (`ShardPlacementPolicy#selectMultiAxisRebalanceCandidate`) shall trigger on sustained imbalance across **any** of the 5 axes (not MSPT alone) and evaluate boundary sections using joint multi-axis pressure reduction, global shape compactness (4-neighbor seam perimeter + bounding-box aspect ratio + discrete Lloyd centroid pull, `Lloyd 1982`), and measured section crossing flux.
   - Every candidate migration shall pass an **8-neighbor local articulation guard** on donor $A$'s $3 \times 3$ section neighborhood (`S-004`) so migrating a boundary section never splits donor $A$'s contiguous territory into disconnected islands.
   - Because measured section mass $c(\sigma)$ and player crossing flux penalize cutting through active sections, territory boundaries naturally shift around organic high-activity areas (spawn hubs, player malls, arenas, farms) wherever they appear.
5. **`BAL-05` (Topology-Aware Low-Load Distribution Mode: `AUTO | PROACTIVE_BALANCE | CONSOLIDATE`):**
   - `sharding.placement.low-load-mode` (mirrored in `QuicksilverConfig`) shall support `AUTO` (default), `PROACTIVE_BALANCE`, and `CONSOLIDATE`.
   - In `AUTO` mode, `QuicksilverShardRouter` inspects `0x1F`/`0x1D` cluster membership:
     - When `distinct(activeServerGroups) > 1` (multi-realm deployment sharing hosts across realms such as `skyblock`, `factions`, and `smp`) **or** `elastic.enabled == true` (`goldleaf-ADR-042`), `AUTO` selects `CONSOLIDATE` so quiet realms pack onto minimal shards and leave spare hosts free for busy sibling realms or hibernation.
     - When all active nodes serve a single dedicated `serverGroup` with elastic hibernation disabled, `AUTO` selects `PROACTIVE_BALANCE` so new players, territories, and storage spread across all `N` active machines proportional to capability weight even at light-to-moderate load.
6. **`BAL-06` (Coordinate-Agnostic Telemetry-Driven Hotspot Redundancy):**
   - Hot replication factor for region $r$ shall adapt dynamically to measured region heat $H(r)$ without coordinate whitelists:
     - Cold/evicted `.lca` blobs -> Cold RAID-5/6 EC (`k + m` across `S_storage`).
     - Normal active regions (`H(r) < hotspot-heat-threshold`) -> Hot Declustered RAID-1 (`RF = baseReplicationFactor`, default `2`).
     - Measured hotspot regions (`H(r) >= hotspot-heat-threshold` sustained for `hotspot-hold-sec`, default `60 s`) -> Escalate warm RAID-1 mirror factor to `RF_hot = min(hotspot-max-rf, |S_storage|)` (default `3`), prioritizing existing `0x1E` crowd-offload peers and adjacent overlap peers (`Offload-as-Replica` -> `Overlap-as-Replica` -> `S_storage` headroom-ranked backup).
     - Down-scale back to `baseReplicationFactor` only after $H(r)$ stays below `hotspot-release-threshold` (`< 0.65 * hotspot-heat-threshold`) for `hotspot-cooldown-sec` (default `300 s`).
7. **`BAL-07` (Storage-Weighted `S_storage` Placement, Headroom-Ranked RAID-6 Healing, & Paced Skew Rebalancing):**
   - `LanStorageReplicationService` shall compute per-node `storageWeightMilli` in `[250, 16000]` from usable/total NVMe capacity instead of hardcoding `1_000`.
   - During grace-gated RAID-5/6 healing (`LanStorageReplicationService#healDegradedBlobs`, `STORAGE-06`), replacement hosts shall be selected from `STORAGE_ONLINE` peers not already holding another fragment of that `(k, m)` stripe by highest storage headroom (`nvmeFreeRatio`, lowest `ecFragmentCount / W_stor`, lowest `walBacklogBytes`), using E-HRW hash order as the deterministic tie-breaker.
   - `ErasureCodedPeerBlobStore#healDegradedBlobs` (`:GoldLeaf:folia-server`) shall enforce the `cold-upload-max-mbps` token bucket on all repair reads/uploads so legacy JVM-coupled EC healing cannot saturate LAN links.
   - Opt-in low-priority cold-EC skew rebalancing (`raid.storage-rebalance-enabled = false` default) shall relocate cold fragments only when cluster storage utilization spread $\max_s u_{s,\text{stor}} - \min_s u_{s,\text{stor}} \ge \text{storage-rebalance-skew-threshold}$ (`0.15`) sustained for `storage-rebalance-hold-sec` (`300 s`), capped at `raid.storage-rebalance-max-mbps` (strictly subordinate to live gameplay and durability healing).
8. **`BAL-08` (Backward-Compatible Wire Framing & Fail-Closed Bounds, `S-004`):**
   - `0x1D` extends the `goldleaf-ADR-042` section 3.2 `0xE1` TLV trailer to `extVersion = 2` (`extLen = 22` bytes, appending `uint16 activityLoadMilli`, `uint8 storageUtilPct`, `uint8 reserved`, `uint16 capabilityComputeMilli`, `uint16 capabilityStorageMilli`); `v1` decoders skip trailing bytes inside `extLen`, and truncated/invalid frames fail closed (`S-004`).
   - `0x26` `StorageHeartbeat` appends optional trailing `int64 nvmeTotalMb` and `int32 storageWeightMilli`; decoders encountering legacy `0x26` frames without those 12 trailing bytes derive fallback weights from `nvmeFreeMb`.

---

### 2. Mathematical Specification

#### 2.1 Capability Vectors & Per-Axis Normalized Utilization

For each healthy shard $s \in S_{\text{compute}}$ (and paired host storage daemon in $S_{\text{storage}}$):

```text
W_cpu(s)  = clamp(availableProcessors / 4.0, 0.25, 16.0)
W_mem(s)  = clamp((maxHeapBytes / 1 GiB) / 8.0, 0.25, 16.0)
W_net(s)  = clamp(softPlayerCap / 100.0, 0.25, 16.0)
W_stor(s) = clamp((nvmeTotalMb / 51200.0), 0.25, 16.0)    // 50 GiB baseline = 1.0x; damped when free < 15%

computeWeightMilli(s) = round(clamp(0.55 * W_cpu + 0.35 * W_mem + 0.10 * W_net, 0.25, 16.0) * 1000)
storageWeightMilli(s) = round(W_stor * freeHeadroomDamping(nvmeFreeMb, nvmeTotalMb) * 1000)
```

where `freeHeadroomDamping` is `1.0` for `freeRatio >= 0.15` and ramps linearly down to `0.25` as `freeRatio -> 0.05` (and `0` admission eligibility below `0.05` free space, fail-closed `S-004`).

Per-axis normalized utilization $u_{s,a} \ge 0$ (`1.0` = soft ceiling):

| Axis $a$ | Formula $u_{s,a}$ | Default Weight $w_a$ | Source |
|---|---|---:|---|
| `cpu` | `0.60 * (msptMean / msptSoftCeiling) + 0.40 * (msptP95 / 50.0)` | `0.30` | `0x1D` |
| `ply` | `effectivePlayers / max(1, softPlayerCap)` | `0.25` | `0x1D` + proxy in-flight logins |
| `mem` | `postGcHeapPct / heapSoftCeilingPct` (default ceiling `75%`, `goldleaf-ADR-053`) | `0.20` | `PostGcHeapOccupancyProbe` / `0x1D` TLV |
| `act` | `shardActivityRate / (W_cpu(s) * activityBaselinePerCore)` | `0.15` | `SectionTelemetryAggregator` / `0x1D` TLV v2 |
| `stor` | `0.80 * (1.0 - nvmeFreeRatio) / 0.85 + 0.20 * min(1.0, walBacklogBytes / walSoftCapBytes)` | `0.10` | `0x26` `StorageHeartbeat` |

Convex bottleneck-aware composite pressure (`BAL-03`):

$$P(s) = 0.60 \sqrt{\sum_{a} w_a \, u_{s,a}^2} + 0.40 \max_{a} u_{s,a}$$

Because $\sum_a w_a = 1.0$, $P(s) \in [0, 1)$ when all axes remain below soft ceilings, while any single axis approaching `1.0` pushes $P(s)$ steeply upward regardless of how low the remaining four axes are.

#### 2.2 Per-Section Telemetry Cost $c(\sigma)$ and Region Heat $H(r)$

From `ChunkTickTelemetry` (`RegionTickTelemetryListener#onRegionPhaseSample`, nanosecond phase totals per tick) and `ChunkActivityCounters` (`goldleaf-ADR-006` section 1.2), updated off-tick with EWMA smoothing factor $\lambda = 0.20$:

```text
rawActivity(sigma) =
    1.0 * entityTicksPerSec
  + 2.0 * redstoneUpdatesPerSec
  + 3.0 * hopperTransfersPerSec
  + 4.0 * pistonMovesPerSec
  + 0.5 * blockGrowthsPerSec

c(sigma) = EWMA(
    0.45 * (sectionTickMs / 50.0)
  + 0.30 * (sectionPlayers / 20.0)
  + 0.15 * min(2.0, rawActivity(sigma) / 5000.0)
  + 0.10 * (sectionDirtyChunksPerSec / 16.0)
)
```

Region heat $H(r)$ aggregates $c(\sigma)$ over the sections covering `.lca` region $r = (r_x, r_z)$ plus region-level `0x1A` write rate:

$$H(r) = \sum_{\sigma \in r} c(\sigma) + 0.25 \cdot \frac{\text{dirtyBytesPerSec}(r)}{256\text{ KiB/s}}$$

No world coordinate enters $c(\sigma)$ or $H(r)$.

#### 2.3 Compact ("Squarer") Spatial Partitioning (`BAL-04`)

1. **Unleased Region Initial Placement (Deterministic Laguerre-Voronoi / Power Diagram):**
   - Sort active shards in the target `serverGroup` (filtered by `localeGroup` preference per `goldleaf-ADR-036` A.3.2) into a deterministic order $s_0, \dots, s_{N-1}$ by `shardId`.
   - Assign deterministic lattice anchors $(a_{x,i}, a_{z,i})$ on a near-square grid of dimensions $G_x = \lceil \sqrt{N} \rceil$, $G_z = \lceil N / G_x \rceil$ in super-region coordinates (scaled to the active world bounding span, defaulting to stride `S_cell = 8` regions = `256` chunks = `4096` blocks when unseeded; for `N = 4`, this forms a `2x2` square layout; for `N = 6`, `3x2`; for `N = 9`, `3x3`).
   - Map any coordinate $(r_x, r_z)$ into periodic or open Laguerre-Voronoi power distance:
     $$\text{PowerDist}(r, s_i) = \left((r_x - a_{x,i})^2 + (r_z - a_{z,i})^2\right) - \rho_i$$
     where power offset $\rho_i = \kappa_{\text{pow}} \cdot (\tau_{s_i,\text{comp}} - \frac{1}{N}) - \kappa_{\text{press}} \cdot (P(s_i) - \bar{P})$ expands the convex cell of higher-capability or lower-pressure shards and contracts the cell of lower-capability or higher-pressure shards while keeping every cell a **convex polygon**.
   - **Best Server for an Unleased Player (`QuicksilverShardRouter`):**
     - In `PROACTIVE_BALANCE` (or `AUTO` on a single dedicated `serverGroup`), select the active shard minimizing:
       $$\text{RouteCost}(s, r) = 0.55 \cdot P(s) + 0.30 \cdot \text{NormPowerDist}(r, s) - 0.15 \cdot \mathbb{1}[\text{warmBloom}(s, r)]$$
       so fresh explorations distribute proportionally across all `N` machines into compact contiguous territories while preferring hosts that already hold a warm `.lca` replica on local NVMe.
     - For an already-leased healthy section, route to its lease primary (or lowest-$P(s)$ active `0x1E` crowd-offload member when the primary section is saturated).
2. **Dynamic Boundary Rebalancing (`ShardPlacementPolicy#selectMultiAxisRebalanceCandidate`):**
   - Eligible trigger: donor $A$ and active peer $B$ satisfy $P(A) - P(B) \ge \Delta P_{\min}$ (default `0.15`) **OR** any single axis satisfies $u_{A,a} - u_{B,a} \ge \Delta u_{a,\min}$ while $P(B)$ stays below `0.85`, sustained for `rebalance-hold-sec` (`30 s`).
   - For each non-blocked, non-combat-frozen boundary section $\sigma \in \text{Owned}(A)$ adjacent to $B$ (or outer boundary of $A$ when $B$ owns `0` sections in `worldId`):
     1. **Articulation Check:** Construct the 8-bit occupancy mask of $A$'s owned sections in the $3 \times 3$ ring around $\sigma$. Count 4-connected components of occupied cells in that $3 \times 3$ ring; reject $\sigma$ if removing $\sigma$ creates `> 1` component (prevents splitting $A$'s territory).
     2. **Projected Pressure Reduction:** Compute $\Delta \Phi_{\text{pressure}} = \big(P(A)^2 + P(B)^2\big) - \big(P'(A)^2 + P'(B)^2\big)$ after shifting section $\sigma$'s measured players, tick MSPT, chunk activity $c(\sigma)$, and estimated chunk memory/disk share from $A$ to $B$.
     3. **Global Compactness Reward (Perimeter + Aspect Ratio + Lloyd Centroid Pull):**
        $$\Delta \Phi_{\text{compact}} = w_p \cdot (\text{targetNeighbors} - \text{localNeighbors}) + w_r \cdot \Delta \text{AspectPenalty}(A, B) + w_c \cdot \frac{\|\sigma - \mu_A\|^2 - \|\sigma - \mu_B\|^2}{\max(1.0, D_{\text{span}}^2)}$$
        where $\text{AspectPenalty}(s) = \frac{W_s}{H_s} + \frac{H_s}{W_s} - 2 \ge 0$ (`0` for a square bounding box) and $\mu_A, \mu_B$ are the current section centroids of $A$ and $B$.
     4. **Net Gain:**
        $$\Delta J(\sigma: A \to B) = \alpha \cdot \Delta \Phi_{\text{pressure}} + \beta \cdot \Delta \Phi_{\text{compact}} - \gamma \cdot \text{CrossingFlux}(\sigma)$$
     5. Select the candidate with maximum $\Delta J > \Delta J_{\min}$ (deterministic tie-break on `(worldId, sx, sz, targetShardId)`), and execute via existing `0x20` Pre-Warm Atomic Cutover (`goldleaf-ADR-036` section 3.2).

#### 2.4 Storage Plane RAID-5 / RAID-6 Topology & Rebuild Balance (`BAL-07`)

| Cluster Size (`S_storage`) | Hot Playable Regions | Recommended Cold EC `(k, m)` | Cold Disk Overhead | Simultaneous Host Failures Tolerated (Cold) | Per-Host Share of World Data (Equal Hosts) |
|---|---|---|---:|---:|---:|
| `2` hosts | Declustered RAID-1 (`RF = 2`) | RAID-1 (`RF = 2`) | `2.00x` | `1` | `100%` (full mirror) |
| `3` hosts | Declustered RAID-1 (`RF = 2`) | RAID-5 `(2, 1)` | `1.50x` | `1` | `50%` |
| `4` hosts (capacity-first) | Declustered RAID-1 (`RF = 2`, hotspot `RF = 3`) | RAID-5 `(3, 1)` | `1.33x` | `1` | `33.3%` |
| `4` hosts (RAID-6 dual-fault) | Declustered RAID-1 (`RF = 2`, hotspot `RF = 3`) | RAID-6 `(2, 2)` | `2.00x` | `2` | `50.0%` |
| `6` hosts (RAID-6 sweet spot) | Declustered RAID-1 (`RF = 2`, hotspot `RF = 3`) | RAID-6 `(4, 2)` | `1.50x` | `2` | `25.0%` |
| `8` hosts | Declustered RAID-1 (`RF = 2`, hotspot `RF = 3`) | RAID-6 `(6, 2)` | `1.33x` | `2` | `16.7%` |

During `LanStorageReplicationService#healDegradedBlobs` replacement selection, eligible `STORAGE_ONLINE` peers not already holding a fragment for `(worldId, storageCategory, regionX, regionZ)` are ranked descending by:

$$\text{HealScore}(s) = 0.50 \cdot \text{nvmeFreeRatio}(s) + 0.35 \cdot \left(1.0 - \min\left(1.0, \frac{\text{ecFragments}(s)}{W_{\text{stor}}(s) \cdot \bar{F}}\right)\right) + 0.15 \cdot \left(1.0 - \min\left(1.0, \frac{\text{walBacklogBytes}(s)}{\text{walSoftCap}}\right)\right)$$

with E-HRW hash order as tie-breaker.

---

### 3. Analytical Network Sizing & Tuning Presets (`1 Gbps WAN` + `2.5 Gbps LAN`)

> **Empirical Status (`Rule D-012`):** The figures below are analytical sizing bounds derived from GoldLeaf's wire framing (`libdeflate` `CompressedWireSliceCache`, `0x10` halo, `0x1A` `20 KiB` chunk deltas from `goldleaf-ADR-043` `E1`, `0x1C` `24 B` quantized kinematics, and `0x15` player snapshots). Operators and future implementation gates shall verify actual cluster throughput under live soak benchmarks before locking production player caps.

#### 3.1 `1 Gbps` WAN Upper Limits (Player-Facing Egress at `Quicksilver`)

At `1 Gbps` symmetric line rate (`125 MB/s`), reserving ~`20-25%` headroom for TCP/TLS framing and low-jitter queuing yields **~`750-800 Mbps` (`94-100 MB/s`)** sustainable egress:

| Workload Profile (`vd = 10..12`, `libdeflate` active) | Estimated Avg Egress / Player | Estimated Concurrent Player Ceiling (1 Gbps Sym.) | Notes |
|---|---:|---:|---|
| Dispersed survival (mixed building / walking / idle) | `0.5 - 1.2 Mbps` (`60 - 150 KB/s`) | `600 - 1,500` players | Chunk bursts amortized across players |
| Dense hub / PvP arena (`QuicksilverEntityFanOutSender` + `BroadcastLodController`) | `1.5 - 3.0 Mbps` (`190 - 375 KB/s`) | `250 - 500` players | Linearized fan-out avoids $O(P^2)$ collapse |
| Heavy exploration / fast elytra (`~42 chunks/s` at `vd = 10`, `8-25 KiB`/chunk) | `2.5 - 5.0 Mbps` (`310 - 625 KB/s`) | `150 - 300` players | Chunk streaming dominates egress |
| Simultaneous cold join burst (`~5 MB` initial chunk stream / player) | Burst | `~18 - 20` joins/sec | `quicksilver:chunk_ref` eliminates shard->proxy duplicates for shared spawn chunks; WAN proxy->client still sends per client |

**Asymmetric ISP WAN Constraint:** Minecraft servers are `~10:1` to `20:1` egress-heavy. On an asymmetric uplink (e.g., `1 Gbps` down / `100 Mbps` up), upload bandwidth bounds concurrency proportionally (`~60 - 150` survival players on `100 Mbps` up).

#### 3.2 `2.5 Gbps` LAN Upper Limits & RAID-6 Rebuild Timing (4-Machine Cluster)

Each `2.5 GbE` full-duplex NIC provides `312.5 MB/s` per direction (**~`2.0 Gbps` / `250 MB/s`** usable at `80%` utilization; `10 Gbps` aggregate bisection across a 4-port `2.5 GbE` switch):

| LAN Traffic Class (Per Host on 4-Machine Cluster) | Typical Budget | Notes |
|---|---:|---|
| Proxy <-> Shard Minecraft traffic | `<= 250 Mbps` | Bounded by `1 Gbps` WAN split 4 ways (lower with `quicksilver:chunk_ref` / `entity_fanout`) |
| Live seams (`0x10` halo, `0x11`/`0x12`, `0x1C` `24 B` kinematics, `0x15` `3 s` checkpoints) | `20 - 60 Mbps` | Compact square territories reduce seam perimeter by $O(\sqrt{A})$; `200` cross-seam players on `0x1C` use `< 1 Mbps` |
| Hot RAID-1 chunk-delta replication (`0x1A`, `~20 KiB` / dirty chunk) | `20 - 80 Mbps` | `500` dirty chunks/sec = `80 Mbps` |
| **Spare LAN headroom per host for `0x20` rebalance + `0x21` cold EC + RAID-6 heal** | **`~1,200 - 1,500 Mbps`** | **`150 - 185 MB/s`** available without contending with live players |

**Analytical RAID-6 Rebuild Duration vs. Pacing Cap (`replica-write-max-mbps`):**

| Data to Rebuild / Host | Cap `400 Mbps` (`50 MB/s`) | Cap `800 Mbps` (`100 MB/s`, Recommended 2.5 GbE) | Cap `1,200 Mbps` (`150 MB/s`) |
|---|---:|---:|---:|
| `100 GB` | `~33 min` | **`~17 min`** | `~11 min` |
| `500 GB` | `~2.8 hr` | **`~1.4 hr`** | `~56 min` |
| `1 TB` | `~5.6 hr` | **`~2.8 hr`** | `~1.9 hr` |

**Single-NIC `Quicksilver` Co-Location Guard:** If `Quicksilver` shares a single `2.5 GbE` port with WAN ingress/egress and LAN shard fan-out (up to `1 Gbps WAN + 1 Gbps LAN = 2 Gbps`), cap that host's `replica-write-max-mbps` at `600 - 800 Mbps` (or place `Quicksilver` on a dedicated NIC).

---

### 4. Configuration Surface

#### 4.1 `config/goldleaf.yml` (`sharding.placement` and `sharding.storage`)

```yaml
sharding:
  placement:
    policy: "COMPACT_MULTI_AXIS"          # NONE | STATIC | SPATIAL_DECLUSTERED_RAID1 | COMPACT_MULTI_AXIS
    low-load-mode: "AUTO"                 # AUTO | PROACTIVE_BALANCE | CONSOLIDATE
    multi-axis-pressure-delta: 0.15       # Minimum composite P(A)-P(B) delta to trigger rebalance (0.05..0.50)
    compactness-aspect-weight: 1.0        # Bounding-box aspect-ratio penalty weight (>= 0.0)
    compactness-centroid-weight: 1.25     # Discrete Lloyd centroid pull weight (>= 0.0)
    crossing-flux-weight: 0.50            # Penalty against slicing high-flux/hotspot sections (>= 0.0)
    section-telemetry-interval-ms: 2000   # Off-tick snapshot publish interval (500..30000 ms, S-005)
    hotspot-rf-enabled: true              # Telemetry-driven RF escalation for measured hotspots
    hotspot-max-rf: 3                     # Upper bound on warm RAID-1 replicas for hot regions (2..6)
    hotspot-heat-threshold: 1.50          # Measured H(r) threshold triggering RF escalation (> 0.0)
    hotspot-release-ratio: 0.65           # Hysteresis release ratio (0.20..0.90)
    hotspot-hold-sec: 60                  # Sustained heat window before escalating RF (>= 10)
    hotspot-cooldown-sec: 300             # Sustained cool window before reducing RF (>= 30)
  storage:
    cold-upload-max-mbps: 800             # 2.5 GbE preset (240 default for 1 GbE); also paces EC healing
```

#### 4.2 `storage-daemon.toml` (`[raid]` preset for 4-Host `2.5 GbE` LAN)

```toml
[raid]
mode = "hybrid"                           # Hot RAID-1 mirrors + Cold Reed-Solomon EC
replication-factor = 2                    # Base RF for standard active regions (hotspots escalate to 3)
ec-data-shards = 2                        # Use (2, 2) for 4-host RAID-6, (3, 1) for 4-host RAID-5, (4, 2) for 6+ hosts
ec-parity-shards = 2
replica-write-max-mbps = 800              # 100 MB/s on 2.5 GbE (~1.7 Gbps reserved for live gameplay + proxy)
storage-rebalance-enabled = false         # Opt-in low-priority background cold-EC skew balancer
storage-rebalance-skew-threshold = 0.15   # Trigger when maxUtil - minUtil >= 0.15 (0.05..0.50)
storage-rebalance-hold-sec = 300          # Sustained skew window before relocating cold fragments (>= 60)
storage-rebalance-max-mbps = 200          # Strictly subordinate to replica-write-max-mbps (<= 50% of cap)
```

Fail-closed validation (`S-004`): reject non-finite or out-of-range weights/thresholds, `hotspot-max-rf < replication-factor`, `hotspot-release-ratio >= 0.95`, or `storage-rebalance-max-mbps > replica-write-max-mbps`.

---

### 5. Rule D-005 4-Part Implementation Blueprint (Future Implementation)

1. **Affected Modules & Classes:**
   - `:GoldLeaf:folia-server`: `ShardPlacementPolicy`, `SectionTelemetryAggregator` (new), `GoldLeafShardEngine`, `ShardingProductionHooks`, `ErasureCodedPeerBlobStore`, `GoldLeafShardPeerTransport`, `GoldLeafConfig`.
   - `:GoldLeaf:storage-daemon`: `DaemonStoragePlacement`, `LanStorageReplicationService`, `DaemonStorageWireCodec`, `StorageDaemonConfig`.
   - `Quicksilver`: `QuicksilverShardRouter`, `QuicksilverLshdCodec`, `QuicksilverConfig`.
2. **Before / After Summary:**
   - Replaces scalar E-HRW + MSPT-only 1-hop rebalancing + hardcoded `1_000` storage weights with decoupled compute/storage capability vectors, epoch-stamped `SectionTelemetryAggregator` snapshots, convex 5-axis pressure scoring `P(s)`, Laguerre-Voronoi + Lloyd-compactness + 8-neighbor articulation rebalancing, `AUTO` multi-realm/single-realm consolidation detection, telemetry-driven hotspot RF escalation, and headroom-ranked paced RAID-6 healing.
3. **Governing ADRs & Invariants:**
   - `goldleaf-ADR-006`, `034`, `036`, `042`, `043`, `053`, `ADR-115`; `BAL-01..08`; `S-002`, `S-004`, `S-005`, `F-001..F-003`, `Rule D-011`.
4. **Risks & Mitigations:**
   - Multi-axis rebalance oscillation -> hysteresis (`rebalance-hold-sec`, `rebalance-cooldown-sec`), minimum net gain $\Delta J_{\min}$, combat/handoff freeze guards.
   - Mixed-version rolling upgrades -> `0x1D` `0xE1` TLV `v2` forward skipping and optional `0x26` trailing fields (`BAL-08`, `S-004`).
   - Background storage rebalancing contending with gameplay -> opt-in default `false`, strict `storage-rebalance-max-mbps <= 0.5 * replica-write-max-mbps`, and priority yield when live `0x1A` or RAID-6 heal queues are active.

---

## Invariants & Requirements

| Req ID | Invariant (`shall` / `shall not`) | Locked Default / Bound | Verification Test(s) |
|---|---|---|---|
| `REQ-GL-SHARD-012` | Compute capability weights (`S_compute`) and storage capability weights (`S_storage`) shall remain decoupled; compute hibernation/wake shall produce `0 B` of RAID-1 or EC remapping (`BAL-01`). | `storageWeightMilli in [250, 16000]`; `0 B` remap | `DaemonStoragePlacementTest`, `MultiAxisShardPlacementTest` |
| `REQ-GL-SHARD-013` | Per-section telemetry aggregation shall execute off-tick, publish an immutable epoch-stamped snapshot via `AtomicReference`, and allocate zero LRU caches (`BAL-02`, `S-005`, `Rule D-011`). | `section-telemetry-interval-ms = 2000` `[500, 30000]` | `SectionTelemetryAggregatorTest` |
| `REQ-GL-SHARD-014` | Multi-axis shard pressure `P(s)` shall use a convex $L_2 + L_\infty$ blend across CPU, players, heap, chunk activity, and NVMe axes so any single saturated axis dominates routing and rebalancing (`BAL-03`). | `multi-axis-pressure-delta = 0.15` `[0.05, 0.50]` | `MultiAxisShardPlacementTest`, `QuicksilverMultiAxisRoutingTest` |
| `REQ-GL-SHARD-015` | Compact spatial placement and dynamic boundary rebalancing shall remain coordinate-agnostic, improve global compactness (perimeter, aspect ratio, Lloyd centroid), and reject any migration that disconnects the donor's 8-connected $3 \times 3$ local neighborhood (`BAL-04`). | `0` hardcoded coordinates; `8`-neighbor articulation guard | `CompactTerritoryPartitionTest` |
| `REQ-GL-SHARD-016` | `low-load-mode: AUTO` shall pack quiet realms when multiple `serverGroup` pools or elastic hibernation are active, and proactively distribute across all active hosts in a dedicated single-realm cluster (`BAL-05`). | `low-load-mode = AUTO` | `QuicksilverMultiAxisRoutingTest` |
| `REQ-GL-SHARD-017` | Hot RAID-1 replication factor shall escalate up to `hotspot-max-rf` for regions whose measured heat $H(r)$ sustains `>= hotspot-heat-threshold` without coordinate whitelists (`BAL-06`). | `hotspot-max-rf = 3`, `hotspot-hold-sec = 60`, `hotspot-release-ratio = 0.65` | `HotspotRedundancyPolicyTest` |
| `REQ-GL-SHARD-018` | RAID-5/6 healing shall rank replacement `STORAGE_ONLINE` peers by NVMe headroom and fragment balance across distinct failure domains, enforce bandwidth token buckets in both `LanStorageReplicationService` and `ErasureCodedPeerBlobStore`, and keep background skew rebalancing opt-in and rate-capped (`BAL-07`). | `storage-rebalance-enabled = false`, `skew >= 0.15`, `rebalance <= 0.5 * replica-write-max-mbps` | `LanStorageBalancedHealTest`, `ErasureCodedPeerBlobStoreTest` |
| `REQ-GL-SHARD-019` | `0x1D` TLV `v2` and `0x26` trailing capacity extensions shall preserve mixed-version wire compatibility and fail closed on truncated or out-of-bounds payloads (`BAL-08`, `S-004`). | `0xE1` `extVersion = 2` (`extLen = 22`) | `GoldLeafAdr059WireCompatTest`, `QuicksilverLshdCodecTest` |

---

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| Pure `4x4` super-region E-HRW (`goldleaf-ADR-036` A.3.2 alone) | Hash-random super-region assignment fragments territories into non-square quilts and increases cross-shard seam perimeter. |
| Linear weighted sum across balance axes | Allows a host at `95%` heap and `5%` CPU to score identically to a balanced host at `50%` on both axes, risking OOM/Full-GC stalls (`goldleaf-ADR-053`). |
| Live RAID-6 erasure coding for hot playable regions | Parity reconstruction latency on every cross-node read or failover stalls region tick threads (`S-005`, `goldleaf-ADR-036` section 3.7). |
| Hardcoded `(0, 0)` spawn protection and spawn RF pinning | Breaks on worlds with multiple player-built hubs, off-origin spawns, or nomadic mega-bases; measured telemetry handles all hotspots uniformly. |
| Global graph min-cut solver (METIS-style central coordinator) | Introduces a single-point-of-failure coordinator and whole-graph churn; Laguerre-Voronoi plus local boundary Lloyd relaxation converges deterministically without consensus. |

---

## Consequences

- **Positive:**
  - Dedicated clusters (for example, 4 equal machines on a single SMP) converge toward balanced 4-way player, tick-CPU, heap, and disk distribution inside squarer contiguous territories.
  - Multi-realm clusters (`skyblock`, `factions`, `smp`) and elastic clusters (`goldleaf-ADR-042`) automatically consolidate quiet realms in `AUTO` mode so spare machines remain free for busy realms or hibernation.
  - High-activity areas automatically receive extra warm RAID-1 redundancy and boundary-cut avoidance purely from measured `ChunkTickTelemetry` and `ChunkActivityCounters` telemetry, with zero coordinate configuration.
  - Storage-daemon RAID-6 healing balances fragments across heterogeneous drives and stays bounded within `2.5 Gbps` LAN budgets alongside `1 Gbps` WAN player traffic.
- **Negative / Trade-offs:**
  - Evaluating 5 axes and global compactness per boundary section adds modest off-tick CPU work during periodic `2 s` rebalance checks (`O(|boundarySections| * |activePeers|)`).
  - Escalating measured hotspot regions to `RF = 3` increases warm local NVMe and `0x1A` delta fan-out for those specific regions while active (bounded by `hotspot-max-rf` and cooled down automatically).
  - On 4 hosts, true RAID-6 `(2, 2)` retains `2.0x` cold storage overhead; achieving `1.5x` RAID-6 `(4, 2)` overhead still requires `>= 6` storage hosts.

---

## Verification & Acceptance Plan (For Future Implementation)

1. **Gate 1 Unit & Property Tests:** Deterministic convergence tests verifying `4`-host equal split (`25%` +/- `3%` per axis), heterogeneous `[2x, 1x, 1x, 0.5x]` proportional split, bounding-box aspect ratio improvement vs. `4x4` E-HRW, `0` articulation splits across randomized boundary shapes, `AUTO` multi-realm vs. single-realm detection, hotspot RF hysteresis, `0x1D` TLV `v2` / `0x26` backward wire decoding, and `ErasureCodedPeerBlobStore` heal pacing.
2. **Discrete-Event Multi-Axis Simulation:** Replay 4-host and 8-host diurnal + hotspot + node-failure workloads confirming zero rebalance oscillation, bounded cross-seam handoff rate, and even storage utilization after RAID-6 healing.
3. **Live Bandwidth & Soak Measurement (`Rule D-012`):** Measure actual WAN egress per player (`vd = 10..12`, `libdeflate`) and `2.5 GbE` LAN saturation under simultaneous gameplay + `800 Mbps` RAID-6 rebuild on a 4-node devstack cluster to convert Section 3 analytical bounds into empirically verified SLOs before promoting this ADR from `Proposed` to `Accepted`.

---

## References

- F. Aurenhammer, *"Power Diagrams: Properties, Algorithms and Applications,"* *SIAM Journal on Computing*, 16(1):78-96, Feb. 1987 ([DOI: 10.1137/0216006](https://doi.org/10.1137/0216006)).
- S. P. Lloyd, *"Least Squares Quantization in PCM,"* *IEEE Transactions on Information Theory*, 28(2):129-137, Mar. 1982 ([DOI: 10.1109/TIT.1982.1056489](https://doi.org/10.1109/TIT.1982.1056489)).
- M. Holland & G. A. Gibson, *"Parity Declustering for Continuous Operation in Redundant Disk Arrays,"* *ASPLOS V*, pp. 23-35, 1992 ([CMU PDL PDF](https://www.pdl.cmu.edu/PDL-FTP/Declustering/ASPLOS.pdf)).
- I. S. Reed & G. Solomon, *"Polynomial Codes Over Certain Finite Fields,"* *Journal of SIAM*, 8(2):300-304, 1960 ([DOI: 10.1137/0108018](https://doi.org/10.1137/0108018)).
- D. G. Thaler & C. V. Ravishankar, *"Using Name-Based Mappings to Increase Hit Rates,"* *IEEE/ACM Transactions on Networking*, 6(1):1-14, Feb. 1998 ([DOI: 10.1109/90.663936](https://doi.org/10.1109/90.663936)).
- Internal Architecture & Source References:
  - [`goldleaf-ADR-006`](goldleaf-ADR-006-native-chunk-telemetry-and-execution-mask-spi.md), [`goldleaf-ADR-034`](goldleaf-ADR-034-disaggregated-sharded-storage-and-player-state-handoff.md), [`goldleaf-ADR-036`](goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md), [`goldleaf-ADR-042`](goldleaf-ADR-042-elastic-sharding-hibernation-and-demand-redistribution.md), [`goldleaf-ADR-043`](goldleaf-ADR-043-always-on-host-storage-daemon-and-wal-raid-plane.md), [`goldleaf-ADR-053`](goldleaf-ADR-053-static-memory-envelope-zero-full-gc-and-bounded-shard-capacity.md)
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/ShardPlacementPolicy.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/GoldLeafShardEngine.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/ErasureCodedPeerBlobStore.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/telemetry/ChunkTickTelemetry.java`
  - `GoldLeaf/folia-server/src/main/java/io/papermc/paper/spi/ChunkActivityCounters.java`
  - `GoldLeaf/storage-daemon/src/main/java/dev/leafcraft/goldleaf/storagedaemon/DaemonStoragePlacement.java`
  - `GoldLeaf/storage-daemon/src/main/java/dev/leafcraft/goldleaf/storagedaemon/LanStorageReplicationService.java`
  - `Quicksilver/proxy/src/main/java/dev/leafcraft/quicksilver/QuicksilverShardRouter.java`
  - `Quicksilver/proxy/src/main/java/dev/leafcraft/quicksilver/QuicksilverLshdCodec.java`
