# GoldLeaf Overview

**GoldLeaf** is an open-source **Folia `26.3+` (Java 25)** multithreaded Minecraft server fork maintained by LeafCraft. It modifies server engine subsystems (threading, storage, memory, networking, world generation, and multi-node scaling) while keeping upstream Paper and Folia gameplay defaults intact and targeting public Bukkit, Paper, and Folia APIs.

---

## 1. Scope: Default, Optional, and Companion Tools

- **Default subsystems (active with default config):** Auto-sized region threading for `4+` cores, Paper + Folia plugin compatibility ([`goldleaf-ADR-044`](adr/goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md), no `goldleaf.yml` keys), native `.lca` world storage (with non-destructive `.mca` auto-detect and lossless export), tight-heap memory residency, native CPU SIMD worldgen and `libdeflate`, Leyden AOT restarts, and region-aware Spark.
- **Optional subsystems (disabled by default in `config/goldleaf.yml`):** OpenCL/Vulkan GPU worldgen and wire offload, entity compute/NPU offload, dynamic simulation distance, technical SMP client protocols (`Servux`, `Syncmatica`, `Jade`, `AppleSkin`, `XaeroMap`), `/bot` fake players, chat-signing disable, and CRIU wake-on-join hibernation.
- **Companion tools:** `Quicksilver` (multi-node world sharding), `goldleaf-lod-client` (256-chunk `.lca` distant terrain for Voxy and Distant Horizons), planned `:GoldLeaf:storage-daemon`, and standalone MIT `api/anvil-api`.

**Scope and compatibility boundaries:** GoldLeaf keeps upstream Paper, Spigot, and Folia gameplay defaults unchanged, with no bundled gameplay tweak toggles and no default-on mob, hopper, or redstone throttling. It targets unobfuscated Minecraft `26.3+` on Java `25` through public Bukkit, Paper, and Folia APIs; plugins that rely on `Unsafe`, private NMS/Netty reflection, raw `.mca` disk reads, or other forks' proprietary APIs fail preflight with `DEVIATION_*` diagnostics (see [`docs/COMPATIBILITY.md`](COMPATIBILITY.md)).

---

## 2. Upstream Engine Constraints and GoldLeaf Changes

Existing Minecraft server architectures face distinct engine constraints:

- **Single-threaded Paper forks** (Paper, Purpur, LeafMC) execute the entire world on one main tick loop. A single high-load district (storage hall, quarry, or perimeter farm) lowers TPS for every player on the server. To reduce tick time under load, several forks provide global degradation settings (aggressive entity activation ranges, Dynamic Activation of Brain, or async shared-state shortcuts) that alter vanilla redstone timings, hopper chains, and farm mechanics.
- **Stock Folia** removes the single-thread bottleneck by splitting loaded chunks into independent regions that tick in parallel. By default, however, stock Folia collapses hosts with `<= 8` cores down to **1 tick thread**, rejects non-Folia Paper plugins at boot while leaving core Bukkit APIs (`CraftScoreboard`, `createWorld`/`unloadWorld`, `CraftScheduler`, off-region `getTPS`, same-region `teleport0`) throwing `UnsupportedOperationException`, and retains vanilla `.mca` 4 KiB sector padding, chunk-save stalls, and high JVM memory residency.
- **Clean-room rewrites** (Rust/C++ server implementations) reduce unhibernated idle RAM, but do not run the Bukkit/Paper/Folia plugin ecosystem and implement a subset of vanilla survival, anti-cheat, redstone, and 3-dimension farm behavior.

GoldLeaf modifies Folia's engine layer across plugin compatibility, storage I/O, small-host region threading, memory residency, worldgen throughput, and startup time.

---

## 3. Hardware Scaling Tiers

GoldLeaf uses one unified engine architecture across constrained hosts, single-host SMP boxes, and multi-node clusters:

| Tier | Typical Hardware | Upstream Bottlenecks | GoldLeaf Engine Mechanism |
| :--- | :--- | :--- | :--- |
| **Constrained Hosts (4-8 cores, 1-2 GiB RAM)** | Ex-office PCs, mini-PCs, and `1-2 GiB` containers (`i5-8500T`, `i7-9700`, Xeon/Precision towers, NVMe or HDD) | Lower single-core IPC saturates single-threaded Paper while leaving 80%+ of CPU cores idle; stock Folia collapses `<= 8` cores to `1` tick thread by default and consumes `~3 GiB` RSS at `vd=16`. | Hardware-envelope auto-tuning allocates multi-region tick threads by core count, while `.lca` off-heap residency, non-hydrating visual streaming, and Ghost View-Ring cut tight-heap RSS by `-47.6%` vs. stock Folia. |
| **Single-Host SMP Servers** | Dedicated boxes and VPS hosts running Paper and Folia plugin stacks | Moving from Paper to stock Folia rejects non-Folia plugins and requires manual scheduler rewrites across cross-region API calls. | Lock-free Paper plugin compatibility and Engine-Managed Locality (`goldleaf-ADR-044`) run standard Paper plugins alongside native Folia plugins across region threads without global tick locks. |
| **Multi-Node Clusters** | 500-2,000+ players across one continuous world on multiple physical nodes | Single-machine limits partition worlds into separate proxy lobbies or closed-source sharding stacks. | `LSHD` v1 region-lease ownership, `Quicksilver` stay-in-play swaps (`startConfigCount=0`), cross-node border sync, and `.lca` region handoffs distribute one world across multiple machines. |

