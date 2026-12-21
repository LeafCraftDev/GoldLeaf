# goldleaf-ADR-058: Consolidated Tier 0 Storage Substrate and Tier 5 Combinatorial Cross-Plane Fault Recovery

- **Status:** Accepted
- **Date:** 2026-12-18
- **Governing Context:** `GoldLeaf` (`:GoldLeaf:folia-server`, `:GoldLeaf:storage-daemon`, `:GoldLeaf:sharding-common`), `api/anvil-api` (`SUBSTRATE-ICD-1.0`, `anvil-api-ADR-009`, Java 17), `goldleaf-ADR-005`, `goldleaf-ADR-043`, `goldleaf-ADR-054`, `goldleaf-ADR-055`, `goldleaf-ADR-056`, `goldleaf-ADR-057`, `ADR-115`, `ADR-126`, `S-002`, `S-004`, `S-005`, `F-001..F-003`.

---

## Context

GoldLeaf's storage stack spans five binary planes: live `.lca` world regions (`LCA-ICD-3.0`), the host sequential replication WAL (`GWAL`, `goldleaf-ADR-043`), 4D Merkle-octant PITR snapshots (`.lcp`, `goldleaf-ADR-054`), causal attributed action logs and rebuildable sidecars (`.lcau` / `.lcax`, `goldleaf-ADR-055`), and server-produced triggered kinematic clip data (`.lctk`, `goldleaf-ADR-057`, with replay playback remaining strictly in external plugins).

Running these planes side by side surfaced three consolidation and reliability opportunities:

1. **Duplicate Substrate Primitives and Magic Collision:** Without a shared Tier 0 registry, `LcauArchiveFormat` (`meta.lcam`) and `goldleaf-ADR-057` (`ActorManifest`) collided on `"LCAM"`, world and actor registries fragmented across planes, and identical custom NBT/text/skin blobs could be stored separately across `.lcp`, `.lcau`, and `.lctk`.
2. **Unexploited Cross-Plane Algebraic Redundancy:** Today, a multi-bit media fault inside a live `.lca` chunk section payload exceeds `LcaRegionReader#healRegionBitRot` Tier 2 recovery and raises `CorruptRegionEntryException`, even when `GoldLeafPitrService` holds an intact prior `.lcp` anchor $S(T_k)$ and `GoldLeafAuditService` holds the exact strict block-mutation sequence (`Disk U RAM`) from $T_k$ to $T_{\text{now}}$.
3. **Co-Compression and Unified Ingest Roadmap:** Keeping physical files decoupled by retention lifecycle preserves `.lca` `Disk = Memory` residency and `O(1)` `.lcau` unlink purge, while shared registries, cross-plane pointers, and a single sequential `GWAL` write barrier allow enabled optional planes to reduce combined disk I/O and footprint below the sum of independent planes.

### Positive Scope Boundaries

