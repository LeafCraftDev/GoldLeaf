# goldleaf-ADR-043 — Always-On Host Storage Daemon, Single-Segment Chunk-Delta WAL, and Decoupled LAN RAID Plane

**Status:** Proposed
**Date:** 2026-12-11
**Governing Context:** `GoldLeaf` (`:GoldLeaf:folia-server`, `:GoldLeaf:sharding-common`, `:GoldLeaf:storage-daemon`), `api/anvil-api` (`LcaRegionFileStorage`, `LcaRegionWriter`), `GoldLeaf/scripts/goldleaf-wake.py`, `goldleaf-ADR-034`, `goldleaf-ADR-036`, `goldleaf-ADR-042`, `anvil-api-ADR-007`, `S-002`, `S-004`, `S-005`.

---

## Context

`goldleaf-ADR-036` implements NAS-less multi-machine durability directly inside the running Folia compute JVM:
- Declustered RAID-1 chunk-delta replication (`0x19` `FRAME_LCA_MANIFEST_SYNC` + `0x1A` `FRAME_LCA_CHUNK_DELTA`, placed via `ShardPlacementPolicy#selectBackupShards`),
- NAS-less RAID-5/6 systematic Cauchy Reed-Solomon cold archiving (`0x21` `FRAME_EC_BLOB_OP`, `ErasureCodedPeerBlobStore`, `ReedSolomonCodec`), and
- Peer playerdata mirroring (`0x22` `FRAME_PLAYER_DATA_BACKUP`).

When paired with `goldleaf-ADR-042`'s elastic `0 <-> 1 <-> N` hibernation (where idle Folia compute JVMs sleep at `0.0 MiB` RAM), coupling the storage/RAID plane to the Folia compute JVM creates **three severe structural problems**:

1. **RAM vs. SSD Write-Endurance Dilemma:** If sleeping a Folia JVM removes that host from RAID-1 / RAID-5/6 membership, every diurnal sleep/wake cycle triggers cluster-wide replica remapping (`260–334 GB/day` of RAID rebuild traffic in `E4`), rapidly exhausting consumer NVMe write endurance (`TBW`). Conversely, keeping idle Folia JVMs awake to preserve `RF >= 2` wastes **`600–793 MiB` PSS** per sleeping shard (`E2`) and prevents true `N -> 1` and `0 -> 1` elasticity on 2–4 machine NAS-less clusters.
2. **Full-Region Mirror Write Amplification:** Syncing full `4.89 MiB` `.lca` files across `100` active survival regions every `30 s` writes **`609.13 GB/day`** (`1,085.6 TB` over 5 years — **`361.9%`** of a `300 TBW` QLC SSD and **`180.9%`** of a `600 TBW` TLC SSD in `E3-C`).
3. **Runtime & Filesystem Pitfalls Verified by Hardware Benchmarks (`E1` & `E3`):**
   - **Codec & `.lca` Engine Constraint (`E1`):** `GoldLeafShardPeerTransport` authenticates every `LSHD` v1 envelope with `CRC-32C` + `HMAC-SHA256`, and `LcaRegionFileStorage` (`:anvil-api`, `anvil-api-ADR-007`) is a deep off-heap Mode A/B + prioritized dictionary + LCD2 CoW writer. Python 3.14 stdlib lacks hardware `CRC-32C`, collapsing a pure-Python daemon to **`6.1 MB/s`** (`99%` CPU, `28.5 ms` p99 on `0x21` GET), whereas a minimal JDK 25 daemon (`JDK25-Serial-32m`) achieves **`391.9 MB/s`** (`116 us` p99) on real NVMe at **`33.9–47.6 MiB` PSS** (`51.8–65.8 MiB` RSS) with zero native C dependencies, zero `LSHD` wire drift, and direct access to `ReedSolomonCodec` and `LcaRegionFileStorage`.
   - **Per-Region `fsync` Cliff on `btrfs`/NVMe (`E1` & `E3-A`):** Calling `fsync()` across `64` separate per-region `.wal` files every `256 KiB` collapsed **both** Python and Java identically to **`7.4 MB/s`** with **`33.5–35.6 ms` p99 spikes**. Moving to a **single host-level sequential WAL segment** with coalesced `1 MiB` `fdatasync` jumped throughput **`28.5x`** to **`211.0 MB/s`**, cut `fsync` p99 **`8.9x`** to **`3.99 ms`**, and achieved **`1.07x` OS-layer Write Amplification** (`write_bytes / logical_bytes`).

---

## Empirical Design Evidence (`E1` & `E3`)

All runtime, WAL layout, flush batching, and compaction thresholds in this ADR are locked to direct hardware measurements executed on **AMD Ryzen 9 3900X (12C/24T)**, **Samsung SSD 9100 PRO 2TB NVMe (`btrfs`)**, **OpenJDK 25.0.5.1**, **Python 3.14.10**, and **`api/anvil-api/build/libs/anvil-api-1.0.4.jar`** using real Minecraft region fixture `overworld_mountain_r.0.0.mca` (`1,024` populated chunks -> `4,892.3 KiB` `.lca`, `6.29 KiB` mean Deflate wire delta).

### `E1` — Host Storage Daemon Runtime Bake-Off (`LSHD` v1 `0x1A` `20 KiB` Deltas + `0x21` `48 KiB` EC)

