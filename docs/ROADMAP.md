# GoldLeaf Roadmap — Pushing Minecraft Server Performance Beyond Assumed Limits

GoldLeaf is a Folia `26.3+` (JDK 25) hybrid world engine built around a single thesis: **solve Minecraft server performance, memory density, storage efficiency, and horizontal scalability beyond what was previously assumed possible on the JVM—while keeping upstream Paper/Folia gameplay defaults, 3-dimension technical-farm parity, and zero-config Paper + Folia plugin compatibility intact** ([`goldleaf-ADR-001`](adr/goldleaf-ADR-001-folia-26x-thin-spi-fork-and-world-engine-plan.md), [`goldleaf-ADR-008`](adr/goldleaf-ADR-008-mob-ai-optimization-boundary-and-farm-parity-gate.md), [`goldleaf-ADR-014`](adr/goldleaf-ADR-014-zero-friction-migration-cli-honest-auto-tuner-and-technical-parity-surface.md), [`goldleaf-ADR-044`](adr/goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md)).

> **Evidence Rule:** No release track or default promotion is marked complete without fresh, timestamp-verified benchmark artifacts built from the current JAR and passing unit, native sanitizer (`ASan`/`UBSan`/`LSan`), and 3-dimension technical-farm parity gates. Published numbers below explicitly state their host envelope and include open regressions alongside wins.

---

## 1. North Star & Five Overarching Goals

1. **Universal Drop-In `26.3+` Server (Paper + Folia Without Tradeoffs):** Run standard Paper and native Folia plugin stacks side by side with zero `goldleaf.yml` config (`goldleaf-ADR-044`), zero added gameplay-breaking defaults, and verified production proof on a real 8-plugin + anti-cheat stack ([`SCORECARD.md`](SCORECARD.md) Metric 8).
2. **OS-Grade Single-Node Performance & Efficiency Leadership:** Push single-region crowd ceilings, multi-region density, tickless `O(active)` entity dormancy, zero-copy chunk residency/wire pipelines, and heterogeneous CPU SIMD / OpenCL / Vulkan GPU acceleration well past historical JVM ceilings (`goldleaf-ADR-045`, `046`, `049`, `050`, `051`)—and turn every `PARTIAL`/`PENDING` gate in [`SCORECARD.md`](SCORECARD.md) to `PASS`.
3. **Elastic, Zero-Idle, NAS-Less Horizontal Scale:** Evolve `GoldLeaf` + `Quicksilver` from static multi-node sharding (`LSHD` v1, `0x1E` crowd offload, `quicksilver:entity_fanout`) into an elastic `0 <-> 1 <-> N` cluster (`goldleaf-ADR-042`, `goldleaf-ADR-043`) where idle compute sleeps at `0.0 MiB` JVM RAM on top of a tiny always-on host storage daemon (`~34–48 MiB` PSS, `1.07x` WAL WAF).
4. **Sustainable Fork Architecture & Upstream Stewardship:** Pay down Layer 1 patch debt *before* Minecraft `26.4` (`goldleaf-ADR-047`, `goldleaf-ADR-048`) so Mojang rebases (`goldleaf-ADR-025`) touch coarse SPI boundaries instead of dozens of scattered internal classes, while steadily upstreaming Wave 1–2 pure-Java fixes and wins ([`UPSTREAM_CANDIDATES.md`](UPSTREAM_CANDIDATES.md)) to `Paper`, `Moonrise`, and `Folia`.
5. **Production Readiness & Real-World Hardware Breadth (`alpha -> beta -> GA`):** Expand validation from single-host dev/benchmark boxes (`Ryzen 9 3900X` / `Threadripper 7970X` + `RTX 3090`) and emulators (`Intel SDE`, `QEMU aarch64`) to physical 4–8 core low-IPC workstations, physical ARM64 Linux servers/SBCs, physical APU/iGPU and NPU vendor runtimes, physical multi-host LAN clusters, real Fabric technical client mods, and Windows/macOS packaging.

---

## 2. Verified Performance Envelope (`2026-12-11` .. `2026-12-14`)

Measurements below consolidate the latest timestamped artifacts across `bamboo` (`AMD Ryzen Threadripper 7970X` 64t, `125 GiB` RAM, `RTX 3090`), the local dev host (`AMD Ryzen 9 3900X` 24t, `62.7 GiB` RAM, `RTX 3090`), and [`SCORECARD.md`](SCORECARD.md).

