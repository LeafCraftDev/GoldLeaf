<div align="center">
  <img src="./docs/assets/GoldLeaf_icon.svg" alt="GoldLeaf Emblem" width="128" height="128">
  <h1>GoldLeaf</h1>
  <p><strong>A vanilla-faithful Folia <code>26.3+</code> (JDK 25) server fork engineered for technical survival worlds — from 4-core surplus workstations to multi-node clusters.</strong></p>
  <p>
    <a href="https://github.com/LeafCraftDev/GoldLeaf/releases">Downloads &amp; Releases</a> &middot;
    <a href="./docs/OVERVIEW.md">Overview &amp; Design Guide</a> &middot;
    <a href="./docs/adr/README.md">Architecture ADRs (001&ndash;044)</a> &middot;
    <a href="./docs/SCORECARD.md">Barbell Scorecard</a> &middot;
    <a href="./REGION_LOGIC.md">Folia Region Logic</a>
  </p>
</div>

---

## What Is GoldLeaf?

**GoldLeaf** is an open-source fork of [PaperMC/Folia](https://github.com/PaperMC/Folia) built for **Minecraft `26.3+`** on **Java 25**. It keeps Folia's regionized multithreading intact while fixing the bottlenecks that hold back both smaller workstations and large survival worlds: automatic multi-core thread tuning, faster `.lca` world storage, accelerated vanilla-exact worldgen, and faster restarts.

---

## Quick Start

1. **Install Java 25** (JDK 25 is required for Minecraft `26.3+`).
2. **Download or build the server JAR** from [GitHub Releases](https://github.com/LeafCraftDev/GoldLeaf/releases) (or build from source below) and start it like any Paper/Folia server:
   ```bash
   java -Xms4G -Xmx4G -jar goldleaf-26.3-alpha.1-paperclip.jar --nogui
   ```
3. **Your existing world stays untouched:** New worlds use GoldLeaf's `.lca` format by default, while existing `.mca` region folders are auto-detected and left unchanged (`auto-migrate-mca: false`). You can convert between `.lca` and `.mca` in either direction at any time using the MIT-licensed migration CLI (`--goldleaf-migrate --from lca --to mca --verify`).
4. **Open Alpha scope:** Primary tested target is **single-machine Linux `x86_64` on JDK 25** (take regular world backups). `linux-aarch64` (QEMU-verified), `windows-x86_64` (CPU/worldgen `.dll`s only), macOS (no prebuilt `.dylib`s), optional OpenCL/Vulkan GPU offload, and multi-node sharding (`sharding.enabled: false`) are currently experimental.

---

## Why GoldLeaf Exists

1. **Single-threaded Paper forks force an unfair trade.** Either one heavy storage hall or perimeter farm drags down TPS for the entire server, or admins turn on global throttling toggles (activation ranges, DAB, async hacks) that silently break vanilla redstone and farm mechanics.
2. **Stock Folia leaves smaller hardware behind.** By default, Folia collapses any machine with `<= 8` cores down to `1` tick thread—leaving 80%+ of a secondhand 4–8 core workstation idle—and still pays full vanilla `.mca` 4 KiB sector fragmentation and slow chunk-save stalls.
3. **Worlds shouldn't be locked into proprietary formats.** Admins rightly distrust custom region formats that are hard to audit or impossible to convert back to vanilla `.mca`.

GoldLeaf solves all three structurally—targeting both ends of the hardware spectrum (**4–8 core surplus workstations** and **500–2,000+ player multi-node worlds**) while adding **zero gameplay-breaking defaults on top of Paper/Folia**.

---

## What GoldLeaf Does

| Capability | Summary |
| :--- | :--- |
| **Workstation-Aware Region Threading** | Automatically detects your CPU core count and enables multi-region tick parallelism on 4–8+ core machines while reserving headroom for networking, chunk I/O, and GC ([`ADR-003`](./docs/adr/goldleaf-ADR-003-gradient-modeled-region-threading-and-small-machine-overhead-elimination.md)). |
| **Native `.lca` Storage (Zero Lock-In)** | New worlds default to `.lca` for `-53.5%` smaller region files on the 4,096-chunk benchmark (up to `-60.9%` on Chunky 10k pregen), `7,449 chunks/sec` median (`8,192 chunks/sec` peak) warmed NVMe reloads at flat `50 ms` max tick RTT, and built-in bit-rot self-healing. Existing `.mca` worlds are auto-detected and left untouched, with a lossless MIT-licensed `.lca <-> .mca` CLI ([`ADR-005`](./docs/adr/goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md), [`ADR-014`](./docs/adr/goldleaf-ADR-014-zero-friction-migration-cli-honest-auto-tuner-and-technical-parity-surface.md), [`ADR-030`](./docs/adr/goldleaf-ADR-030-true-zero-copy-gpu-dma-and-disk-to-active-memory-activation.md)). |
| **Accelerated Vanilla-Exact Worldgen** | Ships precompiled native CPU (`AVX2` `1,043.5 chunks/sec` with no host compiler required, plus bundled `AVX-512`+`VNNI` and `linux-aarch64` `NEON`/`SDOT`) and optional OpenCL (`1,226.2–1,730.2 chunks/sec`) / Vulkan SPIR-V (`504.9 chunks/sec`) GPU worldgen that matches vanilla `26.3` terrain—eliminating chunk-loading walls during fast elytra flight (`0.0%` vs `29.8–40.3%` on stock Folia/Paper) ([`ADR-017`](./docs/adr/goldleaf-ADR-017-typed-ast-ir-opencl-worldgen-pipeline-and-throughput-envelope.md), [`ADR-029`](./docs/adr/goldleaf-ADR-029-ir-generated-native-cpu-worldgen-and-heterogeneous-accelerator-roadmap.md)). |
| **Opt-In Entity Offload & Farm-Safe Overflow** | Optional GPU/native entity offload, batched entity tracking, and farm-safe distant AI throttling keep high-mob worlds playable (`2,375` mobs raised from `11.57` to `19.54–20.0 TPS`; `5,700` mobs from `1.13–1.69` to `6.50–10.66 TPS`) while preserving Overworld, Nether, and End technical farm behavior ([`ADR-035`](./docs/adr/goldleaf-ADR-035-write-through-dma-entity-compute-slab-and-heterogeneous-entity-offload.md)). |
| **2.88–2.97x Faster Warm Restarts (Leyden AOT)** | Verified on OpenJDK 25: launching with `-XX:AOTCache` cuts warm startup from `6.74–6.83 s` to `2.27–2.36 s` (`Done 2.04 s`), paired with per-phase boot/shutdown timing reports and background plugin file prefetching ([`ADR-016`](./docs/adr/goldleaf-ADR-016-boot-shutdown-telemetry-leyden-aot-and-plugin-warmup.md)). |
| **Paper/Folia Parity & Technical SMP Support** | Adds zero default-on gameplay-mechanic overrides on top of Paper/Folia (`paper-world-defaults.yml` and `spigot.yml` are preserved verbatim, and existing `paper-global.yml` files are never mutated; newly generated `paper-global.yml` files raise `chunk-loading-basic` `player-max-chunk-send-rate` / `player-max-chunk-load-rate` from `75/100` to `250/300` so high view-distance `.lca`/SIMD/GPU flight isn't artificially capped—enable `unsupported-settings` in `paper-global.yml` if your SMP uses TNT/sand duping or bedrock breaking). Includes opt-in, region-safe support for `Servux`, `Syncmatica`, `Jade`, `AppleSkin`, and fake players ([`ADR-010`](./docs/adr/goldleaf-ADR-010-region-safe-technical-client-protocol-spi.md), [`ADR-014`](./docs/adr/goldleaf-ADR-014-zero-friction-migration-cli-honest-auto-tuner-and-technical-parity-surface.md), [`ADR-015`](./docs/adr/goldleaf-ADR-015-region-safe-fake-player-and-bot-spi.md)). |
| **Honest Diagnostics & Public-Server Hardening** | Scans plugins off-thread at boot to flag Folia threading hazards before they break live worlds, warns about config conflicts without silently rewriting your YAML, and applies per-player chunk-gen backpressure and packet/NBT guards ([`ADR-007`](./docs/adr/goldleaf-ADR-007-plugin-safety-preflight-and-runtime-hazard-spi.md), [`ADR-011`](./docs/adr/goldleaf-ADR-011-folia-operational-ergonomics-and-region-context-watchdog-diagnostics.md), [`ADR-012`](./docs/adr/goldleaf-ADR-012-per-player-chunk-gen-backpressure-and-decode-time-exploit-hardening.md)). |
| **Layer-1 SPI / Layer-2 Engine Separation** | Separates generic Paper/Folia extension hooks from GoldLeaf's worldgen, `.lca`, native SIMD/GPU, and sharding engines (`50` Minecraft + `15` Paper feature patches over Folia plus `~821 KiB` handwritten C11/OpenCL/Vulkan native code) so merge conflicts stay contained across MC `26.x` updates ([`ADR-001`](./docs/adr/goldleaf-ADR-001-folia-26x-thin-spi-fork-and-world-engine-plan.md)). |

For a full plain-English walkthrough and comparison against Paper, Purpur/LeafMC, and stock Folia, read **[`docs/OVERVIEW.md`](./docs/OVERVIEW.md)**.

---

## Configuration (`config/goldleaf.yml`)

`config/goldleaf.yml` governs **hardware scaling, storage, diagnostics, network offload, and opt-in integrations**—never gameplay mechanics. Upstream Paper/Spigot gameplay settings (`paper-world-defaults.yml`, `spigot.yml`, and existing `paper-global.yml` files) are never mutated; newly generated `paper-global.yml` files only raise `chunk-loading-basic` chunk send/load rate defaults (`75/100` -> `250/300`) to match `.lca`/SIMD/GPU streaming throughput. Invalid settings fail closed on startup rather than silently falling back.

- **`threading`** — Automatic tick-thread sizing for 4–8+ core machines (`auto-tune-workstation: true`, optional min/max bounds).
- **`diagnostics`** — Startup hardware summary, boot/shutdown timing reports, chunk telemetry, and off-thread plugin safety checks.
- **`storage`** — Region storage format (`lca` default for new worlds with non-destructive `.mca` auto-detection and `auto-migrate-mca: false`), backup guards, and codec options.
- **`network`** — Off-tick chunk packet encoding (`off-tick-chunk-packet-encoding: true`), optional wire-delta chunk streaming, and multi-node RPC hooks.
- **`worldgen`** — Precompiled native CPU worldgen (`native-cpu-enabled: true`), optional OpenCL GPU worldgen, and chunk-worker pacing (vanilla-exact by default).
- **`compute`** — Shared GPU/CPU background work scheduling and GPU-accelerated autosave packing (bypassed automatically on CPU-only hosts).
- **`entities`** — Plain-English entity acceleration and overload controls (`gpu-acceleration`, `fast-pathfinding`, `protect-mob-farms`, `throttle-distant-ai-under-load`, `cache-unreachable-villager-pois`, plus `advanced.*`). Note: `travel-spawn-damping-enabled` (damps transient spawns only when every player within `128` blocks is sustained fast-traveling) and `region-spawn-rate-limit-enabled` (smooths natural spawn bursts only when rolling region MSPT `>= 30 ms`) default to `true`—zero effect on stationary players, AFK farms, or `< 30 ms` regions, and toggleable to `false` for pure vanilla overload behavior.
- **`protocols`** — Opt-in region-safe `Servux`, `Syncmatica`, `Jade`, and `AppleSkin` protocol support (all `false` by default).
- **`anti-exploit`** — Per-player chunk-gen backpressure and decode-time packet/NBT hardening.
- **`bots`** — Opt-in region-safe fake player / bot guardrails (`false` by default).
- **`security`** — Opt-in chat-signing disable (`disable-chat-signing: false`).
- **`native-accel`** — Native C11/SIMD accelerator toggles (`enabled: true` with automatic Java fallback; per-kernel switches for `.lca` codec, anti-xray, lighting, path-type baking, tracker sweep, and explosion raycasts).
- **`sharding`** — Opt-in multi-node Folia region sharding settings (`enabled: false` by default).

---

## Plugin Compatibility

GoldLeaf inherits Folia's regionized execution model: **there is no single global main thread**. Plugins must explicitly support Folia (`folia-supported: true` and region/entity-safe scheduling). Rather than pretending incompatible plugins are safe, GoldLeaf's boot-time preflight inspects plugin archives off-thread and reports threading hazards clearly.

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