| Variant | Medium | Idle RSS / PSS | Active RSS / PSS | `0x1A` Throughput | `0x1A` RTT p50 / p99 | `0x21` GET p99 | Verdict |
|---|---|---:|---:|---:|---:|---:|---|
| `Py3.14-PureCRC32C` (stdlib only) | `tmpfs` | `20.9 / 10.3 MiB` | `21.3 / 10.5 MiB` | **`6.1 MB/s`** (`313/s`) | `3,152 / 4,432 us` | `28,475 us` | Rejected (`81x` slower) |
| `Py3.14-HwCRC32C` (custom SSE4.2 `.so`) | NVMe (buf) | `21.0 / 10.3 MiB` | `21.5 / 10.6 MiB` | `322.0 MB/s` (`16,487/s`) | `112.6 / 294.6 us` | `264.6 us` | Native pkg + codec drift |
| **`JDK25-Serial-32m` (`-Xmx32m`, Adopted)** | **NVMe (buf)** | **`51.8 / 33.9 MiB`** | **`65.8 / 47.6 MiB`** | **`391.9 MB/s`** (`20,066/s`) | **`79.8 / 116.2 us`** | `511.2 us` | **Adopted (zero deps, native `.lca`/RS)** |
| `Py3.14-HwCRC32C` (`fsync`/256K, 64 files) | NVMe | `20.8 / 10.3 MiB` | `21.2 / 10.5 MiB` | **`7.4 MB/s`** (`380/s`) | `93.2 / 33,543 us` | `195.0 us` | Proves multi-file `fsync` cliff |
| `JDK25-Serial-32m` (`fsync`/256K, 64 files) | NVMe | `51.6 / 33.8 MiB` | `54.3 / 36.2 MiB` | **`7.4 MB/s`** (`380/s`) | `102.4 / 35,576 us` | `582.6 us` | Proves multi-file `fsync` cliff |

### `E3-A` — Single-Segment Host WAL Flush Policy Sweep (Real NVMe `btrfs`, `/proc/self/io`)

| WAL Flush Policy | Throughput | Chunks/s (`16 KiB`) | `fsync` p50 / p99 | OS Block WAF (`write_bytes / logical`) | Speedup vs 64-File `fsync` |
|---|---:|---:|---:|---:|---:|
| `single_no_fsync` | `529.3 MB/s` | `33,802/s` | `—` | `1.00x` | `71.5x` |
| `single_fdatasync_64K` | `21.7 MB/s` | `1,384/s` | `2.64 / 6.56 ms` | **`2.27x`** | `2.9x` |
| `single_fdatasync_256K` | `79.7 MB/s` | `5,092/s` | `2.69 / 3.28 ms` | `1.27x` | `10.8x` |
| **`single_fdatasync_1M` (Adopted)** | **`211.0 MB/s`** | **`13,474/s`** | **`3.15 / 3.99 ms`** | **`1.07x`** | **`28.5x`** |
| `single_fdatasync_4M` | `372.0 MB/s` | `23,754/s` | `4.57 / 5.16 ms` | `1.02x` | `50.3x` |
| `single_prealloc_fdatasync_1M` (`64M` prealloc) | `287.2 MB/s` | `18,338/s` | `2.90 / 3.41 ms` | **`1.32x`** | `38.8x` |

### `E3-B` & `E3-C` — Real `LcaRegionFileStorage` Wake Replay & 24-Hour Survival TBW Simulation

- **Real `LcaLiveArchive` CoW Ratio (`E3-B`):** Incremental saves (`5 / 20 / 50` chunks) grew `.lca` by **`0.55x`** of Deflate wire size (`14.51 ms` per `20`-chunk flush) thanks to Mode A dictionary + LCD2 slab packing (`anvil-api-ADR-007`).
- **Wake-Time Deduplicated WAL-to-`.lca` Replay (`E3-B`, `80/20` Zipf hot chunks):** Deduplicating by `(regionKey, chunkIndex)` (keeping latest `walSeq`) reduced `1,024` WAL entries to `224` unique chunks, cutting replay time **`3.91x`** from `500.25 ms` down to **`128.10 ms`** (`64` entries -> `36.43 ms`; `256` entries -> `56.52 ms`; `512` entries -> `65.84 ms`).
- **24-Hour Survival TBW (`E3-C`, `100` active `4.89 MiB` `.lca` regions, `290,998` dirty chunk events/day = `1.83 GB/day` raw wire deltas, `RF = 2`):**

| Mirror / Compaction Policy | Disk Writes / Day | Reduction vs Full | `fsync`s / Day | Wake Replay p50 / p95 / Max | 5-Yr TBW | % of `300 TBW` QLC / `600 TBW` TLC |
|---|---:|---:|---:|---:|---:|---:|
| `1. Naive Full-.lca Sync (30s)` | **`609.13 GB/day`** | `1.0x` | `124,338` | `0 ms` | **`1,085.6 TB`** | **`361.9% / 180.9%`** |
| `2. Direct LcaLiveArchive CoW (30s)` | `8.46 GB/day` | `72.0x` | `124,338` | `0 ms` | `15.08 TB` | `5.03% / 2.51%` |
| `3. Single-WAL + Compact @ 1.2 MiB (25%, dedup)` | `4.17 GB/day` | `146.2x` | `3,385` | `34.3 / 49.8 / 58.9 ms` | `7.42 TB` | `2.47% / 1.24%` |
| `4. Single-WAL + Compact @ 2.4 MiB (50%, dedup)` | `3.13 GB/day` | `194.8x` | `2,618` | `43.4 / 66.4 / 75.6 ms` | `5.57 TB` | `1.86% / 0.93%` |
| **`5. Single-WAL + Compact @ 4.0 MiB (dedup, Adopted)`** | **`2.69 GB/day`** | **`226.7x`** | **`2,302`** | **`50.9 / 85.7 / 100.2 ms`** | **`4.79 TB`** | **`1.60% / 0.80%`** |
| `6. Single-WAL + Compact @ 8.0 MiB (dedup)` | `2.33 GB/day` | `261.8x` | `2,061` | `64.3 / 126.5 / 146.3 ms` | `4.15 TB` | `1.38% / 0.69%` |
| `7. Single-WAL + Compact @ 8.0 MiB (no dedup)` | `2.96 GB/day` | `205.8x` | `2,061` | `64.3 / 126.5 / 146.3 ms` | `5.28 TB` | `1.76% / 0.88%` |
| `8. Single-WAL + Timer/Size (30m or 4 MiB, dedup)` | `8.10 GB/day` | `75.2x` | `6,615` | `16.1 / 63.8 / 90.6 ms` | `14.44 TB` | `4.81% / 2.41%` |

