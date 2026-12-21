# goldleaf-ADR-055: Zero-Zstd Causal Action DAG Attributed Audit (`LCAU-1.0`), Split-Plane Rebuildable Sidecar Indexes, and Conflict-Aware Selective Undo

- **Status:** Accepted (Implemented)
- **Date:** 2026-12-18
- **Governing Context:** `GoldLeaf` (`:GoldLeaf:folia-api`, `:GoldLeaf:folia-server`, `:GoldLeaf:storage-daemon`, `:GoldLeaf:sharding-common`), `api/anvil-api` (`LCA-ICD-3.0`, `SUBSTRATE-ICD-1.0`, `anvil-api-ADR-009`, Java 17), `goldleaf-ADR-005`, `goldleaf-ADR-006`, `goldleaf-ADR-011`, `goldleaf-ADR-034`, `goldleaf-ADR-036`, `goldleaf-ADR-042`, `goldleaf-ADR-043`, `goldleaf-ADR-044`, `goldleaf-ADR-050`, `goldleaf-ADR-053`, `goldleaf-ADR-054`, `goldleaf-ADR-056`, `goldleaf-ADR-057`, `goldleaf-ADR-058`, `leaf-video-ADR-003`, `corpus-atlas-ADR-009`, `corpus-atlas-ADR-010`, `GL-PATCH-001`, `REQ-GL-ARCH-002`, `S-001`, `S-002`, `S-003`, `S-004`, `S-005`, `S-007`, `F-001..F-003`.

---

## Context

### 1. Structural Bottlenecks of External SQL and Columnar Audit Plugins

While [`goldleaf-ADR-054`](goldleaf-ADR-054-lossless-4d-spatiotemporal-pitr-and-surgical-restore.md) solves lossless 4D point-in-time state recovery (`.lcp`, layers `0..3`), multiplayer survival servers also require **actor-attributed forensic action history**: answering *"who broke this chest or placed this lava?"* (`/goldleaf history inspect`) and undoing a single actor's grief (`u:<actor>`) without reverting overlapping innocent edits in the same chunks.

Existing Minecraft audit plugins pay four compounding structural penalties because they run as external Bukkit/Fabric event listeners backed by general-purpose SQL or OLAP databases:

