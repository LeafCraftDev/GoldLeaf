# GoldLeaf — What It Is, What It Does, and Why It Exists

**GoldLeaf** is an open-source **Folia `26.3+` (JDK 25)** multithreaded Minecraft server fork maintained by LeafCraft. It is built for technical survival servers and high-concurrency worlds that want **regionized multi-core scaling, modern world storage, and fast restarts without adding gameplay-breaking throttling on top of Paper/Folia**.

---

## 1. The Problem GoldLeaf Solves

Most Minecraft server forks ask administrators to make an uncomfortable trade:

- **Single-threaded Paper forks** (Paper, Purpur, LeafMC) run the entire world on one main tick loop. When a technical player builds a large storage hall, quarry, or perimeter farm, that one district drags down TPS for every other player on the server. To hide the lag, many forks ship global degradation toggles—aggressive entity activation ranges, Dynamic Activation of Brain (DAB), or async hacks on shared state—that silently break vanilla redstone timings, hopper chains, and farm mechanics.
- **Stock Folia** solves the single-thread bottleneck by splitting loaded chunks into independent regions that tick in parallel. However, stock Folia assumes a large datacenter CPU: by default, any machine with `<= 8` cores collapses to **1 tick thread** unless manually tuned. It also inherits vanilla `.mca` 4 KiB sector storage overhead, slow chunk-save stalls during world generation, and sparse operational diagnostics when plugins misbehave across region threads.
- **Clean-room rewrites** (Rust/C++ server clones) reduce idle RAM, but they abandon the Bukkit/Paper/Folia plugin ecosystem and years of subtle vanilla technical mechanics that survival communities depend on.

GoldLeaf builds on Folia to remove the storage, threading, boot, and diagnostic bottlenecks that hold stock Folia back—without adding global gameplay throttling.

---

## 2. The Barbell Hardware Model

Rather than competing for the middle-of-the-road single-VPS Paper market, GoldLeaf targets both ends of the hardware spectrum with one unified architecture:

| Tier | Typical Hardware | What Breaks Today | How GoldLeaf Fixes It |
| :--- | :--- | :--- | :--- |
| **Floor: Surplus & Secondhand Hardware** | 4–8 core ex-office PCs and workstations (`i5-8500T`, `i7-9700`, Xeon/Precision towers, 8–16 GB RAM, NVMe or HDD) | Weak single-core IPC chokes single-threaded Paper while leaving 80%+ of CPU cores idle; stock Folia collapses `<= 8` cores to `1` tick thread by default. | Hardware-envelope auto-tuning unlocks multi-region parallelism out of the box while reserving headroom for Netty, chunk I/O, and GC. |
| **Ceiling: Multi-Node Mega-Servers** | 500–2,000+ players across one seamless world on multiple physical nodes | Single-machine ceiling forces servers into hard-walled proxy lobbies or closed-source sharding stacks. | First-class `LeafShard` region-lease ownership, lightweight cross-node border sync, and `.lca` region handoffs let one world span multiple machines. |

Both ends of the barbell suffer from the exact same four bottlenecks: **storage/save stalls**, **heap density**, **multi-core/multi-node scaling**, and **worldgen bursts**. GoldLeaf addresses all four structurally—never by adding mechanics-weakening shortcuts on top of Paper/Folia.

---

## 3. How GoldLeaf Compares