---

## Decision

Each cluster host shall run a dedicated, lightweight, always-on **Host Storage Daemon** (`:GoldLeaf:storage-daemon`, `JDK25-Serial-32m` profile, `~34–48 MiB` PSS) that consolidates all LAN storage replication (`0x19`/`0x1A` RAID-1 mirrors, `0x21` Reed-Solomon EC fragments, `0x22` playerdata mirrors) into a single persistent plane (`S_storage`) independent of the hibernating Folia compute JVM (`S_compute`, `goldleaf-ADR-042`).

### 1. Normative Specifications & Invariants (`STORAGE-01..07`)

1. **`STORAGE-01` (Consolidated Always-On Storage Ownership):** `:GoldLeaf:storage-daemon` shall be the **sole persistent owner** of LAN storage replication, `0x19`/`0x1A` mirror ingestion/serving, `0x21` erasure-coded fragment storage/healing, and `0x22` playerdata backup storage on a host — whether the local Folia compute JVM is `ACTIVE`, `DRAINING`, or `HIBERNATED`. Replication logic shall not be duplicated across Java and Python or mode-switched on wake/sleep.
2. **`STORAGE-02` (Independent `S_storage` Membership Plane):** Host storage membership (`STORAGE_ONLINE | STORAGE_DEGRADED | STORAGE_OFFLINE`) shall be tracked independently from `S_compute`. `ShardPlacementPolicy#selectBackupShards` and `ErasureCodedPeerBlobStore` `(k, m)` stripe placement shall hash strictly over `S_storage` members, guaranteeing **`0 B`** of RAID-1 or erasure-code remapping on compute hibernation or wake (`ELASTIC-01`, `ELASTIC-02`).
3. **`STORAGE-03` (Single-Writer Local Disk Fencing):** No `.lca` file shall ever be mutated concurrently by the local Folia JVM and the local `storage-daemon` (`S-004`). The daemon owns its fenced storage root (`wal/`, `replicas/`, `ec-shards/`, `playerdata-mirror/`), while an awake Folia JVM writes active leased regions strictly inside its active world directory. Ownership transfers across lease acquisition/wake and quiesce/hibernate exclusively via atomic lock-fenced handoff (`<workdir>/.goldleaf-storage.lock`, hardlink or atomic `Files#move` with `ATOMIC_MOVE` + parent-dir `fsync`).
4. **`STORAGE-04` (Single-Segment Append-Only Host WAL & Coalesced `fdatasync`):** Incoming `0x1A` chunk deltas shall append to a **single host-level sequential WAL segment** (`wal/seg-<id>.wal`, rotated at `64 MiB`, **never preallocated** so CoW filesystems such as `btrfs` retain `~1.07x` OS WAF). `FileChannel#force(false)` (`fdatasync`) shall fire only when pending WAL bytes reach **`>= 1 MiB`** (`wal-flush-batch-kb = 1024`) or the **`30 s`** sync timer (`replica-sync-interval-sec = 30`) expires. Per-chunk and per-region `fsync()` are prohibited.
5. **`STORAGE-05` (Size-Triggered & Wake-Triggered Deduplicated `.lca` Compaction):** Compacting WAL deltas into `replicas/<world>/<cat>/r.<rx>.<rz>.lca` via `LcaRegionFileStorage` (`:anvil-api`) shall trigger **strictly on per-region WAL size (`wal-compact-region-mb = 4.0`) or immediately prior to local JVM promotion on wake/lease-acquire** — never on periodic wall-clock timers (`E3-C` proved 30-min timer compaction triples SSD wear). Compaction shall deduplicate records by `(worldId, storageCategory, rx, rz, chunkIndex)` keeping only the highest monotonic `walSeq` before invoking `LcaRegionFileStorage#writeChunkNbtBytes` (`<= 100.2 ms` worst-case wake promotion).
6. **`STORAGE-06` (TBW Pacing Ceiling & Grace-Gated RAID Healing):** Disk mirror and EC writes shall be bounded by a configurable token-bucket ceiling (`replica-write-max-mbps`, default `16 MiB/s`). Missing `S_storage` peers shall not trigger `ErasureCodedPeerBlobStore#healDegradedBlobs` or RAID-1 re-replication until `storage-heal-grace-sec` (default `600 s`, strictly `>> shardEvictTimeoutMs`) has elapsed continuously, preventing transient host reboots or network blips from writing unnecessary rebuild bytes.
7. **`STORAGE-07` (Isolated Storage Port, Authentication & Crash-Safe WAL Tail Recovery):** `:GoldLeaf:storage-daemon` shall bind its own dedicated `LSHD` v1 authenticated storage port (`storagePort`, distinct from the Folia JVM's CRIU-preserved `lshdPort` and `goldleaf-wake.py`'s HTTP `--control-port`), verify `HMAC-SHA256` + hardware `CRC-32C` + `clockSkewMaxMs` on every peer frame (`S-004`), and on startup sequentially validate the active WAL segment, atomically truncating any torn trailing record whose `CRC-32C` fails before serving requests (`S-004`).

---

### 2. System Architecture & Runtime Footprint

