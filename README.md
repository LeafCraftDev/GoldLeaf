<div align="center">
  <img src="./docs/assets/GoldLeaf_icon.svg" alt="GoldLeaf Emblem" width="128" height="128">
  <h1>GoldLeaf</h1>
  <p><strong>A vanilla-faithful Folia <code>26.3+</code> (JDK 25) server fork with zero-config Paper &amp; Folia plugin compatibility, native <code>.lca</code> storage, and SIMD/GPU acceleration — from 4-core workstations to multi-node clusters.</strong></p>
  <p>
    <a href="https://github.com/LeafCraftDev/GoldLeaf/releases">Downloads &amp; Releases</a> &middot;
    <a href="./docs/OVERVIEW.md">Overview &amp; Design Guide</a> &middot;
    <a href="./docs/adr/README.md">Architecture ADRs (001&ndash;050)</a> &middot;
    <a href="./docs/SCORECARD.md">Barbell Scorecard</a> &middot;
    <a href="./REGION_LOGIC.md">Folia Region Logic</a>
  </p>
</div>

---

## What Is GoldLeaf?

**GoldLeaf** is an open-source fork of [PaperMC/Folia](https://github.com/PaperMC/Folia) built for **Minecraft `26.3+`** on **Java 25**. It keeps Folia's regionized multithreading intact while fixing the bottlenecks that hold back servers of every size: zero-config lock-free Paper plugin compatibility, automatic multi-core thread tuning, faster `.lca` world storage and lower RAM residency, accelerated vanilla-exact worldgen, and faster restarts.

---

## Quick Start

1. **Install Java 25** (JDK 25 is required for Minecraft `26.3+`).
2. **Download or build the server JAR** from [GitHub Releases](https://github.com/LeafCraftDev/GoldLeaf/releases) (or build from source below) and start it like any Paper/Folia server:
   ```bash
   java -Xms4G -Xmx4G -jar goldleaf-26.3-paperclip.jar --nogui
   ```
3. **Your existing world stays untouched:** New worlds use GoldLeaf's `.lca` format by default, while existing `.mca` region folders are auto-detected and left unchanged (`auto-migrate-mca: false`). You can convert between `.lca` and `.mca` in either direction at any time using the MIT-licensed migration CLI (`--goldleaf-migrate --from lca --to mca --verify`).
4. **Open Alpha scope:** Primary tested target is **single-machine Linux `x86_64` on JDK 25** (take regular world backups). `linux-aarch64` (QEMU-verified), `windows-x86_64` (CPU/worldgen `.dll`s only), macOS (no prebuilt `.dylib`s), optional OpenCL/Vulkan GPU offload, and multi-node sharding (`sharding.enabled: false`) are currently experimental.

---

## Why GoldLeaf Exists

1. **Single-threaded Paper forks force an unfair trade.** Either one heavy storage hall or perimeter farm drags down TPS for the entire server, or admins turn on global throttling toggles (activation ranges, DAB, async hacks) that silently break vanilla redstone and farm mechanics.
2. **Stock Folia leaves smaller hardware and standard Paper plugins behind.** By default, Folia collapses any machine with `<= 8` cores down to `1` tick thread, rejects non-Folia Paper plugins while stubbing core Bukkit APIs (`CraftScoreboard`, `createWorld`/`unloadWorld`, `CraftScheduler`, off-region `getTPS`), and still pays full vanilla `.mca` 4 KiB sector fragmentation and slow chunk-save stalls.
3. **Worlds shouldn't be locked into proprietary formats.** Admins rightly distrust custom region formats that are hard to audit or impossible to convert back to vanilla `.mca`.

GoldLeaf solves all three structurally—scaling from **4–8 core surplus workstations and everyday Paper SMPs** up to **500–2,000+ player multi-node worlds** while adding **zero gameplay-breaking defaults on top of Paper/Folia**.

---

## What GoldLeaf Does

| Capability | Summary |
| :--- | :--- |
| **Zero-Config Paper & Folia Plugin Compatibility** | Native `folia-supported: true` plugins run with `~0 ns` intake overhead, while standard Paper/Spigot plugins run automatically out of the box with zero `goldleaf.yml` config via Engine-Managed Locality, `GlobalStatusPlane`, completed region-safe Bukkit APIs (`CraftScoreboard`, `createWorld`/`unloadWorld`, async `CraftScheduler`, off-region `getTPS`, intra-region `teleport0`), cached JDK 25 intake correction, and fail-closed `DEVIATION_*` diagnostics for encapsulation-bypassing plugins ([`ADR-044`](./docs/adr/goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md)). |
| **Workstation-Aware Region Threading** | Automatically detects your CPU core count and enables multi-region tick parallelism on 4–8+ core machines while reserving headroom for networking, chunk I/O, and GC, paired with contextual empty-halo splitting and phase-split read-only fan-out ([`ADR-003`](./docs/adr/goldleaf-ADR-003-gradient-modeled-region-threading-and-small-machine-overhead-elimination.md), [`ADR-039`](./docs/adr/goldleaf-ADR-039-networking-allocations-regionizer-fanout-and-c11-voxel-arena.md), [`ADR-041`](./docs/adr/goldleaf-ADR-041-contextual-parallelism-spawner-empty-halo-and-c11-mob-engine.md)). |
| **Native `.lca` Storage & Low-RAM Residency (Zero Lock-In)** | New worlds default to single-authoritative zero-LZ `.lca` v3 for `-53.5%` smaller region files on the 4,096-chunk benchmark (`6,144.6 B/ch`, up to `-60.9%` on Chunky 10k pregen), `7,449 ch/s` median (`8,192 ch/s` peak) warmed NVMe reloads at flat `50 ms` max tick RTT, Hamming `(72,64)` `SEC-DED` bit-rot self-healing, and `-47.6%` tight-heap RSS via zero-hydration visual streaming and Tier-2 Ghost View-Ring. Existing `.mca` worlds are auto-detected and left untouched, with a lossless MIT-licensed `.lca <-> .mca` CLI ([`ADR-005`](./docs/adr/goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md), [`ADR-014`](./docs/adr/goldleaf-ADR-014-zero-friction-migration-cli-honest-auto-tuner-and-technical-parity-surface.md), [`ADR-030`](./docs/adr/goldleaf-ADR-030-true-zero-copy-gpu-dma-and-disk-to-active-memory-activation.md), [`ADR-040`](./docs/adr/goldleaf-ADR-040-full-lca-native-chunk-residency-and-zero-hydration-streaming.md)). |
| **Accelerated Vanilla-Exact Worldgen** | Ships precompiled native CPU (`AVX2` `1,043.5 ch/s` with no host compiler required, plus bundled `AVX-512`+`VNNI`/`VPOPCNTDQ`/`VBMI2` and `linux-aarch64` `NEON`/`SDOT`) and optional OpenCL (`1,226.2–1,257.3 ch/s` vanilla-exact / `1,730.2–1,765.1 ch/s` opt-in) / Vulkan SPIR-V (`504.9 ch/s`) GPU worldgen that matches vanilla `26.3` terrain—eliminating chunk-loading walls during fast elytra flight (`0.0%` vs `29.8–40.3%` on stock Folia/Paper) ([`ADR-017`](./docs/adr/goldleaf-ADR-017-typed-ast-ir-opencl-worldgen-pipeline-and-throughput-envelope.md), [`ADR-029`](./docs/adr/goldleaf-ADR-029-ir-generated-native-cpu-worldgen-and-heterogeneous-accelerator-roadmap.md)). |
| **Network, Entity & GPU Steady-State Acceleration** | Default-on `CompressedWireSliceCache` + `2.39x` native `libdeflate`, `24.40x` GPU tracker broad-phase (`>= 10k` pairs), `epoll` default + tuned `io_uring`, coalesced broadcast waves, parallel entity sensors/pathfinding, and farm-safe entity acceleration (`20.00 TPS` at `5.32–5.50 ms` max MSPT across 8 live survival regions; opt-in `8.62x–11.40x` fused `GpuChunkWirePipeline` and GPU/native entity offload) while preserving Overworld, Nether, and End technical farm behavior (`6/6` farms verified) ([`ADR-027`](./docs/adr/goldleaf-ADR-027-steady-state-gpu-cpu-workload-arbiter-and-non-worldgen-offload.md), [`ADR-031`](./docs/adr/goldleaf-ADR-031-bidirectional-cpu-gpu-section-codec-and-unified-ram-disk-sinks.md), [`ADR-035`](./docs/adr/goldleaf-ADR-035-write-through-dma-entity-compute-slab-and-heterogeneous-entity-offload.md)). |
| **2.88–2.97x Faster Warm Restarts (Leyden AOT)** | Verified on OpenJDK 25: launching with `-XX:AOTCache` cuts warm startup from `6.74–6.83 s` to `2.27–2.36 s` (`Done 2.04 s`), paired with per-phase boot/shutdown timing reports and background plugin file prefetching ([`ADR-016`](./docs/adr/goldleaf-ADR-016-boot-shutdown-telemetry-leyden-aot-and-plugin-warmup.md)). |
| **Paper/Folia Parity & Technical SMP Support** | Adds zero default-on gameplay-mechanic overrides on top of Paper/Folia (`paper-world-defaults.yml` and `spigot.yml` are preserved verbatim, and existing `paper-global.yml` files are never mutated; newly generated `paper-global.yml` files raise `chunk-loading-basic` `player-max-chunk-send-rate` / `player-max-chunk-load-rate` from `75/100` to `250/300` so high view-distance flight isn't artificially capped—enable `unsupported-settings` in `paper-global.yml` if your SMP uses TNT/sand duping or bedrock breaking). Includes opt-in, region-safe support for `Servux`, `Syncmatica`, `Jade`, `AppleSkin`, `XaeroMap`, and fake players ([`ADR-010`](./docs/adr/goldleaf-ADR-010-region-safe-technical-client-protocol-spi.md), [`ADR-014`](./docs/adr/goldleaf-ADR-014-zero-friction-migration-cli-honest-auto-tuner-and-technical-parity-surface.md), [`ADR-015`](./docs/adr/goldleaf-ADR-015-region-safe-fake-player-and-bot-spi.md)). |
| **Honest Diagnostics, Multi-Node Sharding & Hardening** | Scans plugins off-thread at boot (`--audit-plugins` CLI available offline), warns about config conflicts without silently rewriting your YAML, applies per-player chunk-gen backpressure and packet/NBT guards, and includes built-in opt-in `LSHD` v1 sharding + `Quicksilver` stay-in-play handoffs (`256/256` bots, `startConfigCount=0`, `0` drops) ([`ADR-007`](./docs/adr/goldleaf-ADR-007-plugin-safety-preflight-and-runtime-hazard-spi.md), [`ADR-011`](./docs/adr/goldleaf-ADR-011-folia-operational-ergonomics-and-region-context-watchdog-diagnostics.md), [`ADR-012`](./docs/adr/goldleaf-ADR-012-per-player-chunk-gen-backpressure-and-decode-time-exploit-hardening.md), [`ADR-036`](./docs/adr/goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md)). |
| **Layer-1 SPI / Layer-2 Hybrid Engine Separation** | Separates generic Paper/Folia extension hooks from GoldLeaf's worldgen, `.lca`, Paper compatibility, native SIMD/GPU, and sharding engines (`53` GoldLeaf feature patches: `41` Minecraft + `11` Paper + `1` API over Folia's `21` base patches, plus `~827 KiB` handwritten C11/OpenCL/Vulkan native code) so merge conflicts stay contained across MC `26.x` updates ([`ADR-001`](./docs/adr/goldleaf-ADR-001-folia-26x-thin-spi-fork-and-world-engine-plan.md)). |

For a full plain-English walkthrough and comparison against Paper, Purpur/LeafMC, and stock Folia, read **[`docs/OVERVIEW.md`](./docs/OVERVIEW.md)**.

---

## Configuration (`config/goldleaf.yml`)

`config/goldleaf.yml` governs **hardware scaling, storage, diagnostics, network offload, and opt-in integrations**—never gameplay mechanics. On disk, GoldLeaf writes a **curated set of core operator settings** while keeping internal engine defaults automatic unless explicitly overridden; multi-node cluster settings live in `config/goldleaf-sharding.yml` when `sharding.enabled: true`, and Paper plugin compatibility requires **zero** config keys. Upstream Paper/Spigot gameplay settings (`paper-world-defaults.yml`, `spigot.yml`, and existing `paper-global.yml` files) are never mutated; newly generated `paper-global.yml` files only raise `chunk-loading-basic` chunk send/load rate defaults (`75/100` -> `250/300`) to match `.lca`/SIMD/GPU streaming throughput. Invalid settings fail closed on startup rather than silently falling back.

- **`threading`** — Automatic tick-thread sizing for 4–8+ core machines (`auto-tune-workstation: true`), stub deferral, read-only fan-out, contextual region splitting, and opt-in dynamic simulation distance.
- **`diagnostics`** — Startup hardware summary, boot/shutdown timing reports, chunk telemetry, and off-thread plugin safety checks.
- **`storage`** — Region storage format (`lca` default for new worlds with non-destructive `.mca` auto-detection and `auto-migrate-mca: false`), zero-hydration visual streaming (`direct-lca-visual-streaming: true`), Tier-2 Ghost View-Ring (`ghost-view-ring-enabled: true`), backup guards, and codec options.
- **`network`** — Off-tick chunk packet encoding (`off-tick-chunk-packet-encoding: true`), `CompressedWireSliceCache` + `2.39x` native `libdeflate`, negotiated `LCA_NET_V1` wire streaming, opt-in fused `GpuChunkWirePipeline`, and multi-node RPC hooks.
- **`worldgen`** — Precompiled native CPU worldgen (`native-cpu-enabled: true`), optional OpenCL/Vulkan GPU worldgen (`opencl-gpu-enabled: false`, `gpu-backend: auto`), and chunk-worker pacing (vanilla-exact by default).
- **`compute`** — Shared GPU/CPU background work scheduling, GPU autosave `.lca` packing, and crowded-hub `24.40x` GPU tracker broad-phase (bypassed automatically on CPU-only hosts).
- **`entities`** — Plain-English entity acceleration and overload controls (`protect-mob-farms: true`, `confined-mob-epoch-folding: true`, `parallel-entity-sensors-enabled: true`, `parallel-pathfinding-enabled: true`, `cache-unreachable-villager-pois: true`, plus opt-in `gpu-acceleration`, `fast-pathfinding`, `throttle-distant-ai-under-load`, and `advanced.*`). Note: `travel-spawn-damping-enabled` (damps transient spawns only when every player within `128` blocks is sustained fast-traveling) and `region-spawn-rate-limit-enabled` (smooths natural spawn bursts only when rolling region MSPT `>= 30 ms`) default to `true`—zero effect on stationary players, AFK farms, or `< 30 ms` regions, and toggleable to `false` for pure vanilla overload behavior.
- **`protocols`** — Opt-in region-safe `Servux`, `Syncmatica`, `Jade`, `AppleSkin`, and `XaeroMap` protocol support (all `false` by default).
- **`anti-exploit`** — Per-player tenured-heap chunk-gen backpressure (`watermark: 256`) and decode-time packet/NBT hardening.
- **`bots`** — Opt-in region-safe loopback NMS fake player / bot guardrails (`false` by default).
- **`security`** — Opt-in chat-signing disable (`disable-chat-signing: false`).
- **`native-accel`** — Native C11/SIMD accelerator toggles (`enabled: true` with automatic Java fallback; per-kernel switches for `.lca` codec, anti-xray, lighting, path-type baking, tracker sweep, explosion raycasts, and Linux cgroup-v2 page-cache advisor).
- **`sharding`** — Opt-in multi-node Folia region sharding (`enabled: false` by default; full cluster topology in `config/goldleaf-sharding.yml`).

---

## Plugin Compatibility

GoldLeaf runs both **native Folia plugins** and **standard Paper/Spigot plugins** on top of Folia's parallel regionized tick engine—with zero `goldleaf.yml` configuration and zero tick-thread locks ([`goldleaf-ADR-044`](./docs/adr/goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md)):

- **Native `folia-supported: true` plugins** bypass the intake compatibility layer entirely (`~0 ns` overhead) while still benefiting from GoldLeaf's completed region-safe Bukkit APIs (`CraftScoreboard`, `createWorld`/`unloadWorld`, async `CraftScheduler`, off-region `getTPS`, intra-region `teleport0`, and `< 1 ms` sub-tick Engine-Managed Locality dispatch).
- **Standard Paper/Spigot plugins** (`EssentialsX`, `Vault`, `PlaceholderAPI`, `WorldGuard`, `CoreProtect`, `WorldEdit`, `Multiverse`, etc.) automatically pass through `:bytecode-api` static analysis and cached JDK 25 load-time intake correction (`.goldleaf/compat-cache/`), using lock-free `GlobalStatusPlane` snapshots, non-blocking sub-tick completion + crash-safe escrow, and null-safe concurrent collection hardening—never de-parallelizing regions or wrapping listeners in tick-thread mutexes.
- **Fail-closed safety boundary:** Plugins that bypass Bukkit/Paper contracts via `sun.misc.Unsafe`, `ByteBuddy` connection internals, private Moonrise/NMS reflection, or raw `.mca` file scrapers (`FAWE`, NMS-reflecting `ProtocolLib`/`Iris`, direct `.mca` tools) are flagged and rejected fail-closed with explicit `DEVIATION_*` diagnostics at boot and via the offline `--audit-plugins` CLI (recommend `WorldEdit` + GoldLeaf's `PaperBulkBlockEditSpi`, Folia-native `PacketEvents`, or `api/anvil-api`).
- **Developer stock-Folia QA mode:** Pass `-Dgoldleaf.locality.strict=true` on the JVM command line to restore upstream stock-Folia `TickThread` exceptions and `TickHazardMonitor` auditing when testing cross-fork plugin portability.

---

## Building from Source

Requires **JDK 25**.

```bash
# Apply upstream Paper/Folia and GoldLeaf patches
./gradlew applyAllPatches

# Build the runnable Paperclip JAR
./gradlew :folia-server:createPaperclipJar
```

For architecture decisions, benchmark tables, and SPI contracts, browse **[`docs/adr/README.md`](./docs/adr/README.md)**.

---

## Upstream Heritage & Licensing

GoldLeaf stands on the shoulders of [**PaperMC/Folia**](https://github.com/PaperMC/Folia) and [**PaperMC/Paper**](https://github.com/PaperMC/Paper).

- **GoldLeaf server patches & patcher:** Licensed under **GPLv3** (see [`PATCHES-LICENSE`](./PATCHES-LICENSE)).
- **`.lca` binary specification & `.lca <-> .mca` migration CLI:** Licensed under **MIT** (`api/anvil-api`) for permanent world portability.