### 2.1 Multi-Engine Capacity, Worldgen & Flight (`bamboo`, `2026-12-12` .. `2026-12-14`)

| Workload / Envelope | GoldLeaf Measured | Reference Baselines (Same Host & Harness) | Source Artifact & Notes |
| :--- | :--- | :--- | :--- |
| **Single-Region Capacity (`4c/8t` CCD0, `bounds_v6`)** | **`800` players @ `20.00 TPS`** (`39.51 ms`, `2.78c`, `2,200 MiB` PSS); survive bound **`2,400`** | Stock Paper `26.3`: **`200`** @ `20 TPS` (`250` survive); Stock Folia `26.3`: **`250`** @ `20 TPS` (`450` survive); Pumpkin `0.3.0`: **`400`** @ `20 TPS` (`1,550` survive) | `logs/bench-4way-bamboo/bounds_v6_bamboo.json` (`4.0x` Paper, `3.2x` Folia, `2.0x` Pumpkin) |
| **Single-Region `400p` Efficiency (`4c/8t`, `verify_v6`)** | **`20.00 TPS`, `14.71–16.94 ms` MSPT, `0.76–0.78c`, `1,585–1,606 MiB` PSS** (`465.4 MiB` live heap) | Pre-`ADR-051` GoldLeaf `v2`: `60.94 ms / 4.42c / 5.59 GiB/s` allocs (**`4.1x` lower MSPT, `5.8x` lower CPU**); Stock Folia `26.3`: `17.96 TPS / 54.1 ms / 5.09c / 4,699 MiB` PSS; Pumpkin `0.3.0`: `29.29 ms / 4.76c / 1,141 MiB` PSS | `logs/bench-4way-bamboo/verify_v6_bamboo.json`; *open `v7` regression below* |
| **8-Region Multi-Core Scaling (`8c/16t`, `verify_v6` + tail)** | **`1,200/1,200` @ `20.00 TPS`, `8.07 ms` max MSPT, `1.79c` (`11.2%` of 16t), `2,812 MiB` PSS** (`944 MiB` live heap); **`2,800`** @ `20.00 TPS` bound (`2,850` drops to `19.05 TPS`) | Stock Folia `26.3` @ `1,200p`: `14.02 ms / 6.84c / 5,773 MiB` PSS (**`3.8x` lower CPU, `-51.3%` PSS**); Stock Paper `26.3`: `100` @ `20 TPS`; Pumpkin `0.3.0`: `600` @ `20 TPS` (`1,200` survive) | `verify_v6_bamboo.json`, `bounds_v6_gl_s3_tail.json`, `results_4way.json` |
| **Chunky 10k Worldgen (`bamboo`, `strict .lca`, seed `42424242`)** | `v7` `cpu-avx2`: **`2,660.6 cps`** (`9m 48s`, `5,141 MiB` HWM; up to `2,739.3 cps` 60s); `v7` `gpu`: **`2,183.5 cps`** (`11m 57s`, `12.27c`, **`6,457 MiB` HWM**); `v7` `optin`: **`2,708.0 cps`** (`9m 38s`, **`11.04c`**, `6,184 MiB` HWM; up to `2,968.0` / `3,213.2` peak 60s) | Stock Folia `26.3`: **`1,253.7 cps`** (`20m 48s`, `16.69c`, `4,929 MiB` HWM). **`0` errors** across all `v7` arms; `ADR-045` bounded off-tick QSBR drain cut `gpu` `VmHWM` from `16,864 -> 6,457 MiB` | `chunky10k_v7_bamboo.json`, `logs/bench-head-bamboo/chunky10k.json` *(Ryzen 3900X: `1,043.5` CPU, `1,257.3` GPU, `504.9` Vulkan, `1,765.1` opt-in)* |
| **High-VD `vd=16` Flight (`4` bots @ `48 b/s`, `verify_v6`)** | CPU AVX2: **`391.2 ch/s` fresh** (`15.99/16` lookahead, `16.16 ms`, `66.9 MiB` disk) / **`431.8 ch/s` cold `.lca` reload** (`16.00/16`, `10.60 ms`, `1.34c`, `1,970 MiB` RSS, `15.94 KiB/ch`); GPU: **`440.0 ch/s` fresh** (`4.17c`, `9.47 CPU-ms/ch`) / **`412.6 ch/s` cold** (`9.55 ms`, `1.33c`) | Stock Paper / Folia `26.3`: `299.7–300.0 ch/s` (`10.57–10.86/16` lookahead, `34.1–35.0 ms` fresh / `21.2–21.9 ms` reload, `2,917–3,031 MiB` RSS, `150 MiB` disk); **`0.0%` walls/void** on GoldLeaf | `verify_v6_bamboo.json`, `results_4way.json` |