```text
+------------------------------- Host Machine A --------------------------------+
|  Folia Compute JVM (S_compute)              :GoldLeaf:storage-daemon (S_storage)
|  - Active ticks & primary leases            - Always-on JDK 25 (~34-48 MiB PSS)
|  - Writes active world/region/*.lca         - Owns dedicated storagePort (LAN)
|  - Flushes dirty 0x1A deltas + 0x22 ------> - Single-segment sequential WAL
|  - Lock-fenced promotion on wake   <------- - Dedup compaction via anvil-api
|  - Sleeps at 0.0 MiB (goldleaf-wake.py)     - Serves 0x19/0x1A/0x21/0x22 to LAN
+-----------------------------------------------------------+-------------------+
                                                            | Authenticated LSHD LAN
+------------------------------- Host Machine B (Asleep) ---v-------------------+
|  Folia Compute JVM: 0.0 MiB RAM             :GoldLeaf:storage-daemon (S_storage)
|  goldleaf-wake.py (~21 MiB RSS, 10 MiB PSS) - Stays STORAGE_ONLINE in S_storage
|  - Emits 0x1D HIBERNATED + STORAGE_ONLINE   - Ingests 0x1A WAL & 0x21/0x22
|  - Owns CRIU --compress / Tier 1 AOT        - Hydrates Host A on demand over LAN
+-------------------------------------------------------------------------------+
```

#### Standard JVM Launch Profile (`JDK25-Serial-32m`, Proven by `E1`)
```bash
java -XX:+UseSerialGC -Xms8m -Xmx32m -XX:+UseCompactObjectHeaders \
     -XX:ReservedCodeCacheSize=16m -XX:-UsePerfData \
     -jar goldleaf-storage-daemon.jar --config storage-daemon.toml
```
- Verified footprint (`E1`): **`33.9 MiB` idle PSS (`51.8 MiB` RSS)** -> **`47.6 MiB` active PSS (`65.8 MiB` RSS)** under sustained `391.9 MB/s` (`20,066` chunks/s) NVMe ingestion.
- **Zero-NMS Classpath Isolation:** Pure-Java wire codec, `ReedSolomonCodec`, and E-HRW placement math are extracted into a tiny `:GoldLeaf:sharding-common` subproject (depending only on JDK 25 stdlib and `api/anvil-api`), keeping Minecraft/NMS out of `:GoldLeaf:storage-daemon`'s classpath.

---

### 3. Single-Segment Sequential WAL Format & Lifecycle

#### 3.1 On-Disk Layout (`<storage-root>/`)
```text
<storage-root>/
  .goldleaf-storage.lock          # Advisory lock fencing local JVM <-> daemon handoffs
  wal/
    seg-00000001.wal              # Append-only active segment (rotated at 64 MiB, unpreallocated)
    wal-checkpoint.meta           # Atomic tmp+fsync+rename watermark {lastCompactedSeq, activeSegId}
  replicas/
    <worldId>/<category>/r.<rx>.<rz>.lca
  ec-shards/
    <worldId>/<category>/r.<rx>.<rz>.g<gen>.s<idx>.ec
  playerdata-mirror/
    <playerUuid>.dat.zst
```

#### 3.2 Binary WAL Record Format (Little-Endian / Big-Endian Fixed Header)

| Offset | Size | Field | Semantics |
|---|---:|---|---|
| `0` | `4 B` | `recordMagic` | Fixed `0x4757414C` (`"GWAL"`) |
| `4` | `8 B` | `walSeq` | Strictly monotonic host-local WAL sequence (`> 0`) |
| `12` | `8 B` | `regionKeyHash` | `64`-bit hash + indexed `(worldIdIdx, categoryIdx, rx, rz)` |
| `20` | `4 B` | `regionX` | Region coordinate `X` |
| `24` | `4 B` | `regionZ` | Region coordinate `Z` |
| `28` | `2 B` | `worldCatId` | Compact table ID mapping `(worldId, storageCategory)` persisted in segment header |
| `30` | `2 B` | `chunkIndex` | `0..1023` (`(lz << 5) | lx`) |
| `32` | `8 B` | `contentHash64` | `0x1A` `LcaChunkDelta#contentHash64` |
| `40` | `4 B` | `payloadLen` | Compressed chunk delta length (`1..MAX_LCA_CHUNK_DELTA_BYTES`) |
| `44` | `4 B` | `headerAndPayloadCrc32c` | Hardware `CRC-32C` covering bytes `[0..43]` + `payload` (`S-004`) |
| `48` | `payloadLen` | `payload` | Exact `0x1A` chunk delta bytes |

#### 3.3 Compaction, Segment Reclamation & Crash Recovery
1. **In-Memory Region Index:** For each region with uncompacted WAL deltas, the daemon keeps a compact `Int2LongOpenHashMap` (or primitive arrays) mapping `chunkIndex (0..1023) -> (segId, fileOffset, walSeq)` plus `pendingBytes` (`< 8 KiB` RAM per dirty region).
2. **Deduplicated Compaction (`STORAGE-05`):** When `pendingBytes >= wal-compact-region-mb` (`4.0 MiB`) or the local Folia JVM requests promotion for `(worldId, category, rx, rz)`, the daemon reads only the **latest `walSeq`** offset for each present `chunkIndex`, applies them through `LcaRegionFileStorage#writeChunkNbtBytes` + `flushRegion(rx, rz)`, updates `replicas/<world>/<cat>/r.<rx>.<rz>.lca`, clears the region's WAL index entries, and advances `wal-checkpoint.meta`.
3. **Segment Reclamation:** Whenever a rotated segment's highest `walSeq` has zero remaining live references in the region index, the daemon unlinks `seg-<id>.wal`. If a cold region pins an old segment (`> 4` rotated segments behind active), only that pinned region is compacted so old segments are always bounded (`<= 256 MiB` total WAL disk cap).
4. **Crash Recovery (`STORAGE-07`):** On boot, the daemon replays headers from `wal-checkpoint.meta` onward, rebuilding the in-memory `(region, chunkIndex) -> latest(segId, offset, walSeq)` map and truncating any torn tail record failing `recordMagic` or `CRC-32C` with a `WARNING` log (`S-004`).

