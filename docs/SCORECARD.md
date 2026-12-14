# GoldLeaf + Quicksilver Milestone 6 Barbell Scorecard

> **Release CI Gate:** `PASS` | **Schema:** `m6-scorecard-v2` | **Generated (UTC):** `2026-12-14T10:07:27.632918+00:00`

## Provenance (`goldleaf-ADR-019`)

| Field | Value |
|---|---|
| Monorepo / GoldLeaf / Quicksilver Git SHA | `f21a1f6cd159` / `60a7c4b0c5fb` / `70965642214a` |
| Runtime | `openjdk version "25.0.5.1" 2026-11-17` |
| Hardware Envelope | `AMD Ryzen 9 3900X 12-Core Processor` (`24` cores, `62.7` GiB RAM, GPU: `NVIDIA GeForce RTX 3090, 24576 MiB`) |
| World Seed / Topology Digest | `20260601` / `a2b9bfbfb987c283` |
| `GoldLeaf` JAR SHA-256 | `ce8047417cf791ab42e609cd...` |
| `Quicksilver` JAR SHA-256 | `51c4e8b7c382d1f5abdb278a...` |
| `LeafFuzz` JAR SHA-256 | `a8e174f8b423b97b51f55f2c...` |
| `libgoldleaf_native.so` SHA-256 | `8bf3352d7a5b8313fe841a97...` |
| Artifact Freshness Verified (`S-004`) | `True` |

## Minimum Viable Dashboard (Cross-Runtime Scaling & Parity Gates)

> Language-agnostic outcome metrics measured at the OS, storage-device, and external client-wire boundary (`PASS` = automated & verified; `PARTIAL` = baseline measured, full curve pending CI wiring; `PENDING` = protocol defined, awaiting harness or `goldleaf-ADR-044`).