### 2.2 Adversarial Hotspot, Dupe-Storm & Proxy Entity Fan-Out Suite (`ryzen-3900x-24t`, `2026-12-13` .. `2026-12-14`)

Built in `scripts/bench_goldleaf_6b6t_stress.py` + `scripts/mc_bot_swarm.c` to test real failure modes (moving/churning spawn crowds, `10k–225k` dupe-event entity storms, and single-hotspot multi-shard scaling):

| Scenario | Pre-Optimization Baseline | Post-Optimization Result | Artifact & Honest Status |
| :--- | :--- | :--- | :--- |
| **S1 — Moving + Churning Spawn (`400p`)** | `15.58 TPS` (`63.95 ms`, `35.6 MiB/s`) | **`200p`: `20.00 TPS` (`20.41 ms`, `P99 28.0 ms`, `RTT P99 4.5 ms`)**; **`400p`: `19.63 TPS` (`46.01 ms`, `P99 67.6 ms`, `RTT P99 17.5 ms`)** *(single-region moving ceiling sits near `400p`; `600p` = `87.71 ms / 11.38 TPS`)* | `bench_6b6t_v10_release` (`m6-scorecard-v2`) |
| **S2a/b/c/d — Entity & Dupe Storms (`5` bots)** | `S2a 100k`: `2.92 TPS`; `S2b 50k`: `5.38 TPS`; `S2c 10k`: `6.34 TPS` (`157.1 ms`) | **`S2a 100k` / `225k` shulkers: `20.00 TPS` (`5.94 / 10.16 ms`)**; **`S2b 50k`: `20.00 TPS` (`27.32 ms`, `50k` dormant)**; **`S2c 10k` boats/carts/orbs: `16.43–16.84 TPS` (`59.1–60.4 ms`, `2.65x` speedup)**; **`S2d 1,500` mobs: `20.00 TPS` (`10.22 ms`)** | `bench_6b6t_v10_release` (`OrbMergeSpatialHash`, flat `int[256]` `EntityCollisionGrid`, equilibrium vehicle dormancy) |
| **S4 — Concurrent Spawn (`400p`) + Uncached Worldgen Flyers (`200p`)** | `2.71–3.28 TPS` (`303–369 ms`) | **`19.51 TPS` (`47.02 ms`, `P50 47.0 / P95 61.1 / P99 68.7 ms`, `RTT P99 18.0 ms`, `598/600` alive)** | `bench_6b6t_v10_release` (`AdaptiveChunkGenBackpressure` global heap/queue + `RegionChunkPacer` per-region MSPT gating) |
| **S6 — Real Gameplay Hotspot (`250p` PvP + Bow + TNT + Redstone + Hoppers)** | Not previously instrumented (`P95`/`P99` = `0.0`) | **`20.00 TPS` (`29.88 ms`, `P50 28.0 / P95 45.6 / P99 54.0 ms`, wire `RTT P99 50.0 ms`, `250/250` alive, `10` TNT blasts, `16` piston clocks, `16` hopper chains)** | `bench_6b6t_v10_release` (`TickRegionScheduler` `rawData()` + `0x26/0x3F` wire RTT) |
| **S5b — Single-Hotspot Multi-Shard Split (`Quicksilver` + `4` Shards)** | **S5a (`2` shards, no fan-out):** `16.37 TPS` (`58.5 ms`), `Quicksilver 8.39c` | **`400p`: `20.00 TPS` (`21.6 ms`, `RTT P99 8.5 ms`)**; **`800p`: `20.00 TPS` (`25.8 ms`, `RTT P99 42.0 ms`, `800/800`)**; **`1,132p`: `19.62–20.00 TPS` (`37.8 ms` primary / `21.2–27.0 ms` offloads, balanced `283/283/283/283`, `77.59x` proxy entity fan-out, `0` malformed, `startConfigCount=0`)** | `bench_6b6t_v10_release` (note: single proxy saturates near `~1,100p`; multi-proxy needed above `1,200p`) |
| **8-Plugin Paper Stack + `GrimAC` & Real-SSD 10-Min `WAF`** | `PENDING` in `m6-scorecard-v1` | **`9/9` plugins (`0` `GrimAC` false flags, `0` fatal errors, `150p @ 20.00 TPS`, standalone `P99 28.4 ms` / `Quicksilver P99 18.8 ms` & `RTT P99 6.0 ms`)**; **`1->16c` peak `223.9 players/used_core`**; **`vd=10/16/24` PSS `23.81–26.53 MiB/player`**; **10-min NVMe `WAF = 0.734x` (`fdatasync=0`, `fsync=1`, `ftruncate=3`)** | `bench_plugin_stack_v10_release`, `bench_efficiency_waf_v10_release_final` (`SCORECARD.md` **`8/8 PASS`**) |