---

### 4. Local JVM <-> Storage Daemon Handoff & LAN Protocol

#### 4.1 Local Promotion (Wake / Lease Acquire) & Demotion (Quiesce / Hibernate)
Communication between the local Folia JVM and the local `:GoldLeaf:storage-daemon` uses an authenticated loopback control channel (Unix domain socket `<workdir>/.goldleaf-storage.sock` via JDK 25 `UnixDomainSocketAddress`, or loopback TCP with `cluster-secret` HMAC on Windows):

1. **Active Write Forwarding (While JVM Is `ACTIVE`):** When `LcaRegionStorageProvider` flushes dirty chunks for a locally leased region, `ShardedColdStorageCoordinator` batches changed `(worldId, category, rx, rz, chunkIndex, contentHash64, payload)` entries and streams them to the local `storage-daemon` on the `replica-sync-interval-sec` (`30 s`) cadence (off-tick, `S-005`). The local `storage-daemon` fans those `0x1A` deltas out to the `RF - 1` designated `S_storage` backup daemons (selected via `ShardPlacementPolicy#selectBackupShards` over `S_storage`), respecting `replica-write-max-mbps`.
2. **Local Wake / Lease Promotion (`STORAGE-03`):** When a newly woken Folia JVM acquires a lease for `(worldId, category, rx, rz)`:
   - It sends `PROMOTE_REGION(worldId, category, rx, rz)` to the local `storage-daemon`.
   - If the local daemon already holds a warm mirror (`replicas/.../r.<rx>.<rz>.lca` + any pending WAL entries), it runs deduplicated WAL compaction (`<= 100.2 ms` max per `E3-C`), reconciles its `0x19` manifest hash against peer `S_storage` daemons to pull any missing deltas over LAN, acquires `.goldleaf-storage.lock`, atomically links/moves the up-to-date `.lca` into the JVM's active region path, and returns `PROMOTED_LOCAL` (`0` full-region LAN copy).
   - If the local daemon does not mirror that region, it hydrates from the nearest `STORAGE_ONLINE` peer daemon (`0x19`/`0x1A` or `0x21` EC `ReedSolomonCodec#reconstruct`) and hands off the hydrated `.lca` atomically.
3. **Hibernate / Lease Release Demotion (`STORAGE-03`):** During `ShardingHibernationHook`'s Commit Stage (`goldleaf-ADR-042` §5.2), after `LcaRegionFileStorage#flush()` closes active handles, the JVM calls `DEMOTE_REGION` (under `.goldleaf-storage.lock`), allowing the local daemon to snapshot/absorb final deltas into its `replicas/` tree and push final `0x1A`/`0x21`/`0x22` frames asynchronously over LAN even after the JVM dumps to `0.0 MiB` RAM.

