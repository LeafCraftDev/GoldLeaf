<div align="center">
  <img src="./docs/assets/GoldLeaf_icon.svg" alt="GoldLeaf Emblem" width="128" height="128">
  <h1>GoldLeaf</h1>
  <p><strong>A vanilla-faithful Folia <code>26.3+</code> (JDK 25) server fork engineered for technical survival worlds — from 4-core surplus workstations to multi-node clusters.</strong></p>
  <p>
    <a href="https://leafcraft.net/mc/goldleaf/">Website</a> &middot;
    <a href="./docs/OVERVIEW.md">Overview &amp; Design Guide</a> &middot;
    <a href="./docs/adr/README.md">Architecture ADRs (001&ndash;035)</a> &middot;
    <a href="./REGION_LOGIC.md">Folia Region Logic</a>
  </p>
</div>

---

## What Is GoldLeaf?

**GoldLeaf** is an open-source fork of [PaperMC/Folia](https://github.com/PaperMC/Folia) baselined on unobfuscated **Minecraft `26.3+`** and **Java 25**. It keeps Folia's regionized multithreading intact while adding a razor-thin Service Provider Interface (SPI) layer for modern world storage (`.lca`), workstation-aware thread auto-tuning, fast Project Leyden AOT restarts, operational diagnostics, and multi-node sharding seams (`LeafShard`).

> **Core Invariant:** *Worst case for a technical redstoner is not worst case for everyone else.*

---

## Why GoldLeaf Exists

1. **Single-threaded Paper forks force an unfair trade.** Either one heavy storage hall or perimeter farm drags down TPS for the entire server, or admins turn on global degradation toggles (activation ranges, DAB, async hacks) that silently break vanilla redstone and farm mechanics.
2. **Stock Folia leaves smaller hardware behind.** By default, Folia collapses any machine with `<= 8` cores down to `1` tick thread—leaving 80%+ of a secondhand 4–8 core workstation idle—and still pays full vanilla `.mca` 4 KiB sector fragmentation and `CompoundTag`/`NbtIo` save stalls.
3. **Worlds shouldn't be locked into proprietary formats.** Admins rightly distrust custom region formats that are hard to audit or impossible to convert back to vanilla `.mca`.

GoldLeaf solves all three structurally—targeting both ends of the hardware barbell (**4–8 core surplus workstations** and **500–2,000+ player multi-node worlds**) while adding **zero gameplay-breaking defaults on top of Paper/Folia**.

---

## What GoldLeaf Does

| Capability | Summary |
| :--- | :--- |
| **Workstation-Aware Region Threading** | Detects the host's physical core envelope and unlocks multi-region tick parallelism on 4–8+ core machines automatically while reserving headroom for Netty, chunk I/O, and GC. |
| **Native `.lca` Default + Non-Destructive `.mca` Auto-Detect** | New worlds default to `LCA-ICD-3.0` (`storage.format: lca`, `mode-a`) for `~53%` smaller disk footprint, true zero-copy off-heap GPU/disk ↔ active memory activation (`0` `recalcBlockCounts()` scans, up to `8,194 ch/s` warmed NVMe reload with flat `50 ms` max tick RTT), shared `ActiveSlab` RAM/Disk sinks (`SectionPackSink`), deferred off-tick zero-alloc wire encoding, ordered `writev` gather saves, and inline L1-cache `SEC-DED` + `CBIT` self-healing—while existing `.mca` worlds are auto-detected and preserved untouched (`auto-migrate-mca: false`), backed by an MIT bidirectional `.lca <-> .mca` CLI with `--dry-run` and `--verify`. |
| **Precompiled Native CPU (AVX2) + OpenCL GPU Worldgen & Compute** | Ships precompiled seed-independent Vanilla `26.3` C11/AVX2 worldgen kernels (`libgoldleaf_worldgen_vanilla.{so,dll}` + `gcc`/`clang` source fallback for `arm64`/`riscv64`, `921.5 cps` on CPU with zero host compiler) alongside OpenCL 1.2 GPU worldgen (`1,433–1,487 cps`, zero `FP64`) and `GoldLeafWorkloadArbiter` steady-state GPU/CPU offload—eliminating 8-bot elytra walls (`0.0%` vs `29.8–40.3%` on stock Folia/Paper). |
| **Opt-In GPU/C11 Entity Offload & Farm-Safe Overflow** | Write-through 4096B/64B DMA `EntityComputeSlab` (exact `Brain` gating, GPU entity push repulsion, despawn distances), C11 batched `EntityTracker` deltas (`96.3–96.8%` stationary fast-path skips), Mode A hot-read promotion, per-region unreachable-POI caching, opt-in Hybrid `INT8` fast pathfinding (`A*` stuck-fallback), and farm-safe distant AI throttling—raising `2,375` mobs from `11.57 → 19.54–20.0 TPS` and `5,700` mobs from `1.13–1.69 → 6.50–10.66 TPS` while passing Overworld/Nether/End technical farm parity. |
| **2.88x Faster Warm Boots (Leyden AOT)** | Verified on OpenJDK 25 (`GoldLeaf 26.3`): direct Paperclip-order classpath launch with `-XX:AOTCache` reduces warm startup from `6.83 s` to `2.36 s` (`Done 2.04 s`) with zero NMS patches, paired with per-phase boot/shutdown waterfall telemetry and bounded off-thread plugin JAR/YAML prefetch. |
| **Paper/Folia Parity & Technical SMP Surface** | Adds zero default-on mechanics tweaks on top of Paper/Folia. Preserves upstream `paper-global.yml`, `paper-world-defaults.yml`, and `spigot.yml` verbatim (`unsupported-settings` stay `false` by default for public-server safety—enable them in `paper-global.yml` for TNT/sand duping or bedrock breaking, and tune `spigot.yml` `entity-activation-range` as on stock Paper/Folia) while providing opt-in, region-safe technical client protocol SPIs (`Servux`, `Syncmatica`, `Jade`, `AppleSkin`) and fake-player/bot guardrails. |
| **Honest Folia Diagnostics & Hardening** | Off-thread, zero-classloading plugin safety preflight flags Folia-incompatible plugins at boot; startup hardware advisor warns of config conflicts without silently editing your YAML; adaptive per-player chunk-gen backpressure and decode-time packet/NBT guards harden public servers. |
| **Thin-SPI, Upstream-First Patch Stack** | Layer 1 generic SPIs use standard Paper/Folia/Moonrise packages so generic fixes can be submitted upstream; Layer 2 wires `config/goldleaf.yml` and external engines (`LeafAnvil`, `LeafShard`, `LeafGen`). |

For a full plain-English walkthrough and comparison against Paper, Purpur/LeafMC, and stock Folia, read **[`docs/OVERVIEW.md`](./docs/OVERVIEW.md)**.

---

## Configuration (`config/goldleaf.yml`)

`config/goldleaf.yml` governs **hardware envelope, storage, diagnostics, network offload, and opt-in SPIs**—never gameplay mechanics. Upstream Paper/Spigot gameplay settings (`paper-global.yml`, `paper-world-defaults.yml`, `spigot.yml`) are left untouched. Invalid settings fail closed on startup rather than silently falling back.

- **`threading`** — Workstation-aware tick-thread auto-tuning (`auto-tune-workstation: true`, optional min/max bounds).
- **`diagnostics`** — Startup hardware summary, boot/shutdown telemetry, chunk telemetry SPI, and off-thread plugin safety preflight.
- **`storage`** — Region storage format (`lca` default for new worlds with non-destructive `.mca` auto-detection and `auto-migrate-mca: false`), migration backup guards, and `LCA-ICD-3.0` codec options.
- **`network`** — Deferred off-tick chunk packet encoding (`off-tick-chunk-packet-encoding: true`), negotiated `LCA_NET_V1` wire-delta chunk streaming, and `LeafShard` Tier 4 RPC hooks.
- **`worldgen`** — Layer 1 batch-dispatch SPI, precompiled Vanilla C11/AVX2 CPU worldgen (`native-cpu-enabled: true`), OpenCL GPU pipeline, wave coalescer, and worker pacing (vanilla-exact by default).
- **`compute`** — `GoldLeafWorkloadArbiter` (`P0`/`P1`/`P2` lanes), GPU autosave Mode A packing (`autosave-lca-pack`), and shared `ActiveSlab` direct-slab sinks (`SectionPackSink`).
- **`entities`** — Plain-English entity acceleration & overload controls (`gpu-acceleration`, `fast-pathfinding`, `protect-mob-farms`, `throttle-distant-ai-under-load`, `cache-unreachable-villager-pois`, plus `advanced.*`), all defaulting to vanilla-safe behavior.
- **`protocols`** — Opt-in region-safe `Servux`, `Syncmatica`, `Jade`, and `AppleSkin` SPIs (all `false` by default).
- **`anti-exploit`** — Per-player chunk-gen backpressure and decode-time packet/NBT hardening.
- **`bots`** — Opt-in region-safe fake player / bot SPI guardrails (`false` by default).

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