| Metric | Measurement Protocol | GoldLeaf + Quicksilver (Measured / Current) | Reference / Next Gate | Status |
|---|---|---|---|---|
| **1. Sustainable Population at `20.0 TPS`** | `+25`-bot ramp (`>= 60 s` steady windows), `8` regions, real movement + survival mobs + `1` minecart/boat (`P95 <= 45 ms`, `P99 <= 50 ms`) | Automated `+25`-bot 8-region ramp (`60s` windows): **`425` sustainable players @ `20.00 TPS`** (P95 **`21.7 ms`**, P99 **`30.6 ms`**, `0` drops); 4-shard single-spawn `S5b`: **`1138` bots @ `19.93 TPS`** (`82.2x` fan-out, `startConfigCount=0`) | Pumpkin `0.3.0+26.4` on 8-region + 1-minecart test: `25.95-33.56 ms` (`P99: 38.97-78.86 ms`) | `PASS` |
| **2. Hotspot Worst-Region `P99` MSPT & Client Wire `P99` RTT** | External headless client wire RTT (`P50 / P95 / P99`) + worst-region `P99` MSPT under hotspot and border-crossing load | `S1` moving spawn (`400p`): **`19.52 TPS`**, MSPT P50/P95/P99 **`41.7 / 69.0 / 94.8 ms`**, wire RTT P99 **`13.0 ms`**; `S6` live PvP+TNT+redstone (`250p`): **`20.00 TPS`**, MSPT P50/P95/P99 **`26.1 / 49.2 / 58.4 ms`**, wire RTT P99 **`38.5 ms`** | Direct `TickRegionScheduler` `rawData()` P50/P95/P99 MSPT + external `0x26/0x3F` client wire RTT histogram | `PASS` |
| **3. CPU Efficiency (`players / core` at `20.0 TPS`)** | Process-tree `/proc/<pid>/stat` `CPU-ms / (player * tick)` and `players / core` (server + proxy + any bridged JVM) | Peak **`223.9 players / used core`** (best **`0.2233 CPU-ms / (player*tick)`**) across `1->16c`: `1c`: `24p` (`63 p/used_c`, `0.790 ms/p*t`), `2c`: `80p` (`67 p/used_c`, `0.752 ms/p*t`), `4c`: `192p` (`179 p/used_c`, `0.280 ms/p*t`), `8c`: `384p` (`224 p/used_c`, `0.223 ms/p*t`), `16c`: `474p` (`206 p/used_c`, `0.243 ms/p*t`) | Measured via `taskset`-pinned `/proc/<pid>/stat` process-tree CPU across `1, 2, 4, 8, 16` cores at `20.0 TPS` | `PASS` |
| **4. Resting `PSS` (Post-Leave) & Marginal `MiB / player`** | `/proc/<pid>/smaps_rollup` process-tree `PSS` 10 s & 5 min post-leave + linear `MiB / player` slope (`vd=10/16/24`) | CRIU hibernate (`goldleaf-ADR-042`): **`0.0 MiB` JVM + `15.0 MiB` PSS** wake proxy; live `/proc/<pid>/smaps_rollup` marginal `PSS` slope (`goldleaf-ADR-045`): `vd=10` **`26.53 MiB/pl`** (rest `1575.3 MiB`), `vd=16` **`25.35 MiB/pl`** (rest `1545.1 MiB`), `vd=24` **`23.81 MiB/pl`** (rest `1587.9 MiB`); flight direct-wire `102.9 ch/s`, GC alloc `190.9 MiB/s` | Pumpkin `0.3.0+26.4` resting PSS: `130.3 MiB` fresh / `352.0 MiB` post-leave (`8.7x-23.5x` higher); Stock Folia `vd=10/16/24` active floor `-47.6%` higher | `PASS` |
| **5. Storage Density & Multi-Thread Read / Live-Save Latency** | Identical `4,096` real Overworld chunks (`r.0.0..r.-1.-1`): disk `B/chunk`, warm full read, 1-section probe, and 1-dirty-section CoW gather-write | `.lca` v3 Mode A (`0-LZ`): **`6,144.6 B/ch`** (`25.17 MB`, `-7.0%` vs. `.pump` `zrip` L1); **`83.6-84.9 us/ch`** full read (`0` heap copies), **`13.19 us/ch`** 1-section read (`11.5x` vs. `.pump`); 1-dirty CoW gather **`109.9 us/ch` (1T) / `34.0 us/ch` (4T)**, all-clean **`77.9 us/ch` (1T) / `18.4 us/ch` (4T)** | `.pump` (`zrip` L1, Rust `--release`): `6,609.8 B/ch`, `151.9 us/ch` read/section, `147.7-177.2 us/ch` 1T save | `PASS` |
| **6. SSD Write Amplification (`WAF` & Host TBW)** | `/proc/<pid>/io` `write_bytes` / logical dirty bytes + `strace -c` `fdatasync`/`ftruncate` rate over 10 min of hot-chunk saves | Live `604s` hot-chunk autosave (`20` flushes, `192192` edits): **WAF `0.734x`** (`3.67 MiB` `/proc/<pid>/io` `write_bytes`), disk growth `381952 B`, syscalls (`LD_PRELOAD-shim`): `fdatasync=0`, `fsync=1`, `ftruncate=3` | vs. `.pump` (`FLUSH_DELAY=0`, `8,448 B` full header rewrite + `ftruncate` per flush) | `PASS` |
| **7. Security, Vanilla Parity & Fault-Injection Gate** | `3` movement exploits (`+10k` TP, obsidian `Phase`, `100`-block `NoFall`) + `6/6` 3-dim farms + `1-bit` pointer flip + `Pillar 3` chaos/fuzz | **`3/3`** exploits blocked; **`6/6`** 3-dim farms `PASS`; **`.lca` 1-bit flip `100%` self-healed** (Hamming `(72,64)` `SEC-DED`); `Pillar 3` chaos/fuzz `PASS` | Stock Pumpkin `0.3.0+26.4`: `0/3` exploits blocked (client-authoritative `client_move.rs:280`), `.pump` 1-bit flip permanent `InvalidData` loss | `PASS` |
| **8. Production Plugin Stack + Anti-Cheat Total Cost** | Same 8 plugins (`LuckPerms`, `WorldGuard`, `WorldEdit`, `EssentialsX`, `CoreProtect`, `Vault`, `GrimAC`, `LeafRTP`): total process-tree `PSS`, `P99` MSPT, and `GrimAC` false-flag count | **`9/9`** plugins enabled (`150` live vanilla-physics bots), **`0` `GrimAC` false flags**, `0` fatal errors: standalone **`20.00 TPS`**, P99 **`30.8 ms`**, RTT P99 **`34.0 ms`**, PSS **`2868.9 MiB`**; behind `Quicksilver`: **`20.00 TPS`**, P99 **`22.2 ms`**, RTT P99 **`8.0 ms`**, PSS **`2763.9 MiB`**, **`0` `GrimAC` false flags** | Native in-process `GoldLeaf` (`goldleaf-ADR-044` causal intake + `goldleaf-ADR-009` interceptor-safe LOD) | `PASS` |