#### 4.2 `S_storage` Membership & `0x26` `FRAME_STORAGE_HEARTBEAT`
Storage daemons maintain `S_storage` membership independently of `S_compute` via authenticated `LSHD` v1 frame `0x26` (`FRAME_STORAGE_HEARTBEAT`, emitted every `5,000 ms` between peer storage daemons and `Quicksilver` seeds):
- Fields: `storageNodeId`, `localeGroup`, `storageHost`, `storagePort`, `storageEpoch`, `frameSeq`, `storageState` (`1=ONLINE`, `2=DEGRADED`, `3=OFFLINE`), `nvmeFreeMb`, `walBacklogBytes`, `replicaRegionCount`, `ecFragmentCount`, `timestampMillis`, plus a compact Bloom/hash summary of warm local mirrored regions (enabling `QuicksilverElasticScaler`'s locality-aware wake ranking in `goldleaf-ADR-042` `ELASTIC-05`).
- `goldleaf-wake.py` probes the local daemon's loopback health endpoint before emitting `0x1D` standby beacons so `NODE_FLAG_STORAGE_DAEMON_ONLINE` and TLV `storageDaemonState` stay authoritative while the Folia JVM sleeps.
- When a peer storage daemon misses heartbeats for `>= storage-suspect-timeout-ms` (`30,000 ms`), it enters `STORAGE_DEGRADED` (writes route to surviving `S_storage` peers; no rebuild starts yet). Only after continuous outage `>= storage-heal-grace-sec` (`600 s`) does it transition to `STORAGE_OFFLINE` and allow the lowest-ID `STORAGE_ONLINE` daemon to run paced `ErasureCodedPeerBlobStore#healDegradedBlobs` / RAID-1 re-replication (`STORAGE-06`).

---

### 5. Configuration Schema (`storage-daemon.toml`)

```toml
[daemon]
node-id = "shard-1"
locale-group = "us-east"
cluster-secret-env = "GOLDLEAF_CLUSTER_SECRET"
bind-host = "0.0.0.0"
storage-port = 25586
local-ipc-socket = ".goldleaf-storage.sock"
storage-root = "storage-daemon-data"

[wal]
segment-max-mb = 64
preallocate-segments = false
flush-batch-kb = 1024
replica-sync-interval-sec = 30
compact-region-mb = 4.0
deduplicate-on-compact = true
max-retained-segments = 4

[raid]
mode = "raid1" # "raid1" | "erasure" | "hybrid"
replication-factor = 2
ec-data-shards = 2
ec-parity-shards = 1
replica-write-max-mbps = 16
storage-heartbeat-interval-ms = 5000
storage-suspect-timeout-ms = 30000
storage-heal-grace-sec = 600

[peers]
# Static peer storage endpoints: nodeId = "host:storagePort"
shard-2 = "192.168.4.2:25586"
quicksilver-seeds = ["192.168.2.2:25585"]
```

Fail-closed validation bounds (`S-004`):
- `cluster-secret` non-blank; `storage-port` in `[1024, 65535]`; `flush-batch-kb >= 256` (rejects `< 256 KiB` values proven in `E3-A` to trigger `> 2x` `btrfs` OS WAF); `compact-region-mb >= 1.0`; `replica-write-max-mbps >= 1`; `storage-heal-grace-sec >= 60`; `storage-suspect-timeout-ms >= 2 * storage-heartbeat-interval-ms`.

---

### 6. Rule D-005 4-Part Implementation Blueprint

This ADR serves as the formal `Rule D-005` cross-module design proposal for review prior to implementation.

#### Part 1 — Affected Modules and Classes

| Module | Target Class / File | Classification | Responsibility |
|---|---|---|---|
| `GoldLeaf/settings.gradle.kts` | Build layout | Existing Target | Include `:sharding-common` and `:storage-daemon` subprojects alongside `:folia-api` and `:folia-server`. |
| `:GoldLeaf:sharding-common` | `LshdAuthEnvelope`, `LshdStorageCodec`, `ReedSolomonCodec`, `EhrwPlacementMath` | Proposed Extraction | Zero-NMS pure-Java shared codec (`0x19`, `0x1A`, `0x21`, `0x22`, `0x26`, `A.1.1` HMAC + hardware `CRC-32C`), `ReedSolomonCodec`, and E-HRW ranking shared by `:folia-server` and `:storage-daemon`. |
| `:GoldLeaf:storage-daemon` | `GoldLeafStorageDaemonMain`, `StorageDaemonConfig` | Proposed Addition | Minimal `JDK25-Serial-32m` daemon entrypoint, TOML config loader with fail-closed validation, `S_storage` heartbeat/grace-timer state machine, and loopback Unix-socket IPC server. |
| `:GoldLeaf:storage-daemon` | `SingleSegmentChunkWal` | Proposed Addition | Append-only unpreallocated host WAL (`seg-<id>.wal`), `1 MiB` / `30 s` coalesced `fdatasync`, in-memory `(region, chunkIndex) -> latestWalSeq` index, tail-truncation crash recovery (`STORAGE-04`, `STORAGE-07`). |
| `:GoldLeaf:storage-daemon` | `RegionWalCompactor` | Proposed Addition | Size-triggered (`4.0 MiB`) & wake-triggered deduplicated WAL-to-`.lca` compaction via `LcaRegionFileStorage` (`:anvil-api`), token-bucket `replica-write-max-mbps` pacing, and `.goldleaf-storage.lock` atomic promotion/demotion (`STORAGE-03`, `STORAGE-05`, `STORAGE-06`). |
| `:GoldLeaf:storage-daemon` | `LanStorageReplicationService` | Proposed Addition | Consolidated always-on `0x19`/`0x1A` delta fan-out/serving, `0x21` EC fragment store + grace-gated offline `ReedSolomonCodec` healing, and `0x22` playerdata mirror store (`STORAGE-01`, `STORAGE-02`, `STORAGE-06`). |
| `:GoldLeaf:folia-server` | `ShardedColdStorageCoordinator`, `ErasureCodedPeerBlobStore`, `ShardingBootstrapRegistrar`, `ShardingHibernationHook` | Existing Targets | Delegate LAN replication, hydration, and wake promotion/demotion to the local `storage-daemon` IPC client when `storage-daemon.enabled = true` (retaining legacy in-JVM mode when disabled for full backward compatibility). |
| `Quicksilver/proxy` | `QuicksilverLshdCodec`, `QuicksilverShardRouter` | Existing Targets | Decode `0x26` `FRAME_STORAGE_HEARTBEAT` (`S_storage` state + warm-region summary) to feed `ELASTIC-02` durability checks and `ELASTIC-05` locality-aware wake selection. |
| `GoldLeaf/scripts` | `GoldLeaf/scripts/goldleaf-wake.py` | Existing Target | Probe local `storage-daemon` status over loopback socket to populate `NODE_FLAG_STORAGE_DAEMON_ONLINE` and `0x1D` TLV `storageDaemonState` on standby beacons. |

#### Part 2 — Before / After Architecture Summary
- **Before:** RAID-1 (`0x19`/`0x1A`), RAID-5/6 (`0x21`), and playerdata mirroring (`0x22`) live inside the Folia compute JVM; sleeping a shard drops it from RAID membership, forcing either `RF >= 2` always-on compute (`>= 2` awake JVMs) or `260–334 GB/day` of rebuild churn; naive `.lca` mirror writes risk `609 GB/day` SSD wear.
- **After:** A dedicated `34–48 MiB` PSS Java 25 host daemon (`:GoldLeaf:storage-daemon`) owns `S_storage` continuously across compute hibernation, appends `0x1A` deltas to a single unpreallocated sequential WAL (`1.07x` OS WAF, `211 MB/s`), compacts deduplicated chunks via `LcaRegionFileStorage` at `4.0 MiB` or wake (`2.69 GB/day`, `227x` wear reduction, `<= 100.2 ms` wake promotion), and hands off `.lca` files atomically under `.goldleaf-storage.lock`.

#### Part 3 — Governing ADRs & Safety Invariants
- **Governing ADRs:** `goldleaf-ADR-034`, `goldleaf-ADR-036`, `goldleaf-ADR-042`, `anvil-api-ADR-007`.
- **Safety Invariants:**
  - `S-002`: Every `FileChannel`, `LcaRegionFileStorage` handle, `UnixDomainSocketAddress` channel, and advisory file lock shall close cleanly on all exit and error paths.
  - `S-004`: Fail-closed verification on `HMAC-SHA256`, hardware `CRC-32C`, WAL record CRC tail recovery, single-writer lock fencing, and config bounds (`flush-batch-kb >= 256`).
  - `S-005`: Zero synchronous disk, WAL, IPC, or LAN storage calls on Folia region tick threads.

#### Part 4 — Risks, Trade-Offs, and Mitigations

| Risk / Failure Mode | Severity | Concrete Mitigation |
|---|---|---|
| **Dual-writer `.lca` corruption between local JVM and daemon** | Critical | Strict directory isolation (`active/` vs `replicas/`) + `.goldleaf-storage.lock` atomic promotion/demotion (`STORAGE-03`); daemon never opens JVM's active world files. |
| **WAL segment unbounded disk growth from rarely-touched regions** | High | Cap `max-retained-segments = 4` (`<= 256 MiB`); automatically compact only regions pinning the oldest rotated segment before unlinking it. |
| **Multi-file `fsync` cliff or sub-page `btrfs` write amplification** | High | Single sequential host WAL segment (`preallocate-segments = false`) with fail-closed `flush-batch-kb >= 256` (default `1024 KiB`, `1.07x` OS WAF in `E3-A`). |
| **Power loss mid-WAL append or mid-compaction** | High | Every WAL record carries `CRC-32C` over header + payload (torn tail truncated on boot, `STORAGE-07`); `LcaRegionFileStorage` uses CoW atomic commits + `wal-checkpoint.meta` tmp+`fsync`+rename. |
| **Transient host reboot triggering full RAID rebuild** | Medium | `storage-heal-grace-sec = 600` separates `STORAGE_DEGRADED` from `STORAGE_OFFLINE` (`STORAGE-06`). |
| **Extra `~34–48 MiB` PSS per sleeping host** | Low | `15–20x` smaller than an idle-parked Folia JVM (`600–793 MiB` PSS) while eliminating `260+ GB/day` rebuild wear and enabling `N -> 1` and `0 -> 1` compute scaling. |

---

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Pure-Python Storage Daemon Inside `goldleaf-wake.py`** | `E1` proved Python 3.14 stdlib lacks hardware `CRC-32C`, collapsing throughput **`81x`** to `6.1 MB/s` (`99%` CPU, `28.5 ms` p99 on `0x21` GET), and cannot run `LcaRegionFileStorage` compaction or `ReedSolomonCodec` healing offline. |
| **Python + Custom Native C/SSE4.2 `crc32c` Extension** | Adds cross-platform native build/ABI packaging burden, duplicates `LSHD` binary codecs across Python and Java (drift hazard), and still defers `0x21` EC healing and `.lca` compaction until a Folia JVM wakes. |
| **Mode-Switched Ownership (JVM Replicates When Awake, Daemon When Asleep)** | Duplicates the entire replication stack across two processes and creates race-prone ownership handoffs on every sleep/wake transition. |
| **Go / Rust Standalone Daemon** | Introduces a non-JVM toolchain to the repository and would still require re-implementing `LcaRegionFileStorage` (Mode A/B + prioritized dictionary + LCD2 CoW, `anvil-api-ADR-007`) — a high-risk corruption trap. |
| **Per-Region `.wal` Files with `fsync()`** | `E1` proved `64` per-region WAL files collapse NVMe (`btrfs`) throughput to `7.4 MB/s` (`35.6 ms` p99) in both Python and Java. |
| **Periodic Wall-Clock Compaction (`30 min`)** | `E3-C` proved timer-driven compaction triples 24-hour disk wear (`2.69 -> 8.10 GB/day`) and `fsync` count (`2,302 -> 6,615`) with negligible wake-latency benefit. |
| **Preallocated Ring-Buffer WAL Segments** | `E3-A` proved `64 MiB` preallocation worsens OS-layer WAF on `btrfs` (`1.32x` vs `1.07x` append-only). |

---

## Consequences

- **Positive:**
  - Reduces 24-hour survival mirror disk writes **`226.7x`** (`609.13 -> 2.69 GB/day`, `4.79 TB` over 5 years = **`1.60%`** of a `300 TBW` QLC SSD or **`0.80%`** of a `600 TBW` TLC SSD) while keeping worst-case wake-time `.lca` promotion **`<= 100.2 ms`**.
  - Eliminates `100%` of sleep/wake RAID rebuilds (`0 B` on compute hibernate/wake) and enables true `N -> 1` and `0 -> 1` compute scaling on NAS-less clusters at full `RF >= 2` / RAID-5/6 durability.
  - Consolidates all LAN replication, EC healing, and playerdata mirroring into one zero-dependency Java 25 component sharing exact `LSHD` codecs and `LcaRegionFileStorage` with `:GoldLeaf:folia-server`.
- **Negative / Trade-offs:**
  - Adds a modest `~34–48 MiB` PSS (`~52–66 MiB` RSS) always-on JVM per host alongside `goldleaf-wake.py` (`~10 MiB` PSS), and requires opening one dedicated internal `storage-port` per host.
  - Requires extracting pure-Java codec/placement/RS classes from `:GoldLeaf:folia-server` into `:GoldLeaf:sharding-common` so `:GoldLeaf:storage-daemon` stays free of Minecraft/NMS dependencies.

---

## Verification & Acceptance Plan (For Future Implementation)

Implementation of `goldleaf-ADR-043` shall satisfy all four verification gates (`ADR-094`, `docs/dev/VERIFICATION_GATES.md`) before promotion from `Proposed` to `Accepted`:

1. **`Gate 1` Deterministic Unit & Property Tests (1-to-1 Invariant Traceability):**
   - **`:GoldLeaf:storage-daemon` (`SingleSegmentChunkWalTest`, `RegionWalCompactorTest`, `LanStorageReplicationServiceTest`, proposed additions):**
     - `STORAGE-03`: Concurrent promotion/demotion lock fencing prevents dual-writer access and atomically hands off `.lca` files across `replicas/` <-> `active/`.
     - `STORAGE-04` / `STORAGE-07`: Coalesced `fdatasync` triggers strictly on `>= 1 MiB` or `30 s`; segment rotation at `64 MiB` with `preallocate = false`; crash-recovery fuzz test truncates torn trailing records failing `CRC-32C` without losing prior committed records.
     - `STORAGE-05`: Size-triggered (`4.0 MiB`) and wake-triggered compaction deduplicates hot chunks by latest `walSeq`, produces byte-valid `LcaRegionFileStorage` archives passing `LcaRegionFileStorage#readChunkNbtBytes` roundtrip, and reclaims old segments under `max-retained-segments = 4`.
     - `STORAGE-02` / `STORAGE-06`: Compute `HIBERNATED` transitions emit `0` RAID remap operations; `STORAGE_DEGRADED` suppresses `healDegradedBlobs` until `storage-heal-grace-sec` elapses; token bucket caps sustained writes at `replica-write-max-mbps`.
   - **`:GoldLeaf:folia-server` (`ShardedColdStorageCoordinatorDaemonTest`, proposed addition):**
     - Verify loopback IPC forwarding, `PROMOTE_REGION` local zero-copy handoff vs peer hydration, and `DEMOTE_REGION` handoff inside `ShardingHibernationHook`.
2. **`Gate 2..4` Static, Diff, and Build Gates:**
   - `repo_ast_offload(action="critique_diff")` returns `CLEAR`; `python3 scripts/agent-gate.py --finalize` passes across affected modules; `./GoldLeaf/gradlew -p GoldLeaf :sharding-common:test :storage-daemon:test :folia-server:test` passes with `0` failures.
3. **Live Multi-Machine Hardware Acceptance (`192.168.2.2` + `bamboo` `192.168.4.2`):**
   - Run `:GoldLeaf:storage-daemon` (`JDK25-Serial-32m`) on both hosts alongside `goldleaf-wake.py` and `Quicksilver`:
     1. Verify daemon resting PSS `< 55 MiB` while `bamboo`'s Folia JVM sleeps at `0.0 MiB`.
     2. Mutate `100+` chunks on host A -> verify `0x1A` deltas persist into `bamboo`'s single-segment WAL with `0` wake of `bamboo`'s Folia JVM.
     3. Hibernate host A (`1 -> 0`), then wake **only** `bamboo` (`0 -> 1`) -> assert `bamboo` promotes its local WAL + `.lca` in `< 150 ms` with `100%` chunk-hash parity and `0` data loss.
     4. Kill host A's storage daemon for `60 s` (`< 600 s` grace) and restart -> assert `0 B` of RAID rebuild traffic; simulate `> 600 s` outage -> assert paced `0x21` EC healing completes cleanly.

---

## References

- [`goldleaf-ADR-034`](goldleaf-ADR-034-disaggregated-sharded-storage-and-player-state-handoff.md) — Disaggregated Sharded World Storage & Authoritative Player-State Handoff
- [`goldleaf-ADR-036`](goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md) — Spatially-Aware Load-Balanced Placement, Live Lease Transfers, Crowd Offload & Declustered RAID Redundancy
- [`goldleaf-ADR-042`](goldleaf-ADR-042-elastic-sharding-hibernation-and-demand-redistribution.md) — Elastic Sharding, Zero-Idle Hibernation, Proxy-Automated Wake, and 3-Axis Demand Redistribution
- `anvil-api-ADR-007` (`api/anvil-api/docs/adr/anvil-api-ADR-007-zero-copy-offheap-mode-a-io-gather-write-and-prioritized-dictionaries.md`) — Zero-Copy Off-Heap Mode A I/O, Vectored Gather Writes & Prioritized Dynamic Dictionaries
- Verified Source Files:
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/GoldLeafShardPeerTransport.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/sharding/ShardPlacementPolicy.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/ErasureCodedPeerBlobStore.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/ReedSolomonCodec.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/ShardedColdStorageCoordinator.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/storage/FileSystemColdRegionBlobStore.java`
  - `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionFileStorage.java`
  - `api/anvil-api/src/main/java/io/github/dailystruggle/anvil/LcaRegionWriter.java`
  - `GoldLeaf/scripts/goldleaf-wake.py`

- **External Literature & Specifications:**
  - B. H. Bloom, *"Space/Time Trade-offs in Hash Coding with Allowable Errors,"* *Communications of the ACM*, 13(7):422–426, 1970, [DOI: 10.1145/362686.362692](https://doi.org/10.1145/362686.362692).
  - M. Holland & G. A. Gibson, *"Parity Declustering for Continuous Operation in Redundant Disk Arrays,"* *ASPLOS V*, pp. 23–35, 1992 ([CMU PDL PDF](https://www.pdl.cmu.edu/PDL-FTP/Declustering/ASPLOS.pdf)).
  - G. Castagnoli, S. Bräuer, & M. Herrmann, *"Optimization of Cyclic Redundancy-Check Codes with 24 and 32 Parity Bits,"* *IEEE Trans. Communications*, 41(6):883–892, 1993, [DOI: 10.1109/26.231911](https://doi.org/10.1109/26.231911) (CRC-32C framing, [RFC 3385](https://www.rfc-editor.org/info/rfc3385) / [RFC 3720](https://www.rfc-editor.org/info/rfc3720)).