### 2.3 Storage, Tight-Heap Floor, Boot, Native/GPU `Gate 10` & Cluster Foundations

- **`.lca` v3 Zero-LZ Storage ([`SCORECARD.md`](SCORECARD.md) Metric 5 & 7):** **`6,144.6 B/ch`** (`-53.5%` vs. `.mca` on 4,096 real Overworld chunks, up to `-60.9%` on Chunky 10k), **`83.6–84.9 us/ch`** warm full read (`0` heap copies), **`13.19 us/ch`** 1-section probe, **`7,449 ch/s`** median (`8,192` peak) NVMe reload, and **`100%` 1-bit flip self-healing** via Hamming `(72,64)` `SEC-DED`.
- **Tight-Heap Floor & Warm Boot (`ADR-016`, `037`, `038`, `040`):** `-Xmx1G` `vd=16` steady RSS **`1,554 MiB`** (`-47.6%` vs. Stock Folia `2,964 MiB`, post-DC `RSS-NMT = 28.4 MiB` / `-95.0%`, max GC `7.48 ms` vs. `473 ms`); Leyden `-XX:AOTCache` warm restart **`2.27–2.36 s`** (`2.88–2.97x` faster); CRIU hibernation prototype **`0.0 MiB` JVM + `15.0 MiB` PSS** wake proxy (`2.72 ms` cached SLP, `398.6 ms` compressed wake).
- **Native SIMD & GPU `Gate 10` Speedups (`ADR-027..031`):** **`2.39x`** native `libdeflate` FFM (default-on), **`24.40x`** OpenCL GPU tracker broad-phase on RTX 3090 (default-on), **`8.62x–11.40x`** opt-in fused `GpuChunkWirePipeline` vs. C11 AVX2+wire (**`25.59x–26.68x`** vs. Java), and **100% bit-exact cross-arch SIMD parity** across `x86_64` `AVX2`, Intel SDE `AVX-512`+`VNNI`/`VPOPCNTDQ`/`VBMI2`, and QEMU `linux-aarch64` `NEON`/`SDOT` (`0` `SIGILL`).
- **Barbell Release CI Gate (`SCORECARD.md`):** **`PASS (failures=0)`** across `floor`, `ceiling` (`256/256` live bots across `3` shards + `2` `Quicksilver` proxies, `0` drops, `startConfigCount=0`, `60` seamless handoffs, `93.4–97.1%` chunk fan-out dedup), `fuzz` (`720`-frame LSHD wire-fuzz + live `SIGKILL` failover + `0x22` disk-wipe survival), and `parity` (`ASan`/`UBSan`/`LSan`, `3/3` movement exploits blocked, `6/6` 3-dim technical farms `100%` A/B parity).

---

## 3. Completed Foundations (Compact Archive)

Full per-subsystem specifications and invariant contracts live in [`docs/adr/README.md`](adr/README.md) and [`SCORECARD.md`](SCORECARD.md).