| Capability | Paper | Purpur / LeafMC | Stock Folia | GoldLeaf |
| :--- | :--- | :--- | :--- | :--- |
| **Regionized multi-core ticking** | No (1 main thread) | No (1 main thread) | Yes (`<= 8` cores defaults to 1 thread) | **Yes (auto-tuned for 4–8+ cores)** |
| **Vanilla technical & farm parity by default** | Paper defaults (vanilla redstone dust; `unsupported-settings` exploits off & Spigot activation ranges on by default) | Paper defaults; often relaxed further by popular tuning presets | Paper defaults + regionized tick isolation (Starlight lighting, no cross-region tick sync) | **Matches Paper/Folia gameplay defaults (zero extra gameplay-breaking defaults; `UnsupportedSettings`, `paper-world-defaults.yml`, and `spigot.yml` preserved verbatim; new `paper-global.yml` chunk send/load caps raised to `250/300` without mutating existing configs)** |
| **Native `.lca` world storage (default; `.mca` auto-detect)** | No (`.mca` only) | No (`.mca` / third-party `.linear`) | No (`.mca` only) | **Yes (`-53.5%` smaller on 4,096-chunk benchmark, up to `-60.9%` on Chunky 10k; `7,449 chunks/sec` median / `8,192 chunks/sec` peak warmed NVMe reload; lossless MIT `.mca` round-trip)** |
| **Accelerated vanilla-exact worldgen (CPU SIMD + OpenCL / Vulkan GPU)** | Java CPU only | Java CPU only | Java CPU only | **Yes (`1,043.5 chunks/sec` precompiled AVX2 CPU with zero host compiler; `1,226.2–1,730.2 chunks/sec` OpenCL GPU / `504.9 chunks/sec` Vulkan SPIR-V on RTX 3090; bundled `AVX-512`+`VNNI` and `linux-aarch64` `NEON`/`SDOT`; `0.0%` elytra walls up to `48 b/s` @ `vd=16` delivering `394.8–397.4 ch/s` fresh gen / `409.0–416.6 ch/s` cold reload)** |
| **Warm boot via JDK 25 Leyden AOT** | Manual | Manual | Manual | **First-class workflow (`6.74–6.83 s` -> `2.27–2.36 s`, `2.88–2.97x` faster)** |
| **Boot-time Folia plugin safety preflight** | N/A | N/A | Manual (`folia-supported` flag only) | **Zero-classload bytecode preflight + runtime hazard SPI** |
| **Multi-node scaling & network fan-out** | Single-node only | Single-node only | Single-node only | **Yes (`GoldLeaf` LSHD v1 + `Quicksilver` stay-in-play swap with `startConfigCount=0`, `CompressedWireSliceCache` + `2.44x` native `libdeflate`, `93–97%` proxy fan-out dedup, `34.46x` GPU hub tracker broad-phase; see [`SCORECARD.md`](SCORECARD.md))** |
| **Patch & native engine footprint on MC `26.3+`** | Baseline | Hundreds of gameplay & tweak patches | Thin (`22` patches) | **Engine-class fork (`43` feature patches / `~29.5k` diff lines over Folia + `~820 KiB` C11/SIMD/OpenCL/Vulkan native code, cleanly split into Layer 1 SPIs and Layer 2 engines)** |

---

## 4. The Six Pillars of GoldLeaf

