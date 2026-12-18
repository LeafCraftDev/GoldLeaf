# GoldLeaf Operator Runbook (`v26.3-beta.1`)

Production operations guide for GoldLeaf (`MC 26.3+`, OpenJDK `25`): `config/goldleaf.yml` key reference, offline plugin preflight (`--audit-plugins`), lossless `.mca <-> .lca` world migration and rollback (`--goldleaf-migrate`), fast boots, and multi-OS release verification.

> **Command block rule:** Each code block below is an independent command unless a section numbers sequential steps.

---

## 1. `config/goldleaf.yml` Reference

GoldLeaf writes **25 operator-facing keys** to `config/goldleaf.yml` on first boot (`REQ-GL-PARITY-002`, `goldleaf-ADR-014`). Every key controls infrastructure, hardware scaling, storage, network offload, or opt-in integrations; vanilla gameplay mechanics remain in upstream Paper and Spigot configs.

- **Upstream configs untouched:** GoldLeaf does not mutate existing `paper-global.yml`, `paper-world-defaults.yml`, or `spigot.yml` files (`GlobalConfiguration.UnsupportedSettings` defaults remain `false`). Newly generated `paper-global.yml` files raise only `player-max-chunk-send-rate: 250.0` and `player-max-chunk-load-rate: 300.0` (existing configs with caps `< 150` receive a non-mutating `LOW_CHUNK_RATE_CAP` startup advisory).
- **Paper plugin compatibility:** [`Engine-Managed Locality`](DEFINITIONS.md#engine-managed-locality) (`goldleaf-ADR-044`) is active by default and has no `goldleaf.yml` keys. Pass `-Dgoldleaf.locality.strict=true` on staging servers when auditing upstream stock-Folia plugin portability.
- **Fail-closed validation ([`S-004`](DEFINITIONS.md#s-004)):** Invalid types, inverted bounds, or unknown enum values abort startup with `ConfigurateException`. Unrecognized YAML keys emit a `WARN` log.
- **Advanced overrides preserved:** Internal engine knobs (for example `entities.travel-spawn-damping-enter-mspt: 30.0`, `entities.travel-spawn-damping-enter-entities: 400`, or `storage.lca-compact-heap-pressure-ratio: 0.70`) remain automatic in code and are honored, validated, and preserved on save only when written into `config/goldleaf.yml`.
- **Multi-node sharding split:** Setting `sharding.enabled: true` generates sibling `config/goldleaf-sharding.yml` for cluster topology ([`LSHD`](DEFINITIONS.md#lshd-v1) v1 / `Quicksilver`) so single-host `config/goldleaf.yml` omits cluster topology keys.

### Complete Key Table (`25` Keys)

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

### Default-On Parity Guardrails (`v26.3-beta.1`)

All default-on performance features preserve `100%` vanilla/Paper/Folia gameplay under healthy `20.0 TPS` and healthy heap (`REQ-GL-PARITY-001`):
- `entities.travel-spawn-damping-enabled` engages **only** when region 5 s rolling MSPT `>= 30.0 ms` OR region loaded entities `>= 400` (`0%` effect on healthy regions).
- `entities.cache-unreachable-villager-pois` invalidates immediately on any endpoint, intermediate corridor, or nearby detour chunk/section [`sectionEpoch`](DEFINITIONS.md#sectionepoch) block mutation.
- `storage.lazy-entity-hydration` / `storage.lazy-entity-refreeze` keep entities hydrated out to player tracking range under healthy heap when `view-distance > simulation-distance`, deferring/refreezing inside the tracking ring only under heap pressure (`>= lca-compact-heap-pressure-ratio`).

---

## 2. Offline Plugin Audit Runbook (`--audit-plugins`)

Scan a `plugins/` directory offline before upgrading or deploying, without booting the server, loading plugin classes, or writing world files (`goldleaf-ADR-018`, `goldleaf-ADR-044`). For the plugin compatibility guide, supported alternatives, and canonical `DEVIATION_*` code reference, see [`docs/COMPATIBILITY.md`](COMPATIBILITY.md).

### Standard Audit Command

```bash
java -jar goldleaf-26.3-paperclip.jar --audit-plugins ./plugins
```

### CI / Automation & Sharded Cluster Audit

```bash
java -jar goldleaf-26.3-paperclip.jar --audit-plugins \
  --dir ./plugins \
  --json ./audit-report.json \
  --markdown ./audit-report.md \
  --format markdown \
  --fail-on-warn
```

Add `--sharded` when auditing a plugin stack for multi-node `GoldLeaf + Quicksilver` deployments ([`SHARD_READY`](DEFINITIONS.md#shard-compatibility-codes) / `SHARD_WARN_LOCAL_HEAP` / `SHARD_UNSUPPORTED_LOCAL_CLOSURE`).

### CLI Flags & Exit Codes

| Flag | Description |
| :--- | :--- |
| `<dir>` or `--dir <dir>` / `--plugins <dir>` | Target plugins directory (defaults to `./plugins`). |
| `--json <file>` | Write full machine-readable JSON report. |
| `--markdown <file>` / `--md <file>` | Write Markdown triage report. |
| `--format <text\|json\|markdown>` | Console stdout format (default `text`). |
| `--fail-on-warn` / `--strict` | Exit non-zero on `WARNING` findings as well as `CRITICAL` hazards. |
| `--sharded` | Include multi-node sharding compatibility classifications. |
| `--ownership-snapshot <file>` | Optional custom `server-ownership-contracts.bin` snapshot path. |

- **Exit `0`:** No `CRITICAL` hazards (and no `WARNING`s if `--fail-on-warn` is set).
- **Exit `1`:** One or more `CRITICAL` hazards (or `WARNING`s with `--fail-on-warn`).
- **Exit `2`:** Missing/unreadable directory, I/O error, or invalid snapshot path.

### Verdict & `DEVIATION_*` Triage Table

| Verdict / Finding | Meaning | Operator Action |
| :--- | :--- | :--- |
| `SAFE` (`NATIVE_FOLIA`) | Declares `folia-supported: true`; runs at `~0 ns` intake bypass. | Deploy directly. |
| `SAFE` ([`COMPAT_AUTO_BRIDGED`](DEFINITIONS.md#compat-codes) / `COMPAT_INTAKE_REWRITTEN`) | Standard Bukkit/Paper plugin bridged lock-free by Engine-Managed Locality or deterministic load-time intake rewrite. | Deploy directly; verify on staging. |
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
   java -jar goldleaf-26.3-paperclip.jar --goldleaf-migrate \
     --from mca --to lca --world ./world --dry-run
   ```
   Confirm `exit=0` and `corrupt=0`.
3. **Convert into a separate output directory with full chunk-by-chunk `--verify`:**
   ```bash
   java -jar goldleaf-26.3-paperclip.jar --goldleaf-migrate \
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
   java -jar goldleaf-26.3-paperclip.jar --goldleaf-migrate \
     --from lca --to mca --world ./world --output ./world-restored-mca --verify
   ```
   Confirm `exit=0`, `corrupt=0`, `mismatches=0`, and `verified == converted`.
3. **Copy non-region metadata** (`level.dat`, `playerdata/`, `advancements/`, `stats/`, `data/`, `datapacks/`) alongside the verified `region/`, `entities/`, and `poi/` directories, then boot stock Paper or Folia against `./world-restored-mca`.

---

## 4. Production Launch, Fast Boots & Release Bundle Verification

### Standard Launch (OpenJDK 25)

```bash
java -Xms4G -Xmx4G --enable-native-access=ALL-UNNAMED -jar goldleaf-26.3-paperclip.jar --nogui
```

### Leyden AOT Fast Warm Restarts (`~2.3 s` vs `~6.8 s`)

```bash
python3 GoldLeaf/scripts/goldleaf-launch.py \
  --jar goldleaf-26.3-paperclip.jar \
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

Official `v26.3-beta.1` bundles ship a unified Paperclip JAR containing precompiled native libraries for `linux-x86_64`, `linux-aarch64`, and `windows-x86_64`, paired with `.sha256`, CycloneDX 1.5 `.sbom.json`, and `native-provenance.json`:

```bash
sha256sum -c goldleaf-26.3-beta.1-paperclip.jar.sha256
```

```bash
python3 GoldLeaf/benchmarks/verify_goldleaf.py verify-artifact \
  --jar ./goldleaf-26.3-beta.1-paperclip.jar \
  --sha256 ./goldleaf-26.3-beta.1-paperclip.jar.sha256 \
  --out-dir ./verify-out
```

For full third-party `.lca` round-trip, 1-bit Hamming `SEC-DED` recovery, and cross-fork benchmark commands, see [`docs/testing/SELF_VERIFICATION.md`](testing/SELF_VERIFICATION.md).