| Release / Wave | Scope Delivered | Governing ADRs | Status |
| :--- | :--- | :--- | :--- |
| **`v26.3-alpha.1` — Core Engine & Barbell Foundations** | Workstation auto-tuner, `.lca` v3 storage + MIT `.mca` CLI, Leyden AOT boot, tight-heap NMT/allocator envelope, Ghost View-Ring + zero-hydration `.lca` streaming, direct C11 `DELTA_ROARING` readers, contextual empty-halo splitting, read-only fan-out, `AVX2` / `AVX-512` / `linux-aarch64` `NEON`+`SDOT` SIMD, native C11 `Beardifier`/carvers, OpenCL/Vulkan SPIR-V worldgen, unified-iGPU zero-copy, `K4` `INT8` dispatch, `libdeflate`, GPU tracker (`24.40x`) + fused `GpuChunkWirePipeline`, `LSHD` v1 + `Quicksilver` `256`-bot Barbell Scorecard | `goldleaf-ADR-001` .. `041`, `quicksilver-ADR-001` | **Verified & Tagged (`v26.3-alpha.1`)** |
| **`v26.3-alpha.2` — Zero-Config Paper Compatibility & Curated Config** | Always-on Engine-Managed Locality (4 dispatch classes), `GlobalStatusPlane`, region-safe `CraftScoreboard`/`createWorld`/`unloadWorld`/`getTPS`/`CraftScheduler`/`ChatProcessor`/intra-region `teleport0`, cached JDK 25 `java.lang.classfile` + ASM intake rewriter & `GoldLeafReflectionIntake`, crash-safe `CompatEscrowSpi` + `CompatWaitForGraph` wound-wait, `PaperBulkBlockEditSpi`, deterministic `DEVIATION_*` preflight (`FAWE`/`ProtocolLib`/`Iris`), curated `config/goldleaf.yml` | `goldleaf-ADR-044` | **Implemented & Tagged (`v26.3-alpha.2`)** *(8-plugin live stack gate in `v26.3-beta.1`)* |
| **OS-Grade Engine Wave (Working Tree)** | Unified `ActiveSlab` + 8 B `OffHeapDirtyOverlay` + `QsbrReclaimer` + single-pass C11 wire encoder + direct `ByteBuf` chunk packets (`ADR-045`); `RegionLocal<T>` `percpu` slots + 6-phase `RegionTickPhaseSpi` bus + simulation-only `ThreadedRegionizer` (`ADR-046`); tickless `NO_HZ` `TicklessEntityScheduler` + `NativeComputeRing` ABI `3u` (`ADR-049`); zero-alloc `ConnectionPacketRing` + `StampedLock` extent-latched `.lca` I/O (`ADR-050`); Linux `epoll` default + tuned opt-in `io_uring` + `EventLoopBroadcastWave` + `TrackerChunkViewerCache` (`ADR-051`) | `goldleaf-ADR-045`, `046`, `049`, `050`, `051` | **Code Complete** *(`ADR-045` Gate 4A PSS slope, `ADR-046` Gate 3B soak & `v7` regression closure in `v26.3-beta.1`)* |
| **Hotspot, Dupe-Storm & Proxy Entity Fan-Out Wave (Working Tree)** | `scripts/bench_goldleaf_6b6t_stress.py` S1–S5 harness + `HotspotStimulusPlugin`; `ItemMergeSpatialHash` + non-`Mob` `TicklessEntityScheduler` (`225k` shulkers @ `20.00 TPS / 10.16 ms`); `TrackerEntityStormGovernor`; `TrackedChunk` `O(delta_P)` viewer delta log + `EntityCollisionGrid`; pressure-gated `BroadcastLodController`; `quicksilver:entity_fanout` (`73.68x` fan-out ratio, `-75.3%` proxy CPU) | Extends `goldleaf-ADR-036`, `049`, `051`, `quicksilver-ADR-001` | **Implemented** *(Tier-A `O(1)` fast-path restoration & S1/S2c/S3/S4 qualification in `v26.3-beta.1`)* |

---

## 4. Forward Release Roadmap

### `v26.3-beta.1` — Qualification, Regression Closure & Real-World Plugin Proof
**Objective:** Close every open regression and pending live qualification gate on the already-built `ADR-044..051` + hotspot engine wave, and turn all `PARTIAL`/`PENDING` metrics in [`SCORECARD.md`](SCORECARD.md) to `PASS`.

- [ ] **P0 — Restore `v6` Single-/Multi-Region Crowd Envelope & Eliminate Disconnect Stall (`docs/dev/POTENTIAL_BUGS.md` `2026-12-13`):**
  - Profile `goldleaf-fixed-v7.jar` at `400p` (and A/B `broadcast-lod-enabled` / `quicksilver-entity-fanout-enabled` / `ConnectionPacketRing`) to restore `SharedBroadcastPacketEncoder`'s Tier-A `O(1)` `WaveViewerGroup` fast path (`<= 15 ms / 0.76c` @ `400p`, `800p` 1-region and `2,800p` 8-region `20 TPS` ceilings) and eliminate the `5.1 s` disconnect watchdog stall in `NearbyPlayers$TrackedChunk.removePlayer`.
