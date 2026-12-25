# goldleaf-ADR-057: Zero-Zstd Spatiotemporal Kinematic Clip Data Plane (`LCTK-ICD-1.0`), Trigger-Flushed Archival, and Plugin-Owned Replay Boundary

- **Status:** Accepted (Core Data Plane + Plugin-Owned Replay Playback)
- **Date:** 2026-12-20
- **Governing Context:** `GoldLeaf` (`:GoldLeaf:folia-api`, `:GoldLeaf:folia-server`, `:GoldLeaf:storage-daemon`, `:GoldLeaf:sharding-common`), `api/anvil-api` (`SUBSTRATE-ICD-1.0`, `anvil-api-ADR-009`, Java 17), `anvil-api-ADR-003`, `anvil-api-ADR-007`, `goldleaf-ADR-005`, `goldleaf-ADR-006`, `goldleaf-ADR-036`, `goldleaf-ADR-042`, `goldleaf-ADR-043`, `goldleaf-ADR-053`, `goldleaf-ADR-054`, `goldleaf-ADR-055`, `goldleaf-ADR-056`, `goldleaf-ADR-058`, `GL-PATCH-001`, `REQ-GL-ARCH-002`, `S-001`, `S-002`, `S-004`, `S-005`, `S-007`, `F-001..F-003`.

---

## Context

### 1. Separating Zero-Copy Server Data Production from Plugin-Owned Replay Action

Competitive PvP servers, moderation teams, anticheat operators, and behavioral-forensics pipelines (`LeafSleuth`, `goldleaf-ADR-056`) need bounded, inspectable spatiotemporal recordings of combat exchanges, movement anomalies, and arena matches. Dividing this problem requires separating **data production** from **replay playback**:

1. **Why the Clip Data Format and Archival Belong in the Server/SDK Data Plane:** External plugins cannot efficiently produce `L_inf = 0` off-heap Bitpacked SoA clips (`LCTK-ICD-1.0`) through Bukkit event listeners or external Netty injection without heap allocation churn, per-event object boxing, event chaining, and chunk duplication. Because GoldLeaf already owns Tier 0 off-heap `ActorKinematicRing` / `CombatExchangeRing` slabs (`goldleaf-ADR-056`), `.lcp` Merkle octants (`goldleaf-ADR-054`), `LCAU` causal action logs (`goldleaf-ADR-055`), and `S_storage` `GWAL` (`goldleaf-ADR-043` / `goldleaf-ADR-058` `SUB-05`), compacting sealed `64`-tick off-heap slabs directly into `.lctk` files off-tick avoids event chaining entirely and keeps untriggered gameplay at `0 B/day` disk wear.
2. **Why the Replay Action (Playback Theater & Rendering) Belongs in External Plugins:** In-game replay playback (virtual spectator theaters, `ClientboundSetCameraPacket` POV camera locking, tab-list `listed = false` profile tricks, Bedrock/Geyser viewer degradation, crash-recovery return anchors, playerdata save suppression, staff forensic overlays, `/clips play` commands, and playback UI) is an application-layer concern tied to Minecraft `26.x` client packet quirks and server-specific UX. Owning replay execution inside `:GoldLeaf:folia-server` adds packet-maintenance burden to the server fork.
3. **Proof-of-Viability Discipline:** GoldLeaf's replay playback responsibility is strictly to **supply the direct-readable `.lctk` clip data plane + `WorldHistoryService` + `KinematicTelemetryService` + reserved disjoint virtual entity IDs (`[0x7000_0000, 0x7FFF_FFFE]`) and prove via a minimal standalone plugin** that full in-game replay playback can be built externally against `:GoldLeaf:folia-api` and standard Paper APIs with zero NMS reflection.

### 2. Positive Scope Boundaries

This ADR specifies:
- **Core Data Plane (`api/anvil-api`, `:GoldLeaf:folia-server`, `:GoldLeaf:storage-daemon`, `LCTK-01..06`):**
  - Pure Java 17 zero-Zstd, direct-readable `LCTK-ICD-1.0` binary container specification, closed-form FoR + fixed-width bitpacked SoA GOPs (`LctkOffHeapGopView`), 64-bit `POPCNT` sparse rank bitmaps, `SEC-DED` clip directory, verbatim zero-copy `.lcp` + `LCAU` `bake-on-pin` (`LctkClipBaker`), and zero-allocation read-only `LctkClipReader` / `LctkPlaybackCursor` scrubber in `api/anvil-api` (`io.github.dailystruggle.anvil.kinematics.lctk`).
  - Server-native trigger-flushed off-tick archival (`GoldLeafClipArchiveService`), overlap coalescing (`goldleaf-ADR-056` `KTELEM-06`), dual-host `S_storage` persistence (`GWAL` `0x04` `DaemonClipGopStagingSink` / `DaemonClipArchiver`), multi-shard clip fragment stitching over `LshdHistoryRpcCodec` (`0x27` `0x09`/`0x0A`, `0x28` `0x09`/`0x0A`), data-only `/goldleaf history clips` admin commands (`list|info|record|pin|unpin|export|purge`), offline `LcaHistoryCli` (`--goldleaf-history clips ...`), and read-only clip data access on `:GoldLeaf:folia-api` (`KinematicTelemetryService#listClipsAsync`, `openClipDataAsync`, `pinClipAsync`).