This ADR specifies:
- Adoption of `SUBSTRATE-ICD-1.0` and `anvil-api-ADR-009` ([external monorepo provenance](../DEFINITIONS.md#external-monorepo-provenance)) across GoldLeaf (`"LCAC"` for `LCTK` `ActorManifest`, `"LCAM"` exclusive to `LcauMetaPool`, shared `LeafWorldRegistry`, `LeafActorRegistry`, `LeafBlobPool`, unified `(72, 64)` `SEC-DED`, and `LeafVoxelGeometry`).
- Opt-in off-tick live read-through Tier 5 recovery (`GoldLeafCrossPlaneRecoveryService`, `history.recovery.*` config in `GoldLeafConfig`) merging `GoldLeafPitrService` anchors with atomic `GoldLeafAuditService` `Disk U RAM` events when an off-tick `.lca` section read encounters multi-bit payload corruption (`S-004`, `S-005`).
- Unified typed `GWAL` multiplexed ingest in `:GoldLeaf:storage-daemon` (`0x01..0x04` over `SingleSegmentChunkWal`, `DaemonPitrArchiver`, `DaemonAuditArchiver`, `DaemonClipGopStagingSink`, `DaemonHistoryRpcServer`, and `StorageDaemonHistoryIpcClient`), copy-on-first-edit `.lcp` anchoring against live `.lca`, and Hot-tier strict-`.lcau` elision (`50 ms` single-tick PITR).

Embedding historical `.lcp`, `.lcau`, or `.lctk` payloads inside live `r.<rx>.<rz>.lca` files and folding `.lcax` sidecar indexes into immutable `.lcau` data slabs remain prohibited (`AUDIT-03`, `PITR-02`). While GoldLeaf owns server-native `.lctk` clip data production to avoid Bukkit event chaining, in-game replay playback, virtual theaters, and playback UI remain plugin responsibilities outside GoldLeaf server core (`goldleaf-ADR-057` `LCTK-07`).

---

## Decision

GoldLeaf adopts the **Tier 0 Shared LeafCraft Storage Substrate (`SUBSTRATE-ICD-1.0`)** and **Tier 5 Combinatorial Cross-Plane Fault Recovery** governed by invariants **`SUB-01` through `SUB-06`**.

### 1. Normative Invariants (`SUB-01..06`)

1. **`SUB-01` (Global Magic Uniqueness and Endianness Contract):**
   - Every storage plane in `:anvil-api`, `:GoldLeaf:folia-server`, and `:GoldLeaf:storage-daemon` shall register its container magic in `LeafSubstrateFormat` (`SUBSTRATE-ICD-1.0` section 2.1). `"LCAM"` (`0x4C43414D`) is exclusive to `LcauMetaPool`; `LCTK` `ActorManifest` uses `"LCAC"` (`0x4C434143`).
   - `.lca` (`LCA-ICD-3.0`) retains Big-Endian framing; `.lcp`, `.lcau`, `.lcax`, `.lcaz`, `.lcam`, `.lctk`, `GWAL`, `LCWR`, `LCAR`, and `LCBP` use Little-Endian framing.
2. **`SUB-02` (Lifecycle-Separated Physical Files Over Shared Tier 0 Substrate):**
   - Live `.lca`, tiered `.lcp`, age-unlinked `.lcau`/`.lcax`, and trigger-captured `.lctk` clip data archives shall remain separate physical files under their respective retention lifecycles while sharing `LeafSubstrateFormat`, `LeafVoxelGeometry`, `LeafWorldRegistry` (`world-registry.meta`), `LeafActorRegistry` (`actor-registry.meta`), and 128-bit `LeafBlobPool` (`blobs/pool-%04d.lcbp`).
   - Live `.lca` sections shall remain single-palette and section-framed (`ICD.md` section 7); cross-plane `4x4x4` octant translation uses `LeafVoxelGeometry` bijections without adding per-octant framing to `.lca`.
3. **`SUB-03` (Opt-In Off-Tick Live Read-Through Tier 5 Recovery, `S-005`):**
   - Live Tier 5 recovery in `:GoldLeaf:folia-server` shall default to disabled (`history.recovery.live-cross-plane-heal: false`).
   - When enabled, `GoldLeafCrossPlaneRecoveryService` shall execute on off-tick I/O workers only, rejecting any invocation from a Folia region or global tick thread (`IllegalStateException`, `S-005`), enforcing a re-entrancy guard per `(worldId, chunkX, chunkZ, sectionY)`, and bounding recovery attempts via `history.recovery.max-live-replays-per-minute` (default `60`).
4. **`SUB-04` (Provenance-Gated Fail-Closed Persistence, `S-004`):**
   - Every Tier 5 reconstruction shall produce an explicit `RecoveryProvenance` classification and structured diagnostic log entry (`S-004`).
   - Automated atomic persistence of a repaired `.lca` section back to disk is permitted **only** when `RecoveryProvenance` is `EXACT_HASH_VERIFIED` or `EXACT_REPLAY` (unbroken strict audit chain with `curState == event.oldState()` on every replayed voxel mutation, merged over `GoldLeafAuditService` `Disk U RAM` state).
   - `BOUNDED_STALE_ANCHOR` results shall never overwrite authoritative `.lca` files on disk and may only be returned to a read-only caller when `history.recovery.allow-bounded-stale-fallback: true` (default `false`). `UNRECOVERABLE` faults fail closed immediately.
5. **`SUB-05` (Unified Typed `GWAL` Ingest in `:GoldLeaf:storage-daemon`):**
   - In clustered `goldleaf-ADR-043` deployments, `SingleSegmentChunkWal` multiplexes optional planes over the single sequential Little-Endian `GWAL` (`52 B` header, `1 MiB` coalesced `fdatasync`, `1.07x` OS WAF) via a 1-byte `recordKind` tag (`LeafSubstrateFormat.GWAL_KIND_*`):
     - `0x01`: `LCA_DELTA` (live chunk delta replication; sole record kind indexed into `RegionWalCompactor` deduplication and LAN chunk replication)
     - `0x02`: `LCP_EPOCH` (PITR chunk/playerdata snapshot record ingested by `DaemonPitrArchiver` before `STORAGE-05` deduplication/reclamation)
     - `0x03`: `LCAU_BATCH` (causal audit batch ingested by `DaemonAuditArchiver`)
     - `0x04`: `LCTK_GOP` (triggered kinematic clip GOP data fragment durably staged with `CRC-32C` and `leaseEpoch` fencing by `DaemonClipGopStagingSink`)
   - All four record kinds share one sequential write barrier, cursor-safe segment reclamation (`GoldLeafStorageDaemonMain#computeMinConsumerCursor`), and single-writer `.goldleaf-storage.lock` fence (`STORAGE-03`, `STORAGE-04`).
6. **`SUB-06` (Cross-Plane Co-Compression and `50 ms` Single-Tick PITR):**
   - **Copy-on-First-Edit `.lcp` Anchoring:** Unmodified chunks remain referenced against live `.lca` via `LcpArchiveEngine.BaseChunkVoxelProvider` (`0 B` baseline duplication); `LcpArchiveEngine.EpochBuilder#putCopyOnFirstEditBaselineIfUnenrolled` enrolls pre-mutation baselines only on first mutation after PITR enrollment.
   - **Hot-Tier Strict-`.lcau` Elision (`50 ms` Single-Tick PITR):** When `.lcau` runs in `strict` mode and `history.snapshots.hot-elision-with-strict-audit = true`, sparse Hot-tier `.lcp` epochs (`<= hot-elision-max-voxels-per-section`, default `16` mutated voxels per section via `CrossPlaneRecoveryEngine#shouldElideHotChunk`) elide intermediate `5 min` Merkle slabs by recording a negative `SEC-DED`-protected `deltaBlockId = -(elidedAuditEndTick + 1L)` sentinel in `LcpEpochMap`. Unassisted `LcpArchiveEngine#checkoutChunkVoxels` fails closed (`S-004`), `LcpCompactor` excludes elided Hot epochs from `WARM`/`COLD` promotion, and `CrossPlaneRecoveryEngine#checkoutChunkAtTick` reconstructs any exact `50 ms` tick $t \in [T_k, T_{k+1}]$ via $S(T_k) \oplus \operatorname{Forward}(\text{LCAU}(T_k \dots t])$ with strict `curState == event.oldState()` verification.

---

### 2. Configuration Surface (`config/goldleaf.yml`)

```yaml
history:
  snapshots:
    copy-on-first-edit: true                  # Default-on SUB-06 0 B baseline anchoring against live .lca
    hot-elision-with-strict-audit: true       # Default-on SUB-06 Hot-tier Merkle-slab elision under strict .lcau (hourly Warm boundary materialized)
    hot-elision-max-voxels-per-section: 16    # Bounded [1, 256] mutated voxels/section elision ceiling
  recovery:
    live-cross-plane-heal: false           # Opt-in off-tick Tier 5 read-through recovery on .lca section rot
    allow-bounded-stale-fallback: false    # Fail closed; never writes BOUNDED_STALE_ANCHOR back to disk
    max-live-replays-per-minute: 60        # Bounded [1, 6000] off-tick rate cap per server
```

Fail-closed validation bounds (`S-004`): `max-live-replays-per-minute` in `[1, 6000]`; `hot-elision-max-voxels-per-section` in `[1, 256]`.

---

### 3. Live Off-Tick Read-Through Recovery Flow (`:GoldLeaf:folia-server`)

1. An off-tick chunk read in `GoldLeafChunkDataReadService` (or `LcaRegionStorageProvider` read fault path) encounters a multi-bit `.lca` chunk/section payload fault (`CorruptRegionEntryException`) that exceeds Tier 1-2 `LcaRegionReader#healRegionBitRot`.
2. If `history.recovery.live-cross-plane-heal` is `false`, the fault propagates fail-closed unchanged.
3. If enabled, `GoldLeafCrossPlaneRecoveryService` verifies the calling thread is not a Folia region/main tick thread (`S-005`), acquires the per-section re-entrancy guard and per-minute rate-limit token, snapshots any uncommitted in-RAM `StagedRegionSoa` events for `(worldId, chunkX, chunkZ)` from `GoldLeafAuditService` atomically alongside on-disk `.lcau` segments (`Disk U RAM`), and invokes `CrossPlaneRecoveryEngine#recoverCorruptLcaSection`.
4. On `EXACT_REPLAY` or `EXACT_HASH_VERIFIED`, the service returns the reconstructed `int[4096]` section voxels (and invokes the caller's atomic `.lca` persistence callback when provided), recording a `WARNING` diagnostic with exact `(worldId, chunkX, chunkZ, sectionY, anchorEpochId, replayedEvents, provenance)`.
5. On `BOUNDED_STALE_ANCHOR`, the service logs a `WARNING` (`S-004`), skips disk persistence unconditionally, and returns the anchor voxels only if `allow-bounded-stale-fallback` is `true`. On `UNRECOVERABLE`, it logs a `WARNING` and fails closed.

---

## Consequences

- **Positive:**
  - Resolves cross-plane magic collisions (`"LCAM"` vs `"LCAC"`) and unifies `SEC-DED`, `CRC-32C`, coordinate bijections, registries, and 128-bit blob pooling across `.lca`, `.lcp`, `.lcau`/`.lcax`, `.lctk`, and `GWAL`.
  - Elevates multi-bit `.lca` section corruption, `.lcp` octant corruption, `.lcau` chunk-epoch corruption, and `LeafBlobPool` corruption from permanent local quarantine to algebraically verified cross-plane reconstruction.
  - Preserves zero tick-thread I/O (`S-005`) and fail-closed provenance gating (`S-004`).
- **Trade-offs:**
  - Live read-through recovery consumes off-tick CPU and disk I/O during corruption events (bounded by `max-live-replays-per-minute` and disabled by default).
  - Hot-tier `.lcp` elision (`SUB-06`) requires strict `.lcau` retention across the Hot window; elided Hot epochs fail closed on unassisted `.lcp` checkouts and are never promoted into self-contained `WARM`/`COLD` tiers.

---

## Verification

- `LeafSubstrateFormatTest` (`:anvil-api`): `72/72` `SEC-DED` parity with `LcaSectionCodec` and `LcpArchiveFormat`, `4,096/4,096` `LeafVoxelGeometry` `YZX`/`H_3`/Morton bijection proof, global magic uniqueness assertion, `LeafWorldRegistry` and `LeafActorRegistry` A/B failover and legacy import, and `LeafBlobPool` `0`-read 128-bit write deduplication.
- `CrossPlaneRecoveryProofTest`, `CrossPlaneCoCompressionProofTest`, and `LcaHistoryCliTest` (`:anvil-api`): `L_inf = 0` combinatorial fault-injection proofs across corrupt `.lca` sections (`EXACT_REPLAY`), corrupt `.lcp` `4x4x4` octants (`EXACT_HASH_VERIFIED` forward and inverse), corrupt `.lcau` chunk-epochs (`SYNTHETIC_NET_DIFF`), corrupt `LeafBlobPool` slabs (`EXACT_HASH_VERIFIED`), copy-on-first-edit `0 B` untouched chunk fallback, Hot-tier `0 B` slab elision with `50 ms` single-tick replay and `LcpCompactor` Warm/Cold promotion exclusion, and non-mutating `LcaHistoryCli heal --cross-plane`.
- `DaemonMultiplexedGwalTest` (`:GoldLeaf:storage-daemon`): `0x01..0x04` typed `GWAL` multiplexing over one sequential coalesced barrier, `RegionWalCompactor` isolation to `0x01 LCA_DELTA`, pre-compaction `0x02 LCP_EPOCH` / `0x03 LCAU_BATCH` / `0x04 LCTK_GOP` ingest, `leaseEpoch` fencing, and cursor-safe reclamation.
- `GoldLeafCrossPlaneRecoveryTest` and `GoldLeafCoCompressionServiceTest` (`:GoldLeaf:folia-server`): Off-tick live `.lca` section recovery and `50 ms` single-tick PITR merging `Disk U RAM` staged events, atomic persistence restricted to exact provenance, fail-closed rejection on `BOUNDED_STALE_ANCHOR` when `allow-bounded-stale-fallback = false`, rate limiting, and tick-thread guard enforcement (`S-005`).