- [ ] **P1/P2 — Close Open Correctness & Suite Flakes (`docs/dev/POTENTIAL_BUGS.md`):**
  - Fix `ThreadingBootstrapRegistrar` so `ConfinedMobEpochFolder` fallback remains active when `ticklessEntityScheduling=false` (`TicklessEntitySchedulerParityTest#consolidatedEntitySleepSpiFallbackConfinedMobFoldingAndWakeParity`).
  - Make `Wave2AdrCompletionTest#backpressurePacesGenerationRateWithoutShrinkingSendDistance` heap-occupancy sampling deterministic.
- [ ] **Close Pending Live Gates for `ADR-045` & `ADR-046`:**
  - **`goldleaf-ADR-045` Gate 4A (`scripts/bench_adr045_pss_slope.py`):** Capture automated `vd=10/16/24` `/proc/<pid>/smaps_rollup` marginal `MiB / player` `PSS` slope (`0 -> N` spread players), wire it into `m6-scorecard-v1`, and qualify `network.direct-chunk-wire-buffers` default posture.
  - **`goldleaf-ADR-046` Gate 3B (`scripts/soak_adr046_gate3b.py`):** Complete live multi-player simulation-only `ThreadedRegionizer` soak (`33 <-> 32` transitions, `FULL_COLD` unload hygiene, `0` false merges at `vd=16..24`).
- [ ] **Complete 6b6t Stress Qualification (S1–S5):**
  - Re-verify S1 (`400p+` moving/churning spawn) and S4 (hotspot + cross-border highway streaming) post-`v7` fix; extend non-`Mob` dormancy/spatial-lookup coverage for S2c (`Boat`/`Minecart`/`ExperienceOrb`) and S3 (`ChunkEntitySlices.getEntities` contention under composite `400p + 50k` load).
- [x] **Turn Every Open [`SCORECARD.md`](SCORECARD.md) Minimum Viable Dashboard Metric to `PASS` (`m6-scorecard-v2` — `8/8 PASS`):**
  - **Metric 1 (`PASS`):** Automated `+25`-bot saturation ceiling ramp across 8 live survival regions (`425p @ 20.00 TPS`, `P95=21.7 ms`, `P99=30.6 ms`) + 4-shard `S5b` (`1,132p @ 19.62–20.00 TPS`, `77.6x` fan-out).
  - **Metric 2 (`PASS`):** External client wire `P99` RTT + worst-region `TickRegionScheduler` `P50`/`P95`/`P99` MSPT across `S1` (`400p`) and `S6` (`250p` live PvP+TNT+redstone).
  - **Metric 3 (`PASS`):** Multi-region `players / core` scaling curve across `1 -> 2 -> 4 -> 8 -> 16` cores (peak `223.9 players/used_core`, `0.2233 CPU-ms/(player*tick)`).
  - **Metric 4 (`PASS`):** Linear marginal `MiB / player` `PSS` slope across `vd=10/16/24` (`26.53 / 25.35 / 23.81 MiB/player`, R² `>= 0.926`).
  - **Metric 6 (`PASS`):** Live 10-minute real-NVMe `/proc/<pid>/io` SSD `WAF = 0.734x` (`3.67 MiB` vs `5.00 MiB` logical, `fdatasync=0`, `fsync=1`, `ftruncate=3`).
  - **Metric 8 (`PASS`):** Live 8-plugin production stack + `GrimAC` (`9/9` plugins enabled, `0` `GrimAC` false flags, `0` fatal errors, `150p @ 20.00 TPS` standalone & behind `Quicksilver`).

**Exit Criteria:** Single unified `v26.3-beta.1` JAR passing `GoldLeafTestSuite`, native `ASan`/`UBSan`/`LSan`, `6/6` 3-dim technical farms, `v6`-or-better `bamboo` capacity bounds, and **`8/8` `PASS`** on `SCORECARD.md`.

---

### `v26.3-beta.2` — Layer 1 Patch Consolidation & `MC 26.4` Readiness
**Objective:** Collapse stacked Layer 1 patches into coarse, OS-clean SPI boundaries *before* upstream `MC 26.4` lands so future Mojang rebases stay fast and low-risk.

- [ ] **Two-Axis Working-Set Pager (`goldleaf-ADR-047`):**
  - Implement [`goldleaf-ADR-047`](adr/goldleaf-ADR-047-two-axis-player-working-set-pager-and-refault-distance-ghost-policy.md) (`PlayerWorkingSetPagerSpi`, orthogonal `(simDistance, visualDistance)` rings, refault-distance ghost eviction), collapsing `13` stacked patches on `RegionizedPlayerChunkLoader.java` into `1–2` clean mechanism patches while preserving `vd=16` flight (`>= 430 ch/s` reload, `0.0%` walls) and tight-heap RSS wins.
