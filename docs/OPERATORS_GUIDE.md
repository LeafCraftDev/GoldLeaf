# GoldLeaf Operator Runbook (`v26.3-beta.1`)

Production operations guide for GoldLeaf (`MC 26.3+`, OpenJDK `25`): `config/goldleaf.yml` key reference, offline plugin preflight (`--audit-plugins`), lossless `.mca <-> .lca` world migration and rollback (`--goldleaf-migrate`), native 4D snapshots and causal action audit (`/goldleaf history` and `--goldleaf-history`), fast boots, and multi-OS release verification.

> **Command block rule:** Each code block below is an independent command unless a section numbers sequential steps.

---

## 1. `config/goldleaf.yml` Reference

GoldLeaf writes **26 operator-facing keys** to `config/goldleaf.yml` on first boot (`REQ-GL-PARITY-002`, `goldleaf-ADR-014`). Every key controls infrastructure, hardware scaling, storage, network offload, or opt-in integrations; vanilla gameplay mechanics remain in upstream Paper and Spigot configs.

- **Upstream configs untouched:** GoldLeaf does not mutate existing `paper-global.yml`, `paper-world-defaults.yml`, or `spigot.yml` files (`GlobalConfiguration.UnsupportedSettings` defaults remain `false`). Newly generated `paper-global.yml` files raise only `player-max-chunk-send-rate: 250.0` and `player-max-chunk-load-rate: 300.0` (existing configs with caps `< 150` receive a non-mutating `LOW_CHUNK_RATE_CAP` startup advisory).
- **Paper plugin compatibility:** [`Engine-Managed Locality`](DEFINITIONS.md#engine-managed-locality) (`goldleaf-ADR-044`) is active by default and has no `goldleaf.yml` keys. Pass `-Dgoldleaf.locality.strict=true` on staging servers when auditing upstream stock-Folia plugin portability.
- **Fail-closed validation ([`S-004`](DEFINITIONS.md#s-004)):** Invalid types, inverted bounds, or unknown enum values abort startup with `ConfigurateException`. Unrecognized YAML keys emit a `WARN` log.
- **Advanced overrides preserved:** Internal engine knobs (for example `entities.travel-spawn-damping-enter-mspt: 30.0`, `entities.travel-spawn-damping-enter-entities: 400`, or `storage.lca-compact-heap-pressure-ratio: 0.70`) remain automatic in code and are honored, validated, and preserved on save only when written into `config/goldleaf.yml`.
- **Multi-node sharding split:** Setting `sharding.enabled: true` generates sibling `config/goldleaf-sharding.yml` for cluster topology ([`LSHD`](DEFINITIONS.md#lshd-v1) v1 / `Quicksilver`) so single-host `config/goldleaf.yml` omits cluster topology keys.
- **History and audit split:** 4D PITR snapshots (`.lcp`, `goldleaf-ADR-054`, `goldleaf-ADR-058`) are always active as part of GoldLeaf's storage layer (standalone or delegated via `history.storage-daemon.enabled`), and `history.actions.enabled` defaults to `true`, generating sibling `config/goldleaf-history.yml` on first boot for retention tiers, disk caps (`8 GiB` snapshots / `4 GiB` actions), `SUB-06` co-compression, sidecar index policy, command aliases, and `CoreProtectAPI` compatibility (`goldleaf-ADR-055`). Set `history.actions.enabled: false` in `config/goldleaf.yml` to disable causal action audit while retaining built-in 4D storage snapshots.

### Complete Key Table (`26` Keys)

| YAML Path | Default | Purpose & Notes |
| :--- | :--- | :--- |
| `config-version` | `1` | Internal schema version; do not edit manually. |
| `storage.format` | `"lca"` | Disk format for new worlds (`"lca"` or `"mca"`). Existing `.mca` region folders are auto-detected and left untouched. |
| `storage.auto-migrate-mca` | `false` | Keeps existing `.mca` worlds unmodified on startup; use `--goldleaf-migrate` offline to convert. |
| `storage.skip-save-unmodified-cold-chunks` | `false` | Opt-in: skips persisting freshly generated, unvisited chunks (`inhabitedTime == 0`) to disk. |
| `threading.auto-tune-workstation` | `true` | Auto-sizes Folia region tick threads down to `4–8`-core hosts when `threaded-regions.threads <= 0` (`goldleaf-ADR-003`). |
| `threading.max-auto-threads` | `-1` | Optional upper cap on auto-tuned region tick threads (`-1` = automatic from host core envelope). |
| `threading.dynamic-simulation-distance-enabled` | `false` | Opt-in per-region simulation-distance scaling under overload (never shrinks visual view distance; preserves active farm pins). |
| `worldgen.opencl-gpu-enabled` | `false` | Opt-in OpenCL/Vulkan GPU worldgen acceleration (CPU-only hosts bypass automatically). |
| `worldgen.parity-mode` | `"vanilla-exact"` | Worldgen fidelity mode (`"vanilla-exact"` default). |
| `worldgen.secure-seed.enabled` | `false` | Opt-in 1024-bit Blake2b worldgen seed (`goldleaf-ADR-018`; new worlds only). |
| `entities.protect-mob-farms` | `true` | Exempts trading-hall villagers, iron farms, bartering piglins, fleeing hoglins, vehicles, and bosses from any opt-in AI offload. |
| `entities.throttle-distant-ai-under-load` | `false` | Opt-in MSPT-gated overflow valve for distant non-farm mobs (`0%` effect at healthy `20.0 TPS`). |
| `entities.fast-pathfinding` | `"off"` | Opt-in neural K4 pathfinding with automatic vanilla A* fallback (`"off"`, `"under-load"`, `"always"`). |
| `network.lca-net-v1-enabled` | `true` | Negotiates zero-copy [`LCA_NET_V1`](DEFINITIONS.md#lca_net_v1) chunk streaming with compatible clients/proxies; vanilla clients use standard protocol. |
| `anti-exploit.chunk-gen-backpressure-enabled` | `true` | Per-player tenured-heap & in-flight chunk-gen backpressure (`goldleaf-ADR-012`). |
| `anti-exploit.packet-hardening-enabled` | `true` | Decode-time packet/NBT anti-exploit guards (`goldleaf-ADR-012`, `ADR-022`). |
| `protocols.servux-enabled` | `false` | Opt-in region-safe `Servux` protocol responder (`goldleaf-ADR-010`). |
| `protocols.syncmatica-enabled` | `false` | Opt-in region-safe `Syncmatica` schematic placement sync (`goldleaf-ADR-010`). |
| `protocols.jade-enabled` | `false` | Opt-in region-safe `Jade` tile/entity inspection responder (`goldleaf-ADR-010`). |
| `protocols.appleskin-enabled` | `false` | Opt-in region-safe `AppleSkin` saturation/exhaustion sync (`goldleaf-ADR-010`). |
| `protocols.map-world-id-enabled` | `false` | Opt-in `XaeroMap` world-ID sync across regions/dimensions (`goldleaf-ADR-010`). |
| `lod.enabled` | `false` | Opt-in zero-copy `.lca` LOD supply (`goldleaf:lod_v1`) for Voxy / Distant Horizons (`goldleaf-ADR-052`). |
| `bots.enabled` | `false` | Opt-in region-safe `/bot` loopback fake-player SPI (`goldleaf-ADR-015`). |
| `security.disable-chat-signing` | `false` | Opt-in chat-signing disable (`goldleaf-ADR-018`). |
| `sharding.enabled` | `false` | Opt-in multi-node `LSHD` v1 + `Quicksilver` sharding (generates `config/goldleaf-sharding.yml`). |
| `history.actions.enabled` | `true` | Causal attributed action history and selective rollback (`LCAU-1.0` + `LCAX-1.0`, `4 GiB` default cap, `AUDIT-10` compaction enabled; `goldleaf-ADR-055`). 4D storage snapshots (`.lcp`) remain active in `config/goldleaf-history.yml`. |

### Default-On Parity Guardrails (`v26.3-beta.1`)

All default-on performance features preserve `100%` vanilla/Paper/Folia gameplay under healthy `20.0 TPS` and healthy heap (`REQ-GL-PARITY-001`):
- `entities.travel-spawn-damping-enabled` engages **only** when region 5 s rolling MSPT `>= 30.0 ms` OR region loaded entities `>= 400` (`0%` effect on healthy regions).
- `entities.cache-unreachable-villager-pois` invalidates immediately on any endpoint, intermediate corridor, or nearby detour chunk/section [`sectionEpoch`](DEFINITIONS.md#sectionepoch) block mutation.
- `storage.lazy-entity-hydration` / `storage.lazy-entity-refreeze` keep entities hydrated out to player tracking range under healthy heap when `view-distance > simulation-distance`, deferring/refreezing inside the tracking ring only under heap pressure (`>= lca-compact-heap-pressure-ratio`).

---

## 2. Offline Plugin Audit Runbook (`--audit-plugins`)

Scan a `plugins/` directory offline before upgrading or deploying, without booting the server, loading plugin classes, or writing world files (`goldleaf-ADR-018`, `goldleaf-ADR-044`). Compatibility checks run by default; static CWE and backdoor scanning is opt-in via `--security`. For the plugin compatibility guide, supported alternatives, and canonical `DEVIATION_*` code reference, see [`docs/COMPATIBILITY.md`](COMPATIBILITY.md).

### Standard Audit Command

```bash
java -jar goldleaf-26.3-<build>.jar --audit-plugins ./plugins
```

### CI / Automation, Security Scan & Sharded Cluster Audit

```bash
java -jar goldleaf-26.3-<build>.jar --audit-plugins \
  --dir ./plugins \
  --json ./audit-report.json \
  --markdown ./audit-report.md \
  --format markdown \
  --fail-on-warn
```

Add `--security` to include static CWE and backdoor rules (see [`PLUGIN_SECURITY_CATALOG.md`](PLUGIN_SECURITY_CATALOG.md)). Add `--sharded` when auditing a plugin stack for multi-node `GoldLeaf + Quicksilver` deployments ([`SHARD_READY`](DEFINITIONS.md#shard-compatibility-codes) / `SHARD_WARN_LOCAL_HEAP` / `SHARD_UNSUPPORTED_LOCAL_CLOSURE`).

### CLI Flags & Exit Codes

| Flag | Description |
| :--- | :--- |
| `<dir>` or `--dir <dir>` / `--plugins <dir>` | Target plugins directory (defaults to `./plugins`). |
| `--json <file>` | Write full machine-readable JSON report. |
| `--markdown <file>` / `--md <file>` | Write Markdown triage report. |
| `--format <text\|json\|markdown>` | Console stdout format (default `text`). |
| `--fail-on-warn` / `--strict` | Exit non-zero on `WARNING` findings as well as `CRITICAL` hazards. |
| `--security` | Opt-in: include static CWE and backdoor bytecode checks (`SEC-*`). |
| `--no-security` | Compatibility-only mode (default; accepted as an explicit no-op for scripts). |
| `--sharded` | Include multi-node sharding compatibility classifications. |
| `--ownership-snapshot <file>` | Optional custom `server-ownership-contracts.bin` snapshot path. |

- **Exit `0`:** No `CRITICAL` hazards (and no `WARNING`s if `--fail-on-warn` is set).
- **Exit `1`:** One or more `CRITICAL` hazards (or `WARNING`s with `--fail-on-warn`).
- **Exit `2`:** Missing/unreadable directory, I/O error, or invalid snapshot path.

### Verdict & `DEVIATION_*` Triage Table

| Verdict / Finding | Meaning | Operator Action |
| :--- | :--- | :--- |
| `SAFE` (`NATIVE_FOLIA`) | Declares `folia-supported: true`; runs at `~0 ns` intake bypass. | Deploy directly. |
| `SAFE` ([`COMPAT_AUTO_BRIDGED`](DEFINITIONS.md#compat-codes)) | Standard Bukkit/Paper plugin bridged lock-free by Engine-Managed Locality without bytecode rewrites. | Deploy directly; verify on staging. |
| `WARN` (`COMPAT_INTAKE_REWRITTEN`) | Standard Paper plugin rewritten deterministically at load time and cached in `.goldleaf/compat-cache/` (exits `0` by default; exits `1` with `--fail-on-warn`). | Verify on staging. |
| `WARN` (`COMPAT_ESCALATED_WARN`, including advisory [`DEVIATION_ENTITY_AI_BITMASK`](DEFINITIONS.md#deviation-codes)) | Advisory threading/scheduler, collection, or `Brain#memories` reflection pattern (the latter auto-disables the AI bitmask gate for compatibility). | Test on staging; optionally run with `-Dgoldleaf.locality.strict=true` for strict Folia QA. |
| `HAZARD` (`COMPAT_REJECTED_UNSAFE`: [`DEVIATION_SPARSE_LCA_RESIDENCY`](DEFINITIONS.md#deviation-codes), `DEVIATION_LCA_DISK_FORMAT`, `DEVIATION_ZERO_ALLOC_CONNECTION`, `DEVIATION_REGIONIZER_INTERNALS`, `DEVIATION_NATIVE_WORLDGEN_PIPELINE`) | Bypasses Bukkit/Paper contracts (direct `PalettedContainer`/`sections` surgery, raw `.mca` disk scraping, `ByteBuddy`/reflective `Connection#pendingActions` surgery, Moonrise/`ThreadedRegionizer` reflection, or NMS `NoiseChunk`/`ChunkStatus` reflection). Rejected fail-closed to prevent `.lca` or tick-state corruption. | Replace with a supported alternative (e.g., standard `WorldEdit` using `PaperBulkBlockEditSpi` instead of `FAWE`, Folia-native `PacketEvents` instead of NMS-reflecting `ProtocolLib`, datapack worldgen instead of NMS-hooking `Iris`, or `api/anvil-api` for offline region tooling). |
| `UNREADABLE_ARCHIVE` | Corrupt or unreadable `.jar` file. | Re-download and verify plugin checksum. |

---

## 3. World Migration & Rollback Runbook (`--goldleaf-migrate`)

GoldLeaf's MIT-licensed `LcaMigrationCli` converts `region/`, `entities/`, and `poi/` losslessly between vanilla `.mca` and [`LCA-ICD-3.0`](DEFINITIONS.md#lca-icd-30) `.lca` with **atomic temp-file + `fsync` writes** and **zero modification or deletion of source files** (`goldleaf-ADR-005`, `goldleaf-ADR-014`).

> **Existing `.mca` worlds:** Migration is optional. Existing `.mca` worlds are detected at startup and remain unmodified (`storage.auto-migrate-mca: false`). Migrate when you want `.lca`'s `-53%` to `-61%` disk footprint, faster reload/save times, and inline Hamming `(72,64)` [`SEC-DED`](DEFINITIONS.md#hamming-sec-ded) 1-bit error recovery.

### CLI Flags

| Flag | Description |
| :--- | :--- |
| `--from <mca\|lca>` | Source format (`mca` or `lca`). |
| `--to <lca\|mca>` | Target format (must differ from `--from`). |
| `--world <dir>` | Source world directory containing `region/`, `entities/`, and/or `poi/`. |
| `--output <dir>` | Destination directory (required unless `--dry-run` is set; source files are never deleted). |
| `--dry-run` | Scan all chunks, report exact byte/chunk counts and corrupt entries, and write zero files. |
| `--verify` | Re-read every converted chunk and assert chunk-by-chunk SHA-256 NBT parity; exits non-zero on any mismatch or ECC fault (`S-004`). |

### Forward Migration (`.mca` -> `.lca`)

1. **Stop the server** (`/stop`) and take a verified offline backup of `./world`.
2. **Dry-run audit** (zero disk writes):
   ```bash
   java -jar goldleaf-26.3-<build>.jar --goldleaf-migrate \
     --from mca --to lca --world ./world --dry-run
   ```
   Confirm `exit=0` and `corrupt=0`.
3. **Convert into a separate output directory with full chunk-by-chunk `--verify`:**
   ```bash
   java -jar goldleaf-26.3-<build>.jar --goldleaf-migrate \
     --from mca --to lca --world ./world --output ./world-lca --verify
   ```
   Confirm `exit=0`, `corrupt=0`, `mismatches=0`, and `verified == converted`.
4. **Repeat Steps 2–3** for `world_nether/DIM-1` and `world_the_end/DIM1` (or MC `26.x` `world/dimensions/minecraft/{overworld,the_nether,the_end}`) as applicable.
5. **Swap converted region directories into place** (keeping `./world-mca-backup` archived until after a clean production boot and `/stop`).

### Rollback / Export Back to Vanilla Paper or Folia (`.lca` -> `.mca`)

Export a GoldLeaf `.lca` world back to vanilla `.mca`:

1. **Stop GoldLeaf** (`/stop`).
2. **Export with chunk-by-chunk `--verify`:**
   ```bash
   java -jar goldleaf-26.3-<build>.jar --goldleaf-migrate \
     --from lca --to mca --world ./world --output ./world-restored-mca --verify
   ```
   Confirm `exit=0`, `corrupt=0`, `mismatches=0`, and `verified == converted`.
3. **Copy non-region metadata** (`level.dat`, `playerdata/`, `advancements/`, `stats/`, `data/`, `datapacks/`) alongside the verified `region/`, `entities/`, and `poi/` directories, then boot stock Paper or Folia against `./world-restored-mca`.

---

## 4. Native Snapshots, Action Audit & Recovery (`ADR-054` / `ADR-055`)

GoldLeaf provides two history planes under one command tree (`/goldleaf history`, built-in shorthand `/goldleaf h`) and one offline CLI (`--goldleaf-history`):
- **4D Point-in-Time Snapshots (`goldleaf-ADR-054`, `.lcp`):** Always active as part of GoldLeaf's storage layer (standalone or delegated via `history.storage-daemon.enabled`). Captures chunk voxels, biomes, block entities, entities/POI, `playerdata/<uuid>.dat`, `advancements/<uuid>.json`, `stats/<uuid>.json`, and hash-deduplicated `level.dat` + `data/*.dat` off-tick into content-addressed `4x4x4` Merkle octant archives (`history/snapshots/`) with tiered Hot/Warm/Cold retention, `SUB-06` copy-on-first-edit + Hot strict-audit elision, live region-thread block and entity rewind, and bootable offline `checkout`.
- **Causal Action Audit (`goldleaf-ADR-055`, `LCAU-1.0` / `LCAX-1.0`):** Enabled by default (`history.actions.enabled: true`). Captures block breaks/placements/explosions/fire (including pre-removal `BlockEntity` NBT), container and hopper transfers (including non-empty item `DataComponentPatch` metadata with repeating plain-item `#hopper` noise exclusion while keeping Paper's `hopper.disable-move-event: true`), Tier 1 high-value entity kills and container minecarts (preserving `Motion` velocity and items), hanging/armor-stand placements and breaks, proximal `4x4x4`-octant collapsed unnamed mob kills, sign edits, and bulk edits into per-region primitive rings (`history/actions/`) with rebuildable external sidecar indexes, `AUDIT-10` tiered compaction, and conflict-aware selective rollback + restart-safe undo.

When `history.actions.enabled` is set to `false`, action mutation seams execute a single volatile boolean check while built-in 4D storage snapshots remain active.

### Offsite Backups and Disaster Recovery Scope

On-host `.lcp` snapshots and `.lcau` action archives cover world chunks, block entities, entities, POI, `playerdata/`, `advancements/`, `stats/`, `level.dat`, and `data/*.dat` for in-server operational recovery (grief rollbacks, surgical box/chunk rewinds, paired playerdata restore, bootable offline checkouts, and single-sector bit-rot healing). They do not replace offsite backups for host-level failure domains:
- **Replicate offsite** (`restic`, `borg`, `rclone`, or `storage-daemon` LAN/object replication) to protect against SSD failure, host loss, ransomware, or accidental deletion of the server directory.
- **Include server binaries and plugin state** in offsite backups: `datapacks/`, `plugins/` data folders, `config/`, and external plugin databases.

### Configuring (`config/goldleaf-history.yml`)

1. 4D snapshots are always active (legacy `history.snapshots.enabled: false` logs a warning and is ignored). Control causal action audit in `config/goldleaf.yml`:
   ```yaml
   history:
     actions:
       enabled: true
   ```
2. On first boot, GoldLeaf generates `config/goldleaf-history.yml` with retention, disk cap, command alias, and policy settings:
   - `commands.aliases`: opt-in top-level shortcuts (for example `["glh"]`); `/goldleaf h` is always registered and zero top-level aliases are claimed by default.
   - `commands.require-preview-above-blocks`: default `4096`; edits above this size (or using `preview`, `r:global`, `conflicts:overwrite-with-audit`, `containers:force-with-audit`, or `purge`) return a preview summary and a 60-second sender-bound confirmation token.
   - `snapshots.hot-retention-hours` (`24`), `warm-retention-days` (`14`), `cold-retention-days` (`30`), `max-archive-gb` (`8`), `copy-on-first-edit` (`true`), `hot-elision-with-strict-audit` (`true`).
   - `actions.retention-days` (`30`), `max-archive-gb` (`4`), `sidecar-mode` (`bloom-full` default; `none`, `bloom-hot`, `exact-full`), `conflict-policy` (`preserve-newer` default), `default-container-policy` (`quarantine-diff` default), `coreprotect-api-compat` (`false` default; set `true` to expose `WorldHistoryService#coreProtectCompat()`).

### Fine-Grained Permissions (`goldleaf.history.*`)

Any sender holding at least one child `goldleaf.*` permission can invoke `/goldleaf`:

| Permission | Verbs / Capabilities |
| :--- | :--- |
| `goldleaf.history.inspect` | `inspect` (wand toggle and coordinate inspect), `page` |
| `goldleaf.history.lookup` | `lookup`, `snapshots`, `status`, `page` |
| `goldleaf.history.rollback` | `rollback`, `undo`, `confirm`, `cancel` |
| `goldleaf.history.rewind` | `rewind`, `undo`, `confirm`, `cancel` |
| `goldleaf.history.override` | `r:global`, `containers:force-with-audit`, `conflicts:overwrite-with-audit` |
| `goldleaf.history.admin` | `checkpoint`, `verify`, `purge`, `index` |

### Common Operator Workflows (`/goldleaf history`)

All archive reads, diff planning, and verification run off-tick ([`S-005`](DEFINITIONS.md#s-005)). Block mutations execute through `GoldLeafBulkBlockEditService` (using direct cold `.lca` section edits for unloaded chunks and owning-region dispatch for loaded chunks).

```text
# Toggle the in-game inspect wand (left-click or right-click any block without mutating it)
/goldleaf history inspect

# Inspect a specific coordinate from chat or console, then page results
/goldleaf history inspect 120 64 -40 w:world
/goldleaf history page 2

# Filter action history by actor, radius, time window, action type, block spec, world, or causal root ID
/goldleaf history lookup u:Griefer t:2h r:30 a:block_break b:diamond_ore w:world
/goldleaf history lookup cause:42

# Preview and execute a conflict-aware selective player rollback (preserves later edits by others)
/goldleaf history rollback u:Griefer t:2h r:40 preview
/goldleaf history confirm <token>

# Undo a single explosion, piston burst, or bulk-edit chain by its causal root ID
/goldleaf history rollback cause:42

# Flush dirty loaded chunks into a manual snapshot checkpoint, then verify both archives
/goldleaf history checkpoint
/goldleaf history verify

# List retained snapshots and surgically rewind a region, bounding box, or full archived world scope
/goldleaf history snapshots
/goldleaf history rewind t:30m r:50 containers:quarantine-diff preview
/goldleaf history confirm <token>

# Reverse a previous rollback or rewind using the printed undoId (persisted across restarts)
/goldleaf history undo <undoId>

# Check archive health (standalone or storage-daemon), rebuild .lcax sidecars, or purge old segments and compact snapshots
/goldleaf history status
/goldleaf history index rebuild
/goldleaf history purge 30d
```

**Container anti-dupe policies (`containers:`):**
- `quarantine-diff` (default): skips live containers that changed after target time and reports modified containers so items are not duplicated.
- `skip-containers`: leaves all container block entities untouched during rewind/rollback.
- `paired-playerdata`: pairs container restoration with `players:<name|uuid|in-scope>` inventory sync.
- `force-with-audit`: forces container overwrite (requires `goldleaf.history.override` and logs a `WARNING` audit record).

### Offline Disaster Recovery (`--goldleaf-history`) & Hot Filesystem Backups

Inspect, verify, heal, query, export, or check out archives without booting the server:

```bash
# List retained snapshot epochs
java -jar goldleaf-26.3-<build>.jar --goldleaf-history snapshots --archive ./history

# Verify SEC-DED pointers, CRC-32C framing, and sidecar/meta integrity (exits non-zero on fault)
java -jar goldleaf-26.3-<build>.jar --goldleaf-history verify --archive ./history --deep-decode

# Recover damaged archives non-destructively into a separate directory
java -jar goldleaf-26.3-<build>.jar --goldleaf-history heal --archive ./history --output ./history-healed

# Check out a world or region snapshot at a specific timestamp into a separate output directory
java -jar goldleaf-26.3-<build>.jar --goldleaf-history checkout \
  --archive ./history --time 2026-12-18T10:00:00Z --scope world --output ./world-checkout

# Query or export action history offline with named actors, action/block filters, and state-palette decoding (JSONL or CSV)
java -jar goldleaf-26.3-<build>.jar --goldleaf-history query --archive ./history --actor Griefer a:block_break b:oak_planks
java -jar goldleaf-26.3-<build>.jar --goldleaf-history export --archive ./history --output ./audit.jsonl --format jsonl

# Deterministically rebuild .lcax sidecar indexes from immutable data segments
java -jar goldleaf-26.3-<build>.jar --goldleaf-history rebuild-index --archive ./history --mode bloom4
```

For external offsite backups (`restic`, `borg`, `rsync`, or ZFS/Btrfs snapshots) on a running server, flush all regions first via GoldLeaf's restored region-safe `/save-off`, `/save-all flush`, copy `./world` and `./history`, then run `/save-on`.

---

## 5. Production Launch, Fast Boots & Release Bundle Verification

### Standard Launch (OpenJDK 25)

```bash
java -Xms4G -Xmx4G --enable-native-access=ALL-UNNAMED -jar goldleaf-26.3-<build>.jar --nogui
```

Pass `-Dgoldleaf.native.disable=true` to run on pure Java Tier-0 fallback without loading native C11 libraries.

### Leyden AOT Fast Warm Restarts (`~2.3 s` vs `~6.8 s`)

Download `goldleaf-launch.py` from the same GitHub Release (or run `scripts/goldleaf-launch.py` from a source checkout):

```bash
python3 ./goldleaf-launch.py \
  --jar goldleaf-26.3-<build>.jar \
  --ram 4G \
  --gc-profile auto \
  --aot
```

### Region-Aware Spark Profiling

GoldLeaf bundles a region-aware Spark profiler (`RegionizedSparkPlugin`) enabled by default (`spark.enabled: true` in `paper-global.yml`):
- `/spark tps`: live worst-region and aggregate TPS/MSPT.
- `/spark profiler start --timeout 60`: samples all active Folia region tick threads concurrently.
- `/goldleaf hud`: live per-region tick, entity, and storage telemetry.

### Verify Official Release Bundles & Multi-OS Natives

Official `v26.3-beta.1` bundles ship `goldleaf-26.3-<build>.jar` (containing precompiled native libraries for `linux-x86_64`, `linux-aarch64`, and `windows-x86_64`), paired with `.sha256`, CycloneDX 1.5 `.sbom.json`, `native-provenance.json`, `bluemap-lca-addon-26.3-<build>.jar`, `egg-goldleaf.json`, `goldleaf-launch.py`, and `verify_goldleaf.py`:

```bash
sha256sum -c goldleaf-26.3-<build>.jar.sha256
```

```bash
python3 ./verify_goldleaf.py verify-artifact \
  --jar ./goldleaf-26.3-<build>.jar \
  --sha256 ./goldleaf-26.3-<build>.jar.sha256 \
  --out-dir ./verify-out
```

For full third-party `.lca` round-trip, 1-bit Hamming `SEC-DED` recovery, and cross-fork benchmark commands, see [`docs/testing/SELF_VERIFICATION.md`](testing/SELF_VERIFICATION.md).