## Zero-Gap 1.0 Flagship Proof (`m6-scorecard-v2`)

> All numbers below are provenance-locked to the exact rebuilt `GoldLeaf` JAR, `Quicksilver` JAR, and `libgoldleaf_native.so` SHA-256 digests listed above (`S-004` freshness verified).

### Hotspot, Dupe-Storm, Streaming & Live Gameplay (`S1–S6`)

| Scenario | Workload | Alive | TPS | MSPT (avg) | P50 / P95 / P99 (ms) | Wire RTT P99 | Notes |
|---|---|---:|---:|---:|---|---:|---|
| **`S1`** | Moving + churning spawn (`200p`) | `199/200` | **`20.00`** | `21.14` | `19.8 / 32.9 / 39.1` | `3.5 ms` | `1.18c`, `10.7 MiB/s` |
| **`S1`** | Moving + churning spawn (`400p`) | `400/400` | **`19.52`** | `45.11` | `41.7 / 69.0 / 94.8` | `13.0 ms` | `2.69c`, `43.0 MiB/s` |
| **`S4`** | `0` spawn + `0` uncached flyers | `532/0` | **`19.78`** | `47.36` | `45.0 / 72.3 / 79.6` | `31.0 ms` | `3.10c`, live terrain gen |
| **`S6`** | Live PvP + bow + TNT + `16` piston clocks + `16` hopper chains | `250/250` | **`20.00`** | `28.15` | `26.1 / 49.2 / 58.4` | `38.5 ms` | `11` TNT blasts, `2.52c` |
| **`S5b` (`4` shards)** | Single-spawn split (`400p`) behind `Quicksilver` | `400/400` | **`19.96`** | `33.98` | `max P95 50.2 / P99 80.0` | `22.0 ms` | split `288 / 110 / 0 / 0`, fan-out **`82.2x`** |
| **`S5b` (`4` shards)** | Single-spawn split (`800p`) behind `Quicksilver` | `800/800` | **`19.73`** | `35.40` | `max P95 49.4 / P99 73.2` | `62.5 ms` | split `288 / 128 / 191 / 191`, fan-out **`82.2x`** |
| **`S5b` (`4` shards)** | Single-spawn split (`1200p`) behind `Quicksilver` | `1138/1200` | **`19.93`** | `39.59` | `max P95 58.2 / P99 90.5` | `1250.0 ms` | split `289 / 256 / 296 / 295`, fan-out **`82.2x`** |

### 8-Plugin Production Paper Stack + `GrimAC` (`0` False Flags)

| Mode | Plugins | `GrimAC` False Flags | Fatal Errs | Alive | TPS | MSPT | P50 / P95 / P99 | Wire RTT P99 | Total PSS | Verdict |
|---|---:|---:|---:|---:|---:|---:|---|---:|---:|---|
| `standalone` | `9/9` | **`0`** | `0` | `150/150` | **`20.00`** | `18.18` | `17.2 / 26.9 / 30.8` | `34.0 ms` | `2868.9 MiB` | **`PASS`** |
| `quicksilver` | `9/9` | **`0`** | `0` | `150/150` | **`20.00`** | `12.69` | `12.2 / 18.8 / 22.2` | `8.0 ms` | `2763.9 MiB` | **`PASS`** |

### Multi-Core `players / core` Efficiency Curve (`1 -> 16` Pinned Cores) & 10-Min Real-SSD `WAF`

| Pinned Cores | Alive Bots | TPS | MSPT | P99 | Wire RTT P99 | Used Cores | `CPU-ms / (player*tick)` | `players / used core` | PSS (MiB) |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `1` | `24` | **`20.00`** | `7.7` | `16.7` | `4.5 ms` | `0.38c` | `0.7899` | **`63.3`** | `1160` |
| `2` | `80` | **`19.81`** | `4.2` | `14.5` | `3.5 ms` | `1.19c` | `0.7523` | **`67.1`** | `2543` |
| `4` | `192` | **`20.00`** | `4.3` | `7.2` | `3.0 ms` | `1.07c` | `0.2795` | **`178.9`** | `2439` |
| `8` | `384` | **`20.00`** | `6.5` | `12.3` | `3.5 ms` | `1.72c` | `0.2233` | **`223.9`** | `2685` |
| `16` | `474` | **`20.00`** | `7.7` | `13.5` | `6.0 ms` | `2.31c` | `0.2432` | **`205.6`** | `2726` |