- [ ] **`SectionFolio` & Coarse Spawner/Worldgen Driver Boundaries (`goldleaf-ADR-048`):**
  - Implement [`goldleaf-ADR-048`](adr/goldleaf-ADR-048-section-folio-unification-and-coarse-spawner-worldgen-driver-boundaries.md) in three staged gates: (1) `NaturalSpawnerSpi` extraction, (2) `SectionFolio` + `ChunkSidecarTable` representation unification, and (3) 6-entrypoint `ChunkStatusTasks` / `StarLightInterface` driver boundary—retiring `~3,800+` lines of fine-grained patches across `NaturalSpawner` and `~35+` internal Mojang worldgen classes.

**Exit Criteria:** Zero throughput, memory, or vanilla-parity regression against `v26.3-beta.1` with dramatically reduced Layer 1 patch count and clean `applyAllPatches` rebuilds.

---

### `v26.3.0` (`GA`) — Production Release & Paced Upstream Stewardship
**Objective:** Ship a boringly reliable, operator-ready `v26.3.0` GA release while contributing proven pure-Java fixes and wins back upstream.

- [ ] **Operator & Production Release Hygiene:**
  - Finalize curated `config/goldleaf.yml`, `--audit-plugins` / `--goldleaf-migrate` operator runbooks, multi-hour soak + `SIGKILL` crash-recovery proof, and reproducible release bundles (`linux-x86_64`, `linux-aarch64`, `windows-x86_64` natives).
  - Run a real Fabric technical client mod soak (`Servux`, `Syncmatica`, `Jade`, `AppleSkin`, `XaeroMap`) against live multi-region worlds.
- [ ] **Upstream PR Stewardship ([`UPSTREAM_CANDIDATES.md`](UPSTREAM_CANDIDATES.md)):**
  - Submit paced, human-owned, cleanly scoped PRs to `PaperMC/Paper`, `Moonrise`, and `PaperMC/Folia` (max `1–2` open PRs per repo at a time):
    - **Wave 1 (low-risk bugfixes):** `P-01..P-06` and `F-01` (closed-channel fallback guard, `io_uring` close guard, `PacketTooLarge` fallbacks, FD cache cap, Folia cross-seam `F-001` guards).
    - **Wave 2 (measured pure-Java wins):** `P-07..P-12` and `F-02..F-07` (`RegionPoiSpatialIndex`, `TrackerChunkViewerCache`, `VersionedSeenBySet`, workstation tick-thread auto-tuner, Level `34–44` stub deferral, `RegionLocal<T>` / `RegionTickPhaseSpi`).

**Exit Criteria:** Tagged `v26.3.0` GA release with full provenance scorecard, zero open High/Medium bugs in `POTENTIAL_BUGS.md`, and Wave 1 upstream PRs submitted.

---

### Post-GA Track A — Elastic Multi-Node Plane (`goldleaf-ADR-043` + `goldleaf-ADR-042`)
**Objective:** Deliver a zero-idle, NAS-less elastic cluster (`0 <-> 1 <-> N` shards) that eliminates always-on compute RAM waste and SSD wear cliffs.

- [ ] **Always-On Host Storage Daemon (`goldleaf-ADR-043` — Ship First):**
  - Implement [`goldleaf-ADR-043`](adr/goldleaf-ADR-043-always-on-host-storage-daemon-and-wal-raid-plane.md) (`:GoldLeaf:storage-daemon`, `~34–48 MiB` PSS `JDK25-Serial-32m`, single-segment sequential chunk-delta WAL at `1.07x` WAF, decoupled `S_storage` LAN RAID/EC plane, `0x26` storage heartbeats) so compute shards can sleep without triggering RAID rebuild storms.
- [ ] **Elastic `0 <-> 1 <-> N` Sharding & Hibernation (`goldleaf-ADR-042`):**
  - Implement [`goldleaf-ADR-042`](adr/goldleaf-ADR-042-elastic-sharding-hibernation-and-demand-redistribution.md): `MEMBER_STATE_HIBERNATED` (`0.0 MiB` idle compute), compressed CRIU (`~398.6 ms` wake) with automatic Leyden AOT fallback, `Quicksilver` single-writer autoscaler (`0x25` directives, `0x1D` TLV), and 3-axis demand redistribution.