### Pillar 1: Paper/Folia-Faithful Performance & Auto-Tuned Threading
- **No extra gameplay-breaking defaults:** GoldLeaf adds zero default-on optimizations that alter redstone update order, hopper/piston timings, or mob farm behavior beyond upstream Paper, Spigot, and Folia (`goldleaf-ADR-008`, `goldleaf-ADR-013`).
- **Upstream Paper/Spigot/Folia gameplay defaults preserved verbatim (`goldleaf-ADR-014`):** Unlike forks that silently override Paper gameplay configs (such as Leaves' default-on `mc-technical-survival-mode`), GoldLeaf leaves `GlobalConfiguration.UnsupportedSettings` (`allow-piston-duplication`, `allow-permanent-block-break-exploits`, `allow-headless-pistons`, `allow-unsafe-end-portal-teleportation`, `skip-tripwire-hook-placement-validation`), `paper-world-defaults.yml`, and `spigot.yml` untouched—and never mutates existing operator-edited YAML files. Newly generated `paper-global.yml` files raise only the infrastructure chunk rate caps (`chunk-loading-basic.player-max-chunk-send-rate: 250.0`, `player-max-chunk-load-rate: 300.0`, up from `75.0`/`100.0`) so high view-distance (`vd=16+`) flight is not artificially throttled to `~36 blocks/s` (existing configs receive an informational `LOW_CHUNK_RATE_CAP` startup advisory). Technical SMPs that rely on TNT/carpet/sand duping, bedrock breaking, or vanilla-distance mob activation should explicitly enable those toggles in `paper-global.yml` and raise `entity-activation-range` in `spigot.yml`.
- **Workstation-aware threading (`goldleaf-ADR-003`):** When `threaded-regions.threads <= 0`, GoldLeaf inspects the host's CPU core count and allocates multi-region tick threads automatically instead of collapsing 4–8 core machines to a single thread.

### Pillar 2: Native `.lca` World Storage with Zero Lock-In
- **Native `.lca` default with non-destructive `.mca` auto-detection (`goldleaf-ADR-005`, `goldleaf-ADR-014`):** New worlds default to `.lca` (`storage.format: lca`, uncompressed Mode A), while existing `.mca` region folders are automatically detected and left untouched (`storage.auto-migrate-mca: false`). Dropping the GoldLeaf JAR onto an existing server makes **zero** unsolicited changes to your world files.
- **No 4 KiB sector fragmentation or NBT save stalls (`goldleaf-ADR-005`):** `.lca` eliminates vanilla `.mca` 4 KiB sector padding and heavy NBT re-serialization on save—cutting region disk usage by `-53.5%` on the 4,096-chunk benchmark (`28.36 MiB` vs `61.02 MiB`, and `-60.9%` on Chunky 10k pregen per `goldleaf-ADR-029`), speeding up shutdown saves by `~15.5x`, adding built-in bit-rot self-healing, and keeping generator threads clear of save-queue backpressure.
- **Zero-copy disk-to-memory reload (`goldleaf-ADR-030`):** Uncompressed `.lca` Mode A uses the same compact layout on NVMe disk, in off-heap active memory, and for GPU transfers. Reloading a chunk skips NBT decompression and full block-count scans while verifying data integrity inline—reaching `7,449 chunks/sec` median (`8,192 chunks/sec` peak) on warmed NVMe (`+27%–50%` faster than `.mca`) at a flat `50 ms` max tick RTT.
- **Reversible MIT Migration CLI (`goldleaf-ADR-014`):** A standalone, MIT-licensed `.lca <-> .mca` tool supports `--dry-run` (exact savings and health report with zero writes) and `--verify` (full chunk-by-chunk semantic round-trip verification) so you can return to vanilla `.mca` at any time.

### Pillar 3: Fast Restarts & Honest Operational Diagnostics
- **2.88x faster warm boots (`goldleaf-ADR-016`):** Measured on OpenJDK 25 (`GoldLeaf 26.3`), launching via the direct Paperclip-order classpath with Project Leyden `-XX:AOTCache` cuts warm startup from **`6.83 s` to `2.36 s`** (`-65.5%`, `Done 2.04 s`) with zero NMS patches.
- **Boot/shutdown waterfall telemetry:** `BootShutdownTelemetry` tracks per-phase startup and `/stop` drain durations, highlighting slow plugins (`> 250 ms`) and lingering non-daemon threads that stall JVM exit.
- **Bounded plugin I/O prefetch:** Pre-faults `plugins/*.jar` and YAML files into the OS page cache off-thread before single-threaded plugin enablement—preserving exact Bukkit/Folia lifecycle semantics.
- **Region-context watchdog & startup advisor (`goldleaf-ADR-011`, `goldleaf-ADR-014`):** Emits plain-language startup advisories when `paper-global.yml` / `spigot.yml` conflict with hardware limits or farm parity, without ever silently rewriting your configs.

### Pillar 4: Layer-1 SPI / Layer-2 Engine Separation & Upstream Discipline
- GoldLeaf targets **unobfuscated Minecraft `26.3+` on JDK 25**, eliminating legacy remapping overhead.
- Changes are separated into **Layer 1** (generic, upstream-mergeable SPI seams inside `folia-server` using standard Paper/Folia/Moonrise packages with zero GoldLeaf branding) and **Layer 2** (`dev.leafcraft.goldleaf.*` engines, `goldleaf.yml`, and precompiled C11/SIMD/OpenCL/Vulkan accelerators).
- **Honest maintenance footprint:** Because GoldLeaf ships a native worldgen AST compiler, `.lca` sparse residency, native `libdeflate`/wire-slice caching, and `LeafShard` multi-node sharding, the fork currently carries **43 feature patches (~29.5k diff lines)** on top of Folia (`35` Minecraft patches + `8` Paper patches) plus **`~820 KiB` of C11/OpenCL/Vulkan native sources**. Keeping engine logic behind Layer 1 SPIs reduces merge conflicts across Mojang `26.x` drops, but rebasing remains an engine-scale maintenance commitment rather than a 5-patch micro-fork (`goldleaf-ADR-001`).

### Pillar 5: Technical SMP Protocols, Anti-Exploit & Bot SPI
- **Opt-in technical client protocols (`goldleaf-ADR-010`):** Region-safe, permission-gated built-in responders for `Servux` (VarInt+NBT metadata + loaded-chunk structure bounding boxes with zero sync cross-region loads), `Syncmatica` (path-safe async placement registry), `Jade` (reach-bounded block-entity/entity inspection with container-lock privacy), `AppleSkin`, and `XaeroMap` world-ID—all defaulting to `false` until enabled in `config/goldleaf.yml`.
- **Region-safe fake player / bot SPI (`goldleaf-ADR-015`):** Opt-in loopback NMS `ServerPlayer` + Netty `EmbeddedChannel` bots (`/bot spawn|action|despawn|list`, `isRealPlayer = false`, `S-002` cleanup) for Carpet-class technical SMP workflows and automated testing (`LeafFuzz`).
- **Adaptive anti-exploit hardening (`goldleaf-ADR-012`):** Per-player chunk-generation backpressure and decode-time packet/NBT guards protect tick regions from elytra chunk-flooding and malformed payloads without throttling legitimate builders.
- **Boot-time plugin safety preflight (`goldleaf-ADR-007`):** Scans plugin archives off-thread without classloading them, reporting Folia threading hazards before they corrupt live worlds.

### Pillar 6: Multi-Node Scaling (`LeafShard` Seams) & Hardware Validation Envelope
- Folia's default `16x16`-chunk region grid aligns cleanly inside `32x32`-chunk `.lca` region files (four regions per file, or 1:1 when configured for `32x32` regions).
- GoldLeaf exposes region-lease ownership and lightweight border-sync hooks so a single continuous survival world can scale horizontally across multiple physical machines via `LeafShard` (`goldleaf-ADR-001`, `goldleaf-ADR-002`, `goldleaf-ADR-036`).
- **Hardware validation status:** Published benchmarks in [`SCORECARD.md`](SCORECARD.md) are measured on a single high-end x86_64 host (`Ryzen 9 3900X`, `62.7 GiB` RAM, `RTX 3090`) using `taskset` core pinning, QEMU `aarch64` emulation, and multi-JVM local clusters. Physical 4–8 core low-IPC workstations, physical ARM64 SBCs, unified-memory APUs/iGPUs, Windows/macOS GPU stacks, and multi-host LAN production clusters remain open hardware-validation targets (tracked in [`ROADMAP.md`](ROADMAP.md)).

---

## 5. Configuration Surface (`config/goldleaf.yml`)

Every option in `config/goldleaf.yml` governs **infrastructure, hardware scaling, storage, network offload, or opt-in integrations**—never gameplay mechanics. Upstream gameplay and exploit settings remain untouched in `paper-global.yml`, `paper-world-defaults.yml`, and `spigot.yml`. Invalid values fail closed at startup rather than silently falling back or discarding errors.

| Section | Purpose | Default Posture |
| :--- | :--- | :--- |
| `threading` | Workstation-aware Folia tick-thread auto-tuning (`auto-tune-workstation`), Level 34–44 stub deferral, Phase-Split Read-Only Fan-Out (`NaturalSpawner`, `EntityTracker`, chunk encoding), and contextual empty-halo region splitting (`ADR-003`, `ADR-039`, `ADR-041`) | Lossless defaults enabled (`true`) |
| `diagnostics` | Startup hardware summary, boot/shutdown timing reports, chunk telemetry, and off-thread plugin safety checks | Enabled (`fail-closed` off by default) |
| `storage` | Region disk format (`lca` or `mca`), `.lca` Mode A (`lca-active-mode-a-strict: true`), zero-hydration outer visual streaming (`direct-lca-visual-streaming: true`, `max-inflight-per-player: 32`), Tier-2 Ghost View-Ring (`ghost-view-ring-enabled: true`, `max-evictions-per-tick: 32`, including fresh untouched outer-ring post-send eviction), backup guards, and codec settings (`ADR-005`, `ADR-030`, `ADR-038`, `ADR-040`) | **`lca`** (non-destructive `.mca` auto-detect), `auto-migrate-mca: false`, `direct-lca-visual-streaming: true`, `ghost-view-ring-enabled: true` |
| `network` | Off-tick chunk packet encoding (`off-tick-chunk-packet-encoding: true`), epoch-keyed `CompressedWireSliceCache` + native `libdeflate` (`2.44x` vs JDK `Deflater`), optional wire-delta chunk streaming, and multi-node RPC hooks | Off-tick encoding & wire-slice `libdeflate` cache enabled (`true`); wire-delta negotiated |
| `worldgen` | Precompiled Vanilla C11/SIMD CPU worldgen (`AVX2`/`AVX-512`/`NEON`, `native-cpu-enabled: true`) plus optional OpenCL/Vulkan SPIR-V GPU worldgen (`opencl-gpu-enabled`, `gpu-backend: auto\|opencl\|vulkan`) and chunk-worker pacing | Vanilla-exact default (`native-cpu-enabled: true`, `gpu-backend: auto`) |
| `compute` | Shared GPU/CPU background workload scheduling, GPU autosave Mode A packing (`autosave-lca-pack`), unified-memory iGPU zero-copy thresholds, and crowded-hub GPU tracker broad-phase (`tracker-broadphase-enabled: true`, `34.46x` at `>= 10k` pairs) | Active on GPU hosts; automatic zero-overhead bypass on CPU-only hosts |
| `entities` | Plain-English entity acceleration & overload controls (`gpu-acceleration`, `fast-pathfinding`, `protect-mob-farms`, `confined-mob-epoch-folding: true`, `throttle-distant-ai-under-load`, `cache-unreachable-villager-pois`, plus `advanced.k4-backend`) (`ADR-035`, `ADR-038`) | Vanilla-safe defaults (`gpu-acceleration: false`, `fast-pathfinding: off`, `protect-mob-farms: true`, `confined-mob-epoch-folding: true`, `cache-unreachable-villager-pois: true`) |
| `protocols` | Region-safe technical client protocols (`Servux`, `Syncmatica`, `Jade`, `AppleSkin`) | All `false` (opt-in) |
| `anti-exploit` | Tenured-heap & in-flight (`watermark: 256`) per-player chunk-gen backpressure (`ADR-012`) and decode-time packet/NBT hardening | Protective defaults (`chunk-gen-saturation-watermark: 256`, ZGC tenured-heap safe) |
| `bots` | Region-safe fake player / bot guardrails | Disabled (`false`, opt-in) |
| `security` | Opt-in chat-signing disable (`disable-chat-signing`) (`goldleaf-ADR-018`) | Disabled (`false`, opt-in) |
| `native-accel` | Native C11/SIMD accelerator toggles via JDK 25 FFM (`AVX2`, `AVX-512`+`VNNI`/`VPOPCNTDQ`/`VBMI2`, `linux-aarch64` `NEON`/`SDOT`, Linux cgroup-v2 `page-cache-advisor-enabled: true`) (`ADR-028`, `ADR-038`) | Enabled (`true`) with automatic Java fallback |
| `sharding` | Multi-node Folia region sharding with live MSPT/P95/NVMe `0x1D` heartbeats, `0x1E` crowd offload, and `0x20` automatic load rebalancing (`ADR-001`, `ADR-034`, `ADR-036`) | Disabled (`false`, opt-in) |

---

## 6. Who Should (and Shouldn't) Use GoldLeaf

**GoldLeaf is a strong fit if you:**
- Run a **technical survival SMP**, skyblock, or open-world server where players spread out and build heavy redstone/farms.
- Host on a **4–8 core surplus workstation or mini-PC** and want real multi-core scaling without buying a high-frequency single-core flagship CPU.
- Plan to scale a **single continuous world** across multiple machines or want **`.lca` disk/save performance** with provable `.mca` reversibility.
- Want **fast `26.x` updates** and **honest diagnostics** instead of opaque "magic performance" YAML tweaks.

**GoldLeaf is probably not the right fit if you:**
- Depend on legacy **Paper/Spigot plugins that do not support Folia** (GoldLeaf will not fake single-thread compatibility; it reports incompatible plugins honestly at boot).
- Need **Minecraft `< 26.3`** (GoldLeaf is baselined exclusively on unobfuscated `26.3+` and JDK 25).
- Prefer a single-threaded server with Purpur-style gameplay customization toggles.

---

## 7. Architecture Decision Records

Every subsystem, benchmark methodology, and binary contract in GoldLeaf is documented in a numbered Architecture Decision Record. See **[`docs/adr/README.md`](adr/README.md)** for the complete, canonical index (ADRs `001`–`043`), **[`docs/SCORECARD.md`](SCORECARD.md)** for the provenance-verified Barbell Release CI Scorecard, and **[`docs/ROADMAP.md`](ROADMAP.md)** for milestone completion evidence.

Good starting points if you want to dive deeper:
- **Core architecture & barbell model:** [`goldleaf-ADR-001`](adr/goldleaf-ADR-001-folia-26x-thin-spi-fork-and-world-engine-plan.md) & [`goldleaf-ADR-003`](adr/goldleaf-ADR-003-gradient-modeled-region-threading-and-small-machine-overhead-elimination.md)
- **`.lca` storage, zero-copy reload & `.mca` migration:** [`goldleaf-ADR-005`](adr/goldleaf-ADR-005-lca-format-adoption-across-disk-memory-and-network.md), [`goldleaf-ADR-014`](adr/goldleaf-ADR-014-zero-friction-migration-cli-honest-auto-tuner-and-technical-parity-surface.md) & [`goldleaf-ADR-030`](adr/goldleaf-ADR-030-true-zero-copy-gpu-dma-and-disk-to-active-memory-activation.md)
- **Native CPU & OpenCL GPU worldgen:** [`goldleaf-ADR-017`](adr/goldleaf-ADR-017-typed-ast-ir-opencl-worldgen-pipeline-and-throughput-envelope.md) & [`goldleaf-ADR-029`](adr/goldleaf-ADR-029-ir-generated-native-cpu-worldgen-and-heterogeneous-accelerator-roadmap.md)
- **Entity offload & farm parity:** [`goldleaf-ADR-035`](adr/goldleaf-ADR-035-write-through-dma-entity-compute-slab-and-heterogeneous-entity-offload.md)
- **Multi-node sharding & placement:** [`goldleaf-ADR-034`](adr/goldleaf-ADR-034-disaggregated-sharded-storage-and-player-state-handoff.md) & [`goldleaf-ADR-036`](adr/goldleaf-ADR-036-spatial-load-balanced-placement-and-declustered-raid-redundancy.md)

---

## 8. Licensing & Upstream Credit

- **GoldLeaf** is a fork of [**PaperMC/Folia**](https://github.com/PaperMC/Folia) (and [**PaperMC/Paper**](https://github.com/PaperMC/Paper)) distributed under **GPLv3** as a binary-diff patcher—never redistributing Mojang's server JAR.
- The **`.lca` binary specification** (`api/anvil-api`) and **`.lca <-> .mca` round-trip converter** are **MIT-licensed** so server worlds always remain portable and lock-in free.