- **Real-SSD 10-Min Live Autosave `WAF` (`604s`, `20` flushes, `192,192` block edits):** **`WAF = 0.734x`** (`3.67 MiB` `/proc/<pid>/io` `write_bytes` vs. `5.00 MiB` logical dirty bytes; disk growth `381,952 B`; syscalls: `fdatasync=0`, `fsync=1`, `ftruncate=3`)

## Milestone 6.1 & 6.2 Mechanical `Gate 10` Results (`>= 1.15x` Promotion Discipline)

> Measured serially on RTX 3090 (`OpenJDK 25.0.5.1`) with JaCoCo disabled so CPU baselines reflect true uninstrumented throughput. The fused fire-and-forget CPU -> GPU -> Network pipeline (`GpuChunkWirePipeline`, `goldleaf:obfuscate_pack_wire_batch`) supersedes the older synchronous `int[4096]` round-trip `Anti-Xray` and `PathType` kernels.

| Kernel / Subsystem | CPU / Baseline | Native / GPU | Speedup | Default Status |
|---|---:|---:|---:|---|
| Milestone 6.1 — Native `libdeflate` FFM vs. JDK `Deflater` (32 KiB x 400, level 4) | `132.88 ms` | `55.64 ms` | **`2.39x`** | **PROMOTED (`true`)** |
| Milestone 6.2 — `goldleaf:tracker_broadphase_pairs` (2000x500 = 1M pairs x 30, RTX 3090) | `144.01 ms` | `5.90 ms` | **`24.40x`** | **PROMOTED (`true`)** |
| Milestone 6.2 — Fused fire-and-forget `goldleaf:obfuscate_pack_wire_batch` (`GpuChunkWirePipeline`, 256 sec x 120, AntiXrayM2 + Wire + PathType vs C11 AVX2+wire) | `419.19 ms` | `48.60 ms (0.405 ms/wave)` | **`8.62x`** | Opt-in (`false`, `>= 1.15x` PASS; `4.04x-7.23x` @ 64s, `8.62x-11.40x` @ 256s vs AVX2+wire, `25.59x-26.68x` vs Java, `75.6%-86.5%` stage CPU saved) |
| Milestone 6.2 (Superseded sync) — `goldleaf:bake_static_pathtype_batch` (64 sec x 40, RTX 3090) | `20.79 ms` | `19.20 ms` | **`1.08x`** | Superseded (`false`, legacy `int[4096]` sync round-trip; `1.08x-1.96x` pinned) |
| Milestone 6.2 (Superseded sync) — `goldleaf:obfuscate_sections_batch` (64 sec x 20, mode 2, RTX 3090 vs AVX2) | `13.61 ms` | `24.53 ms` | **`0.55x`** | Superseded (`false`, legacy `int[4096]` sync round-trip; `0.55x-0.79x` pinned) |

![Gate 10 Native & GPU Speedups](media/m6-border-handoff-latency.svg)

## Pillar 1 — Workstation Floor (`4-8` Cores & Tight Heap)

- **Stage Status:** `PASS` | **Pinned Cores:** `0-7` | **Heaps:** `['1G', '1536M', '2G']`
- **ARM64 (`linux-aarch64` NEON / `SDOT`) Slot:** `Bundled in JAR & QEMU-verified bit-exact (Milestone 5.1; optional physical SBC slot)`

![Floor Memory Efficiency](media/m6-floor-memory-mspt.svg)

## Pillar 2 — Multi-Node Mega-Server Ceiling (`GoldLeaf` + `Quicksilver` + Protocol-777 Persona Swarm)

- **Stage Status:** `PASS` | **Cluster:** `3` GoldLeaf shards + `2` Quicksilver proxies