All three tiers hit the same five engine bottlenecks: **storage/save stalls**, **heap density**, **multi-core and multi-node scaling**, **worldgen bursts**, and **plugin compatibility**.

---

## 4. Cross-Fork Engine Comparison

| Capability | Paper | Purpur / LeafMC | Stock Folia | CanvasMC (`26.3`) | GoldLeaf |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Regionized multi-core ticking** | No (1 main thread) | No (1 main thread) | Yes (`<= 8` cores defaults to 1 thread) | Yes (EDF default; opt-in `AFFINITY` work-stealing scheduler + Moonrise executor tweak) | **Yes (auto-tuned for 4-8+ cores, contextual empty-halo splitting, phase-split read-only fan-out)** |
| **Paper & Folia plugin ecosystem** | Full Paper/Bukkit plugins | Full Paper/Bukkit plugins | Folia-native plugins only (`folia-supported: true` required; core APIs throw `UnsupportedOperationException`) | Folia/Canvas-native plugins only (`folia-supported`/`canvas-supported`) | **Folia-native (`~0 ns` intake bypass) + lock-free Paper compatibility & Engine-Managed Locality (`goldleaf-ADR-044`, no `goldleaf.yml` keys), plus off-thread bytecode preflight & `DEVIATION_*` diagnostics** |
| **Vanilla technical & farm parity by default** | Paper defaults (vanilla redstone dust; `unsupported-settings` exploits off & Spigot activation ranges on by default) | Paper defaults; frequently relaxed by tuning presets | Paper defaults + regionized tick isolation (Starlight lighting, no cross-region tick sync) | Paper/Folia defaults + opt-in Purpur/Luminol gameplay & degradation toggles | **Matches Paper/Folia gameplay defaults verbatim (`UnsupportedSettings`, `paper-world-defaults.yml`, and `spigot.yml` untouched; `6/6` 3-dim technical farms verified; new `paper-global.yml` chunk send/load caps raised to `250/300` without mutating existing configs)** |
| **Native `.lca` world storage (default; `.mca` auto-detect)** | No (`.mca` only) | No (`.mca` / third-party `.linear`) | No (`.mca` only) | No (`.mca` only; `11.68-11.74 KiB/ch` in Chunky 10k) | **Yes (uncompressed `0-LZ` `.lca` v3: `-53.5%` smaller on 4,096-chunk benchmark / `6,144.6 B/ch`, `-42.5%` vs. CanvasMC on Chunky 10k at `6.75 KiB/ch`; `7,449 ch/s` median / `8,192 ch/s` peak warmed NVMe reload; Hamming `(72,64)` `SEC-DED` 1-bit recovery; lossless MIT `.mca` round-trip)** |
| **Accelerated vanilla-exact worldgen (CPU SIMD + OpenCL / Vulkan GPU)** | Java CPU only | Java CPU only | Java CPU only | Java CPU only (`294.0-297.4 ch/s` on Chunky 10k with `AFFINITY` + Vector SIMD) | **Yes (`463.6 ch/s` CPU-AVX2 vs. CanvasMC's `297.4 ch/s` on identical durable Chunky 10k; `1,043.5 ch/s` high-concurrency AVX2 CPU, `1,226.2-1,257.3 ch/s` vanilla-exact / `1,730.2-1,765.1 ch/s` opt-in OpenCL GPU and `504.9 ch/s` Vulkan SPIR-V on RTX 3090; bundled `AVX-512`+`VNNI`/`VPOPCNTDQ`/`VBMI2` and `linux-aarch64` `NEON`/`SDOT`)** |
| **Region-aware Spark profiler & diagnostics** | Bundled Spark (single-thread) | Bundled Spark (single-thread) | Disabled (`if (false)`) | Region-aware Spark (`FoliaSparkPlugin`) | **Region-aware Spark (`RegionizedSparkPlugin`: `RegionThreadDumper`, worst-region `RegionTickStatistics`, lock-free `RegionWorldInfoProvider`) + `/goldleaf hud`, boot/shutdown waterfall telemetry, and region watchdog (`goldleaf-ADR-011`)** |
| **Memory residency & warm boot (JDK 25 Leyden AOT)** | Manual | Manual | Manual | Pure vanilla hydration (`+16.3%` higher resting PSS & `+27.6%` slower cold boot than GoldLeaf on `26.3`) | **Tight-heap `-47.6%` RSS vs. stock Folia (`-14.0%` resting PSS & `-21.6%` faster cold boot vs. CanvasMC `26.3`), non-hydrating outer visual streaming + Ghost View-Ring default-on; Leyden AOT warm boot `6.74-6.83 s -> 2.27-2.36 s` (`2.88-2.97x` faster)** |
| **Hotspot crowds, entity storms & multi-node scaling** | Single-node only | Single-node only | Single-node only | Single-node only; no tickless entity dormancy (`0.59 TPS` @ `300p` S1, `5.36 TPS` @ `50k` shulkers, `2.75 TPS` @ S4 flight, `40.79 ms` @ `150p` S6) | **Yes (holds `20.00 TPS` @ `300p` lossless S1 `30.53 ms`, `50k` shulkers `2.91 ms`, S4 `19.51 TPS`, S6 `18.73 ms`; plus `GoldLeaf` LSHD v1 + `Quicksilver` stay-in-play swap with `startConfigCount=0`, `2.39x` native `libdeflate`, `77.6x` proxy entity fan-out up to `1,132` bots, `24.40x` GPU tracker; `8/8 PASS` + full CanvasMC head-to-head in [`SCORECARD.md`](testing/SCORECARD.md))** |
| **Patch & native engine footprint on MC `26.3+`** | Baseline | Hundreds of gameplay & tweak patches | Thin (`21` base patches) | Paper + bundled region-threading & QoL patches | **Hybrid Engine Fork (`53` GoldLeaf feature patches: `41` Minecraft + `11` Paper + `1` API / `~33.4k` diff lines over Folia + `~827 KiB` handwritten C11/SIMD/OpenCL/Vulkan native sources, split into Layer 1 SPIs and Layer 2 engines)** |

---

## 5. Engine Subsystems

### 5.1 Paper and Folia Plugin Compatibility

Active by default ([`goldleaf-ADR-044`](adr/goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md), `ADR-007`, [`COMPATIBILITY.md`](COMPATIBILITY.md)):

- **Engine-Managed Locality (no `goldleaf.yml` keys):** Stock Folia exposes raw region-threading topology at every Bukkit API boundary, rejecting non-Folia plugins and requiring manual `50 ms` tick-boundary thread hops for Folia-native plugins. GoldLeaf keeps region ownership *inside* the tick engine while routing locality at the Bukkit/Paper boundary across four dispatch classes: (1) lock-free off-region reads via `GlobalStatusPlane` and `TieredChunkReadRouter` / `Sparse LcaNativeChunk`; (2) `~0 ns` inline execution for same-region operations (including intra-region `teleport0`); (3) sub-tick (`< 1 ms`) auto-routed cross-region `void`/packet/command mutations via immediate inboxes and `CausalTicketOrderingQueue`; and (4) owning-region execution, explicit async APIs, or crash-safe in-place `CompatEscrowSpi` + total-order wound-wait deadlock breaking (`CompatWaitForGraph`) for transactional and synchronous `Cancellable` operations (`S-003`).
- **Completed Bukkit/Paper API surface:** Replaces stock Folia `UnsupportedOperationException` stubs with region-safe implementations of `CraftScoreboard` / `CraftScoreboardManager` (packet-backed virtual scoreboards and coordinated vanilla main scoreboard), `createWorld` / `unloadWorld` (plus `createWorldAsync` / `unloadWorldAsync`), off-region `getTPS` / `getAverageTickTime` / `getTickableTileEntityCount`, async `CraftScheduler` delegation, non-blocking `ChatProcessor`, and region-routed Console/RCON coordinate commands for both native Folia and Paper plugins.
- **Deterministic JDK 25 intake correction with `~0 ns` native Folia bypass:** Native `folia-supported: true` plugins bypass intake transformation completely (`~0 ns`). Standard Paper/Spigot JARs pass through `:bytecode-api` static analysis and cached JDK 25 `java.lang.classfile` + ASM load-time intake correction (`.goldleaf/compat-cache/`). This step remaps versioned CraftBukkit descriptors, intercepts mapped Paper/NMS reflection via sentinel handles (`GoldLeafReflectionIntake`), routes `BukkitScheduler` tasks via `AffinitySchedulerBridge`, and hardens eligible escaped interface collections with null-safe concurrent adapters without adding tick-thread locks.
- **Fail-closed encapsulation boundaries and strict QA mode:** Plugins that bypass method contracts via `sun.misc.Unsafe`, `ByteBuddy` connection internals, private Moonrise/NMS reflection, or raw `.mca` file scrapers (`FAWE`, NMS-reflecting `ProtocolLib`/`Iris`, direct `.mca` tools) fail closed at boot preflight and `--audit-plugins` with `DEVIATION_*` diagnostics (full table in [`COMPATIBILITY.md`](COMPATIBILITY.md)). High-throughput bulk edits use GoldLeaf's region-partitioned, `.lca`-aware `PaperBulkBlockEditSpi`. Plugin developers auditing upstream stock-Folia portability can pass `-Dgoldleaf.locality.strict=true` to restore stock `TickThread` exceptions and `TickHazardMonitor` auditing.

### 5.2 Gameplay Parity and Auto-Tuned Threading

Active by default (`goldleaf-ADR-003`, `ADR-008`, `ADR-013`, `ADR-014`, `ADR-039`, `ADR-041`):

- **Upstream Paper/Spigot/Folia gameplay defaults (`goldleaf-ADR-008`, `ADR-013`, `ADR-014`):** GoldLeaf leaves `GlobalConfiguration.UnsupportedSettings` (`allow-piston-duplication`, `allow-permanent-block-break-exploits`, `allow-headless-pistons`, `allow-unsafe-end-portal-teleportation`, `skip-tripwire-hook-placement-validation`), `paper-world-defaults.yml`, and `spigot.yml` untouched (`6/6` 3-dimension technical farms A/B verified) and does not mutate existing operator-edited YAML files. Newly generated `paper-global.yml` files raise only the infrastructure chunk rate caps (`chunk-loading-basic.player-max-chunk-send-rate: 250.0`, `player-max-chunk-load-rate: 300.0`, up from `75.0`/`100.0`) for high view-distance (`vd=16+`) flight (existing configs receive an informational `LOW_CHUNK_RATE_CAP` startup advisory). Technical SMPs that use TNT/carpet/sand duping, bedrock breaking, or vanilla-distance mob activation can enable those toggles in `paper-global.yml` and raise `entity-activation-range` in `spigot.yml`.
- **Workstation-aware threading and contextual parallelism (`goldleaf-ADR-003`, `ADR-039`, `ADR-041`):** When `threaded-regions.threads <= 0`, GoldLeaf inspects the host's CPU core count and allocates multi-region tick threads instead of collapsing 4-8 core machines to a single thread. Level 34-44 regionizer stub deferral, phase-split read-only fan-out (`NaturalSpawner`, `EntityTracker`, chunk encoding), contextual empty-halo region splitting, parallel entity sensors/pathfinding, and farm-safe entity fast paths (`ConfinedMobEpochFolder`, CPU Brain/Goal bitmask gates) hold `20.00 TPS` across 8 live survival regions (`~2,400+` entities) at `5.32-5.50 ms` max MSPT (`13.4%` of 6 tick threads).

### 5.3 Native `.lca` World Storage and Tiered Memory Residency

Active by default, backed by standalone MIT `api/anvil-api` (`goldleaf-ADR-005`, `ADR-014`, `ADR-029`, `ADR-030`, `ADR-037`, `ADR-038`, `ADR-040`):

- **Native `.lca` default with non-destructive `.mca` auto-detection (`goldleaf-ADR-005`, `goldleaf-ADR-014`):** New worlds default to `.lca` (`storage.format: lca`, uncompressed `0-LZ` on-disk format), while existing `.mca` region folders are detected and left unmodified (`storage.auto-migrate-mca: false`). Booting the GoldLeaf JAR on an existing server performs no unsolicited writes to `.mca` world files.
- **No 4 KiB sector fragmentation or NBT save stalls (`goldleaf-ADR-005`, `goldleaf-ADR-029`):** `.lca` v3 removes vanilla `.mca` 4 KiB sector padding and heavy NBT re-serialization on save. It cuts region disk usage by `-53.5%` on the 4,096-chunk benchmark (`6,144.6 B/ch` / `25.17 MB`, up to `-60.9%` on Chunky 10k pregen), speeds up shutdown saves by `~15.5x`, adds inline Hamming `(72,64)` `SEC-DED` 1-bit recovery (`100%` 1-bit flip correction), and keeps generator threads clear of save-queue backpressure.
- **Zero-copy disk-to-memory reload and tight-heap residency (`goldleaf-ADR-030`, `ADR-037`, `ADR-038`, `ADR-040`):** `.lca` uses the same compact layout on NVMe disk, in off-heap active memory (`Sparse LcaNativeChunk` + direct C11 `DELTA_ROARING` readers), and for GPU transfers. Warmed NVMe reload reaches `7,449 ch/s` median (`8,192 ch/s` peak; `83.6-84.9 us/ch` full read, `13.19 us/ch` 1-section probe) at flat `50 ms` max tick RTT. Non-hydrating outer visual streaming (`direct-lca-visual-streaming: true`), Tier-2 Ghost View-Ring (`ghost-view-ring-enabled: true`), lazy chunk/entity structures, and Linux cgroup-v2 page-cache eviction cut tight-heap `-Xmx1G` `vd=16` RSS by `-47.6%` vs. stock Folia (`1,554 MiB` vs. `2,964 MiB`, post-disconnect `RSS-NMT` `-95.0%`).
- **Reversible MIT Migration CLI (`goldleaf-ADR-014`):** A standalone, MIT-licensed `.lca <-> .mca` tool (`--goldleaf-migrate`) supports `--dry-run` (exact savings and health report with no writes) and `--verify` (full chunk-by-chunk semantic round-trip verification) for exporting back to vanilla `.mca`.

### 5.4 Heterogeneous Native SIMD and GPU Acceleration

CPU SIMD acceleration is active by default; GPU and NPU offload paths are opt-in (`goldleaf-ADR-017`, `ADR-026`, `ADR-027`, `ADR-028`, `ADR-029`, `ADR-031`, `ADR-035`):

- **Precompiled native CPU worldgen and SIMD kernels (`goldleaf-ADR-028`, `ADR-029`):** Bundles bit-exact C11/SIMD libraries via JDK 25 FFM for `x86_64` (`AVX2` and `AVX-512`+`VNNI`/`VPOPCNTDQ`/`VBMI2`) and `linux-aarch64` (`NEON`/`SDOT`) with automatic Java fallback and no runtime C compiler dependency. On CPU (`AVX2`, including native C11 `Beardifier` and carvers), vanilla-exact Chunky 10k worldgen reaches `1,043.5 ch/s`; native kernels also accelerate `.lca` codecs, Anti-Xray, Starlight lighting, path-type baking, tracker sweeps, explosion raycasts, and `2.39x` native `libdeflate` chunk compression.
- **Optional OpenCL and Vulkan SPIR-V GPU offload (`goldleaf-ADR-017`, `ADR-026`, `ADR-027`, `ADR-029`, `ADR-031`, `ADR-035`):** On GPU-equipped hosts (including unified-memory iGPU zero-copy), GoldLeaf accelerates vanilla-exact OpenCL worldgen (`1,226.2-1,257.3 ch/s`; `1,730.2-1,765.1 ch/s` opt-in), Vulkan SPIR-V worldgen (`504.9 ch/s`), autosave `.lca` packing, crowded-hub GPU tracker broad-phase (`24.40x` at `>= 10k` pairs on RTX 3090, promoted default-on), opt-in fused fire-and-forget GPU chunk wire encoding (`GpuChunkWirePipeline`, `8.62x-11.40x` vs. C11 AVX2+wire / `25.59x-26.68x` vs. Java), and opt-in entity compute offload + `K4` (`auto|npu|vnni|cpu|gpu|vulkan|java`). CPU-only hosts bypass GPU paths.

### 5.5 Fast Restarts, Operational Diagnostics, and Technical SMP Protocols

Operational diagnostics are active by default; technical client protocols and fake-player bots are opt-in (`goldleaf-ADR-010`, `ADR-011`, `ADR-012`, `ADR-014`, `ADR-015`, `ADR-016`, `ADR-018`, `ADR-021`, `ADR-022`, `ADR-033`):

- **2.88-2.97x faster warm boots (`goldleaf-ADR-016`):** Measured on OpenJDK 25 (`GoldLeaf 26.3`), launching via the direct Paperclip-order classpath with Project Leyden `-XX:AOTCache` (`scripts/goldleaf-launch.py`) cuts warm startup from **`6.74-6.83 s` to `2.27-2.36 s`** (`Done 2.04 s`) without NMS patches.
- **Region-aware Spark profiler, boot/shutdown waterfall telemetry, and startup advisor (`goldleaf-ADR-011`, `ADR-014`, `ADR-016`):** Stock Folia disables bundled Spark (`if (false)`). GoldLeaf ships a region-aware `RegionizedSparkPlugin` (`RegionThreadDumper` sampling all live region tick threads, lock-free worst-region `RegionTickStatistics`, and off-tick-safe `RegionWorldInfoProvider`) so `/spark profiler`, `/spark tps`, and `/spark health` are active by default (configurable via `spark.enabled` in `paper-global.yml` or `-Dpaper.preferSparkPlugin=true`). `BootShutdownTelemetry` tracks per-phase startup and `/stop` drain durations and reports slow plugins (`> 250 ms`) and lingering non-daemon threads. Bounded plugin I/O prefetch warms `plugins/*.jar` and YAML files off-thread before plugin enablement, while the startup advisor flags hardware and config conflicts without rewriting operator YAML files.
- **Opt-in technical client protocols and bot SPI (`goldleaf-ADR-010`, `ADR-015`, `ADR-018`):** Region-safe, permission-gated responders for `Servux`, `Syncmatica`, `Jade`, `AppleSkin`, and `XaeroMap` world-ID, plus opt-in loopback NMS `ServerPlayer` fake players (`/bot spawn|action|despawn|list`, `isRealPlayer = false`, `S-002` cleanup) for Carpet-class technical SMP workflows and automated testing (`LeafFuzz`), all defaulting to `false` until enabled.
- **Adaptive anti-exploit hardening (`goldleaf-ADR-012`, `ADR-021`, `ADR-022`, `ADR-033`):** Per-player tenured-heap and in-flight (`watermark: 256`) chunk-generation backpressure paired with per-region MSPT gating (`RegionChunkPacer`), decode-time packet/NBT guards, and outbound `PacketTooLarge` chunk-ban fallbacks bound overloaded tick regions without stalling independent healthy regions.

### 5.6 Multi-Node Sharding (`LSHD` v1 + `Quicksilver`) and Test Hardware Envelope

Companion multi-node stack (`goldleaf-ADR-001`, `ADR-002`, `ADR-034`, `ADR-036`):

- **Single-world horizontal scaling (`goldleaf-ADR-001`, `ADR-002`, `ADR-034`, `ADR-036`):** Folia's default `16x16`-chunk region grid aligns inside `32x32`-chunk `.lca` region files. `LSHD` v1 region-lease fencing, live MSPT/P95/NVMe `0x1D` heartbeats, `0x1E` crowd offload, `0x20` automatic rebalancing, and `Quicksilver` stay-in-play proxy handoffs (`startConfigCount=0`, `93.4-97.1%` chunk fan-out dedup, `77.6x` entity fan-out compression) have passed `256/256`-bot ramps (`60` live handoffs, `0` drops), `800-1,132`-bot 4-shard single-spawn `S5b` splits (`19.62-20.00 TPS`), live `SIGKILL` failover, and `0x22` disk-wipe inventory/XP recovery. *(Current multi-machine limits tracked in [`ROADMAP.md`](ROADMAP.md) Post-GA Track A: explicit `Entity#teleportAsync` teleports into remote-leased sections currently hand off post-arrival on the next `ServerPlayer#doTick()` rather than short-circuiting upfront, single-proxy `Quicksilver` saturates near `~1,000-1,100p` pending `M >= 2` L4 scale-out, and elastic `0 <-> 1 <-> N` hibernation + `:GoldLeaf:storage-daemon` are queued under `ADR-042`/`ADR-043`.)*
- **Verified `m6-scorecard-v2` release proof (`8/8 PASS`) and test hardware envelope:** Every software gate in [`SCORECARD.md`](testing/SCORECARD.md) is `PASS` on a single provenance-locked build: the live 8-plugin Paper stack + `GrimAC` (`9/9` plugins enabled, **`0` `GrimAC` false flags**, `20.00 TPS` standalone and behind `Quicksilver`), `1 -> 16` core `players/core` curve (`223.9 players/used_core`), `vd=10/16/24` PSS slopes (`23.81-26.53 MiB/player`), live 10-min NVMe SSD `WAF = 0.734x` (`0` per-flush `ftruncate`), and live PvP/TNT/redstone `S6` (`250p @ 20.00 TPS`). Published benchmarks are measured on a single x86_64 host (`Ryzen 9 3900X`, `62.7 GiB` RAM, `RTX 3090`) using `taskset` core pinning, Intel SDE (`AVX-512`), QEMU `aarch64` (`NEON`/`SDOT`), and multi-JVM local clusters. Physical 4-8 core low-IPC workstations, physical ARM64 SBCs, physical APU/iGPU and NPU silicon, Windows/macOS GPU stacks, and physical multi-host WAN/LAN production clusters remain `v1.1+` hardware-validation targets (tracked in [`ROADMAP.md`](ROADMAP.md)).

### 5.7 Layer-1 SPI and Layer-2 Hybrid Engine Separation

- GoldLeaf targets **unobfuscated Minecraft `26.3+` on JDK 25**, which removes legacy remapping overhead.
- Changes are separated into **Layer 1** (generic, upstream-mergeable SPI seams inside `folia-server` and `folia-api` using standard Paper/Folia/Moonrise packages with no GoldLeaf branding) and **Layer 2** (`dev.leafcraft.goldleaf.*` engines, `goldleaf.yml`, and precompiled C11/SIMD/OpenCL/Vulkan accelerators).
- **Maintenance footprint:** Under its Hybrid Engine Fork Charter (`goldleaf-ADR-001`), GoldLeaf owns the worldgen AST compiler, `.lca` sparse residency, Paper compatibility engine, native `libdeflate`/wire-slice caching, and `LSHD` multi-node sharding. The fork currently carries **53 GoldLeaf feature patches (~33.4k diff lines)** on top of Folia's `21` base patches (`41` Minecraft + `11` Paper + `1` API) plus **`~827 KiB` of handwritten C11/OpenCL/Vulkan native sources** (plus generated vanilla worldgen C bundles). Layer 1 SPI boundaries keep Mojang `26.x` merge conflicts localized while representing an engine-scale maintenance commitment.

---

## 6. Configuration Surface (`config/goldleaf.yml`)

Options in `config/goldleaf.yml` govern **infrastructure, hardware scaling, storage, network offload, and opt-in integrations**; gameplay mechanics remain in upstream Paper and Spigot configs. On disk, GoldLeaf writes **25 operator-facing keys** to `config/goldleaf.yml` while keeping internal engine defaults automatic unless overridden. Multi-node cluster settings live separately in `config/goldleaf-sharding.yml` when `sharding.enabled: true`, and **Paper plugin compatibility (`goldleaf-ADR-044`) has no `goldleaf.yml` keys** (developer strict-Folia QA mode uses `-Dgoldleaf.locality.strict=true`). Invalid config values abort startup with `ConfigurateException`. Full key tables and `--audit-plugins` / `--goldleaf-migrate` runbooks live in [`docs/OPERATORS_GUIDE.md`](OPERATORS_GUIDE.md).

| Section | Purpose | Default Posture |
| :--- | :--- | :--- |
| `threading` | Workstation-aware Folia tick-thread auto-tuning (`auto-tune-workstation`), Level 34-44 stub deferral, phase-split read-only fan-out (`NaturalSpawner`, `EntityTracker`, chunk encoding), contextual empty-halo region splitting, and opt-in dynamic simulation distance (`ADR-003`, `ADR-038`, `ADR-039`, `ADR-041`) | Lossless defaults enabled (`true`); `dynamic-simulation-distance-enabled: false` |
| `diagnostics` | Startup hardware summary, boot/shutdown waterfall telemetry, bounded plugin I/O prefetch, chunk telemetry SPI, region-context watchdog, and off-thread plugin safety preflight (`ADR-006`, `ADR-007`, `ADR-011`, `ADR-016`) | Enabled (`fail-closed` off by default) |
| `storage` | Region disk format (`lca` or `mca`), active `.lca` residency (`lca-active-strict: true`), non-hydrating outer visual streaming (`direct-lca-visual-streaming: true`, `max-inflight-per-player: 32`), Tier-2 Ghost View-Ring (`ghost-view-ring-enabled: true`, `max-evictions-per-tick: 32`), lazy entity hydration, and migration guards (`ADR-005`, `ADR-030`, `ADR-038`, `ADR-040`) | **`lca`** (non-destructive `.mca` auto-detect), `auto-migrate-mca: false`, `direct-lca-visual-streaming: true`, `ghost-view-ring-enabled: true` |
| `network` | Off-tick chunk packet encoding (`off-tick-chunk-packet-encoding: true`), `CompressedWireSliceCache` + `2.39x` native `libdeflate`, negotiated `LCA_NET_V1` wire streaming, coalesced broadcast waves, opt-in fused `GpuChunkWirePipeline`, and multi-node RPC hooks (`ADR-005`, `ADR-009`, `ADR-031`) | Off-tick encoding & wire-slice `libdeflate` cache enabled (`true`); `gpu-chunk-wire-pipeline-enabled: false` |
| `worldgen` | Precompiled native C11/SIMD CPU worldgen (`AVX2`/`AVX-512`/`NEON`, `native-cpu-enabled: true`), velocity/facing chunk prioritization, optional OpenCL/Vulkan SPIR-V GPU worldgen (`opencl-gpu-enabled: false`, `gpu-backend: auto\|opencl\|vulkan`), and chunk-worker pacing (`ADR-017`, `ADR-020`, `ADR-029`) | Vanilla-exact default (`native-cpu-enabled: true`, `opencl-gpu-enabled: false`, `gpu-backend: auto`) |
| `compute` | Shared GPU/CPU workload arbiter, GPU autosave `.lca` packing (`autosave-lca-pack-enabled: true`), unified-memory iGPU zero-copy thresholds, and crowded-hub GPU tracker broad-phase (`tracker-broadphase-enabled: true`, `24.40x` at `>= 10k` pairs) (`ADR-027`, `ADR-032`) | Active on GPU hosts; bypassed on CPU-only hosts |
| `entities` | Entity acceleration & farm-safe overload controls (`protect-mob-farms: true`, `confined-mob-epoch-folding: true`, `parallel-entity-sensors-enabled: true`, `parallel-pathfinding-enabled: true`, `cpu-brain-bitmask-gate: true`, `cache-unreachable-villager-pois: true`, overload/fast-travel spawn pacing, plus opt-in `gpu-acceleration`, `fast-pathfinding`, `throttle-distant-ai-under-load`, and `advanced.k4-backend`) (`ADR-035`, `ADR-038`, `ADR-041`) | Vanilla-safe defaults (`gpu-acceleration: false`, `fast-pathfinding: off`, `throttle-distant-ai-under-load: false`, `protect-mob-farms: true`) |
| `protocols` | Region-safe technical client protocols (`Servux`, `Syncmatica`, `Jade`, `AppleSkin`, `XaeroMap` world-ID) (`ADR-010`) | All `false` (opt-in) |
| `anti-exploit` | Global tenured-heap & in-flight (`watermark: 256`) per-player chunk-gen backpressure (paired with per-region `RegionChunkPacer` MSPT gating) and decode-time packet/NBT hardening (`ADR-012`, `ADR-033`) | Protective defaults (`chunk-gen-backpressure-enabled: true`, `packet-hardening-enabled: true`) |
| `bots` | Region-safe loopback NMS fake player / bot guardrails (`ADR-015`) | Disabled (`false`, opt-in) |
| `security` | Opt-in chat-signing disable (`disable-chat-signing`) (`ADR-018`) | Disabled (`false`, opt-in) |
| `native-accel` | Native C11/SIMD accelerator toggles via JDK 25 FFM (`AVX2`, `AVX-512`+`VNNI`/`VPOPCNTDQ`/`VBMI2`, `linux-aarch64` `NEON`/`SDOT`) and Linux cgroup-v2 `page-cache-advisor-enabled: true` (`ADR-028`, `ADR-038`) | Enabled (`true`) with automatic Java fallback |
| `sharding` | Multi-node Folia region sharding (`config/goldleaf-sharding.yml`) with live MSPT/P95/NVMe `0x1D` heartbeats, `0x1E` crowd offload, and `0x20` automatic rebalancing (`ADR-001`, `ADR-034`, `ADR-036`) | Disabled (`false`, opt-in) |

---

## 7. Target Workloads and Compatibility Requirements

**Target workloads:**

- **Survival SMPs, community, towny/claims, and economy servers:** Runs standard Paper and Folia plugin stacks together (`goldleaf-ADR-044`) with multi-core region threading, lower RAM residency, and Leyden AOT restarts.
- **Technical survival SMPs:** Isolates heavy redstone, storage halls, and 3-dimension mob farms into independent regions with `.lca` chunk I/O and upstream Paper/Folia gameplay defaults (see Section 5.2).
- **Constrained and secondhand hosts:** Targets 4-8 core workstations, mini-PCs, `1-2 GiB` containers, and ARM64 Linux servers with automatic core-count thread sizing and tight-heap residency.
- **Multi-node continuous worlds:** Scales a single world across multiple machines via `GoldLeaf` `LSHD` v1 and `Quicksilver` stay-in-play proxy handoffs (`startConfigCount=0`).

**Platform and compatibility requirements:**

- **Minecraft and JVM versions:** Requires unobfuscated Minecraft `26.3+` on OpenJDK `25`. Earlier Minecraft versions (`< 26.3`) and JDK releases (`< 25`) are outside target scope.
- **Public API encapsulation boundary:** Plugins using `Unsafe`, private Netty/NMS reflection, or raw `.mca` disk reads fail load-time preflight with `DEVIATION_*` codes; supported alternatives and triage rules live in [`docs/COMPATIBILITY.md`](COMPATIBILITY.md).
- **Gameplay customization boundary:** Custom gameplay rules are supplied via plugins and datapacks rather than server-JAR toggles.

*(Release status: GoldLeaf `26.3` is in active open alpha; primary tested target is Linux `x86_64` on JDK 25. Keep regular world backups and run `--audit-plugins` before migrating a live production server.)*

---

## 8. Architecture Decision Records

Every subsystem, benchmark methodology, and binary contract in GoldLeaf is documented in a numbered Architecture Decision Record. See **[`docs/adr/README.md`](adr/README.md)** for the index (ADRs `001`-`053`, covering implemented subsystems `001`-`041`, `044`-`046`, and `049`-`052`, plus proposed architectural designs `042`-`043`, `047`-`048`, and `053`), **[`docs/COMPATIBILITY.md`](COMPATIBILITY.md)** for the public plugin compatibility contract, **[`docs/OPERATORS_GUIDE.md`](OPERATORS_GUIDE.md)** for operator runbooks, **[`docs/testing/SCORECARD.md`](testing/SCORECARD.md)** for the Barbell Release CI Scorecard, and **[`docs/ROADMAP.md`](ROADMAP.md)** for milestone completion evidence.

Key subsystem ADRs:
- **Core architecture & hybrid engine charter:** [`goldleaf-ADR-001`](adr/goldleaf-ADR-001-folia-26x-thin-spi-fork-and-world-engine-plan.md) & [`goldleaf-ADR-003`](adr/goldleaf-ADR-003-gradient-modeled-region-threading-and-small-machine-overhead-elimination.md)
- **Paper plugin compatibility & Engine-Managed Locality:** [`goldleaf-ADR-044`](adr/goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md)
- **`.lca` storage, zero-copy reload, tiered residency & `.mca` migration:** [`goldleaf-ADR-005`](adr/goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md), [`goldleaf-ADR-014`](adr/goldleaf-ADR-014-zero-friction-migration-cli-honest-auto-tuner-and-technical-parity-surface.md), [`goldleaf-ADR-030`](adr/goldleaf-ADR-030-true-zero-copy-gpu-dma-and-disk-to-active-memory-activation.md) & [`goldleaf-ADR-040`](adr/goldleaf-ADR-040-full-lca-native-chunk-residency-and-zero-hydration-streaming.md)
- **Native CPU SIMD & OpenCL/Vulkan GPU worldgen:** [`goldleaf-ADR-017`](adr/goldleaf-ADR-017-typed-ast-ir-opencl-worldgen-pipeline-and-throughput-envelope.md) & [`goldleaf-ADR-029`](adr/goldleaf-ADR-029-ir-generated-native-cpu-worldgen-and-heterogeneous-accelerator-roadmap.md)
- **Entity offload, contextual parallelism & farm parity:** [`goldleaf-ADR-035`](adr/goldleaf-ADR-035-write-through-dma-entity-compute-slab-and-heterogeneous-entity-offload.md) & [`goldleaf-ADR-041`](adr/goldleaf-ADR-041-contextual-parallelism-spawner-empty-halo-and-c11-mob-engine.md)
- **Multi-node sharding & placement:** [`goldleaf-ADR-034`](adr/goldleaf-ADR-034-disaggregated-sharded-storage-and-player-state-handoff.md) & [`goldleaf-ADR-036`](adr/goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md)

---

## 9. Licensing, Upstream Credit, and External References

- **GoldLeaf** is a fork of [**PaperMC/Folia**](https://github.com/PaperMC/Folia) (and [**PaperMC/Paper**](https://github.com/PaperMC/Paper) / [**Tuinity/Moonrise**](https://github.com/Tuinity/Moonrise)) distributed under **GPLv3** as a binary-diff patcher (without redistributing Mojang's server JAR).
- The **`.lca` binary specification** (`api/anvil-api`) and **`.lca <-> .mca` round-trip converter** are **MIT-licensed** so server worlds remain portable and independent of the server binary.
- **Research papers, specs, libraries & ecosystem prior art:** Full primary citations and attributions live in **[`docs/REFERENCES.md`](REFERENCES.md)** and each governing ADR's `## References` section.