- **Plugin-Owned Replay Playback Boundary (`LCTK-07`):**
  - Explicit exclusion of `ReplayPlaybackService`, `GoldLeafReplayTheaterService`, `ReplayViewerSession`, `PreTheaterReturnAnchorStore`, `inVirtualTheater` playerdata save suppression, `ForensicOverlayRenderer`, core replay `VirtualActorPacketEmitter` theater sessions, and `/goldleaf history clips play|stop` commands from GoldLeaf server core.
  - Core reservation of disjoint virtual entity IDs **`[0x7000_0000, 0x7FFF_FFFE]`** (disjoint from `ServerLevel` IDs and [`goldleaf-ADR-036`](goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md)'s `[0x4000_0000, 0x6FFF_FFFF]` cross-shard replica IDs) plus a minimal external proof-of-viability playback plugin acceptance gate.

Real-time Tier 0 in-RAM capture, hitbox rewind, `LocalVoxelDeltaView`, and `requestClip` trigger coalescing remain governed by companion [`goldleaf-ADR-056`](goldleaf-ADR-056-generalized-kinematic-telemetry-and-lag-compensated-context-spi.md).

---

## Decision

GoldLeaf standardizes the **Zero-Zstd Spatiotemporal Kinematic Clip Data Plane (`LCTK-ICD-1.0`, `.lctk`)** and **Dual-Host Trigger-Flushed Clip Archival** inside `api/anvil-api`, `:GoldLeaf:folia-server`, and `:GoldLeaf:storage-daemon`, while establishing a **Plugin-Owned Replay Playback Boundary** governed by invariants **`LCTK-01` through `LCTK-07`**.

### 1. Normative Invariants (`LCTK-01..07`)

1. **`LCTK-01` (Zero-Zstd Direct-Readable Bitpacked SoA Columns, Dual Fidelity Modes, and Extensible Track Registry):**
   - Both `LCTK-ICD-1.0` data GOPs and control directories shall prohibit Zstd (`RFC 8878`), Zlib/Deflate solid streams, LZ4 solid blocks, external trained dictionaries, and sequential variable-length bitstreams (Golomb-Rice, RLE, recurrent delta chains) that require scanning ticks `0..i-1` to read tick `i`.
   - Each clip shall declare `fidelityMode`: `QUANTIZED_REPLAY` (`1/4096` block = `0.244 mm` quantized positions + 16-bit rotations + sparse visual/combat/projectile tracks) or `LOSSLESS_FORENSIC` (adds `TRACK_POSE_EXACT_RESIDUAL` and exact IEEE-754 rotation residuals guaranteeing `L_inf = 0` bit-exact round-trip parity for anticheat physics and mouse-GCD analysis).
   - `TRACK_POSE_3D` shall use closed-form quadratic/linear Frame-of-Reference (FoR) + fixed-width bitpacked signed residuals (`(p0: i32, v0: i24, a0: i16)` in `Q12` and per-axis fixed bit-widths `bitsX/Y/Z in [0..32]`), serving random tick `i` in `O(1)` directly from off-heap bytes.
   - `TRACK_POSE_EXACT_RESIDUAL`, `TRACK_ROTATION_GCD`, and `TRACK_INPUT_STATE` shall use 64-bit `POPCNT` rank bitmaps (`posResidualMask64`, `nonGcdMask64`, `changeMask64`) + dense little-endian tables for `O(1)` direct access (`0 B` residual tables when positions lie on `Q12` or mouse input obeys GCD), and sparse event tracks (`0x05..0x09`, including verbatim `CombatExchange80B`) shall use aligned record arrays indexed by `eventTickMask64` + `u16` prefix counts; unknown extension tracks (`0x10..0x7F`) shall carry explicit byte-length prefixes (`S-004`).
2. **`LCTK-02` (Power-of-Two Direct-Readable `256 B`-Aligned GOPs, `O(1)` Zero-Decode Reading, and `CRC-32C` / `SEC-DED` Fault Isolation):**
   - Every clip shall partition time into power-of-two, self-contained GOPs (`gop-ticks` in `{32, 64}`, default `64` ticks = `3.2 s`), each aligned to `256 B` with magic `"LCGP"` and hardware `CRC-32C`, wrapped directly by `LctkOffHeapGopView` (`0` decode scratch buffers on forward, reverse, or random tick reads) and carrying a GOP Keyframe Net-Block-Delta Index for `O(changedArenaBlocks)` random jumps.
   - The file header (`"LCTK"`), duplicated head/tail `ClipDirectory` (`"LCDI"`), and `ChapterIndex` entries shall carry Extended Hamming `(72, 64)` `SEC-DED` parity (`SUBSTRATE-ICD-1.0` section 3.1). `ActorManifest` shall use `"LCAC"` (resolving the `"LCAM"` collision with `LcauMetaPool`). A 1-bit pointer flip repairs in place via `SEC-DED`; a payload fault quarantines only the intersecting GOP(s) (`S-004`).
3. **`LCTK-03` (Server-Native Trigger-Flushed Archival Without Event Chaining and Bounded NVMe TBW):**
   - Default policy (`history.clips.recording-mode = "triggered"`) shall write `0 B/day` for benign untriggered gameplay; sealed `64`-tick Tier 0 off-heap slabs flush directly off-tick when a `ClipTriggerRequest` fires via `KinematicTelemetryService#requestClip` (`goldleaf-ADR-056` `KTELEM-06`), with zero Bukkit event chaining and zero heap `byte[]` staging copies (`S-005`).
   - Opt-in `recording-mode = "policy-continuous"` scoped to explicit world/arena bounds shall require non-zero `max-archive-gb` and `max-write-mbps` ceilings and fail closed if unbounded (`S-004`).
   - All `.lctk` flushes shall coalesce `fdatasync` through `S_storage` (`flush-batch-kb >= 256`, default `1024`), enforce `max-archive-gb` (default `16`) and `max-write-mbps` (default `8`), and unlink expired auto-clips in `O(1)`.
4. **`LCTK-04` (Decoupled World Linkage, Verbatim Zero-Copy Bake-on-Pin, and Sub-Epoch PITR Contract):**
   - Auto-captured clips shall default to `worldMode = LINKED`, referencing [`goldleaf-ADR-054`](goldleaf-ADR-054-lossless-4d-spatiotemporal-pitr-and-surgical-restore.md) (`.lcp`) and [`goldleaf-ADR-055`](goldleaf-ADR-055-causal-ast-attributed-audit-and-split-plane-sidecar-index.md) (`LCAU`) by pointer (`0 B` chunk duplication) plus any unflushed `RegionAuditRing` deltas in `TRACK_WORLD_DELTA_INLINE`.
   - Pinning or exporting a clip runs an off-tick `LctkClipBaker` pass copying verified `.lcp` `"LCPB"` slabs (`<= max-bake-chunk-radius`, default `3`, capped at `8`) and `[t_start, t_end]` `LCAU` sub-blocks verbatim via direct off-heap gather writes / `FileChannel#transferTo` into a portable `BAKED_SELF_CONTAINED` `.lctk` decoupled from world-history retention rollover (`anvil-api-ADR-007`).
5. **`LCTK-05` (Dual-Host `S_storage` Ownership and Multi-Shard Clip Stitching over `0x27`/`0x28`):**
   - `LctkArchiveEngine`, `LctkOffHeapGopView`, `LctkForBitPacker`, `LctkClipReader`, `LctkClipBaker`, and `LctkPlaybackCursor` shall live in `api/anvil-api` (pure Java 17, MIT, zero Folia/Paper/NMS imports), shared identically by standalone `GoldLeafClipArchiveService` and clustered `:GoldLeaf:storage-daemon` (`S_storage`, `.goldleaf-storage.lock`, `GWAL` `0x04` `DaemonClipGopStagingSink` -> `DaemonClipArchiver`).
   - Multi-shard clip listing, fetching, and mid-clip shard-transfer fragment stitching shall reuse authenticated `LshdHistoryRpcCodec` / `DaemonHistoryWireCodec` (`0x27` `HQ_OP_CLIP_LIST` `0x09`/`0x89`, `HQ_OP_CLIP_FETCH` `0x0A`/`0x8A`; `0x28` `HA_OP_CLIP_FRAGMENT_SHIP` `0x09`/`0x89`, `HA_OP_CLIP_MAINT` `0x0A`/`0x8A`, disjoint from `0x06` `HA_OP_WAL_APPEND` and `0x08` `HA_OP_DEMOTE_REGION`) with zero compute wakes while shards are `HIBERNATED` (`goldleaf-ADR-042`).
6. **`LCTK-06` (Data-Only Admin/CLI Surface and Read-Only Plugin Clip Data Access):**
   - Core `/goldleaf history clips` commands (`goldleaf.history.clips.*`, `S-007` messages) shall be strictly data-management operations: `list|info|record|pin|unpin|export|purge` (no in-game `play`/`stop` replay commands in core).
   - Offline `LcaHistoryCli` (`--goldleaf-history clips ...`) in `api/anvil-api` shall support `list`, `inspect`, `verify` (exiting nonzero on any fault, `S-004`), `bake`, `heal` (non-mutating single-GOP quarantine), and `export [--format jsonl|csv] [--anonymize]`.
   - `:GoldLeaf:folia-api` shall expose read-only clip data access (`listClipsAsync`, `openClipDataAsync`, `pinClipAsync`) free of GoldLeaf branding (`GL-PATCH-001`, `REQ-GL-ARCH-002`) so external replay, anticheat, and forensic plugins read server-produced `.lctk` tracks directly off-tick without event chaining or file-path scraping.
7. **`LCTK-07` (Plugin-Owned Replay Playback Boundary, Disjoint Virtual Entity IDs, and Proof-of-Viability Gate):**
   - In-game replay execution is **not** GoldLeaf server core's responsibility: `:GoldLeaf:folia-server` and `:GoldLeaf:folia-api` shall not ship `ReplayPlaybackService`, `GoldLeafReplayTheaterService`, `ReplayViewerSession`, `PreTheaterReturnAnchorStore`, `inVirtualTheater` playerdata save suppression, `ForensicOverlayRenderer`, or core replay `VirtualActorPacketEmitter` theater sessions.
   - GoldLeaf core shall reserve the disjoint virtual entity ID range **`[0x7000_0000, 0x7FFF_FFFE]`** (disjoint from `ServerLevel` entity IDs and `[0x4000_0000, 0x6FFF_FFFF]` cross-shard replica IDs, `S-001`), expose `ActorMetadata#clientFlags` (`CLIENT_FLAG_BEDROCK_GEYSER`, `goldleaf-ADR-056` `KTELEM-09`), and provide only the minimal stateless Layer 1 packet-emission primitive (`io.papermc.paper.telemetry.VirtualActorPacketService` / `GoldLeafVirtualActorPacketService`, restricted strictly to `[0x7000_0000, 0x7FFF_FFFE]` with zero world mutation and `S-002` disconnect teardown) covering virtual player and non-player entity spawns, movement/head look, pose metadata, main/off-hand swing and crit animations, hurt flash, equipment slots, and POV camera targeting without NMS or `PacketEvents`.
   - Acceptance of `goldleaf-ADR-057` includes the minimal zero-NMS proof fixture (`PluginReplayProofAcceptanceTest`), the headless MC `26.3` wire-codec virtual client replication suite (`ReplayWireClientReplicationTest`), and the standalone sibling plugin `:GoldLeaf:goldleaf-replay` (`GoldLeafReplayPlugin`, `ReplaySessionController`, `ReplayHotbarController`, `ModeratorReplayCommand`, packaged as a self-contained `pluginJar` bundling `:anvil-api` and compiled strictly against `:GoldLeaf:folia-api` and `:anvil-api` with zero NMS, zero `:folia-server` imports, and zero `PacketEvents`) proving moderator X-ray/bot tunnel replay (`WorldHistoryService` with automatic overlapping `.lctk` kinematic stitching), fine look-based combat `.lctk` replay, clickable clip listing, and PDC-guarded hotbar scrubber controls externally.

---

### 2. `LCTK-ICD-1.0` Binary Container Specification (`api/anvil-api`)

```text
+===================================================================================+
| File Header ("LCTK", 256 B aligned, Extended Hamming (72,64) SEC-DED + CRC-32C)   |
|   magic=0x4C43544B | formatVersion=0x0001 | fidelityMode | worldMode | flags32    |
|   clipId(UUIDv7:128b) | originNodeId | leaseEpoch | startWallMs | endWallMs       |
|   gopTicks(64 in {32,64}) | actorCount | trackMask64 | worldLinkDescriptorOffset  |
+-----------------------------------------------------------------------------------+
| Actor Manifest Slab ("LCAC", 256 B aligned, CRC-32C; SUBSTRATE-ICD-1.0 magic)       |
|   O(1) Header Directory: u32 actorOffset[actorCount]                              |
|   Per actorSlotId: uuid(128b), actorKind, displayName, clientProtocolVersion,     |
|                    clientFlags(ADR-056), signedTextureProperty,                 |
|                    initialEquipment[6], initialPotionMask, sensitivityGcdFloat    |
+-----------------------------------------------------------------------------------+
| World Link / Optional Baked Arena Slab ("LCWL" / "LCWB", 256 B aligned, CRC-32C)  |
|   LINKED: (worldId, chunkBounds, adr054EpochId, adr055Span, mutationSeqRange)     |
|   BAKED_SELF_CONTAINED: verbatim zero-copy .lcp "LCPB" slabs (3x3..5x5 arena)     |
|                         + verbatim LCAU [t_start, t_end] chunk sub-blocks         |
+-----------------------------------------------------------------------------------+
| GOP Stream (N x direct-readable off-heap "LCGP" SoA slabs, 256 B + CRC-32C)       |
|   GOP k [startTick .. startTick + gopTicks - 1] (wrapped by LctkOffHeapGopView):  |
|     - Keyframe Header: visual/equip snapshot, active projectiles, ADR-055 offset, |
|                        GOP Net-Block-Delta Index (O(changedBlocks) random jump),  |
|                        fixed per-track column byte offsets                        |
|     - Track 0x01 TRACK_POSE_3D: quadratic/linear FoR (p0,v0,a0) + fixed bitpack   |
|     - Track 0x02 TRACK_POSE_EXACT_RESIDUAL: posResidualMask64 + dense POPCNT tbl  |
|     - Track 0x03 TRACK_ROTATION_GCD: bitpacked k_i + nonGcdMask64 + dense float[] |
|     - Track 0x04 TRACK_INPUT_STATE: changeMask64 + dense long[] + linear FoR ns   |
|     - Track 0x05 TRACK_COMBAT_EXCHANGE: combatTickMask64 + verbatim 80B structs   |
|     - Track 0x06 TRACK_VISUAL_DIFF: tickMask64 + aligned equip/pose/potion recs   |
|     - Track 0x07 TRACK_BALLISTIC_TRAJECTORY: tickMask64 + spawn(pos,vel)/impact   |
|     - Track 0x08 TRACK_WORLD_DELTA_INLINE: tickMask64 + aligned PackedVoxelOp     |
|     - Track 0x09 TRACK_ANNOTATION_MARKER: tickMask64 + aligned flag/kill markers  |
|     - Track 0x10..0x7F TRACK_EXT_*: length-prefixed consumer extension tracks     |
+-----------------------------------------------------------------------------------+
| Duplicated Tail ClipDirectory & ChapterIndex ("LCDI", 256 B aligned, SEC-DED)     |
|   GOP[0..N-1] -> (byteOffset, byteLen, startTick, endTick, gopCrc32c)             |
|   ChapterMarkers[0..M-1] -> (tick, gopIndex, markerKind, actorSlotId, tagId)      |
+===================================================================================+
```

#### Projected Storage, Random-Access & SSD Write Envelope (Design Targets for `Gate 1` / `Gate 10` Verification)

| Scenario | Projected Direct-Readable Footprint | Comparison vs. Unconditional `20 Hz` Raw Logging |
|---|---:|---|
| Single actor kinematic SoA columns (`QUANTIZED_REPLAY`) | `~3..7 B/tick` (`60..140 B/s`) | `~7x..16x` smaller than raw `48 B/frame`; `0 B` decode scratch per viewer |
| Single actor forensic SoA columns (`LOSSLESS_FORENSIC`, legitimate GCD mouse) | `~5..10 B/tick` (`100..200 B/s`) | `L_inf = 0` bit-exact IEEE-754 parity; `O(1)` direct random read (`< 1 us`) |
| `1v1` 3-minute PvP duel (`3,600` ticks, `LINKED` world pointer) | `~45..75 KiB` | `0 B` chunk duplication; `1,000` duels/day = `~55..80 MB/day` (`< 3.5%` of `ADR-043` `2.69 GB/day` chunk WAL) |
| `10v10` 5-minute team fight (`6,000` ticks, `LINKED`) | `~420..680 KiB` | Shared multi-actor clip (zero per-player clip duplication) |
| Pinned `1v1` duel after zero-copy `bake-on-pin` (`3x3..5x5` arena `.lcp` slabs + deltas) | `~150..450 KiB` | Portable standalone file copied via `transferTo`/gather writes, decoupled from `ADR-054` rollover |

---

### 3. Configuration Surface (Data Plane Only: `config/goldleaf.yml` & `storage-daemon.toml`)

```yaml
history:
  clips:
    enabled: false                          # Default off; requires telemetry.kinematics.enabled = true for capture
    recording-mode: "triggered"             # triggered | policy-continuous
    default-fidelity: "lossless-forensic"   # quantized-replay | lossless-forensic
    default-world-mode: "linked"            # linked | baked-on-capture
    gop-ticks: 64                           # Power-of-two in {32, 64} (64 ticks = 3.2 s; native 64b POPCNT bitmaps)
    retention-days: 7                       # Auto-clip retention in [1, 365]; pinned clips exempt up to pinned cap
    pinned-retention-days: 90               # In [1, 3650]
    max-archive-gb: 16                      # Hard disk cap >= 1
    max-write-mbps: 8                       # Off-tick write token bucket >= 1
    flush-batch-kb: 1024                    # >= 256 KiB coalesced fdatasync (ADR-043 E3-A WAF guard)
    max-bake-chunk-radius: 3                # In [1, 8] (3 => 7x7 chunk arena bake)
```

```toml
# storage-daemon.toml (Clustered Host-Daemon Extension to goldleaf-ADR-043)
[history.clips]
enabled = false
archive-root = "history/clips"              # Under <storage-root>/history/clips/
max-archive-gb = 16
max-write-mbps = 8
flush-batch-kb = 1024
retention-days = 7
pinned-retention-days = 90
```

Fail-closed validation bounds (`S-004`): `flush-batch-kb >= 256`, `gop-ticks` in `{32, 64}`, `retention-days` in `[1, 365]`, `pinned-retention-days` in `[1, 3650]`, `max-archive-gb >= 1`, `max-write-mbps >= 1`, `max-bake-chunk-radius` in `[1, 8]`, and dual-writer lock fencing against `.goldleaf-storage.lock`. No `history.clips.playback.*` block exists in core `goldleaf.yml`.

---

### 4. Core Data Plane vs. Plugin Playback Responsibility Matrix

| Concern | GoldLeaf Server Core & `api/anvil-api` (Data Plane, Zero Event Chaining) | External Replay Plugin (Proven via Minimal Proof Plugin) |
|---|---|---|
| **Capture & Trigger Archival** | `KinematicTelemetryService` off-heap Tier 0 slabs + `requestClip` coalescing (`goldleaf-ADR-056`) -> `GoldLeafClipArchiveService` / `DaemonClipArchiver` (`GWAL` `0x04`) | Deciding domain-specific trigger policies (e.g., PvP duel start/end, anticheat VL threshold, staff `/record`) |
| **Clip Codec & World Bake** | `api/anvil-api` `LctkFormat`, `LctkOffHeapGopView`, `LctkForBitPacker`, `LctkClipWriter`, `LctkClipReader`, `LctkClipBaker`, `LctkArchiveEngine`, `LctkPlaybackCursor`, offline `LcaHistoryCli clips` | Reading `.lctk` frames and linked `WorldHistoryService` terrain via `:GoldLeaf:folia-api` + `LctkClipReader` |
| **Virtual Replay Action & UX** | Reserved disjoint virtual entity ID range `[0x7000_0000, 0x7FFF_FFFE]` + `ActorMetadata#clientFlags` (`CLIENT_FLAG_BEDROCK_GEYSER`) | Packet-only virtual actor rendering, spectator theater or ghost overlay, player return anchors, POV camera locking, scrubbing controls, forensic overlays, Bedrock policy, `/play` commands, and UI |

---

### 5. Invariants & Requirements

| Req ID | Invariant (`shall` / `shall not`) | Locked Default / Bound | Verification Test(s) |
|---|---|---|---|
| `REQ-GL-STOR-012` | Opt-in zero-Zstd direct-readable `LCTK-ICD-1.0` spatiotemporal kinematic clip data plane (`api/anvil-api` + `:GoldLeaf:folia-server` + `:GoldLeaf:storage-daemon`) shall prohibit Zstd/Zlib/LZ4 solid blocks, external dictionaries, and sequential variable-length decode bitstreams, support `QUANTIZED_REPLAY` and `L_inf = 0` `LOSSLESS_FORENSIC` modes via power-of-two (`{32, 64}`-tick, default `64`) `256 B`-aligned `CRC-32C` off-heap Bitpacked SoA GOPs (`LctkOffHeapGopView`, `"LCAC"` manifest, `POPCNT` rank bitmaps, verbatim `CombatExchange80B`, `TRACK_EXT_*`, GOP Net-Block-Delta Index) and duplicated `SEC-DED` `"LCDI"` directories (`O(1)` zero-decode reads, single-GOP quarantine), flush triggered clips directly from Tier 0 off-heap slabs off-tick via `S_storage` (`GWAL` `0x04`, `0x27`/`0x28` multi-shard stitching, zero Bukkit event chaining), support pointer-linked `ADR-054`/`055` terrain with verbatim zero-copy `bake-on-pin`, expose data-only `/goldleaf history clips`, offline `--goldleaf-history clips`, and read-only `:GoldLeaf:folia-api` clip data access, while excluding all in-game replay playback (virtual spectator theater, `ReplayPlaybackService`, return anchors, forensic overlays, playback UI) from GoldLeaf server core, reserving `[0x7000_0000, 0x7FFF_FFFE]` for external plugins, and proving playback viability via a minimal standalone plugin with zero NMS reflection (`LCTK-01..07`). | `history.clips.enabled = false`, `recording-mode = "triggered"`, `default-fidelity = "lossless-forensic"`, `gop-ticks = 64` (`{32, 64}`), `max-archive-gb = 16`, `max-write-mbps = 8`, `flush-batch-kb = 1024` (`>= 256`), `max-bake-chunk-radius = 3` (`[1, 8]`), reserved virtual IDs `[0x7000_0000, 0x7FFF_FFFE]` | `LctkCodecParityAndFaultIsolationTest`, `LctkGcdRotationForensicTest`, `LctkClipBakerAndSubEpochTest`, `LctkPlaybackScrubTest`, `LcaHistoryCliClipsTest`, `DaemonMultiplexedGwalTest`, `PluginReplayProofAcceptanceTest` *(planned)* |

---

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Force Plugins to Capture Clip Data via Bukkit Events or External Netty Injection** | Introduces tick-thread event-listener allocation churn, event chaining, missing `arrivalNanoTime`/hitbox-rewind context, and full chunk duplication; the server data plane can compact Tier 0 off-heap slabs directly into `.lctk` off-tick with zero heap staging copies (`LCTK-01`, `LCTK-03`). |
| **Build Full In-Game Replay Playback & Virtual Spectator Theater Inside `:GoldLeaf:folia-server`** | Pulls Minecraft `26.x` packet-protocol churn (`ClientboundSetCameraPacket`, `listed = false` tab-list tricks, Bedrock/Geyser viewer handling), crash-safe spectator return anchors, and playback UX into the server fork for an application-layer concern that plugins own better (`LCTK-07`). |
| **Record Raw `Clientbound*Packet` Streams Inside Zlib/Zstd Replay Files** | Breaks across Minecraft `26.x` protocol upgrades, duplicates full chunk payloads per clip, prevents `O(1)` reverse scrubbing, and couples entire clips inside one LZ77/FSE corruption blast radius (`LCTK-01`, `LCTK-02`). |
| **Use Sequential Variable-Length Codecs (2nd-Order Golomb-Rice, RLE/XOR Bitstreams)** | Forces sequential bit-scanning from tick `0..i` and per-viewer decoded frame scratch buffers on every seek, violating direct-readable off-heap storage parity (`anvil-api-ADR-003`, `anvil-api-ADR-007`). |

---

## Consequences

- **Positive:**
  - Produces `L_inf = 0` direct-readable `.lctk` kinematic/combat clip data directly from Tier 0 off-heap slabs with zero Bukkit event chaining, `0 B/day` untriggered disk wear, and verbatim zero-copy `bake-on-pin` world linkage.
  - Keeps `:GoldLeaf:folia-server`, `:GoldLeaf:folia-api`, and `:GoldLeaf:storage-daemon` free of replay theater maintenance, client packet-version coupling, crash-recovery spectator anchors, and playback UX sprawl.
  - Gives external replay, moderation, and anticheat plugins a fast, protocol-independent `.lctk` data source plus a collision-free `[0x7000_0000, 0x7FFF_FFFE]` virtual entity ID space.
- **Negative / Trade-offs:**
  - Server operators wanting in-game replay playback install an external replay plugin consuming GoldLeaf's `.lctk` clip data API rather than running a built-in `/goldleaf history clips play` command.
  - External playback plugins own spectator theater teardown, pre-theater return anchors, and Bedrock degradation policy.

---

## Verification & Acceptance Plan

Implementation of `goldleaf-ADR-057` shall satisfy these gates (`REQ-GL-STOR-012`) before promotion from `Proposed` to `Accepted`:

1. **`Gate 1` Core Data Plane, Codec Parity, and Fault-Isolation Tests:**
   - `LctkCodecParityAndFaultIsolationTest`, `LctkGcdRotationForensicTest`, `LctkClipBakerAndSubEpochTest`, `LctkPlaybackScrubTest`, and `LcaHistoryCliClipsTest` (`api/anvil-api`): Bit-exact `L_inf = 0` round-trip, `0 B` decode scratch on `LctkOffHeapGopView` `O(1)` random tick reads, zero Zstd/Zlib/LZ4 magic bytes, `"LCAC"` manifest uniqueness, `SEC-DED` directory repair, single-GOP `CRC-32C` quarantine, verbatim zero-copy `bake-on-pin`, and offline CLI `list|inspect|verify|bake|heal|export --anonymize`.
   - `DaemonMultiplexedGwalTest` + `DaemonClipArchiverTest` (`:GoldLeaf:storage-daemon`): `GWAL` `0x04` ingest, single-writer `.goldleaf-storage.lock` fencing, and `0x27`/`0x28` (`0x09`/`0x0A`) multi-shard fragment shipping/stitching/maintenance.
2. **`Gate 10` Data Plane Footprint & Random-Access Gate:**
   - Verifies direct-readable `B/tick` footprint, `< 1 us` p50 direct off-heap random tick retrieval, and `< 3.5%` daily NVMe write delta vs. `ADR-043` `GWAL`.
3. **External Plugin Proof-of-Viability Acceptance (`LCTK-07`):**
   - `PluginReplayProofAcceptanceTest`: Builds and runs a minimal standalone replay plugin (outside `:GoldLeaf:folia-server` core, compiled strictly against `:GoldLeaf:folia-api`, `api/anvil-api` `LctkClipReader`, and standard Paper APIs with zero NMS reflection) that reads a server-recorded `.lctk` clip + `WorldHistoryService` terrain and renders historical block deltas and virtual ghost actor movement inside `[0x7000_0000, 0x7FFF_FFFE]` to a spectator viewer with deterministic `S-002` teardown.

---

## References

- J. Goldstein, R. Ramakrishnan, & U. Shaft, *"Compressing Relations and Indexes,"* *14th IEEE International Conference on Data Engineering (ICDE '98)*, pp. 370-379, 1998 (Frame-of-Reference / FoR). [DOI: 10.1109/ICDE.1998.655800](https://doi.org/10.1109/ICDE.1998.655800)
- D. Lemire & L. Boytsov, *"Decoding billions of integers per second through vectorization,"* *Software: Practice and Experience*, 45(1):1-29, 2015 (fixed-width bitpacking / BP128). [DOI: 10.1002/spe.2203](https://doi.org/10.1002/spe.2203) / [arXiv:1209.2137](https://arxiv.org/abs/1209.2137)
- G. Castagnoli, S. Bräuer, & M. Herrmann, *"Optimization of Cyclic Redundancy-Check Codes with 24 and 32 Parity Bits,"* *IEEE Transactions on Communications*, 41(6):883-892, 1993. [DOI: 10.1109/26.231911](https://doi.org/10.1109/26.231911)
- R. W. Hamming, *"Error Detecting and Error Correcting Codes,"* *Bell System Technical Journal*, 29(2):147-160, 1950. [DOI: 10.1002/j.1538-7305.1950.tb00463.x](https://doi.org/10.1002/j.1538-7305.1950.tb00463.x)
- Companion GoldLeaf ADRs: [`goldleaf-ADR-009`](goldleaf-ADR-009-entity-tracker-scaling-off-tick-packet-encoding-and-lca-anti-xray-spi.md), [`goldleaf-ADR-036`](goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md), [`goldleaf-ADR-042`](goldleaf-ADR-042-elastic-sharding-hibernation-and-demand-redistribution.md), [`goldleaf-ADR-043`](goldleaf-ADR-043-always-on-host-storage-daemon-and-wal-raid-plane.md), [`goldleaf-ADR-051`](goldleaf-ADR-051-linux-epoll-default-broadcast-waves-and-tracker-viewer-caches.md), [`goldleaf-ADR-054`](goldleaf-ADR-054-lossless-4d-spatiotemporal-pitr-and-surgical-restore.md), [`goldleaf-ADR-055`](goldleaf-ADR-055-causal-ast-attributed-audit-and-split-plane-sidecar-index.md), [`goldleaf-ADR-056`](goldleaf-ADR-056-generalized-kinematic-telemetry-and-lag-compensated-context-spi.md).
- Internal monorepo references: `api/anvil-api/docs/adr/anvil-api-ADR-003-offheap-direct-section-storage.md`, `api/anvil-api/docs/adr/anvil-api-ADR-007-zero-copy-offheap-io-and-prioritized-dynamic-dictionaries.md`, `leaf-video/docs/adr/leaf-video-ADR-003-spatiotemporal-database-decode-map-and-causal-compaction.md`, `api/anvil-api/docs/ICD.md`, `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/CrossShardPlayerReplicaManager.java`, `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/LshdHistoryRpcCodec.java`.