**Exit Criteria:** Verified `0 -> 1 -> 3 -> 1 -> 0` automated lifecycle on `Quicksilver` + `GoldLeaf` + `:GoldLeaf:storage-daemon` with zero player loading screens (`startConfigCount=0`), zero data loss across `SIGKILL` + hibernate/wake, and measured `<= 1.2x` WAL WAF.

---

### Post-GA Track B — Minecraft `26.4` Forward-Port (`goldleaf-ADR-025`)
**Objective:** Forward-port GoldLeaf cleanly once upstream Paper/Folia `26.4` branches land.

- [ ] **Server & Worldgen Rebase (`goldleaf-ADR-025`):**
  - Complete [`goldleaf-ADR-025`](adr/goldleaf-ADR-025-minecraft-26-4-forward-port-architecture.md) on top of the coarse `ADR-047`/`ADR-048` SPI seams (`16x16x16` per-block biomes, `UpscaleFunction`/`DomainWarpFunction` AST/SIMD/GPU emitters, Protocol `778`, updated `.goldleaf/compat-cache/` schema key; `:anvil-api` storage SDK support is already implemented).

**Exit Criteria:** Full `GoldLeafTestSuite`, native sanitizers, cross-arch SIMD parity, `6/6` 3-dim technical farm parity, and `SCORECARD.md` CI gate green on `MC 26.4`.

---

### Ongoing / Community-Assisted — Physical Hardware & Platform Validation Matrix
**Objective:** Replace emulated/single-host coverage with real silicon telemetry across every supported deployment tier.

| Target Tier | Concrete Validation Target | Current State |
| :--- | :--- | :--- |
| **Low-IPC Workstations & Mini-PCs** | Physical `4–8` core `i5-8500T` / `i7-9700` / ex-office Xeon with NVMe & spinning HDD | Pinned `0-7` cores verified on `Ryzen 9 3900X` / `Threadripper 7970X`; physical low-IPC silicon pending |
| **Physical ARM64 Linux (`aarch64`)** | Physical `Ampere` / `Graviton` server & `Raspberry Pi 4/5` SBC (`NEON` + `SDOT`) | Prebuilt `.so` bundled & bit-exact under QEMU `cortex-a53`/`max`; physical silicon pending |
| **Unified-Memory APU / iGPU & NPU** | Physical `Ryzen 780M/890M`, `Intel Arc/Iris Xe`, and vendor NPU runtimes (`AMD XDNA`, `Intel NPU`, `Apple ANE` via `NpuInt8Executor` SPI) | OpenCL unified-memory override & loopback `NpuInt8Executor` verified bit-exact; physical silicon pending |
| **Physical Multi-Host LAN Cluster** | `2–4` separate physical nodes running `Quicksilver` + `GoldLeaf` + `:GoldLeaf:storage-daemon` | Local multi-JVM 3-shard + 2-proxy cluster verified (`256/256` + `400/400` S5b); multi-host LAN pending |
| **Windows & macOS Native / GPU Packaging** | Native Windows `x86_64` / macOS `arm64` GPU (OpenCL/Vulkan/MoltenVK) prebuilts & CI smoke | Linux `x86_64` + `aarch64` + Windows `x86_64` CPU natives bundled; Windows/macOS GPU prebuilts pending |

---

## 5. Hard Guardrails (Non-Negotiable Across All Releases)

1. **Vanilla & Technical Farm Parity (`goldleaf-ADR-008`, `goldleaf-ADR-014`):** Zero gameplay-breaking defaults added on top of Paper/Folia. Any lossy crowd/entity-storm safeguard must remain auto pressure-gated with hysteresis and preserve `100%` vanilla behavior under normal load; every entity/region/chunk optimization must pass the 3-dimension 6-farm A/B suite before default promotion.
2. **Thread & Resource Safety (`S-001`..`S-007`, `F-001`..`F-003`):** Zero synchronous chunk, disk, or DB/network I/O on tick/region threads; zero leaked off-heap arenas, chunk tickets, `ByteBuf`s, or file descriptors on error paths; zero silent exception swallowing.
3. **Architecture Proposal Gate (`Rule D-005`):** Before touching `> 1` production class, crossing a module boundary, or changing a signature/bound, run design critique and obtain explicit approval on a 4-part proposal before editing production code.
4. **Honest, Timestamp-Verified Telemetry:** Always verify JAR and native `.so` timestamps are newer than source edits before benchmarking, and publish wins, regressions, and unmeasured hardware gaps with equal candor.