1. **Row, B-Tree, and Uncompressed Hot-Window Disk Amplification:**
   - Legacy row-store plugins (CoreProtect SQLite/MySQL, Fabric Ledger SQLite) record every block, container, and physics tick as an individual row across multiple secondary B-tree indexes (`3..7` indexes per table) with Java `ObjectOutputStream` or inline SNBT blobs. Even a freshly bulk-loaded CoreProtect-schema SQLite 3.51 database (`5` tables, `12` indexes) measured **`84.83 B/event`** (`40.45 MiB` for `499,992` events in `scripts/bench_pitr_audit_sqlite.py`), and fragmented long-lived MySQL/SQLite tables routinely reach `200..273 B/event`.
   - Newer columnar backends (CoreProtect v25 DuckDB/ClickHouse, HyperProtect PostgreSQL 17 + TimescaleDB Hypercore, Prism v4.5 ClickHouse) compress cold rows down to `~3..6 B/event` via `Delta/T64 + ZSTD(3)/LZ4`, yet still store each mutated block as an independent flat row (failing to lift explosions, box fills, strokes, piston cycles, or hopper bursts into typed causal operations), retain multi-day uncompressed hot B-tree windows (HyperProtect's 2-day hot window is larger than its entire 333-day cold store), and require either an embedded `512 MiB+` JNI C++ DuckDB buffer manager (`10 GiB` `.tmp` spill) or an external `2..64 GiB` database server.
2. **Tick-Thread GC Churn and Forced Paper Event Hooks:**
   - External plugins cannot observe hopper transfers when Paper's `hopper.disable-move-event: true` optimization is active; forcing `InventoryMoveItemEvent` allocates event and `ItemStack` snapshots on every hopper tick. Similarly, `BlockBreak`/`Place`/`FromTo`/`Explode`/`Piston` listeners allocate `BlockState`, `BlockData`, and `Location` objects on region tick threads, directly conflicting with [`goldleaf-ADR-053`](goldleaf-ADR-053-static-memory-envelope-zero-full-gc-and-bounded-shard-capacity.md)'s zero-Full-GC stillness SLO.
3. **Zstd Solid-Block Corruption Blast Radius:**
   - Columnar `Zstd(3)` blocks couple `10,000..122,880` events inside one FSE/LZ77 stream. In fault-injection testing (`GoldLeafPitrAuditBenchmarkTest`), a single 1-bit flip inside a `Zstd(3)` block destroyed **`22.46%..37.29%`** of the entire epoch's events (`56,136..115,730` events lost), whereas chunk-granular zero-Zstd `CRC-32C` + `SEC-DED` slabs lost **`0.07%..0.10%`** (`165..525` events, **`221x..564x`** smaller blast radius).
4. **Slow Event-Replay Rollbacks and Mutable Index Coupling:**
   - Replaying tens of thousands of Bukkit `Block#setBlockData` calls sequentially triggers redundant physics, lighting, and chunk-dirtying storms, and embedding mutable query indexes inside authoritative data files forces full archive rewrites whenever index policies change or corrupt.

### 2. Empirical Prototype Verification (`5` Independent Same-Data Proofs)

Two test prototypes in `:anvil-api` (`api/anvil-api/src/test/java/io/github/dailystruggle/anvil/GoldLeafPitrAuditBenchmarkTest.java`, `GoldLeafCausalAstStorageBenchmarkTest.java`) and an independent cross-language Python/SQLite verifier (`scripts/bench_pitr_audit_sqlite.py`) validated the zero-Zstd Causal Action DAG and split-plane sidecar architecture against real `26_3_R1/r.0.0.mca`-seeded worlds across three workloads: `REALISTIC_SMP` (`77.2%` block / `20.3%` container / `2.5%` sign+chat+cmd), `ADVERSARIAL_HIGH_ENTROPY` (`0` box/explosion/farm bursts, `11,973` unique meta payloads), and `GRIEF_AND_FARM_STORM`.

Every measurement below passed all five equivalence and safety proofs:
- **Proof 1 (Exact Canonical Stream `SHA-256`):** 100% bit-exact event/field/meta round-trip across every engine (`SHA-256` match on all profiles).
- **Proof 2 (Query Result Parity):** 100% identical result sets across `260` Java point/radius/actor/container queries and `86` cross-language SQLite queries.
- **Proof 3 (`31M`-Voxel `L_inf = 0` & Conflict-Aware Undo):** Exact voxel checkout, container-net parity, and verified conflict-aware `undoCause(rootCauseId)` preserving overlapping innocent edits.
- **Proof 4 (Cross-Language SQLite 3.51 Verification):** Independent Python decoder and 5-table CoreProtect-schema SQLite verifier matching Java `SHA-256` digests verbatim.
- **Proof 5 (`SEC-DED` & Corruption Blast-Radius Isolation):** `100/100` 1-bit pointer heals, `221x..564x` smaller 1-bit and `22x..99x` smaller `4 KiB` sector blast radius vs `Zstd(3)`, plus `76` injected sidecar corruption faults surviving with `0` lost events via automatic fallback and byte-identical rebuild.

#### Measured Storage & Throughput (`249,984` events/profile, `24` epochs, `64` real chunks)

| Workload Profile | CoreProtect SQLite 3.51 (500k ref) | Per-Col `LZ4` (HyperProtect model) | Per-Col `Zstd(3)` (CoreProtect v25 model) | `LCAU-V2` (0-Zstd bare) | **`CausalDAG-Solo` (0-Zstd)** | **`CausalDAG-StateLinked` (0-Zstd + ADR-054)** | Combined `MerkleOctant + CausalDAG-Linked` vs `FlatLCP + Zstd3` |
|---|---:|---:|---:|---:|---:|---:|---:|
| **`REALISTIC_SMP`** | `84.83 B/ev` | `8.20 B/ev` | `5.33 B/ev` | `3.80 B/ev` | **`2.96 B/ev`** (`0.84M` enc / `6.26M` dec ev/s) | **`2.93 B/ev`** (`90.3%` lifted, `62.2%` old / `92.7%` new elided) | **`1.41 MiB`** vs `2.19 MiB` (**`1.55x`** smaller) |
| **`ADVERSARIAL_HIGH_ENTROPY`** | `N/A` | `16.58 B/ev` | `11.59 B/ev` | `10.97 B/ev` | **`10.91 B/ev`** (`0.49M` enc / `4.34M` dec ev/s) | **`10.23 B/ev`** (`0%` burst, `99.7%` old / `99.7%` new elided) | **`6.59 MiB`** vs `7.04 MiB` (**`1.07x`** smaller) |
| **`GRIEF_AND_FARM_STORM`** | `N/A` | `7.35 B/ev` | `4.45 B/ev` | `2.72 B/ev` | **`1.96 B/ev`** (`1.24M` enc / `14.62M` dec ev/s) | **`1.90 B/ev`** (`96.0%` lifted, `86.3%` old / `95.3%` new elided) | **`1.02 MiB`** vs `2.08 MiB` (**`2.05x`** smaller) |

#### Measured Split-Plane Sidecar Query Latency (`REALISTIC_SMP`, `24` epochs, `0` bytes injected into data slabs)

| Plane Configuration | Data `B/ev` | External Index `B/ev` | Point Hit p50 | Point Miss p50 | Sidecar Corruption Loss |
|---|---:|---:|---:|---:|---|
| `V2 Bare` (0-injection) | `3.84` | `0.00` | `586.6 us` | `164.7 us` | N/A (no sidecar) |
| `V3 Inline` (`BLOOM_4B` coupled in slab) | `4.26` | *(inline)* | `213.7 us` | `7.7 us` | `1` chunk quarantined |
| **`V2 + Sidecar (Full BLOOM_4B)`** | **`3.84`** | **`0.54`** | **`212.3 us`** | **`9.9 us`** | **`0` events** (fallback + `35.9 ms` / `6.97M ev/s` byte-identical rebuild) |
| **`V2 + Sidecar (Hot 6/24 BLOOM)`** | **`3.84`** | **`0.13`** | `473.3 us` | `122.9 us` | **`0` events** (fallback + rebuild) |
| **`V2 + Sidecar (Full EXACT_HASH)`** | **`3.84`** | `4.27` | **`143.6 us`** | **`11.0 us`** | **`0` events** (fallback + rebuild) |
| **`V2 + Merkle-Guided (net state)`** | **`3.84`** | **`0.00`** | **`42.7 us`** | **`2.0 us`** | **`0 B` idx** (`95.1%` epochs skipped via `ADR-054` `octRef`) |

On the `500k` `REALISTIC_SMP` query suite (`BLOOM_4B`), zero-Zstd `LCAU` beat both `Per-Col Zstd(3)` and warm in-RAM SQLite 3.51 simultaneously: `/co i` **`445.1 us`** p50 vs `625.0 us` SQLite and `7,410.3 us` `Zstd(3)`; `/co l r:50` **`4.04 ms`** vs `71.2 ms` SQLite and `35.43 ms` `Zstd(3)`; `u:actor` **`4.16 ms`** vs `34.88 ms` `Zstd(3)`.

### 3. Positive Scope Boundaries

This ADR specifies GoldLeaf's opt-in **Layer 4 Attributed Action History Plane (`LCAU-1.0`)**: zero-allocation per-region primitive ring capture at internal server mutation seams (preserving `hopper.disable-move-event: true`, covering blocks, containers, hoppers, signs, entity kills, hanging entities, chat, and pre-capture redacted commands with per-category toggles), shared immutable `worldUuid <-> u16` registration with `exclude-worlds` filtering, zero-Zstd Causal Action DAG encoding with optional `goldleaf-ADR-054` state-linked elision, decoupled rebuildable `LCAX-1.0` split-plane sidecar indexes and `SEC-DED` Zone Maps, conflict-aware selective player and causal-root rollback under the unified `/goldleaf history` command surface (via two-pass `GoldLeafBulkBlockEditService`), multi-node sharding and hibernation integration (`goldleaf-ADR-036`, `042`, `043`), the shared Layer 1 `WorldHistoryService` SPI (`:GoldLeaf:folia-api`, free of GoldLeaf branding), an opt-in `S-005`-safe `CoreProtectAPI` compatibility adapter, and unified offline CLI verification/query/export/index-rebuild tooling (`--goldleaf-history`). Authoritative state snapshots (`layers 0..3`, `.lcp`) remain governed by [`goldleaf-ADR-054`](goldleaf-ADR-054-lossless-4d-spatiotemporal-pitr-and-surgical-restore.md). Moderation UX, wand menus, and staff workflows remain out of scope for core ADRs and belong in external plugins built over `WorldHistoryService`.

---

## Decision

GoldLeaf standardizes an opt-in **Zero-Zstd Causal Action DAG Attributed Action History Engine (`LCAU-1.0`)**, a **Split-Plane Rebuildable Sidecar Index (`LCAX-1.0`)**, a **Conflict-Aware Selective Rollback Coordinator** exposed under the unified `/goldleaf history` surface, and the **Layer 1 `WorldHistoryService` Public SPI** in `:GoldLeaf:folia-api` (shared with `goldleaf-ADR-054`) governed by invariants **`AUDIT-01` through `AUDIT-10`**.

### 1. Normative Specifications and Invariants (`AUDIT-01..10`)

1. **`AUDIT-01` (Zero-Zstd Native Causal Action DAG and Exact Event Fidelity):**
   - Both the `LCAU-1.0` data plane and `LCAX-1.0` sidecar index plane shall prohibit Zstd, Zlib/Deflate solid streams, LZ4 solid blocks, and external trained dictionaries.
   - Off-tick epoch encoders shall lift contiguous bursts and reversible physics sequences into typed causal root AST nodes (`CAUSE_BOX_FILL`, `CAUSE_EXPLOSION`, `CAUSE_PISTON_OSC`, `CAUSE_WATER_CYCLE`, `CAUSE_HOPPER_BURST`, `CAUSE_STROKE`) interleaved with atomic residual events via a 1-bit prefix tag (`0 = atomic`, `1 = causal root`), backed by zero-dead-entry local chunk dictionaries and a content-addressed `CRC-32C` meta/NBT pool (`contentHash64` + exact-byte verification).
   - Default `history.actions.capture-mode = "strict"` shall reconstruct every captured event with `100%` exact canonical `SHA-256` fidelity (`L_inf = 0`); opt-in `history.actions.capture-mode = "coalesced"` may fold intra-epoch hopper flow sums and net-zero piston/water oscillations while preserving exact epoch-boundary world and container state (`L_inf = 0`).
2. **`AUDIT-02` (Optional State-Linked Attribution Elision with `goldleaf-ADR-054`):**
   - When `history.snapshots.enabled = true` and `history.actions.link-snapshots = true`, `CausalAstCodec` may operate in **State-Linked mode**, comparing each block event's `oldState`/`newState` against `goldleaf-ADR-054`'s `MerkleOctantPitrArchive` boundary snapshots (`epoch - 1` and `epoch`) and emitting 1-bit elision flags (`elideOld`, `elideNew`) whenever the state matches the boundary snapshot.
   - Whenever multiple events mutate the same `(x, y, z)` within a single epoch or an uncaptured environmental mutation diverges from the boundary snapshot, the encoder shall emit an explicit inline state bridge so full-stream decode remains `100%` exact (`SHA-256` invariant). When `history.snapshots.enabled = false`, `CausalDAG-Solo` shall encode completely self-contained slabs with zero snapshot archive dependency.
3. **`AUDIT-03` (Zero-Injection Immutable Data Plane and Split-Plane Rebuildable Sidecar Index):**
   - Immutable `LCAU` chunk slabs (`history/actions/data/seg-*.lcau`) shall carry `0 B` of embedded Bloom or hash query structures.
   - All spatial/coordinate acceleration filters (`BLOOM_4B`, `BLOOM_6B`, `BLOOM_10B`, `EXACT_HASH`, or `HOT_ONLY` Bloom over recent epochs) shall reside strictly in decoupled, `CRC-32C`-framed external sidecar files (`history/actions/idx/sidecar-*.lcax`) alongside a memory-mapped `SEC-DED`-protected Zone Map (`history/actions/idx/zonemap-*.lczm`).
   - Any sidecar `CRC-32C` mismatch, truncation, or missing sidecar file shall fail over automatically to the immutable `LCAU` data plane with `0` lost events (`S-004`, incrementing `auditSidecarFallbacksTotal` and logging a rate-limited `WARNING`), and `--goldleaf-history rebuild-index` (or `/goldleaf history index rebuild`) shall regenerate byte-identical sidecar files directly from `history/actions/data/` without rewriting data segments.
   - For net block-state history queries when `history.snapshots.enabled = true`, readers shall support `0 B` **Merkle-guided epoch skipping** by checking `ADR-054` `octRef` equality across consecutive epochs before touching `LCAU` slabs.
4. **`AUDIT-04` (Zero-Allocation Per-Region Primitive Ring, Capture Hygiene, Entity/Hanging Seams, and Sharded Primary-Only Capture):**
   - On `:GoldLeaf:folia-server`, action capture shall hook internal server mutation seams (`ServerLevel`, `LevelChunkSection`, `HopperBlockEntity`, `AbstractContainerMenu`, `SignBlockEntity`, `LivingEntity#die`, `HangingEntity` / `ArmorStand` placement/break/slot mutation, and `PlayerChat`/command dispatch) directly rather than registering Bukkit `EventListener`s, keeping Paper's `hopper.disable-move-event: true` active.
   - Explicit per-category capture toggles (`history.actions.capture`: `blocks`, `containers`, `hoppers`, `signs`, `entity-kills`, `hanging-entities`, `chat`, `commands`) shall compile into a single `volatile int activeCaptureMask` checked alongside the `volatile boolean` guard (`~0 ns`, zero allocation when disabled).
   - **Pre-Capture Secret Redaction:** Because `.lcau` segments are immutable and purged only at whole-segment granularity, commands matching `history.actions.redact-commands` (case-insensitive root match stripping leading `/` and optional `plugin:` prefix; pre-populated by default with `login`, `l`, `register`, `reg`, `changepassword`, `changepw`, `passwd`, `2fa`, `totp`, `auth`, `email`, `recovery`) shall be stripped **before** entering `RegionAuditRing` or the meta byte arena (`redact-mode = "mask-args"` default records `<cmdRoot> [REDACTED]`; `"drop"` suppresses the event completely), guaranteeing zero password/token bytes ever enter RAM rings or immutable disk slabs.
   - **Entity Kills & Hanging Entities (`LCAU-1.0` Action Codes `8..10`):** Internal hooks shall record `ENTITY_KILL` (`code = 8`), `HANGING_PLACE` (`code = 9`), and `HANGING_BREAK` (`code = 10`, covering item frames, glow item frames, armor stands, and paintings) inside `actionMask16` (bits `8..10`). For high-value/restorable entity kills (villagers, named pets/tameables, mounts, bosses, or named/equipped entities) and all hanging/armor-stand mutations, capture shall write selective lossless restoration NBT (entity type, UUID, custom name, villager trades/profession, owner UUID, facing, painting variant, item-frame held `ItemStack` + rotation, armor-stand pose/equipment) into the bounded off-tick meta byte arena -> `LcauMetaPool` (`eventFlags.bit3 = ENTITY_OR_HANGING_NBT`), while common unnamed ambient mob kills record compact primitive tuples at `0 B` NBT cost.
   - Each Folia region thread shall append fixed-width `24 B` packed primitive records (`3 x long`) into a pre-allocated, bounded per-region `RegionAuditRing` (`long[]`, power-of-two capacity, default `4,096` slots = `96 KiB`/region) with `0` tick-thread heap allocations, `0` `BlockState`/`ItemStack` clones, and `0` blocking I/O (`S-005`, aligned with `goldleaf-ADR-053` zero-Full-GC stillness SLO). Because each `RegionAuditRing` belongs to one `ServerLevel`, `worldId: u16` (backed by the shared immutable non-recycled `worldUuid <-> u16` registry `history/world-registry.meta`, `goldleaf-ADR-054` `PITR-02`) shall live on the ring/drain header rather than inside each `24 B` slot, freeing 8 bits in `word0` for `eventFlags: u8`. Worlds matching `history.exclude-worlds` shall bypass ring allocation and registry enrollment completely.
   - Write-side attribution from bulk-edit or custom-block plugins (`WorldHistoryService#pushAttributionContext` / `popAttributionContext` and direct `logBlockMutation` / `logContainerDelta`) shall reuse the same zero-allocation per-region context stack (`depth <= 16`) and `RegionAuditRing` path without Bukkit event listeners.
   - Overflow on a full ring shall never block or spin-wait a tick thread: it shall drop excess events deterministically, increment `auditRingDropsTotal`, and emit a rate-limited `WARNING` (`S-004`). When `history.actions.enabled = false`, mutation seams shall execute a single `volatile boolean` guard (`~0 ns`, zero allocation).
   - In multi-node sharded deployments (`goldleaf-ADR-036`, `042`), only the authoritative primary shard holding the active `RegionShardFence` `leaseEpoch` for `(worldId, rx, rz)` shall record mutations into `RegionAuditRing` (recording the acting player's UUID from `0x17` cross-seam / `0x1E` crowd-offload intents with `0` duplicate records on offload or border-halo replicas), and the source shard shall drain `RegionAuditRing` into `S_storage` before committing `0x20` `EPOCH_CUTOVER` or acknowledging `ELASTIC-06` `beforeHibernate()`.
5. **`AUDIT-05` (Chunk-Granular `CRC-32C` and `SEC-DED` Fault Isolation):**
   - Every chunk sub-block inside an epoch slab shall be independently framed with hardware `CRC-32C`, every `RegionEpochHeader` and `ZoneMapEntry` shall record `(originNodeId, leaseEpoch)` alongside `(worldId: u16, rx, rz, epochId)` (matching `ADR-054` `CoordKey` via `world-registry.meta`) for unambiguous multi-shard ordering, and every chunk mini-directory entry (`20 B` containing `chunkIdx`, `sectionYMask32`, `offset`, `length`) and Zone Map descriptor shall be protected by Extended Hamming `(72, 64)` `SEC-DED` parity.
   - A 1-bit flip in any directory/zone pointer shall repair in place via `SEC-DED`; a payload bit flip or `4 KiB` sector loss shall quarantine strictly the intersecting chunk-epoch sub-block(s) while leaving all other chunks, epochs, and meta pool entries 100% readable, surfacing structured coordinates `(worldId, rx, rz, cx, cz, epochId)` (`S-004`).
6. **`AUDIT-06` (Unified `/goldleaf history` Surface, Optional Preview Gate, Conflict-Aware Selective Rollback, and Multi-Shard Routing):**
   - `/goldleaf history inspect|lookup|page|rollback|undo|confirm|cancel|status|purge|index` (shorthand `/goldleaf h`, opt-in top-level aliases via `history.commands.aliases`, fine-grained `goldleaf.history.*` permissions with root `/goldleaf` visible to any child permission) shall share one uniform `key:value` parameter grammar (`u:`, `t:`, `r:`, `box:`, `region:`, `w:`, `a:`, `b:`, `cause:`, `conflicts:`, `containers:`, `players:`, `preview`) with `goldleaf-ADR-054`. Causal-root grief undo uses `/goldleaf history rollback cause:<rootCauseId>` (unifying causal-chain and filter rollbacks), while `/goldleaf history undo <undoId>` reverses a prior `rollback` or `rewind` checkpoint.
   - Diff planning shall run strictly off-tick (`S-005`), require explicit spatial scope (`r:`, `box:`, `region:`, or `r:global` with `goldleaf.history.override`), support optional `preview` -> `confirm <token>` (locking all policies into `<token>` with automatic preview escalation above `history.commands.require-preview-above-blocks`, default `4096`, or on `r:global`, `conflicts:overwrite-with-audit`, `containers:force-with-audit`, or `purge`), and commit an automatic pre-operation undo checkpoint (`undoId`, cluster-wide in sharded mode) before mutating live world state.
   - Default `history.actions.conflict-policy = "preserve-newer"` shall check every candidate voxel `(x, y, z)` for later non-matching mutations (failing closed if an `S_storage` peer holding post-target epochs for `(worldId, rx, rz)` is `STORAGE_OFFLINE` with no reachable replica, `S-004`), skip conflicting coordinates, and report exact conflict counts (`conflicts:overwrite-with-audit` requires `goldleaf.history.override` and logs a structured `WARNING`).
   - Live world writes shall dispatch exclusively through `GoldLeafBulkBlockEditService` (`RegionShardFence`, context-aware `ClaimVerifier` passing `(opKind: REWIND|ROLLBACK|UNDO, actorUuid, actorName, claimOverrideGranted)` per `S-003`, deterministic two-pass apply with `box:`/`r:` boundary half-block validation per `S-001`, `sectionEpoch` bump, Starlight relight, `PostBatchMutationListener` notification, `F-001..F-003`), routing remote-leased region partitions over authenticated `0x28` `LSHD` RPC fenced on `expectedLeaseEpoch`, enforcing container anti-dupe controls including offline per-UUID login-fenced `paired-playerdata` (`goldleaf-ADR-054` `PITR-07` & §5.4.5), and emitting configurable operator messages (`S-007`).
7. **`AUDIT-07` (Unified Dual-Host Ownership, `O(1)` Online Purge, Hibernation Compatibility, and Bounded TBW):**
   - `LcauArchiveEngine`, `CausalAstCodec`, `LcauZoneMap`, and `LcauSidecarIndex` shall live in `api/anvil-api` (pure Java 17, zero Folia/Paper/NMS imports), shared identically by standalone `GoldLeafAuditService` and clustered `:GoldLeaf:storage-daemon` (`S_storage`, `goldleaf-ADR-043`, `.goldleaf-storage.lock` single-writer fencing, `>= 1 MiB` coalesced `fdatasync`, unpreallocated segments at `~1.07x` OS WAF). Read queries over `0x27` resolve with `0` compute wakes even while compute shards are `HIBERNATED` (`goldleaf-ADR-042`).
   - Retention expiration (`/goldleaf history purge <age>` or automatic `retention-days` / `max-archive-gb` cap) shall unlink expired immutable epoch segment files and matching sidecar files in `O(1)` with zero table locks, zero `VACUUM` pauses, and zero rewriting of surviving segments.
8. **`AUDIT-08` (Opt-In `S-005`-Safe `CoreProtectAPI` Compatibility Adapter and Unified Offline History CLI):**
   - An opt-in adapter (`history.actions.coreprotect-api-compat = false`) shall expose lookup/log bridge methods compatible with standard `CoreProtectAPI` plugin call patterns without installing CoreProtect or an SQL engine, enforcing strict `S-005` execution contracts on synchronous return types:
     - `hasPlaced(...)` and `hasRemoved(...)` shall execute non-blockingly against the in-memory `RegionAuditRing` tail and memory-mapped `LcauZoneMap` within `history.actions.coreprotect-recent-window-seconds` (default `3600`, bounded `[60, 86400]`); if a tick-thread call requires disk slab decode or exceeds the memory-resident window, it shall fail closed (return `false`, increment `coreprotectSyncFallbackRejectionsTotal`, and emit a rate-limited `WARNING`, `S-004`, `S-005`) rather than blocking the tick thread.
     - Disk-backed synchronous `blockLookup(...)` and `performLookup(...)` shall enforce an off-tick thread assertion (`!isOnRegionOrMainTickThread()`, matching CoreProtect's own async-caller requirement) and fail closed with `IllegalStateException` if called from a Folia region or global tick thread (`S-004`, `S-005`).
     - `logPlacement(...)`, `logRemoval(...)`, and `logContainerTransaction(...)` shall append non-blockingly into `RegionAuditRing` (`0` disk I/O), and unsupported legacy raw-SQL extensions shall fail closed (`S-004`).
   - Unified offline `LcaHistoryCli` (`--goldleaf-history`, shared with `goldleaf-ADR-054` and matching `LcaMigrationCli`'s `--output` convention) in `api/anvil-api` shall run without booting a server and support `verify --archive <history-dir>` (exiting nonzero on any `SEC-DED`/`CRC-32C`/world-registry/meta-ref fault, `S-004`), `rebuild-index --archive <history-dir> --mode bloom4|bloom6|bloom10|exact|hot`, `query --archive <history-dir> [filters...]`, and `export --archive <history-dir> --output <file> [--format jsonl|csv]`.
9. **`AUDIT-09` (Layer 1 `WorldHistoryService` Public SPI Boundary):**
   - `:GoldLeaf:folia-api` shall expose `io.papermc.paper.history.WorldHistoryService` (shared with `goldleaf-ADR-054` `PITR-09`, free of GoldLeaf branding, `GL-PATCH-001`, `REQ-GL-ARCH-002`, `get()`/`register()` discovery) providing non-blocking `CompletableFuture` action/snapshot/actor-UUID queries (`S-005`, full `0x27` filter parity), zero-allocation write-side attribution context + explicit `logBlockMutation`/`logContainerDelta` ring writers, context-aware `ClaimHook` (`S-003`), and read-only `PostBatchMutationListener` notifications after bulk commits.
10. **`AUDIT-10` (Time-Scaled Action LOD Compaction, Adaptive Anti-Flood Burst Coalescing, and Pressure-Triggered Retention Pruning):**
   - To bound long-term disk growth and defeat adversarial storage-flood attacks (such as rapid place/break macros or container cycling loops) without sacrificing recent forensic fidelity or `goldleaf-ADR-058` Hot-tier `50 ms` single-tick PITR (`SUB-04`, `SUB-06`), `LcauLodCompactor` (`api/anvil-api`, pure Java 17) and `GoldLeafAuditService` shall enforce configurable tiered Level-of-Detail (LOD) compaction and adaptive anti-flood coalescing under `history.actions.compaction.*` (enabled by default alongside `history.actions.enabled = true` in standalone `config/goldleaf.yml`):
     - **Hot Window (`0..hot-strict-hours`, default `24 h`, `[1, 168]`):** Preserves `100%` strict canonical fidelity for normal gameplay. When `adaptive-burst-coalesce = true`, any single `(actorId, chunk)` exceeding `burst-actor-chunk-threshold` (default `256` events per flush, `[64, 16384]`) is folded off-tick (`S-005`) using actor-safe net-delta rules while leaving all other actors and chunks in the same region strict, emitting a rate-limited `WARNING` (`S-004`).
     - **Warm (`hot-strict-hours..warm-retention-days`, default `1 d..7 d`) -> Cold (`warm-retention-days..retention-days`, default `7 d..30 d`) LOD Compaction:** Background off-tick maintenance (`LcauArchiveEngine#compactLodSegments`) merges and folds aged segments per `(worldId, rx, rz, timeBucket)` at `warm-bucket-minutes` (default `60 min`, `[15, 360]`) and `cold-bucket-hours` (default `24 h` day-scale, `[6, 168]`), capping work per maintenance pass (`<= 16` segments) so urgent ring drains and RYOW lookups never stall.
     - **Actor-Safe Net-Delta Invariants (`L_inf = 0`):** Within each bucket, consecutive voxel mutations by the same `actorId` on `(x, y, z)` fold to `(firstOldState -> finalNewState)` and cancel to `0 B` when `firstOldState == finalNewState`; consecutive container mutations by the same `actorId` on `(x, y, z)` net per `itemStateId` and cancel to `0 B` on zero net delta. Any intervening mutation by a different `actorId` flushes the prior actor's run first so cross-actor ordering and `preserve-newer` conflict behavior remain exact. Irreversible forensic actions (`SIGN_EDIT`, `CHAT`, `COMMAND`, `ENTITY_KILL`, `HANGING_PLACE`, `HANGING_BREAK`) pass through verbatim. Cold segments drop `.lcax` Bloom sidecars when `drop-cold-sidecars = true` while retaining `LcauZoneMap` pruning.
     - **Crash-Safe Swap & Pressure-Triggered Pruning:** Replacement `.lcau` segments are written and `force(true)` synced to disk first, `LcauZoneMap` is atomically swapped second under writer fencing, and replaced segments are unlinked only after `ZoneMap` durability (`S-002`, `S-004`). When archive size reaches `prune-pressure-ratio` (default `0.80`, `[0.50, 0.95]`) of `max-archive-gb`, maintenance proactively runs aggressive LOD compaction (materializing state bridges before folding any linked segment) before crossing `100%` of `max-archive-gb` triggers `O(1)` oldest-segment unlink so storage cannot balloon unboundedly.
11. **No-LZ Dictionary + 1-Hop Prior-Reference Meta Pool & Full Container Component Parity (2026-12-21 Amendment):**
   - **No-LZ direct-access `LcauMetaPool` (`flags = 0x03`, `FLAG_PAGED_ZERO_LZ | FLAG_DICT_PRIOR_POOL`):** Encodes metadata payloads (`meta.lcam`) in a flat `byte[]` arena identical in RAM and on disk (`Disk = Memory`, without LZ/Zstd unpacking, `lenField` bit 31 == 0) using a predefined static Minecraft token table (`<= 128` 1-byte opcodes), an append-only dynamic sub-token dictionary (`<= 16,384` 2-byte opcodes promoted on >=2nd occurrence and stored in a trailing `CRC-32C`-framed dictionary footer), and `<= 1`-hop star-anchored `KIND_PRIOR_PATCH -> KIND_ANCHOR` sparse byte patches against similar prior entries (`64`-entry `CRC-32C` pages; backward-compatible reader for `flags = 0x01`).
   - **Full container item-component capture & repeating plain-hopper exclusion:** Adds 8-arg `PaperHistorySpi#onContainerTransfer(..., byte @Nullable [] itemComponentNbt)` + `PaperHistorySpi#encodeItemComponents` (capped at `64 KiB`, zero allocation for plain stackable items with empty `DataComponentPatch`) wired into `AbstractContainerMenu#clicked` (including same-item/same-count component swap detection) and `HopperBlockEntity`; carries `metaBytes` through `PlannedContainerDelta`, `LcauArchiveEngine#computeConflictAwarePlan`, `LcauLodCompactor`, `GoldLeafAuditRollbackCoordinator` (`undo-batches.tsv` Base64 persistence), and `GoldLeafWorldHistoryService#applyLiveContainerDeltasOnRegionThread` (`ItemStack.isSameItemSameComponents` matching). A fixed `2048`-slot (`32 KiB`, zero-allocation) repeating plain-item `#hopper` suppressor excludes looped hopper/hopper-minecart farm churn (`> 16` transfers of the same plain item at the same `BlockPos` inside `200` ticks) while never suppressing custom-component items or player clicks.
   - **Full `BlockEntity` NBT & two-tier entity/hanging capture and rollback:** Adds 8-arg `PaperHistorySpi#onBlockBreak`/`onBlockPlace`/`onBlockChange` (`encodeBlockEntity` pre-removal NBT capped at `64 KiB`, zero allocation for plain blocks, wired in `ServerPlayerGameMode`, `ServerExplosion`, `FireBlock`) and 7-arg `onEntityKill`/`onHangingPlace`/`onHangingBreak` (`LivingEntity#die`, `BlockAttachedEntity`, `ArmorStand`, `HangingEntityItem`, `ArmorStandItem`, `AbstractMinecartContainer`). Tier 1 high-value entities (named, hanging, armor stands, container entities including chest/hopper minecarts and boats preserving `Motion` velocity and `Items`, villagers, tamed pets, mounts, allays, persistent mobs, mobs with custom-component gear) store binary Mojang NBT with reset health; Tier 2 unnamed generic hostile mobs and farm animals store `0 B` NBT and collapse proximally by `4x4x4` octant in `LcauLodCompactor` and `LcauArchiveEngine` (skipping unnamed hostile respawns and capping passive farm-animal respawns at `<= 32` per group). `GoldLeafAuditRollbackCoordinator` and `GoldLeafWorldHistoryService` apply post-bulk `BlockEntity` NBT and entity/hanging reverts on owning Folia region threads (`F-001`, UUID dedup, `ContainerPolicy` gating) and persist inverse `B\t`/`E\t` ops in `undo-batches.tsv`.

---

### 2. Unified Dual-Host Pipeline and Zero-Alloc Capture Architecture

```text
+---------------------------------------------------------------------------------+
|  Folia Compute JVM (:GoldLeaf:folia-server)                                     |
|                                                                                 |
|  Tick Thread (Region R, Primary RegionShardFence Owner):                        |
|    ServerLevel / LevelChunkSection / HopperBlockEntity / ContainerMenu          |
|      --(single volatile check; 0 heap allocs; hopper.disable-move-event=true)-> |
|    RegionAuditRing[R] (pre-allocated 4096 x 24 B primitive long[], ~12..69 ns)  |
|      |                                                                          |
|      | (lock-free SPSC tail publish; off-tick drain; flushed on 0x20/hibernate) |
|      v                                                                          |
|  Off-Tick History Drain Worker (S-005):                                         |
|    - Standalone mode: batches 1..5 min epoch -> api/anvil-api LcauArchiveEngine |
|    - Clustered mode (ADR-043): streams packed action frames -> storage-daemon   |
|      GWAL -> DaemonAuditArchiver (S_storage) -> api/anvil-api LcauArchiveEngine |
+---------------------------------------------------------------------------------+
                                       |
                                       v
+---------------------------------------------------------------------------------+
|  Fault-Isolated On-Disk Split-Plane Store (<actions-root>/, history/actions/)   |
|    data/seg-NNNNNNNN.lcau     # Immutable zero-injection CausalDAG chunk slabs  |
|    meta/meta-NNNNNNNN.lcpm    # Content-addressed CRC-32C NBT/sign/chat pool    |
|    idx/zonemap-NNNNNN.lczm    # Memory-mapped SEC-DED Zone Map (48 B / slab)    |
|    idx/sidecar-NNNNNN.lcax    # Rebuildable CRC-32C external Bloom/Exact index  |
|                                                                                 |
|  Optional Link to ADR-054 (<snapshots-root>/, history/snapshots/):              |
|    - Write path: 1-bit oldState/newState elision against MerkleOctantPitrArchive|
|    - Read path:  0 B Merkle-guided octRef epoch skipping on net-state queries   |
+---------------------------------------------------------------------------------+
```

#### Per-Region Primitive Ring Slot Layout (`24 B` = `3 x long`, Zero Heap Objects)
- **Ring & Drain Header (Scoped to One `ServerLevel` / Folia Region):** Stores `worldId: u16` (resolved once on world load from the immutable persisted `worldUuid <-> u16` registry `history/world-registry.meta`, matching `ADR-054` `CoordKey` and `ADR-055` `ZoneMapEntry` without wasting per-event bits or capping at 256 worlds), `worldUuid: UUID`, `regionX: i32`, and `regionZ: i32`.
- **`word0 (64 b)`:** `(catAction: u8 << 56) | (eventFlags: u8 << 48) | (relTickOrMillis: u24 << 24) | (actorDictIdx: u24)`
  - `catAction: u8`: canonical action codes `0..7` (`BLOCK_BREAK`, `BLOCK_PLACE`, `BLOCK_CHANGE`, `CONTAINER_ADD`, `CONTAINER_REMOVE`, `SIGN_EDIT`, `CHAT`, `COMMAND`), `8 = ENTITY_KILL`, `9 = HANGING_PLACE`, `10 = HANGING_BREAK`.
  - `eventFlags: u8` (8 bits freed by moving `worldId: u16` to the ring header): `bit0 = HAS_META_ARENA_HANDLE`, `bit1 = HAS_CAUSE_SEQ`, `bit2 = PLUGIN_ATTRIBUTED_CONTEXT`, `bit3 = ENTITY_OR_HANGING_NBT`, `bits 4..7 = reserved 0` (fail-closed).
- **`word1 (64 b)`:** Packed `(x: i26, z: i26, yOffset: u12)` (`yOffset = y - minWorldY`, covering `[-33.5M, +33.5M]` horizontally and `4,096` blocks vertically).
- **`word2 (64 b)`:** `(oldStateOrItem: u24 << 40) | (newStateOrDelta: u24 << 16) | (metaRingHandleOrCauseSeq: u16)`
  - Rare rich metadata (container NBT, sign text, chat/redacted command strings, selective restoration NBT for villagers/named pets/item frames/armor stands/paintings, `< 3%` of events) writes into a separate bounded off-tick-drained byte arena referenced by `metaRingHandleOrCauseSeq`, keeping `97%+` of block, hopper, and ambient mob mutations completely object-free on region tick threads.
- **Pre-Capture Command Redaction Seam:** Command dispatch checks `history.actions.redact-commands` (case-insensitive command root after stripping `/` and optional `plugin:` prefix) **before** touching `RegionAuditRing` or the meta byte arena, either masking arguments (`<cmdRoot> [REDACTED]`) or dropping the event so sensitive credentials never enter RAM rings or immutable `.lcau` segments.
- **Hopper / Dropper Net Coalescing Seam:** `HopperBlockEntity#tryMoveItems` records `(pos, itemDictId, +/-count)` directly into the region ring after a successful transfer without firing `InventoryMoveItemEvent`, preserving Paper's `hopper.disable-move-event: true` speedup while delivering full hopper attribution.

---

### 3. Binary Format Specification (`LCAU-ICD-1.0` & Split-Plane `LCAX-1.0`)

#### 3.1 Immutable Zero-Injection Data Plane (`data/seg-*.lcau`)

Each epoch slab packs all active regions/chunks from one `1..5 min` epoch window into `256 B`-aligned region-epoch records containing independently `CRC-32C`-framed chunk sub-blocks (`0 B` of Bloom or hash filters inside the data file):

```text
RegionEpochHeader (64 B, SEC-DED protected + CRC-32C):
  magic="LCAU", formatVersion=0x0001, flags (bit0=stateLinked, bit1=coalesced),
  worldId (u16, immutable world-registry.meta ID), rx (i32), rz (i32), epochId (u32),
  originNodeHash (u32), leaseEpoch (u32), baseTimeMillis (i64),
  chunkCount (u16), headerSecDed64, headerCrc32c

ChunkMiniDirectory[chunkCount] (20 B each, SEC-DED protected):
  localChunkIdx (u10), sectionYMask32 (u32), subBlockOffset (u32), subBlockLen (u32),
  chunkActorBloom32 (u32), dirSecDed8 (u8)

ChunkSubBlock[0..chunkCount-1] (single-authoritative zero-LZ direct-access frame, hardware CRC-32C):
  Header:
    magic="LCAU" (int32), flagsByte (bits 7..4 = version 1, bit 3 = RESERVED 0 fail-closed,
    bit 2 = FLAG_STATE_LINKED, bits 1..0 = blockMode: 0=MICRO_INLINE, 1=CAUSAL_BITPACK, 2=COLUMNAR_BITPACK),
    zzVarInt chunkX, zzVarInt chunkZ, zzVarLong baseTick
    [if FLAG_STATE_LINKED]:
      varLong packedStartRoot ((startRootId << 1) | customMinYBit),
      zzVarLong deltaEndRoot (endRootId - startRootId), [if customMinYBit: zzVarInt minSectionY]
  Uncompressed Direct-Access Micro-Header [present when blockMode != MICRO_INLINE]:
    uint8 lxBounds ((minLx << 4) | maxLx), uint8 lzBounds ((minLz << 4) | maxLz),
    zzVarInt minY, varInt deltaY (maxY - minY), varInt relSectionYMask,
    varInt actorDictLen, zzVarInt actorDict[actorDictLen] (shared with body; omitted from body)
  Direct Bit-Packed Body (zero outer LZ77/Huffman wrapper, mirroring anvil-api-ADR-008 Disk=Memory parity;
    LcauMetaPool ("LCAM", exclusive per SUBSTRATE-ICD-1.0) also stores raw CRC-32C pages; shared Tier 0
    registries/blobs and Tier 5 cross-plane recovery are governed by SUBSTRATE-ICD-1.0 & goldleaf-ADR-058):
    Local State & Meta Dictionaries (stateDict[], metaDict[]; actorDict hoisted into micro-header)
    Causal Root + Atomic Stream (3-bit opcode per node inside MODE_CAUSAL_BITPACK):
      0 = OP_ATOMIC:          (action, elideFlags, dt, actorIdx, lx, lz, y, old/new states, meta/amt/cause)
      1 = OP_BOX_FILL:        (actor, dt, stepDt, x0, y0, z0, dx, dy, dz, axisOrder, states)
      2 = OP_RAY_STROKE:      (actor, dt, stepDt, x0, y0, z0, sx, sy, sz, runLen, states)
      3 = OP_PISTON_OSC:      (actor, dt, stepDt, pos, alternating state pairs, runLen)
      4 = OP_WATER_MIRROR:    (actor, reverseFlag, k-step spread + symmetric recede mirror)
      5 = OP_FIXED_POS_BURST: (actor, dt, pos, hoisted hopper/container burst)
      6 = OP_BOX_BITMASK:     (actor, dt, x0, y0, z0, dx, dy, dz, axisOrder, occupancyBitmask, states)
      7 = OP_LIFTED_RUN:      (actor, hoisted causal run with delta coords/states)
      Each causal root carries an optional rootCauseId for targeted undoCause(rootCauseId).
  Trailer:
    int32 crc32c (over entire sub-block header + micro-header + body)
```

- **Direct-Access Predicate Pushdown (`CausalAstCodec`):** `decodeChunkBlockForCoord`, `decodeChunkBlockForActor`, and `decodeChunkBlockForBox` reject non-zero reserved bit 3 (`LcauCorruptionException`), short-circuit in `O(1)` on micro-header bounding-box, relative section mask, or `actorDict` misses, test parametric AST roots (`OP_BOX_FILL`, `OP_RAY_STROKE`, `OP_PISTON_OSC`, `OP_WATER_MIRROR`, `OP_FIXED_POS_BURST`, `OP_BOX_BITMASK`, `OP_LIFTED_RUN`) directly without expanding non-matching bursts, and materialize PITR boundary voxels (`BoundaryLookupContext#decodeVoxel`), `LcauMetaPool` entries, and `AuditEvent` records only for matched events.
- **State-Linked Elision Contract (`AUDIT-02`):** When `FLAG_STATE_LINKED == 1` (selected per-chunk by minimax only when total framed bytes shrink below `Solo`), each block transition tests `oldState == merklePitr.getVoxel(epoch - 1, x, y, z)` and `newState == merklePitr.getVoxel(epoch, x, y, z)`. Matching states emit a 1-bit `1` flag and `0` state payload bits (`62.2%..99.7%` old-state elision and `92.7%..99.7%` new-state elision verified empirically). Non-matching intermediate states (multi-touch within the same epoch) emit a 1-bit `0` flag followed by the inline `localStateIdx` bridge, preserving exact `SHA-256` event reconstruction.

#### 3.2 Memory-Mapped `SEC-DED` Zone Map (`idx/zonemap-*.lczm`)

Every committed region-epoch slab appends one `48 B` fixed-width entry into the memory-mapped Zone Map (`100,000` slabs = `4.8 MiB` total RAM):

```text
ZoneMapEntry (48 B):
  worldId (u16), rx (i32), rz (i32), epochId (u32), minTimeSec (u32), maxTimeSec (u32),
  segmentId (u24), slabOffset256 (u24), slabLen256 (u16), actionMask16 (u16),
  actorBloom64 (u64), materialBloom64 (u64), chunkSummaryMask32 (u32), entrySecDed8 (u8)
```

- **Global Actor Queries (`u:<player> t:7d`):** Scanning `4.8 MiB` of contiguous `actorBloom64` words runs in `< 1 ms` in L3 cache and skips `99%+` of non-matching region slabs before issuing a single disk read.
- **Spatial Queries (`/goldleaf history inspect` / `r:<radius>`):** Direct hash/binary jump on `(worldId, rx, rz)` checks `chunkSummaryMask32` and `ChunkMiniDirectory#sectionYMask32`, touching only chunks that actually contain mutations in the requested `(x, y, z)` vertical slice.

#### 3.3 Split-Plane Rebuildable External Sidecar Index (`idx/sidecar-*.lcax`, `LCAX-1.0`)

To achieve `< 250 us` `/goldleaf history inspect` point queries without polluting immutable data files with query-specific structures:

```text
SidecarHeader (32 B, independently CRC-32C verified for positioned probes):
  0x00 int32   magic="LCAX" (0x5841434C)
  0x04 uint8   version=0x01
  0x05 uint8   modeOrdinal (SidecarMode.ordinal())
  0x06 uint16  chunkCount (0..1024)
  0x08 int64   segmentId
  0x10 int32   boundDataSegCrc32c
  0x14 int32   actorSectionOffset (byte offset of ActorToChunkIndex)
  0x18 int32   actorCount (sorted unique actors in segment)
  0x1C int32   headerCrc32c (CRC-32C over bytes [0x00..0x1C))

ChunkFilterDirectory (chunkCount * 6 + 4 bytes + int32 dirCrc32c):
  Entry[chunkCount]: uint16 localIdx (sorted ascending) + uint32 entryOffset
  uint32 endOfChunkEntriesOffset
  int32  dirCrc32c (CRC-32C over directory entries + sentinel)

Per-Chunk Filter Entry (independently CRC-32C framed):
  int32 entryCrc32c, uint16 localIdx, int32 sectionYMask32, uint8 filterKind, uint8 param, int32 wordCount, int32 words[wordCount]
  - If uniqueCoords <= 8:  FILTER_INLINE_EXACT sorted 24-bit packed coord list (0% false positives)
  - Else if BLOOM_kB:      FILTER_BLOOM 64-bit register-blocked Bloom filter (4/6/10 bytes per unique coord)
  - Else if EXACT_HASH:    FILTER_EXACT_HASH open-addressing 24-bit exact coordinate hash table (0% false positives)

ActorToChunkIndex at actorSectionOffset (independently CRC-32C framed):
  int32 actorSectionCrc32c (CRC-32C over actor directory + chunk index lists)
  ActorDir[actorCount]: int32 actorId (sorted ascending for binary search) + uint32 listOffset
  uint32 listEndOffset
  uint16 chunkIndexLists[...] (sorted localIdx values touched by each actor)

Full-File Trailer (verified by readAndVerify / verify):
  int32 fileCrc32c (CRC-32C over bytes [0 .. fileLen - 4))
```

- **Direct Positioned Probing & Persistent Handle Residency (`LcauSidecarIndex`, `LcauArchiveEngine`):** `probeChunkFilter` reads only the header, `ChunkFilterDirectory`, and target chunk filter via positioned `FileChannel#read` (single `pread` fast path when `fileSize <= 4,096 B`) with zero map allocations; `probeActorChunks` reads only the header and `ActorToChunkIndex` so `lookupActor` reads and decodes only chunks touched by `actorId`. `LcauArchiveEngine` keeps persistent read-only `FileChannel` handles (bounded FIFO open-handle window) and immutable per-segment `ChunkMiniDirectory` arrays resident, releasing all handles on `close()`, `rebuildSidecars()`, `materializeStateBridgesForPitrEpoch()`, and `purgeSegmentsOlderThan()` (`S-002`).
- **Policy Flexibility (`history.actions.sidecar-mode`):** Operators can choose `bloom-hot` (only recent Hot epochs indexed, `~0.13 B/ev`), `bloom-full` (default `BLOOM_4B`), `exact-full` (`0%` false-positive decodes), or `none` (relying strictly on `ADR-054` `0 B` Merkle-guided epoch skipping for net-state queries).
- **Fault Tolerance & Deterministic Rebuild (`AUDIT-03`):** If any sidecar header, directory, chunk filter entry, or actor index section fails `CRC-32C` verification (or `boundDataSegCrc32c` mismatches), the reader evicts the sidecar handle and falls back immediately to decoding the immutable `LCAU` data segment (`0` lost events). Online `/goldleaf history index rebuild` and offline `--goldleaf-history rebuild-index` stream `data/seg-*.lcau` to produce a byte-identical `.lcax` file via atomic sibling write + `ATOMIC_MOVE`.

---

### 4. Conflict-Aware Selective Rollback, Unified Command Surface, and Sharding Integration (`AUDIT-06`, `AUDIT-08`)

#### 4.1 Unified Operator Commands (`/goldleaf history`, `goldleaf.history.*`)

Action history (`goldleaf-ADR-055`) and state snapshots (`goldleaf-ADR-054`) share one unified command tree under `/goldleaf history` (built-in shorthand `/goldleaf h`, opt-in top-level aliases via `history.commands.aliases`) and one uniform `key:value` parameter grammar:

- **Read-Only Inspection & Discovery:**
  - `/goldleaf history inspect` (player-only wand toggle) and `/goldleaf history inspect <x> <y> <z> [w:<world>]` (player or console): Reads matching chunk-epochs off-tick (`S-005`) via Zone Map + sidecar (or `ADR-054` Merkle-guided skip) and formats paginated `(time, actor, action, state/item, rootCauseId)` history with clickable `cause:<rootCauseId>` and page links.
  - `/goldleaf history lookup <filters...>` (`u:`, `t:`, `r:`, `box:`, `region:`, `w:`, `a:`, `b:`, `cause:`): Off-tick filtered scan using Zone Map `actorBloom64`/`materialBloom64`/`actionMask16` pushdown.
  - `/goldleaf history page <n>`: Navigates to page `n` of the sender's latest `inspect` or `lookup` result.
  - `/goldleaf history status`: Unified health report across both engines (active mode, ring drops, sidecar fallbacks, `SEC-DED` repairs, retention span, storage vs `max-archive-gb`).
- **Mutating Operations (Optional `preview` -> `confirm <token>` Gate):**
  - `/goldleaf history rollback <filters...> [containers:<policy>] [conflicts:<policy>] [players:<selector>] [preview]`: Selectively undoes matching actions (`u:<actor>`, `a:`, `b:`, etc.) or an entire causal chain via `cause:<rootCauseId>` (for example one griefer's TNT chain or WorldEdit box fill), checking later-actor conflicts off-tick. Spatial scope (`r:`, `box:`, `region:`) is required unless `r:global` is passed with `goldleaf.history.override`.
    - Passing `preview` (or exceeding `history.commands.require-preview-above-blocks`, default `4096`, or using `r:global`, `conflicts:overwrite-with-audit`, or `containers:force-with-audit`) returns a read-only impact + conflict summary and mints a sender-bound `<token>` (TTL `60 s`) locking all filter and policy arguments. Below that threshold without `preview`, `rollback` executes directly after committing an automatic pre-operation undo checkpoint (`undoId`) and dispatching through `GoldLeafBulkBlockEditService`.
  - `/goldleaf history undo <undoId> [preview]`: Reverses a previous `rollback` or `ADR-054` `rewind` using its auto-committed pre-operation undo checkpoint (`tierFlags` bit `8`).
  - `/goldleaf history confirm <token>` / `/goldleaf history cancel [token]`: Executes (with zero policy overrides allowed on `confirm`) or discards a pending preview plan.
- **Maintenance:**
  - `/goldleaf history purge <age> [preview]`: Performs `O(1)` expiration of segments older than `<age>` (gated by `confirm <token>`).
  - `/goldleaf history index <none|bloom-hot|bloom-full|exact-full|rebuild>`: Switches sidecar policy or rebuilds `.lcax` sidecars off-tick.

*(Snapshot verbs `rewind` and `snapshots` share this exact tree; see [`goldleaf-ADR-054`](goldleaf-ADR-054-lossless-4d-spatiotemporal-pitr-and-surgical-restore.md) section 5.1. When `history.actions.enabled = true` and `history.snapshots.enabled = false`, action verbs operate normally and `rewind`/`snapshots` return a configurable `S-007` disabled message. Root `/goldleaf` visibility admits any sender with at least one child `goldleaf.*` permission, enforcing `goldleaf.history.inspect`, `goldleaf.history.lookup`, `goldleaf.history.rollback`, `goldleaf.history.rewind`, `goldleaf.history.override`, and `goldleaf.history.admin` per verb.)*

#### 4.2 Conflict-Aware Rollback Algorithm (`preserve-newer` Default)
1. Collect all matching target events `E_target` in `[t_start, now]` matching the user's filter (or `cause:<rootCauseId>`), ordered reverse-chronologically by `(wallTimeMillis, leaseEpoch, eventSeq)`.
2. Collect all **newer non-matching events** `E_later` touching the same chunk-epochs after the earliest affected timestamp. In multi-node sharded mode, if any `S_storage` peer owning post-target epochs for a touched `(worldId, rx, rz)` is `STORAGE_OFFLINE` with no reachable replica, abort fail-closed under `preserve-newer` to prevent unverified conflict omission (`S-004`).
3. For each distinct coordinate `(x, y, z)` touched by `E_target`:
   - Let `t_last_target` be the newest timestamp at which `E_target` mutated `(x, y, z)`, and `earliest_old_state` be the state immediately prior to `E_target`'s earliest mutation at `(x, y, z)`.
   - If any event in `E_later` mutated `(x, y, z)` at `t > t_last_target`, classify `(x, y, z)` as a **later-actor conflict**: skip under `preserve-newer` (recording it in the conflict summary) or revert with `WARNING` audit under `overwrite-with-audit` (`goldleaf.history.override`).
   - Otherwise, enqueue `(x, y, z) -> earliest_old_state` into the region-partitioned `GoldLeafBulkBlockEditService` batch (or remote `0x28` owner-shard batch in sharded mode).

#### 4.3 Multi-Node Sharding & Elastic Hibernation Integration (`goldleaf-ADR-036`, `042`, `043`)
1. **Primary-Only Capture for `0x17` and `0x1E`:** Border-seam edits and `0x1E` Shared-World Crowd Offload block edits reconcile on the Primary shard via `0x17` carrying the acting player's UUID. Capturing exclusively on the `RegionShardFence` owner prevents duplicate records on offload/border shards while preserving exact player attribution.
2. **Pre-Cutover and Pre-Hibernation Ring Drain:** Before `0x20` `EPOCH_CUTOVER` (`leaseEpoch + 1`) and `ELASTIC-06` `beforeHibernate()` (`.goldleaf-quiesce-ack.json`), the compute shard flushes `RegionAuditRing` to `:GoldLeaf:storage-daemon` so no tail events are dropped across region migrations or compute sleep.
3. **Zero-Wake `0x27` Scatter-Gather Queries:** Narrow spatial queries (`inspect`, `r:`, `box:`, `region:`) target only `S_storage` daemons holding segments for those `(worldId, rx, rz)` regions (`0x26` heartbeat summaries + Cold archive index); global actor queries (`u:<actor> t:7d`) scatter compact `0x27` RPCs across `STORAGE_ONLINE` peers whose memory-mapped Zone Maps scan `actorBloom64` in `< 1 ms`, deduplicate `RF >= 2` replicas by `(worldId, rx, rz, epochId, leaseEpoch)`, complete with **`0` compute wakes** for `HIBERNATED` shards, and surface explicit partial-coverage warnings if any `S_storage` peer is `STORAGE_OFFLINE` (`S-004`).
4. **Owner-Shard `0x28` Rollback Execution:** Multi-shard `rollback` and `undo` mint one cluster-wide `undoId`, dispatch remote-leased region partitions to their owning primary shards via authenticated `0x28` RPC fenced by `expectedLeaseEpoch` (failing closed on `0x20` race), propagate `0x10` dirty voxels automatically, and honor `history.commands.offline-region-policy` (`reject` default fail-closed) for unleased/hibernated regions.
5. **Canonical `0x27` / `0x28` Wire Layout Binding (`LshdHistoryRpcCodec`):** Exact `A.1.1` envelope framing, shared fragment header (`960 B` WAN/IPv6-safe default / `48_000 B` LAN max, `8 MiB` reassembly cap, `MAX_INFLIGHT_STREAMS = 64`), and unified status codes (`0x00..0x0B`, `0xFF`) are specified canonically in [`goldleaf-ADR-054` section 5.4](goldleaf-ADR-054-lossless-4d-spatiotemporal-pitr-and-surgical-restore.md). Action-history workflows bind to these exact opcodes:
   - `0x27` (`FRAME_HISTORY_QUERY_RPC`, read-only over `S_storage`, `0` compute wakes): `HQ_OP_STATUS` (`0x01`/`0x81`), `HQ_OP_ACTION_QUERY` (`0x04`/`0x84`, carrying `queryMode = POINT_INSPECT | FILTER_LOOKUP | CAUSE_LOOKUP | ROLLBACK_CANDIDATES`, `scopeKind = GLOBAL | POINT | BOX | REGION | CHUNK`, inclusion and exclusion filters across actors, `actionMask16` bits `0..10` including entity kills and hanging entities, and materials, `scannedEpochs[]` for `RF >= 2` dedup, and `coverageFlags`), `HQ_OP_CONFLICT_CHECK` (`0x05`/`0x85`, requiring `coverageFlags.bit0 == COMPLETE` under `preserve-newer` or returning `STATUS_CONFLICT_UNVERIFIED` `0x06`), `HQ_OP_PURGE_PREVIEW` (`0x06`/`0x86`), `HQ_OP_FRAG_ACK` (`0x07`), and `HQ_OP_ACTOR_LOOKUP` (`0x08`/`0x88`, historical `actorUuid <-> actorName` manifest lookup).
   - `0x28` (`FRAME_HISTORY_APPLY_RPC`, fenced mutating execution): `HA_OP_REGION_APPLY` (`0x01`/`0x81`, `sourceKind = 2` for `rollback`, carrying `expectedLeaseEpoch`, `ClaimVerificationContext` override bit `flags.bit3`, `conflictPolicy`, `containerPolicy`, `statePalette[]`, `48 b` `voxelOps[]`, two-pass apply + boundary half-block validation reporting `skippedBoundaryHalfBlocks`, and `entityOps[]` for restored villagers/pets/hanging entities), `HA_OP_PLAYERDATA_SYNC` (`0x02`/`0x82`, 2-phase `FENCE_AND_CAPTURE_UNDO -> APPLY_PLAYERDATA` / `RELEASE_FENCE_ABORT` across both online hosting shards and offline `S_storage` per-UUID login fences with `playerState` `0..6`), `HA_OP_UNDO_EXEC` (`0x03`/`0x83`), gated `HA_OP_OFFLINE_PATCH` (`0x04`/`0x84`), `HA_OP_STORAGE_MAINT` (`0x05`/`0x85`, `PURGE_EXECUTE | INDEX_REBUILD | INDEX_SET_MODE`), and `HA_OP_FRAG_ACK` (`0x07`).

#### 4.4 Unified Offline History CLI (`LcaHistoryCli`, `AUDIT-08`)

Shared with `goldleaf-ADR-054` in `api/anvil-api` (`--goldleaf-history`, matching `LcaMigrationCli`'s `--output` convention):

```bash
# Query action history offline using the same key:value filter grammar
java -jar goldleaf.jar --goldleaf-history query --archive <history-dir> [u:<actor>] [t:<range>] [r:<...>] [a:<...>] [b:<...>] [cause:<id>]

# Export action history for external analytics or dashboards (JSONL or CSV)
java -jar goldleaf.jar --goldleaf-history export --archive <history-dir> --output <file> [--format jsonl|csv]

# Verify SEC-DED, CRC-32C, meta-pool, and optional snapshot state-link integrity (exits nonzero on fault, S-004)
java -jar goldleaf.jar --goldleaf-history verify --archive <history-dir> [--deep-decode]

# Deterministically rebuild .lcax sidecar indexes from immutable data/seg-*.lcau segments
java -jar goldleaf.jar --goldleaf-history rebuild-index --archive <history-dir> --mode bloom4|bloom6|bloom10|exact|hot
```

---

### 5. Layer 1 Public Service Contract (`io.papermc.paper.history.WorldHistoryService`, `:GoldLeaf:folia-api`, `AUDIT-09`)

Action history (`goldleaf-ADR-055`) and state snapshots (`goldleaf-ADR-054` section 6) share one Layer 1 upstream-candidate public SPI in `:GoldLeaf:folia-api`, `io.papermc.paper.history.WorldHistoryService`, free of GoldLeaf branding (`GL-PATCH-001`, `REQ-GL-ARCH-002`) with `get()`/`register()` discovery matching `ChunkTelemetryService` (`goldleaf-ADR-006`) and `KinematicTelemetryService` (`goldleaf-ADR-056`). For action-plane consumers, the SPI exposes three minimal plugin-enabling access seams while keeping moderation UX, chat ergonomics, wand menus, and staff workflows inside external plugins:

1. **Non-Blocking Action Query & Historical Actor Lookup (`S-005`):** `queryActionsAsync(ActionQueryRequest)` exposes full `0x27` `HQ_OP_ACTION_QUERY` capabilities (`[minTimeMs, maxTimeMs]`, `GLOBAL | POINT | CHUNK | BOX | REGION` scopes, inclusion and exclusion filters across actors, `actionMask16` bits `0..10` including entity kills and hanging entities, and materials, `rootCauseId`, container stack deltas, and cursor pagination), while `lookupActorUuidAsync(String)` and `lookupActorNamesAsync(UUID)` resolve historical player UUIDs across name changes (`HQ_OP_ACTOR_LOOKUP`).
2. **Zero-Allocation Write-Side Attribution Context & Direct Ring Entry Points (`AUDIT-04`):** `pushAttributionContext(@Nullable UUID actorUuid, String actorName, long rootCauseId)` / `popAttributionContext(long contextToken)` maintain a bounded per-region primitive context stack (`depth <= 16`, `0` heap allocations) so WorldEdit/FAWE and custom-machinery plugins attribute mutations to the initiating player or plugin tag without registering Bukkit event listeners. Explicit `logBlockMutation(...)` and `logContainerDelta(...)` write directly into `RegionAuditRing` (`eventFlags.bit2 = PLUGIN_ATTRIBUTED_CONTEXT`).
3. **Context-Aware `ClaimHook` (`S-003`) & Read-Only Post-Batch World Mutation Hook:** `ClaimHook` receives `ClaimVerificationContext(OperationKind opKind, @Nullable UUID actorUuid, String actorName, boolean claimOverrideGranted)` so protection plugins distinguish normal edits from authorized `ROLLBACK`/`REWIND`/`UNDO` grief repairs (`goldleaf.history.override`). `registerPostBatchMutationListener` / `unregisterPostBatchMutationListener` emit read-only `(opKind, txId, undoId, worldId, chunkX, chunkZ, minX..maxZ, appliedBlockCount)` notifications after `GoldLeafBulkBlockEditService` commits each partition so spatial-index plugins (shop/machine registries, tile map renderers) stay coherent when Bukkit block events are bypassed.

*(For plugins relying on legacy `CoreProtectAPI` signatures, `GoldLeafCoreProtectApiBridge` enforces the `AUDIT-08` `S-005` contract: `hasPlaced`/`hasRemoved` stay non-blocking over `RegionAuditRing` + memory-mapped `LcauZoneMap` within `coreprotect-recent-window-seconds` and fail closed rather than blocking a tick thread, while disk-backed `blockLookup`/`performLookup` assert off-tick execution and throw `IllegalStateException` on tick-thread callers.)*

---

### 6. Configuration Schemas and Fail-Closed Validation Bounds

#### 6.1 `config/goldleaf.yml` (`history`, `history.commands`, & `history.actions`)

```yaml
history:
  exclude-worlds: []                          # Shared with ADR-054; glob patterns (<= 128 entries) skipped by capture & world-registry.meta
  commands:                                   # Shared with goldleaf-ADR-054
    aliases: []                               # Opt-in top-level aliases (e.g. ["glh"]); /goldleaf h is built-in
    preview-ttl-seconds: 60                   # [10, 600]
    require-preview-above-blocks: 4096        # >= 0; 0 requires preview->confirm for every mutation
    offline-region-policy: "reject"           # reject | acquire-temp-lease | storage-daemon-offline-patch
    max-post-batch-listeners: 16              # [1, 64]; cap on WorldHistoryService PostBatchMutationListener registrations
  actions:
    enabled: true                             # Enabled by default in standalone mode (auto-delegates when storage-daemon.enabled = true)
    archive-dir: "history/actions"            # Relative to world/server root (standalone mode)
    capture-mode: "strict"                    # strict (SHA-256 exact) | coalesced (epoch-net hopper/osc fold)
    capture:
      blocks: true                            # Block break, place, and state changes
      containers: true                        # Player/menu container add/remove deltas
      hoppers: true                           # Native hopper/dropper transfers (preserves hopper.disable-move-event: true)
      signs: true                             # Sign text edits
      entity-kills: true                      # LivingEntity#die (selective NBT for villagers/named pets/mounts/bosses)
      hanging-entities: true                  # Item frames, glow item frames, armor stands, paintings (selective NBT)
      chat: true                              # Player chat messages
      commands: true                          # Player command execution (subject to redact-commands)
    redact-commands:                          # Stripped before entering RegionAuditRing / meta arena (<= 256 entries)
      - "login"
      - "l"
      - "register"
      - "reg"
      - "changepassword"
      - "changepw"
      - "passwd"
      - "2fa"
      - "totp"
      - "auth"
      - "email"
      - "recovery"
    redact-mode: "mask-args"                  # mask-args (<cmdRoot> [REDACTED]) | drop (suppress completely)
    link-snapshots: true                      # Automatically uses ADR-054 state elision when history.snapshots.enabled = true
    epoch-interval-seconds: 300               # [60, 900]
    retention-days: 30                        # [1, 365]; O(1) whole-segment expiration
    max-archive-gb: 4                         # [1, 4096]
    max-write-mbps: 16                        # [1, 512]
    flush-batch-kb: 1024                      # [256, 8192]; ADR-043 E3-A coalesced fdatasync floor
    region-ring-slots: 4096                   # Power-of-two in [1024, 65536]; per-region primitive long[] ring
    sidecar-mode: "bloom-full"                # none | bloom-hot | bloom-full | exact-full
    sidecar-hot-epochs: 24                    # [1, 288]; used when sidecar-mode = bloom-hot
    conflict-policy: "preserve-newer"         # preserve-newer | overwrite-with-audit
    default-container-policy: "quarantine-diff" # quarantine-diff | skip-containers | paired-playerdata | force-with-audit
    rollback-max-blocks: 262144               # [1024, 4194304]
    coreprotect-api-compat: false             # Opt-in S-005-safe CoreProtectAPI shim (zero SQL dependency)
    coreprotect-recent-window-seconds: 3600   # [60, 86400]; bounded non-blocking window for sync hasPlaced/hasRemoved
    compaction:
      enabled: true                           # Default on when history.actions.enabled = true (AUDIT-10)
      hot-strict-hours: 24                    # [1, 168]; strict canonical window aligned with ADR-054 Hot tier
      warm-bucket-minutes: 60                 # [15, 360]; Warm LOD actor-safe net-delta bucket width
      warm-retention-days: 7                  # [1, 90]; Warm LOD span before day-scale Cold folding
      cold-bucket-hours: 24                   # [6, 168]; Cold LOD day-scale net-delta bucket width
      drop-cold-sidecars: true                # Drop .lcax Bloom on Cold segments (ZoneMap remains active)
      adaptive-burst-coalesce: true           # Real-time Hot anti-flood folding per (actor, chunk)
      burst-actor-chunk-threshold: 256        # [64, 16384]; events/(actor,chunk) per flush triggering adaptive fold
      prune-pressure-ratio: 0.80              # [0.50, 0.95]; proactive aggressive LOD threshold before max-archive-gb unlink
```

#### 6.2 `storage-daemon.toml` (`[history.actions]` Extension to `goldleaf-ADR-043`)

```toml
[history]
exclude-worlds = []                           # Shared ephemeral-world exclusion globs (<= 128 entries)

[history.actions]
enabled = false
archive-root = "history/actions"              # Under <storage-root>/history/actions/
capture-mode = "strict"
link-snapshots = true
epoch-interval-seconds = 300
retention-days = 30
max-archive-gb = 64
max-write-mbps = 16
flush-batch-kb = 1024
sidecar-mode = "bloom-full"
sidecar-hot-epochs = 24
```

Fail-closed validation bounds (`S-004`):
- `exclude-worlds` shall contain at most `128` non-blank glob patterns (`<= 128` chars each); `redact-commands` shall contain at most `256` non-blank command roots (`<= 64` chars each); `redact-mode` restricted to `mask-args | drop`; `coreprotect-recent-window-seconds` in `[60, 86400]`; `max-post-batch-listeners` in `[1, 64]`; `region-ring-slots` shall be a power of two in `[1024, 65536]`; `flush-batch-kb >= 256`; `epoch-interval-seconds` in `[60, 900]`; `retention-days` in `[1, 365]`; `max-archive-gb >= 1`; `max-write-mbps >= 1`; `preview-ttl-seconds` in `[10, 600]`; `require-preview-above-blocks >= 0`; and `capture-mode`, `sidecar-mode`, `conflict-policy`, `default-container-policy`, and `offline-region-policy` restricted to their enumerated values.
- If `storage-daemon.enabled = true` and `goldleaf.yml` enables local standalone action writing to the same `<actions-root>`, startup fails closed with `IllegalStateException` (`AUDIT-07`).

---

### 7. Rule D-005 4-Part Implementation Blueprint

This ADR is the formal `Rule D-005` cross-module design proposal prior to implementation.

#### Part 1: Affected Modules and Classes

| Module | Target Class / File | Classification | Responsibility |
|---|---|---|---|
| `api/anvil-api` | `LcauArchiveFormat`, `LcpWorldRegistry`, `CausalAstCodec`, `LcauMetaPool`, `LcauZoneMap`, `LcauSidecarIndex`, `LcauArchiveEngine` | Proposed Addition | Pure Java 17 zero-Zstd `LCAU-1.0` Causal Action DAG encoder/decoder (action codes `0..10` including entity kills and hanging entities), shared immutable `worldUuid <-> u16` registry (`world-registry.meta`), `(originNodeId, leaseEpoch)` header tagging, optional `LcpMerkleOctantPool` state-linked elision and `0 B` Merkle-guided epoch skipping, content-addressed `CRC-32C` meta pool, `SEC-DED` Zone Map, decoupled rebuildable `LCAX-1.0` sidecar index, actor manifest lookup, and `O(1)` segment purge (`AUDIT-01..03`, `AUDIT-05`, `AUDIT-07`). |
| `api/anvil-api` | `LcaHistoryCli` | Proposed Addition | Unified offline `--goldleaf-history` CLI (shared with `goldleaf-ADR-054`) supporting `verify`, `rebuild-index`, `query`, and `export` (`AUDIT-08`). |
| `:GoldLeaf:folia-api` | `io.papermc.paper.history.WorldHistoryService` (+ query/attribution/claim-context/post-batch-listener records) | Proposed Addition | Layer 1 upstream-candidate public SPI free of GoldLeaf branding (`GL-PATCH-001`, `REQ-GL-ARCH-002`, `get()`/`register()` discovery) exposing async `0x27`-parity queries + actor-UUID lookup (`S-005`), zero-alloc write-side attribution context + `logBlockMutation`/`logContainerDelta`, context-aware `ClaimHook`, and read-only `PostBatchMutationListener` (`AUDIT-09`). |
| `:GoldLeaf:sharding-common` | `LshdHistoryRpcCodec` (`0x27` / `0x28`) | Proposed Addition | Authenticated `LSHD` v1 wire codecs (`HMAC-SHA256` + `CRC-32C`) for cross-shard `S_storage` Zone Map scatter-gather queries (`0x27`, including exclusion filters, `CHUNK` scope, and `HQ_OP_ACTOR_LOOKUP`) and `expectedLeaseEpoch`-fenced owner-shard rollback batches + offline login-fenced `HA_OP_PLAYERDATA_SYNC` (`0x28`). |
| `:GoldLeaf:folia-server` | `RegionAuditRing`, `GoldLeafAuditService`, `GoldLeafWorldHistoryService` | Proposed Addition | Layer 2 `WorldHistoryService` + `PaperHistorySpi.Provider` implementation, zero-alloc per-Folia-region primitive `long[]` ring buffers (`worldId: u16` on ring header, `eventFlags: u8` in `word0`, per-category capture bitmask, pre-capture `redact-commands` filter, scoped attribution context stack, entity-kill & hanging-entity selective NBT arena, primary-only `RegionShardFence` capture for `0x17`/`0x1E`, preserving `hopper.disable-move-event: true`), off-tick drain worker + pre-cutover/pre-hibernation flush, standalone `LcauArchiveEngine` writer, and clustered `GWAL` shipper (`AUDIT-04`, `AUDIT-07`, `AUDIT-09`, `S-005`). |
| `:GoldLeaf:folia-server` | `GoldLeafAuditRollbackCoordinator`, `GoldLeafHistoryCommand`, `GoldLeafCoreProtectApiBridge` | Proposed Addition | Unified `/goldleaf history` command router (shared with `goldleaf-ADR-054`), off-tick inspect/lookup/rollback planner (`0x27`/`0x28` multi-shard scatter-gather and owner-shard dispatch, `preserve-newer` conflict check with offline-peer fail-closed guard, `cause:<rootCauseId>` selective undo, `undo <undoId>`), two-pass `GoldLeafBulkBlockEditService` + context-aware `ClaimVerifier` integration (`S-001`, `S-003`), and opt-in `S-005`-safe `CoreProtectAPI` compatibility adapter (`AUDIT-06`, `AUDIT-08`). |
| `:GoldLeaf:folia-server` | `GoldLeafBulkBlockEditService`, `GoldLeafCommands`, `GoldLeafConfig`, `StorageBootstrapRegistrar`, `ShardingHibernationHook`, `ServerLevel` / `HopperBlockEntity` / `LivingEntity` / `HangingEntity` / `ArmorStand` patch seams | Existing Targets | Context-aware `ClaimVerifier`, two-pass apply + boundary half-block validation, and `PostBatchMutationListener` fan-out in `GoldLeafBulkBlockEditService`; register `/goldleaf history` (shorthand `h`) + decoupled root `/goldleaf` gate; parse `history.exclude-worlds`, `history.commands.*`, and `history.actions.*` (toggles, redaction, CoreProtect window) + fail-closed validation; `volatile`-gated zero-alloc mutation hooks; pre-cutover/pre-hibernation ring drain; clean shutdown drain (`S-001`, `S-002`, `S-003`, `S-007`). |
| `:GoldLeaf:storage-daemon` | `DaemonAuditArchiver` | Proposed Addition | Consumes committed action frames off `GWAL` inside `S_storage` under `.goldleaf-storage.lock`, shares authoritative `world-registry.meta`, drives `LcauArchiveEngine` + `LcauSidecarIndex` (linked with `DaemonPitrArchiver` when enabled), and serves zero-wake read-only query and actor-lookup RPC over `.goldleaf-storage.sock` and `0x27` (`AUDIT-07`). |

#### Part 2: Before and After Architecture Summary
- **Before:** Operators wanting per-player inspect/rollback install external plugins (CoreProtect, HyperProtect, Prism, Ledger) that impose Bukkit event-listener GC churn (forbidding `hopper.disable-move-event: true`), require `84..273 B/ev` SQLite/MySQL B-trees or heavy JNI DuckDB / external PostgreSQL+TimescaleDB / ClickHouse servers (`512 MiB..64 GiB` RAM), couple tens of thousands of events inside fragile Zstd solid blocks (`22.5%..37.3%` 1-bit loss), and replay rollbacks through slow sequential Bukkit API calls without native multi-shard coordination.
- **After:** GoldLeaf offers an opt-in pure-Java 17 zero-Zstd Causal Action DAG engine (`api/anvil-api`) exposed under the unified `/goldleaf history` surface and `--goldleaf-history` CLI, fed by zero-allocation per-region primitive rings (`~0` GC churn, keeping `hopper.disable-move-event: true`), achieving `1.90..2.93 B/ev` on survival/storm workloads (`10.23 B/ev` on zero-burst adversarial), `42.7..212.3 us` point inspect latency via decoupled rebuildable `LCAX-1.0` sidecars and `ADR-054` Merkle-guided skipping, `221x..564x` finer corruption fault isolation than `Zstd(3)`, `O(1)` lock-free retention purge, zero-wake multi-shard `S_storage` queries (`0x27`), and conflict-aware selective player / causal-root (`cause:<rootCauseId>`) rollbacks via `GoldLeafBulkBlockEditService` and `0x28` owner-shard dispatch.

#### Part 3: Governing Requirements and Safety Invariants
- **Requirement ID:** `REQ-GL-STOR-011` (`PLANNED` in [`REQUIREMENTS.md`](../REQUIREMENTS.md) and [`TRACEABILITY.md`](../TRACEABILITY.md)).
- **Governing ADRs:** `goldleaf-ADR-005`, `goldleaf-ADR-006`, `goldleaf-ADR-011`, `goldleaf-ADR-034`, `goldleaf-ADR-036`, `goldleaf-ADR-042`, `goldleaf-ADR-043`, `goldleaf-ADR-044`, `goldleaf-ADR-050`, `goldleaf-ADR-053`, `goldleaf-ADR-054`, `goldleaf-ADR-056`, `goldleaf-ADR-057`, `leaf-video-ADR-003`, `corpus-atlas-ADR-009`, `corpus-atlas-ADR-010`.
- **Safety and Threading Invariants:**
  - `S-001`: Deterministic two-pass bulk apply and `box:`/`r:` boundary half-block validation prevent attachment pops, fluid leaks, and orphaned multi-block halves during selective rollback.
  - `S-002`: Every `FileChannel`, memory-mapped Zone Map / sidecar handle, lock handle, off-tick executor, attribution context token, and region ring buffer releases on all exit/error paths in `finally`.
  - `S-003`: Selective rollbacks (`u:`, `cause:`) and `undo` preserve context-aware `ClaimVerifier` (`ClaimVerificationContext` with `goldleaf.history.override` gating) and `RegionShardFence` via `GoldLeafBulkBlockEditService` (and `expectedLeaseEpoch` fencing on remote `0x28` dispatch).
  - `S-004`: Fail-closed validation on format versions, `SEC-DED` `DED` faults, `CRC-32C` mismatches, sidecar checksum fallback, ring drop counters, non-recycled `worldUuid <-> u16` registry exhaustion, single-writer fencing, offline `S_storage` peer conflict-check refusal under `preserve-newer`, partial-coverage warnings on scatter queries, `leaseEpoch` mismatches during `0x20`, tick-thread `CoreProtectAPI` `blockLookup`/`performLookup` rejections, throwing `PostBatchMutationListener` quarantine, and config bounds.
  - `S-005`: Zero blocking disk, archive, IPC, `LSHD` RPC, or `CoreProtectAPI` slab-decode I/O on Folia region tick threads.
  - `S-007`: Configurable operator messages for inspect/lookup summaries, disabled-engine notices, busy queues, conflict reports, partial-coverage warnings, and syntax errors.
  - `F-001..F-003`: All live rollback and undo mutations execute on owning Folia region threads.

#### Part 4: Risks, Trade-Offs, and Mitigations

| Risk / Failure Mode | Severity | Concrete Mitigation |
|---|---|---|
| **Per-region ring overflow under extreme TNT/WorldEdit burst** | Medium | Pre-allocated power-of-two `RegionAuditRing` (`4,096..65,536` slots) + fast off-tick drain; on saturation, drops deterministically without ever blocking a tick thread, logs rate-limited `WARNING`, and increments `auditRingDropsTotal` (`AUDIT-04`, `S-004`). |
| **State-linked elision desync if a snapshot epoch expires before its linked action epoch** | High | Retention coordinator (`AUDIT-07`) either pins referenced `ADR-054` Merkle boundary epochs until linked action epochs expire or automatically materializes inline state bridges during Warm/Cold retention rollover (`AUDIT-02`, `S-004`). |
| **Sidecar `.lcax` corruption causing false-negative missed query results** | High | Every sidecar header and per-chunk filter is checksum-verified and bound to `boundDataSegCrc32c`; any fault immediately falls back to scanning immutable `LCAU` data slabs (`0` missed events) and triggers operator rebuild notice (`AUDIT-03`, `S-004`). |
| **Selective rollback overwriting a later innocent player's build** | High | Default `conflict-policy = "preserve-newer"` checks all post-target events at each voxel `(x, y, z)` and skips conflicting coordinates while reporting exact conflict counts (`AUDIT-06`). |
| **Offline `S_storage` peer hiding later-actor conflicts during sharded `preserve-newer` rollback** | High | When any `S_storage` peer holding post-target epochs for a target `(worldId, rx, rz)` is `STORAGE_OFFLINE` with no reachable replica, `preserve-newer` fails closed (refusing rollback until peer/replica is reachable or `conflicts:overwrite-with-audit` is explicitly invoked with `goldleaf.history.override`, `S-004`). |
| **Duplicate action capture or lost tail events across `0x1E` crowd offload, `0x20` cutover, and hibernation** | High | Capture runs exclusively on the authoritative primary `RegionShardFence` owner (attributing `0x17` intents to the acting player's UUID), and `RegionAuditRing` drains to `S_storage` before `0x20` `EPOCH_CUTOVER` and `beforeHibernate()` (`AUDIT-04`). |
| **Secrets (passwords, 2FA codes) captured into immutable `.lcau` segments** | High | Pre-capture `history.actions.redact-commands` filter strips or masks secret command arguments before entering `RegionAuditRing` or the meta byte arena (`AUDIT-04`). |
| **Dynamic worlds overflowing `worldId` or aliasing historical IDs** | High | Store `worldId: u16` on the `RegionAuditRing` / drain header backed by the shared immutable non-recycled `worldUuid <-> u16` registry (`world-registry.meta`), and ignore ephemeral worlds via `history.exclude-worlds` (`AUDIT-04`, `S-004`). |
| **Legacy plugins calling synchronous `CoreProtectAPI` lookups on Folia tick threads** | High | Serve `hasPlaced`/`hasRemoved` non-blockingly from `RegionAuditRing` + memory-mapped `LcauZoneMap` (failing closed beyond the memory-resident window) and throw `IllegalStateException` on tick-thread `blockLookup`/`performLookup` calls (`AUDIT-08`, `S-004`, `S-005`). |
| **Third-party plugins expecting raw SQL access to CoreProtect tables** | Low | `CoreProtectAPI` compatibility adapter covers standard Java API methods only and documents that direct JDBC queries against `co_*` SQL tables are outside scope (`AUDIT-08`). |

---

## Invariants & Requirements

| Req ID | Invariant (`shall` / `shall not`) | Locked Default / Bound | Verification Test(s) |
|---|---|---|---|
| `REQ-GL-STOR-011` | Opt-in Layer 4 attributed action history plane (`LCAU-1.0` + `LCAX-1.0` in pure Java 17 `api/anvil-api`) shall prohibit Zstd/Zlib/LZ4 solid streams and external dictionaries while lifting burst/physics sequences into typed Causal Action DAG roots with exact canonical `SHA-256` fidelity in `strict` mode (`AUDIT-01`), support optional `goldleaf-ADR-054` Merkle boundary state elision with automatic inline bridges (`AUDIT-02`), keep immutable `LCAU` data slabs free of embedded Bloom/hash filters while isolating rebuildable `CRC-32C` external `.lcax` sidecars and `SEC-DED` Zone Maps with `0`-loss fallback and `0 B` Merkle-guided net-state skipping (`AUDIT-03`), capture mutations into bounded zero-allocation per-region primitive `long[]` rings (`worldId: u16` on ring/drain header backed by immutable non-recycled `world-registry.meta`, `eventFlags: u8` in `word0`, `history.exclude-worlds` filtering, explicit per-category toggles, pre-capture `redact-commands` secret redaction, selective restoration NBT for entity kills and hanging entities, zero-alloc plugin attribution context) exclusively on the primary `RegionShardFence` owner preserving `hopper.disable-move-event: true` and draining before `0x20` cutover / hibernation (`AUDIT-04`), isolate corruption to single `CRC-32C` chunk sub-blocks tagged with `(originNodeId, leaseEpoch)` (`AUDIT-05`), execute conflict-aware selective player and `cause:<rootCauseId>` rollbacks via unified `/goldleaf history` (optional `preview` -> `confirm <token>`, fine-grained `goldleaf.history.*` permissions, `0x27`/`0x28` multi-shard routing, offline-peer fail-closed `preserve-newer`) through two-pass `GoldLeafBulkBlockEditService` with context-aware `ClaimVerifier`, boundary half-block validation, and `PostBatchMutationListener` hooks (`AUDIT-06`), share one dual-host engine across standalone and `:GoldLeaf:storage-daemon` (`S_storage`) with `0`-wake hibernated reads and `O(1)` segment purge (`AUDIT-07`), provide an opt-in `S-005`-safe `CoreProtectAPI` compatibility adapter (non-blocking `hasPlaced`/`hasRemoved`, off-tick assertion on `blockLookup`/`performLookup`) plus unified fail-closed `--goldleaf-history` CLI (`AUDIT-08`), and expose Layer 1 `io.papermc.paper.history.WorldHistoryService` in `:GoldLeaf:folia-api` free of GoldLeaf branding (`AUDIT-09`). | `history.actions.enabled = true` (standalone; `max-archive-gb = 4`; `storage-daemon.toml` defaults `false`), `history.exclude-worlds = []`, `capture-mode = "strict"`, `redact-mode = "mask-args"`, `region-ring-slots = 4096`, `flush-batch-kb = 1024` (`>= 256`), `sidecar-mode = "bloom-full"`, `conflict-policy = "preserve-newer"`, `require-preview-above-blocks = 4096`, `max-post-batch-listeners = 16`, `coreprotect-api-compat = false`, `coreprotect-recent-window-seconds = 3600` (`[60, 86400]`) | `LcauCausalDagParityTest`, `LcauStateLinkedElisionTest`, `LcauSplitPlaneSidecarTest`, `RegionAuditRingZeroAllocTest`, `GoldLeafAuditRollbackCoordinatorTest`, `GoldLeafCoreProtectApiBridgeTest`, `GoldLeafWorldHistoryServiceTest`, `LcaHistoryCliTest` |

---

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **CoreProtect Legacy (SQLite / MySQL) or Fabric Ledger** | Measured at `84.83 B/ev` even on freshly bulk-loaded CoreProtect-schema SQLite (`200..273+ B/ev` in production fragmented B-trees), requires `3..7` secondary B-tree indexes, forces `hopper.disable-move-event: false` Bukkit event GC churn, and stalls during `/co purge` / `VACUUM` / `ALTER TABLE`. |
| **CoreProtect v25 Embedded DuckDB / ClickHouse, HyperProtect PG17+TimescaleDB, or Prism v4.5 ClickHouse** | Requires `512 MiB+` JNI C++ memory + `10 GiB` `.tmp` spill (DuckDB) or an external `2..64 GiB` database server, suffers multi-day uncompressed hot-window bloat (TimescaleDB), remains trapped behind Bukkit event listeners, leaves `1.5x..2.3x` storage overhead vs Causal Action DAG lifting, and couples `56k..115k` events inside Zstd solid blocks (`221x..564x` worse 1-bit blast radius). |
| **Compact `50 MB` WAL + Periodic `Zstd(3)` Fold** | Doubles surviving archive size (`6.04 B/ev` vs `2.96-3.19 B/ev` for `LCAU`) and multiplies physical media write amplification across NVMe, SATA SSD, and HDD RAID1 (`scripts/bench_audit_wal_vs_lcau_waf.py`): OS `write_bytes` reach `53.48-99.94 MiB` (`10x-31x` post-fix `LCAU`'s `3.15-5.37 MiB`), an un-simulated `90 s` real-time run (`0` ingest `fsync`, `0` `sync_file_range`, `0` `posix_fadvise`) still flushes `43.93-44.84 MiB` (`87.85 MiB` RAID1) to dedicated SATA/HDD media via Linux `vm.dirty_expire` writeback (`3.6x-12.1x` post-fix `LCAU`'s `3.64-12.52 MiB`), cache-pressure fold eviction adds `47.72-47.97 MiB` of physical disk readback and `1.24-1.63 s` fold stalls, and fine-grained `64 KiB` `fdatasync` pushes dedicated writes to `98.41-149.86 MiB` (`75.64 s` on HDD). Short-burst (`~2 s`) microbenchmarks hide this write cost when the unlinked WAL expires inside `vm.dirty_expire_centisecs` (`< 30 s`). |
| **Embedding Bloom/Hash Filters Inline Inside Immutable `LCAU` Data Slabs (`V3 Inline`)** | Empirically measured at `4.26 B/ev` coupled (`+0.42 B/ev` permanent overhead), forces rewriting authoritative data segments to change filter policy (`bloom-hot` vs `bloom-full` vs `exact`), and turns a filter bit flip into a quarantined chunk instead of `0`-loss fallback (`AUDIT-03`). |
| **Bukkit `EventListener`-Based Audit Capture** | Allocates `BlockState`, `BlockData`, `Location`, and `ItemStack` objects on tick threads (violating `goldleaf-ADR-053`'s zero-Full-GC stillness SLO) and disables Paper's `hopper.disable-move-event: true` optimization. |

---

## Consequences

- **Positive:**
  - Beats SQLite/MySQL (`~28x..44x` smaller), HyperProtect `LZ4` (`~2.8x..3.9x` smaller), and CoreProtect v25 / ClickHouse `Zstd(3)` (`~1.13x..2.34x` smaller even on zero-burst adversarial data) with zero external database daemons, zero JNI C++ memory overhead, and zero Zstd multi-chunk corruption blast radius.
  - Preserves `goldleaf-ADR-053`'s zero-Full-GC stillness SLO and Paper's `hopper.disable-move-event: true` speedup via `24 B` zero-allocation per-region primitive rings.
  - Keeps authoritative audit history immutable and zero-injection while allowing operators to swap, shrink, drop, or deterministically rebuild external `.lcax` query indexes at `~6.97M ev/s`.
  - Enables conflict-aware selective player and causal-root (`undoCause`) rollbacks executed via region-safe `GoldLeafBulkBlockEditService`.
- **Negative / Trade-offs:**
  - Adding internal mutation hooks inside `ServerLevel`, `HopperBlockEntity`, and `AbstractContainerMenu` introduces small Paper/Folia patch seams (`GL-PATCH-001` Layer 1 SPI hooks) that must be maintained across Minecraft version rebases.
  - Keeping `history.actions.link-snapshots = true` couples retention ordering between `ADR-054` Merkle boundary epochs and linked `LCAU` epochs unless inline bridges are materialized during compaction.
  - Operators running third-party web dashboards that query CoreProtect's MySQL tables directly via SQL cannot point SQL tools at `.lcau` segments and must use `--goldleaf-history export` or the Java API bridge.

---

## Verification & Acceptance Plan (For Future Implementation)

Implementation of `goldleaf-ADR-055` shall satisfy all four verification gates (`docs/dev/VERIFICATION_GATES.md` / `REQ-GL-STOR-011`) before promotion from `Proposed` to `Accepted`:

1. **`Gate 1` Deterministic Unit, Same-Data Proof, and Fault-Injection Tests:**
   - `LcauCausalDagParityTest` (`api/anvil-api`): Verifies exact canonical `SHA-256` event/field/meta round-trip across `REALISTIC_SMP`, `ADVERSARIAL_HIGH_ENTROPY`, and `GRIEF_AND_FARM_STORM` profiles, `0` Zstd/Zlib/LZ4 headers anywhere in outputs, `100/100` `SEC-DED` 1-bit directory repairs, `(originNodeId, leaseEpoch)` header tagging, and single-chunk fault quarantine (`<= 0.10%` 1-bit loss).
   - `LcauStateLinkedElisionTest` (`api/anvil-api`): Verifies exact `SHA-256` replay under `ADR-054` Merkle boundary state elision including multi-touch intra-epoch mutations and unrecorded silent state bridges, plus safe materialization on retention rollover.
   - `LcauSplitPlaneSidecarTest` (`api/anvil-api`): Verifies `0` injected filter bytes in `LCAU` data slabs, `0` false negatives across `BLOOM_4B`/`6B`/`10B`/`EXACT_HASH` and `0` false positives for `EXACT_HASH`, `0` lost events across injected sidecar corruption faults (automatic fallback to immutable data), byte-identical `--goldleaf-history rebuild-index`, and `0 B` Merkle-guided net-state query parity.
   - `RegionAuditRingZeroAllocTest` (`:GoldLeaf:folia-server`): Verifies zero heap allocations on steady-state ring appends (`worldId: u16` on ring header, `eventFlags: u8` in `word0`), zero-allocation `pushAttributionContext`/`popAttributionContext` + direct `logBlockMutation`/`logContainerDelta` writes, per-category `history.actions.capture.*` bitmask gating, pre-capture `redact-commands` masking/dropping (confirming zero secret bytes reach ring or meta arena), `ENTITY_KILL` / `HANGING_PLACE` / `HANGING_BREAK` selective restoration NBT capture, `history.exclude-worlds` bypass, primary-only `RegionShardFence` capture for `0x17`/`0x1E` with acting-player attribution, pre-`0x20` / pre-hibernation ring drain, deterministic non-blocking drop accounting on overflow (`S-004`), `~0 ns` volatile fast-path when `history.actions.enabled = false`, and hopper capture with `hopper.disable-move-event: true`.
   - `LshdHistoryRpcCodecTest` (`:GoldLeaf:sharding-common`): Shared wire-codec verification with `goldleaf-ADR-054` covering `HQ_OP_ACTION_QUERY` (inclusion/exclusion filters, `CHUNK` scope, `actionMask16` bits `0..10`), `HQ_OP_ACTOR_LOOKUP`, `HQ_OP_CONFLICT_CHECK` (`STATUS_CONFLICT_UNVERIFIED` on incomplete coverage), `HA_OP_REGION_APPLY` (`sourceKind = ROLLBACK`, `skippedBoundaryHalfBlocks`, `entityOps[]`), offline login-fenced `HA_OP_PLAYERDATA_SYNC`, `HA_OP_STORAGE_MAINT` (`INDEX_REBUILD` / `INDEX_SET_MODE` / `PURGE_EXECUTE`), `A.1.1` `HMAC-SHA256` + `CRC-32C`, replay/skew defense, and bounded fragment reassembly.
   - `GoldLeafAuditRollbackCoordinatorTest` (`:GoldLeaf:folia-server`): Verifies unified `/goldleaf history` `key:value` parsing, optional `preview` -> `confirm <token>` policy locking, fine-grained `goldleaf.history.*` permissions + decoupled root `/goldleaf` gate, off-tick inspect/lookup/rollback planning (`S-005`), conflict-aware `preserve-newer` skipping of later innocent edits for both `u:<actor>` and `cause:<rootCauseId>` (including fail-closed refusal when a post-target `S_storage` peer is `STORAGE_OFFLINE`), `0`-wake `0x27` scatter-gather + partial-coverage reporting, two-pass `GoldLeafBulkBlockEditService` apply + boundary half-block validation + context-aware `ClaimVerifier` (`ClaimVerificationContext`, `S-003`) + `PostBatchMutationListener` notifications + `RegionShardFence` / `0x28` `expectedLeaseEpoch` dispatch, villager/pet/hanging-entity restoration, and cluster-wide `undo <undoId>`.
   - `GoldLeafCoreProtectApiBridgeTest` (`:GoldLeaf:folia-server`): Verifies non-blocking `hasPlaced`/`hasRemoved` execution over `RegionAuditRing` + memory-mapped `LcauZoneMap` (with fail-closed return + `coreprotectSyncFallbackRejectionsTotal` increment when tick-thread queries exceed the memory-resident window), `IllegalStateException` fail-closed rejection when `blockLookup`/`performLookup` are called on a Folia region/global tick thread (`S-004`, `S-005`), off-tick lookup parity, and non-blocking `logPlacement`/`logRemoval`/`logContainerTransaction` ring capture.
   - `GoldLeafWorldHistoryServiceTest` (`:GoldLeaf:folia-server`): Shared Layer 1 SPI verification with `goldleaf-ADR-054` covering `WorldHistoryService.get()`/`register()` discovery without GoldLeaf branding (`GL-PATCH-001`), full `0x27`-parity `queryActionsAsync` (inclusion/exclusion filters, `CHUNK` scope, container stack deltas) + `lookupActorUuidAsync`/`lookupActorNamesAsync`, zero-alloc write-side attribution context, and read-only `PostBatchMutationListener` fan-out.
   - `LcaHistoryCliTest` (`api/anvil-api`): End-to-end offline `--goldleaf-history` `verify` (exit `0` on clean archive, nonzero on injected corruption), `rebuild-index`, `query`, and `export --output`.
   - `GoldLeafMinimaxDominanceProofTest` (`api/anvil-api`): Disk-backed empirical verification of `CausalAstCodec` direct-access (`0-LZ`) minimax dispatch (`MODE_MICRO_INLINE`, parametric bit-packed `MODE_CAUSAL_BITPACK` with `OP_BOX_FILL`, `OP_RAY_STROKE`, `OP_PISTON_OSC`, `OP_WATER_MIRROR`, `OP_FIXED_POS_BURST`, `OP_BOX_BITMASK`, `OP_LIFTED_RUN`, and adaptive `MODE_COLUMNAR_BITPACK` with per-column tiered-vs-fixed bit widths and adaptive Golomb-Rice `k in 0..7`), uncompressed direct-access micro-header and predicate-pushdown decoders, uncompressed `LcauMetaPool` `64`-entry `CRC-32C`-framed content-addressed pages (with reserved compression bit `31` failing closed on decode), compact `6 B/entry` `ChunkMiniDirectory` + `LCAX` `ChunkFilterDirectory` / `ActorToChunkIndex` positioned `FileChannel` seeks, `B = 16` `LcauZoneMap.ZoneTree` pruning over `E = 8,640` 30-day epochs, and reverse-chronological `LcauArchiveEngine#lookupRecent` (`LIMIT k`).
2. **Minimax Competitive Bounds, Non-LZ Invariant, and Native SoA Measurements (`CausalAstCodec`, `BitEntropyCodec`, `LcauMetaPool`, `LcauSidecarIndex`, `LcauZoneMap`, `LcauArchiveEngine`, `LcauNativeCodecSpi`):**
   - **Minimax Space and Non-LZ Framing:** Each `CRC-32C`-isolated chunk sub-block uses a single direct-access (`0-LZ`) frame choosing `argmin(MICRO_INLINE, CAUSAL_BITPACK, COLUMNAR_BITPACK)` with reserved bit `3` fail-closed `0` (mirroring `anvil-api-ADR-008`), and `LcauMetaPool` stores raw content-addressed `64`-entry `CRC-32C` pages with reserved `lenField` bit `31` fail-closed `0` (all LZ77 and Canonical Huffman code removed from `BitEntropyCodec`). Parametric AST roots (`OP_BOX_FILL`, `OP_RAY_STROKE`, `OP_PISTON_OSC`) encode `m`-event causal bursts in `O(log m)` bits (`O(log m / m)` relative to per-column compressors).
   - **Bounded Query I/O:** Sorted `6 B/entry` `ChunkMiniDirectory` (resident per segment) and `LCAX` `ChunkFilterDirectory` + `ActorToChunkIndex` enable single-`pread` positioned `FileChannel` reads over persistent read-only handles without scanning full region segments or unrelated chunks; `LcauZoneMap.ZoneTree` (`B = 16`) prunes `E` epochs in `O(log_16 E)` node visits; `lookupRecent` scans candidate epochs in reverse chronological order and halts after collecting `limit` events.
   - **Zero-Boxing SoA Ring Drain & Optional Native C11/SIMD Acceleration (`LcauNativeCodecSpi`, `goldleaf-ADR-028` ABI `4u`):** `RegionAuditRing#drainToSoa` drains packed primitive ring slots directly into reusable `SoaAuditBatch` arrays feeding `LcauArchiveEngine#appendRegionEpochSoa` -> `CausalAstCodec#encodeChunkBlockSoa` without per-event `AuditEvent` boxing. When `:GoldLeaf:folia-server` registers `GoldLeafLcauNativeCodecProvider` (gated by `native-accel.audit-codec` and `-Dgoldleaf.native.disable=true`), chunks with `> 8` events execute `gl_lcau_encode_chunk_soa` over non-critical FFM using bounded thread-confined off-heap slabs (released in `clearThreadLocalScratch()` and `GoldLeafAuditService` shutdown, `S-002`). Measured on `AVX2+BMI2` in `GoldLeafPitrAuditNativeParityBenchmarkTest` with byte-for-byte Java parity across `scalar` and `AVX2+BMI2` plus 8 concurrent threads: `256`-event survival chunk encode drops from `204.71 us` to `31.51 us` (`6.50x` speedup, `97.5%` heap allocation cut `25,499 -> 640 B/op`), `60,000`-event 384-chunk CPU encode reaches `7.76 ms` (`7.72M ev/s`, `3.64x` vs Java `28.25 ms`), and full disk-backed 24-epoch writes drop from `63.01 ms` to `25.38 ms` (`2.36M ev/s`, `2.48x` faster end-to-end).
   - **Measured Disk-Backed Results (`GoldLeafMinimaxDominanceProofTest`, exact canonical `SHA-256` parity across all workloads):**

| Workload | Events | `LCAU-Minimax` (`B/ev`) | Tuned `LowCardinality + Zstd(3)` (`B/ev`) | `Per-Col Zstd(3)` (`B/ev`) | `Per-Col LZ4` (`B/ev`) |
|---|---:|---:|---:|---:|---:|
| `CUBOID_BOX_FILL` | `1,024` | `0.09` | `0.33` | `0.52` | `0.60` |
| `PISTON_OSCILLATION` | `500` | `0.18` | `0.60` | `1.83` | `4.73` |
| `CAUSAL_STRUCTURED_MIX` | `688` | `0.36` | `0.91` | `1.84` | `3.62` |
| `REALISTIC_SURVIVAL_MIX` | `12,000` | `0.99` | `1.39` | `2.54` | `6.24` |
| `ADVERSARIAL_PURE_RANDOM` | `4,000` | `8.85` | `10.29` | `11.54` | `24.31` |
| `UNIQUE_HIGH_ENTROPY_TEXT` | `400` | `88.35` *(raw meta pages)* | `11.06` | `12.12` | `27.33` |
| `ULTRA_SPARSE_1EV_CHUNKS` | `64` | `27.75` | `4.75` | `9.02` | `9.72` |

   - **Query I/O and End-to-End Runtime Measurements (`GoldLeafMinimaxDominanceProofTest` & `GoldLeafProductionCodecEndToEndBenchmarkTest` Suite 3, uninstrumented single-fork JVM, `60,265` events across `24` epochs x `4` regions, `SHA-256 = 0dd723edc99f`):**
     - Single-chunk `/co i` seek inside a `128`-chunk (`31,832 B`) segment issues `1` positioned `pread` of `242 B` (`0.76%` of segment bytes); `LCAX` positioned chunk probe reads `1,848 B` of `134,332 B` (`1.38%`); inverted `ActorToChunkIndex` decodes `1/128` chunks (`0.77%` data bytes, `0.32%` sidecar bytes).
     - `30`-day `ZoneTree` over `E = 8,640` 5-minute epochs visits `36` summary nodes for both narrow time-window and full-30-day selective-chunk queries (vs `8,640` linear scans); reverse-chronological `lookupRecent(..., limit = 5)` across `10` epochs scans `1` segment.
     - Pure-Java Suite 3 warmed disk latency (uncompressed `meta.lcam` pages) vs `SQLite 3.51.2` (`49.7–52.2 us` `/co i`, `12,023–12,487 us` `r:50`, `886.8–924.8 us` `u:<actor>`, `4.37 MiB`) and `Tuned LC+Zstd(3) 8k` (`2,074–2,147 us` `/co i`, `863–889 us` `r:50`, `3,350–3,517 us` `u:<actor>`, `153.5 KiB`): `LCAU-Solo(NONE)` `136.5 KiB` (`21.40x` CR, `2.32 B/ev`, `93.8–118.2 us` `/co i`, `546.0–607.5 us` `u:<actor>` = `1.52x–1.62x` faster than SQLite); `LCAU-Solo(BLOOM_4B)` `221.8 KiB` (`7.89–9.16 ms` full decode = `12.6x–14.3x` vs SQLite, `106.6–108.5 us` `/co i` = `19.45x–19.79x` vs `LC+Zstd(3)`, `678.0–702.6 us` `r:50` = `17.73x–17.77x` vs SQLite, `689.5–716.6 us` `u:<actor>` = `1.29x` faster than SQLite, `2.05 M ev/s` sidecar rebuild); `LCAU-StateLinked(NONE)` `133.8 KiB` (`21.84x` CR, `2.27 B/ev`, `86.7–87.1 us` `/co i`, `850.0–903.0 us` `u:<actor>`); `LCAU-StateLinked(BLOOM)` `219.1 KiB` (`72.3–87.7 us` `/co i` = `24.5x–28.7x` vs `LC+Zstd(3)`, `927.7–953.8 us` `u:<actor>`). With `GoldLeafLcauNativeCodecProvider` active in `:GoldLeaf:folia-server`, 60k-event SoA disk writes run at `25.38 ms` (`2.36M ev/s`, faster than both `SQLite` `162.5 ms` and `Tuned LC+Zstd(3)` `38.8 ms`).
   - **Multi-Tier Physical Write-Amplification (`WAF`) Measurements (`scripts/bench_audit_wal_vs_lcau_waf.py`, `1,000,000` `REALISTIC_SMP` events, `24` epochs, `64` chunks, canonical `SHA-256 = 6126d23456bc29398cb8cee98c429774fb2392d38956801d8df0984b904e2d76`):**
     - Executed across three `btrfs` (`chattr +C` `nodatacow`, input fixture streamed from RAM `tmpfs`) hardware tiers on `fedora` (Linux `7.3.7-200.fc44.x86_64`, OpenJDK `21.0.13.1`, `api/anvil-api/build/libs/anvil-api-1.0.6.jar`): **NVMe SSD** (`Samsung SSD 9100 PRO 2TB`, `/dev/nvme0n1p3`, shared host root/home filesystem), **dedicated SATA SSD** (`Crucial MX500 500GB` / `CT500MX500SSD1`, `/dev/sdb2`), and **dedicated Spinning HDD RAID1** (`2x Toshiba MG07ACA14TE 7200 RPM`, `/dev/sdc3` + `/dev/sdd3`). Per-process `/proc/<pid>/io` `write_bytes` isolates benchmark writes identically across all three tiers; `/proc/diskstats` physical deltas are reported from the two dedicated idle devices (`SATA-MX500` and `HDD-RAID1`) because `nvme0n1` shares host OS root I/O.

| Architecture (`1,000,000` events) | Final Size (`B/ev`) | `syscw` (`sync` / `sfr`) | OS `write_bytes` (MiB, WAF vs `LCAU`) | `SATA-MX500` Phys W / R (MiB) | `HDD-RAID1` 1x (2x) Phys W / R (MiB) | Wall Time NVMe / SATA / HDD (`s`) | Peak Flush/Fold NVMe / SATA / HDD (`ms`) |
|---|---:|---:|---:|---:|---:|---:|---:|
| **`lcau_chunk_synced`** (`LcauArchiveEngine`) | `3.04 MiB` (`3.19`) | `97` (`97` / `0`) | `9.62-9.70` (`3.16x-3.19x`) | `20.14` / `7.03` | `11.14` (`22.27`) / `0.00` | `1.47` / `3.83` / `9.87` | `248.3` / `528.7` / `579.8` |
| `wal_50m_buffered_burst` (`< 30 s` unlink) | `5.76 MiB` (`6.04`) | `14,056` (`1` / `0`) | `53.48-53.54` (`17.59x-17.61x`) | `6.56` / `0.00` | `6.18` (`12.37`) / `0.00` | `2.17` / `2.14` / `2.24` | `1239.1` / `1268.8` / `1327.0` |
| `wal_50m_os_writeback_30s` (`vm.dirty_expire`) | `5.76 MiB` (`6.04`) | `14,056` (`1` / `25`) | `53.59-53.63` (`17.62x-17.64x`) | `55.34` / `47.97` | `54.34` (`108.67`) / `47.72` | `2.21` / `2.31` / `2.65` | `1244.4` / `1294.2` / `1588.7` |
| `wal_50m_durable_1m` (`fdatasync` @ `1 MiB`) | `5.76 MiB` (`6.04`) | `14,056` (`73` / `0`) | `56.02-56.05` (`18.42x-18.43x`) | `60.58` / `0.22` | `57.38` (`114.76`) / `0.11` | `2.45` / `2.41` / `8.88` | `1252.0` / `1169.0` / `1316.9` |
| `wal_50m_durable_64k` (`fdatasync` @ `64 KiB`) | `5.76 MiB` (`6.04`) | `14,056` (`793` / `0`) | `89.59-99.94` (`29.46x-32.86x`) | `149.86` / `0.78` | `98.41` (`196.83`) / `0.20` | `4.36` / `3.81` / `75.64` | `1273.4` / `1241.9` / `1368.1` |
| `sqlite_coreprotect_wal` (`5` tbl, `12` idx) | `80.59 MiB` (`84.50`) | `645,823` (`72` / `0`) | `600.34-600.50` (`197.43x-197.48x`) | `605.88` / `0.20` | `603.88` (`1207.76`) / `0.06` | `11.13` / `15.99` / `118.86` | `672.3` / `4216.6` / `9429.3` |

     - Key empirical findings (`logs/audit-wal-vs-lcau-waf/audit_wal_vs_lcau_waf_20261219_121836.{json,md}`): `lcau_chunk_synced` writes `9.62-9.70 MiB` at the OS layer with `0` WAL and `0.00 MiB` HDD fold readback (`5.5x` fewer OS bytes written than buffered `50 MB WAL + fold`, `5.8x-10.3x` fewer than durable WAL, and `62x` fewer than CoreProtect-schema SQLite). On dedicated drives, `wal_50m_buffered_burst` writes only `6.18-6.56 MiB` to media because the `50 MB` WAL is created and unlinked inside `~2.2 s` (`< 30 s` `vm.dirty_expire_centisecs`), whereas `wal_50m_os_writeback_30s` (simulated writeback + cache-eviction cold fold) records `54.34-55.34 MiB` dedicated physical writes (`17.87x-18.20x` vs `LCAU` final size) plus `47.72-47.97 MiB` of physical disk readback during the `1.24-1.59 s` fold stall.
     - **Un-Simulated `90 s` Real-Time Writeback Validation (`logs/audit-wal-vs-lcau-waf/audit_wal_vs_lcau_waf_20261219_124345.{json,md}`, host sysctls `vm.dirty_expire_centisecs = 3000`, `vm.dirty_writeback_centisecs = 1500`, `16 GiB` available RAM):** Pacing the same `1,000,000` events (`24` epochs) across `~87-88 s` real wall-clock time with `0` ingest `fsync`/`fdatasync`, `0` `sync_file_range`, and `0` `posix_fadvise` directly confirmed kernel writeback on both dedicated idle drives via `5 s` `/proc/diskstats` sampling:
       - **`wal_50m_realtime_buffered` (`1` final `fsync`, `0` `sync_file_range`):** `0.00 MiB` physical writes through `t = 25 s`, `0.03-0.05 MiB` at `t = 30 s`, jumping to `19.15 MiB` (SATA) / `18.62 MiB` single-mirror (`37.24 MiB` RAID1, HDD) at `t = 35 s` and `37.56 MiB` (SATA) / `37.52 MiB` (`75.05 MiB` RAID1, HDD) at `t = 70 s` before the fold started, finishing at **`44.84 MiB`** (`SATA-MX500`) and **`43.93 MiB`** single-mirror (**`87.85 MiB`** RAID1, `HDD-RAID1`) vs **`20.25 MiB`** (`SATA-MX500`, `7.89 MiB` OS) and **`10.61 MiB`** single-mirror (**`21.23 MiB`** RAID1, `7.87 MiB` OS) for `lcau_realtime_chunk_synced` (`2.2x` SATA and `4.1x` HDD more physical writes in `88 s`).
       - **Idle-RAM readback and `io_ms` optimization (post-fix `LcauArchiveEngine` + `GoldLeafAuditService`):** With `16 GiB` free RAM and no competing cache pressure, Linux kept clean copies of the flushed WAL pages in page cache, so real-time fold disk reads remained `0.12-0.20 MiB` (cold `47.72-47.97 MiB` readback occurs only when memory pressure or concurrent I/O evicts older WAL pages before fold). Meanwhile, the initial un-coalesced `LcauArchiveEngine` ran `97` separate `create + fsync(true) + rename` barriers (`4` per epoch across `.lcau`, `meta.lcam`, `.lcax`, and `zonemap.lcaz`), driving `8.22-8.50 s/disk` HDD `io_ms` and `2.77-3.59 s` SATA `io_ms`. Wiring `AuditConfig#flushBatchKb` (`1 MiB` coalesced `fdatasync`), dirty-tracking `LcauMetaPool`, dropping `fsync` on rebuildable `.lcax` sidecars (`AUDIT-03`), and debouncing per-chunk saves in `GoldLeafAuditService` cut `io_ms` and physical writes sharply (`logs/audit-wal-vs-lcau-waf/audit_wal_vs_lcau_waf_20261219_{131923,132305,132820}.json`):
         - **`lcau_chunk_synced` (24 epochs, post-fix, `30` `fdatasync`, `0` `fsync`):** `5.36-5.37 MiB` OS writes (`1.76x-1.77x` OS WAF), **`10.68 MiB`** phys writes / **`0.69 s`** `io_ms` / `1.83 s` wall on `SATA-MX500` (`-75%` busy time), **`6.61 MiB`** (`13.21 MiB` RAID1) / **`2.57 s/disk`** `io_ms` / `3.91 s` wall on `HDD-RAID1` (`-69%` busy time). On the `90 s` real-time cadence (`lcau_realtime_chunk_synced`), `SATA-MX500` dropped to **`12.52 MiB`** phys writes and **`1.06 s`** `io_ms` (`2.0x` less busy and `3.6x` fewer writes than un-fsynced `wal_50m_realtime_buffered`), while `HDD-RAID1` dropped to **`7.39 MiB`** (`14.78 MiB` RAID1) and **`2.57 s/disk`**.
         - **`lcau_ram_batched_1m` (`1 MiB` RAM-buffered batches, `7` `fdatasync`, `0` `fsync`):** **`2.82 MiB`** final size (`2.96 B/ev`), **`3.15-3.20 MiB`** OS writes (**`1.12x-1.13x`** OS WAF), **`4.42 MiB`** phys writes / **`0.79 s`** `io_ms` / `1.64 s` wall on `SATA-MX500` (`10.1x` fewer flash writes than `90 s` un-fsynced WAL), and **`3.64 MiB`** single-mirror (**`7.27 MiB`** RAID1) / **`0.71 s/disk`** `io_ms` / `1.72 s` wall on `HDD-RAID1` (`12.1x` fewer platter writes than `90 s` un-fsynced WAL, `8.6x` less busy than `1 MiB` durable WAL, and `166x` fewer writes than SQLite).
3. **`Gate 2..4` Static, Diff, and Hardware Acceptance:**
   - All 7 locks in `GoldLeaf/scripts/check_goldleaf_invariants.py`, `GoldLeaf/scripts/check_goldleaf_definitions.py`, and `scripts/lint_doc_register.py --check-prose` pass with zero errors.
   - Promote `REQ-GL-STOR-011` from `PLANNED` to `ACTIVE` in `REQUIREMENTS.md` and `TRACEABILITY.md`, and register static predicates in `INVARIANT_CONTRACTS.json`.

---

## References

- **Primary External Citations (verified in [`REFERENCES.md`](../REFERENCES.md)):**
  - B. H. Bloom, *"Space/Time Trade-offs in Hash Coding with Allowable Errors,"* *Communications of the ACM*, 13(7):422-426, 1970 ([DOI: 10.1145/362686.362692](https://doi.org/10.1145/362686.362692)) - Register-blocked sidecar Bloom filters (`LCAX-1.0`) and Zone Map `actorBloom64`/`materialBloom64`.
  - G. Castagnoli, S. Bräuer, & M. Herrmann, *"Optimization of Cyclic Redundancy-Check Codes with 24 and 32 Parity Bits,"* *IEEE Transactions on Communications*, 41(6):883-892, 1993 ([DOI: 10.1109/26.231911](https://doi.org/10.1109/26.231911)) & RFC 3385 / RFC 3720 - Chunk-granular `CRC-32C` slab and sidecar verification.
  - R. W. Hamming, *"Error Detecting and Error Correcting Codes,"* *Bell System Technical Journal*, 29(2):147-160, 1950 ([DOI: 10.1002/j.1538-7305.1950.tb00463.x](https://doi.org/10.1002/j.1538-7305.1950.tb00463.x)) & M. Y. Hsiao, *IBM J. Res. Develop.*, 14(4):395-401, 1970 - Extended Hamming `(72, 64)` `SEC-DED` Zone Map and mini-directory protection.
  - S. Chambi, D. Lemire, O. Kaser, & R. Godin, *"Better bitmap performance with Roaring bitmaps,"* *Software: Practice and Experience*, 46(5):709-719, 2016 ([DOI: 10.1002/spe.2325](https://doi.org/10.1002/spe.2325)) - Sparse octant/chunk occupancy sets.
  - G. M. Morton, *"A Computer Oriented Geodetic Data Base and a New Technique in File Sequencing,"* IBM Ltd., Ottawa, Canada, Mar. 1966 & J. Skilling, *"Programming the Hilbert curve,"* *AIP Conference Proceedings*, 707(1):381-387, 2004 ([DOI: 10.1063/1.1751381](https://doi.org/10.1063/1.1751381)) - Spatial locality ordering of chunk audit coordinates.
  - G. L. Steele Jr., D. Lea, & C. H. Flood, *"Fast Splittable Pseudorandom Number Generators,"* *ACM OOPSLA '14*, pp. 453-472, 2014 ([DOI: 10.1145/2660193.2660195](https://doi.org/10.1145/2660193.2660195)) - `SplitMix` 64-bit mixing for `contentHash64` and Bloom filter hash pairs.
  - M. Thompson, D. Farley, M. Barker, P. Gee, & A. Stewart, *"LMAX Disruptor: High Performance Alternative to Bounded Queues for Exchanging Data Between Concurrent Threads,"* May 2011 ([LMAX Disruptor](https://lmax-exchange.github.io/disruptor/disruptor.html)) - Zero-allocation pre-allocated primitive SPSC ring buffer (`RegionAuditRing`).
  - Y. Collet & M. Kucherawy (Ed.), [RFC 8878: Zstandard Compression and the `application/zstd` Media Type](https://www.rfc-editor.org/info/rfc8878), Feb. 2021 - Benchmarked as `Per-Col Zstd(3)` baseline and rejected for `LCAU-1.0` due to multi-chunk bit-rot blast radius and inferior compression vs Causal Action DAG lifting.
- **Related GoldLeaf ADRs:**
  - [`goldleaf-ADR-005`](goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md): Native `.lca` Format (`LCA-ICD-3.0`) Adoption Across Disk, Memory, and Network
  - [`goldleaf-ADR-006`](goldleaf-ADR-006-native-chunk-telemetry-and-execution-mask-spi.md): Native Chunk Telemetry and Execution Mask SPI (`ChunkTelemetryService` Layer 1 discovery pattern)
  - [`goldleaf-ADR-011`](goldleaf-ADR-011-folia-operational-ergonomics-and-region-context-watchdog-diagnostics.md): Folia Operational Ergonomics, Region-Context Watchdog Diagnostics, and Region-Safe Admin Commands
  - [`goldleaf-ADR-034`](goldleaf-ADR-034-disaggregated-sharded-storage-and-player-state-handoff.md): Disaggregated Sharded World Storage & Authoritative Player-State Handoff
  - [`goldleaf-ADR-036`](goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md): Spatially-Aware Load-Balanced Placement, Live Lease Transfers, Crowd Offload & Declustered RAID Redundancy
  - [`goldleaf-ADR-042`](goldleaf-ADR-042-elastic-sharding-hibernation-and-demand-redistribution.md): Elastic Sharding, Zero-Idle Hibernation, Proxy-Automated Wake, and 3-Axis Demand Redistribution
  - [`goldleaf-ADR-043`](goldleaf-ADR-043-always-on-host-storage-daemon-and-wal-raid-plane.md): Always-On Host Storage Daemon, Single-Segment Chunk-Delta WAL, and Decoupled LAN RAID Plane
  - [`goldleaf-ADR-044`](goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md): Default-Active Lock-Free Paper Plugin Compatibility & Engine-Managed Locality
  - [`goldleaf-ADR-050`](goldleaf-ADR-050-zero-alloc-connection-ring-and-vfs-extent-latched-lca-io.md): Zero-Allocation Bounded `Connection` Packet Ring Buffer and VFS Extent-Latched `.lca` Concurrent I/O
  - [`goldleaf-ADR-053`](goldleaf-ADR-053-static-memory-envelope-zero-full-gc-and-bounded-shard-capacity.md): Static-Memory Runtime Envelope, Zero-Full-GC Stillness SLO, and Bounded-Shard Capacity Knees
  - [`goldleaf-ADR-054`](goldleaf-ADR-054-lossless-4d-spatiotemporal-pitr-and-surgical-restore.md): Lossless 4D Spatiotemporal Point-in-Time Recovery (`.lcp`), Fault-Isolated Native Codecs, and Live Surgical Restore
  - [`goldleaf-ADR-056`](goldleaf-ADR-056-generalized-kinematic-telemetry-and-lag-compensated-context-spi.md): Generalized Kinematic Telemetry, Combat Rewind, and Local Voxel-Delta Context SPI (`KinematicTelemetryService`)
  - [`goldleaf-ADR-057`](goldleaf-ADR-057-lctk-spatiotemporal-kinematic-clip-format-and-virtual-replay.md): Zero-Zstd Spatiotemporal Kinematic Clip Format (`LCTK-ICD-1.0`), Trigger-Flushed Archival, and Packet-Only Virtual Replay
- **Monorepo Sibling Specifications and Empirical Benchmarks (provenance references):**
  - `api/anvil-api/src/test/java/io/github/dailystruggle/anvil/GoldLeafPitrAuditBenchmarkTest.java` (5-proof zero-Zstd `LCAU` vs `Per-Col Zstd(3)` / `LZ4` + Bloom/Exact skip benchmark)
  - `api/anvil-api/src/test/java/io/github/dailystruggle/anvil/GoldLeafCausalAstStorageBenchmarkTest.java` (Verified empirical prototype for `MerkleOctantPitrArchive`, `CausalAstAuditArchive` Solo + State-Linked, conflict-aware `undoCause`, and `SplitPlaneSidecar` zero-loss fallback + rebuild)
  - `scripts/bench_pitr_audit_sqlite.py` (Cross-language Python verifier and 5-table CoreProtect-schema SQLite 3.51 benchmark)
  - `scripts/bench_audit_wal_vs_lcau_waf.py` (Head-to-head 6-arm audit storage WAF benchmark comparing production `LcauArchiveEngine`, `50 MB WAL + Zstd(3) Fold` across 4 durability/writeback policies, and CoreProtect-schema SQLite 3.51 on NVMe, SATA SSD, and Spinning HDD RAID1)
  - `corpus-atlas/docs/adr/corpus-atlas-ADR-009-dual-regime-corpus-compiler-multi-facet-evidence-and-split-plane-isolation.md` & `corpus-atlas/docs/adr/corpus-atlas-ADR-010-tri-regime-temporal-stream-compiler-multi-lens-auditing-and-federated-interop.md` (Split-plane index isolation and causal AST temporal stream compiler precedents)
  - `leaf-video/docs/adr/leaf-video-ADR-003-spatiotemporal-database-decode-map-and-causal-compaction.md` (Content-addressed spatiotemporal pool and causal look-back deduplication)