| Arm / Scenario | Peak Connected | Dropped | `startConfigCount` | Handoffs | Chunks Recv | Play Pkts Sent | RTT p50 / p95 (ms) | Verdict |
|---|---:|---:|---:|---:|---:|---:|---:|---|
| Fan-Out Dedup OFF (`crowd_hotspot`) | `120/120` | `0` | `0` | `2` | `27,138` | `7,296` | `0.2 / 8.4` | `PASS` |
| Fan-Out Dedup ON (`crowd_hotspot`) | `120/120` | `0` | `0` | `0` | `27,019` | `6,223` | `3.3 / 65.5` | `PASS` |
| Ramp (`spread_survival`) | `256/256` | `0` | `0` | `6` | `70,218` | `301,077` | `0.1 / 8.1` | `PASS` |
| Ramp (`border_crossing`) | `256/256` | `0` | `0` | `60` | `81,200` | `350,679` | `0.1 / 52.5` | `PASS` |
| Ramp (`crowd_hotspot`) | `256/256` | `0` | `0` | `0` | `168,884` | `286,918` | `3.0 / 55.2` | `PASS` |

![Multi-Node Scaling](media/m6-ceiling-scaling.svg)

![Quicksilver Fan-Out Deduplication](media/m6-fanout-dedup.svg)

## Pillar 3 — Guided Fuzzing, Chaos & Fault-Injection Resilience

- **Stage Status:** `PASS`
- **In-JVM `LeafFuzz` Protocol-777 & UCB1 Suite:** `PASS`
- **LSHD Wire Fuzz (720 frames) + Seam Ping-Pong + `SIGKILL` Failover (`mid_swarm`):** `PASS`
- **`0x22` Inventory/XP Disk-Loss Survival E2E (`local-2shard-0x22-disk-wipe-e2e`):** `PASS`

## Pillar 4 — Vanilla Parity Gate & Honest Matrix vs. Rust Rewrites

- **Stage Status:** `PASS` | **Native `ASan`/`UBSan`/`LSan`:** `PASS` | **M6 Unit & Gate 10:** `N/A` | **Quicksilver Fan-Out Unit:** `N/A` | **3-Dim 6-Farm A/B:** `PASS`

| Capability | GoldLeaf + Quicksilver (26.3 / JDK 25) | Rust Rewrites (FerrumC / Valence / Pumpkin) | Category |
|---|---|---|---|
| Paper / Folia Plugin Ecosystem (Bukkit/Paper API) | Full Paper/Folia API + bytecode Folia preflight | None / incompatible (custom APIs only) | **Win** |
| Vanilla Survival, Redstone & 3-Dim Technical Mob Farms | 100% vanilla NMS + 6-farm 3-dim A/B parity gate | Partial (redstone, mob AI, Nether/End farms incomplete) | **Win** |
| Seamless Multi-Node Single-World Sharding (Zero Loading Screens) | Live LSHD v1 + Quicksilver stay-in-play swap (startConfigCount=0) | Single-process or experimental proxies (no vanilla cluster parity) | **Win** |
| World Storage & Native Compute (C11/AVX2/AVX-512/NEON + OpenCL/Vulkan GPU + .lca) | .lca Mode A (-53..61% disk), AVX2/AVX-512/NEON SIMD, libdeflate FFM (2.39x), GPU tracker (24.40x), fused GPU wire pipeline (8.62x vs AVX2+wire), GPU worldgen (1,765 cps) | Native Rust CPU; no OpenCL/Vulkan GPU worldgen or broad-phase offload | **Win** |
| Idle Baseline Memory Floor (0 players) | CRIU / Leyden AOT hibernate (goldleaf-ADR-042): 0.0 MiB JVM + 15.0 MiB PSS wake proxy (0.0 MiB marginal behind Quicksilver; 2.72 ms cached SLP; 398.6 ms CRIU wake); warm unhibernated JVM ~550-720 MiB RSS (-47.6% vs Stock Folia) | Always-on native process: ~40-120 MiB cold / 130.3 MiB fresh PSS -> 352.0 MiB post-leave PSS on Pumpkin 0.3.0+26.4 (8.7x-23.5x higher resting PSS) | **Win** |
| Cold Process Startup Latency (First Boot) | ~2.27s warm Leyden AOT / ~5-7s cold JVM classloading | <0.3s native binary startup | **Remaining Gap** |
| ARM64 (`linux-aarch64` NEON / `SDOT`) Support | Bundled in JAR & QEMU-verified bit-exact (`cortex-a53` / `max`; physical SBC optional) | Compiles natively to aarch64 out of the box | **Win** |
