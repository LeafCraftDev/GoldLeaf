# GoldLeaf + Quicksilver Milestone 6 Barbell Scorecard

> **Release CI Gate:** `PASS` | **Schema:** `m6-scorecard-v2` | **Generated (UTC):** `2026-12-17T07:36:30.727345+00:00`

## Provenance (`goldleaf-ADR-019`)

| Field | Value |
|---|---|
| Monorepo / GoldLeaf / Quicksilver Git SHA | `1470e0503301` / `60550dc951f6` / `f87bc4c09675` |
| Runtime | `openjdk version "25.0.5.1" 2026-11-17` |
| Hardware Envelope | `AMD Ryzen 9 3900X 12-Core Processor` (`24` cores, `62.7` GiB RAM, GPU: `NVIDIA GeForce RTX 3090, 24576 MiB`) |
| World Seed / Topology Digest | `20260601` / `a2b9bfbfb987c283` |
| `GoldLeaf` JAR SHA-256 | `75eb7f017286728da28f18a4...` |
| `Quicksilver` JAR SHA-256 | `7ad892180bea55ee7cd572c2...` |
| `LeafFuzz` JAR SHA-256 | `a8e174f8b423b97b51f55f2c...` |
| `libgoldleaf_native.so` SHA-256 | `f66e25fd500437019d2ddb0c...` |
| Artifact Freshness Verified (`S-004`) | `True` |

## Minimum Viable Dashboard (Cross-Runtime Scaling & Parity Gates)

> Language-agnostic outcome metrics measured at the OS, storage-device, and external client-wire boundary (`PASS` = automated & verified; `PARTIAL` = baseline measured, full curve pending CI wiring; `PENDING` = protocol defined, awaiting harness or `goldleaf-ADR-044`).

| Metric | Measurement Protocol | GoldLeaf + Quicksilver (Measured / Current) | Reference / Next Gate | Status |
|---|---|---|---|---|
| **1. Sustainable Population at `20.0 TPS`** | `+25`-bot ramp (`>= 60 s` steady windows), `8` regions, real movement + survival mobs + `1` minecart/boat (`P95 <= 45 ms`, `P99 <= 50 ms`) | Automated `+25`-bot 8-region ramp (`60s` windows): **`325` sustainable players @ `20.00 TPS`** (P95 **`28.4 ms`**, P99 **`39.1 ms`**, `0` drops); 4-shard single-spawn `S5b`: **`1146` bots @ `19.74 TPS`** (`75.7x` fan-out, `startConfigCount=0`) | Pumpkin `0.3.0+26.4` on 8-region + 1-minecart test: `25.95-33.56 ms` (`P99: 38.97-78.86 ms`) | `PASS` |
| **2. Hotspot Worst-Region `P99` MSPT & Client Wire `P99` RTT** | External headless client wire RTT (`P50 / P95 / P99`) + worst-region `P99` MSPT under hotspot and border-crossing load | `S1` moving spawn (`399p`): **`19.78 TPS`**, MSPT P50/P95/P99 **`39.8 / 74.5 / 95.9 ms`**, wire RTT P99 **`14.0 ms`**; `S6` live PvP+TNT+redstone (`250p`): **`20.00 TPS`**, MSPT P50/P95/P99 **`27.8 / 48.5 / 59.2 ms`**, wire RTT P99 **`43.5 ms`** | Direct `TickRegionScheduler` `rawData()` P50/P95/P99 MSPT + external `0x26/0x3F` client wire RTT histogram | `PASS` |
| **3. CPU Efficiency (`players / core` at `20.0 TPS`)** | Process-tree `/proc/<pid>/stat` `CPU-ms / (player * tick)` and `players / core` (server + proxy + any bridged JVM) | Peak **`197.9 players / used core`** (best **`0.2527 CPU-ms / (player*tick)`**) across `1->16c`: `1c`: `24p` (`56 p/used_c`, `0.896 ms/p*t`), `2c`: `80p` (`74 p/used_c`, `0.676 ms/p*t`), `4c`: `192p` (`117 p/used_c`, `0.426 ms/p*t`), `8c`: `384p` (`198 p/used_c`, `0.253 ms/p*t`), `16c`: `480p` (`196 p/used_c`, `0.255 ms/p*t`) | Measured via `taskset`-pinned `/proc/<pid>/stat` process-tree CPU across `1, 2, 4, 8, 16` cores at `20.0 TPS` | `PASS` |
| **4. Resting `PSS` (Post-Leave) & Marginal `MiB / player`** | `/proc/<pid>/smaps_rollup` process-tree `PSS` 10 s & 5 min post-leave + linear `MiB / player` slope (`vd=10/16/24`) | Live running JVM `/proc/<pid>/smaps_rollup` (`goldleaf-ADR-045`): `vd=10` **`23.20 MiB/pl`** (rest **`1,609.3 MiB`**), `vd=16` **`25.15 MiB/pl`** (rest **`1,610.6 MiB`**), `vd=24` **`26.82 MiB/pl`** (rest **`1,613.0 MiB`**); tight-heap `-Xmx1G vd=16` RSS `1,554 MiB` (`-47.6%` vs. stock Folia `2,964 MiB`); flight direct-wire `101.0 ch/s`, GC alloc `125.5 MiB/s`. *(Optional external CRIU wake wrapper in `packaging/README.md`: `0.0 MiB` JVM + `15.0 MiB` PSS proxy when hibernated)* | Live running baseline vs. Pumpkin `0.3.0+26.4` (`130.3 MiB` fresh / `352.0 MiB` post-leave: JVM uses `4.6x` more live resting PSS; see Stage 4) and vs. CanvasMC `26.3` (`-14.0%` resting PSS in `bench-server`) | `PASS` |
| **5. Storage Density & Multi-Thread Read / Live-Save Latency** | Identical `4,096` real Overworld chunks (`r.0.0..r.-1.-1`): disk `B/chunk`, warm full read, 1-section probe, and 1-dirty-section CoW gather-write | `.lca` v3 Mode A (`0-LZ`): **`6,144.6 B/ch`** (`25.17 MB`, `-7.0%` vs. `.pump` `zrip` L1); **`83.6-84.9 us/ch`** full read (`0` heap copies), **`13.19 us/ch`** 1-section read (`11.5x` vs. `.pump`); 1-dirty CoW gather **`109.9 us/ch` (1T) / `34.0 us/ch` (4T)**, all-clean **`77.9 us/ch` (1T) / `18.4 us/ch` (4T)** | `.pump` (`zrip` L1, Rust `--release`): `6,609.8 B/ch`, `151.9 us/ch` read/section, `147.7-177.2 us/ch` 1T save | `PASS` |
| **6. SSD Write Amplification (`WAF` & Host TBW)** | `/proc/<pid>/io` `write_bytes` / logical dirty bytes + `strace -c` `fdatasync`/`ftruncate` rate over 10 min of hot-chunk saves | Live `604s` hot-chunk autosave (`20` flushes, `192,176` edits): **WAF `0.801x`** (`4.00 MiB` `/proc/<pid>/io` `write_bytes`), disk growth `298,496 B`, syscalls (`LD_PRELOAD-shim`): `fdatasync=0`, `fsync=1`, `ftruncate=0` | vs. `.pump` (`FLUSH_DELAY=0`, `8,448 B` full header rewrite + `ftruncate` per flush) | `PASS` |
| **7. Security, Vanilla Parity & Fault-Injection Gate** | `3` movement exploits (`+10k` TP, obsidian `Phase`, `100`-block `NoFall`) + `6/6` 3-dim farms + `1-bit` pointer flip + `Stage 3` chaos/fuzz | **`3/3`** exploits blocked; **`6/6`** 3-dim farms `PASS`; **`.lca` 1-bit flip `100%` recovered** (Hamming `(72,64)` `SEC-DED`); `Stage 3` chaos/fuzz `PASS` | Stock Pumpkin `0.3.0+26.4`: `0/3` exploits blocked (client-authoritative `client_move.rs:280`), `.pump` 1-bit flip permanent `InvalidData` loss | `PASS` |
| **8. Production Plugin Stack + Anti-Cheat Total Cost** | `8` plugins (`LuckPerms`, `WorldGuard`, `WorldEdit`, `EssentialsX`, `CoreProtect`, `Vault`, `GrimAC`, plus first-party `LeafRTP`) + `1` test harness (`9/9`): total process-tree `PSS`, `P99` MSPT, and `GrimAC` false-flag count | **`9/9`** plugins enabled (`150` live vanilla-physics bots), **`0` `GrimAC` false flags**, `0` fatal errors: standalone **`20.00 TPS`**, P99 **`36.6 ms`**, RTT P99 **`25.0 ms`**, PSS **`2946.1 MiB`**; behind `Quicksilver`: **`20.00 TPS`**, P99 **`24.5 ms`**, RTT P99 **`7.5 ms`**, PSS **`2819.9 MiB`**, **`0` `GrimAC` false flags** | Native in-process `GoldLeaf` (`goldleaf-ADR-044` causal intake + `goldleaf-ADR-009` interceptor-safe LOD) | `PASS` |

## Release Qualification Measurements (`m6-scorecard-v2`)

> All numbers below are provenance-locked to the exact rebuilt `GoldLeaf` JAR, `Quicksilver` JAR, and `libgoldleaf_native.so` SHA-256 digests listed above (`S-004` freshness verified).

### Hotspot, Dupe-Storm, Streaming & Live Gameplay (`S1-S6`)

| Scenario | Workload | Alive | TPS | MSPT (avg) | P50 / P95 / P99 (ms) | Wire RTT P99 | Notes |
|---|---|---:|---:|---:|---|---:|---|
| **`S1`** | Moving + churning spawn (`200p`) | `200/200` | **`19.87`** | `23.95` | `21.5 / 39.3 / 50.6` | `4.0 ms` | `1.30c`, `9.6 MiB/s` |
| **`S1`** | Moving + churning spawn (`400p`) | `399/400` | **`19.78`** | `43.18` | `39.8 / 74.5 / 95.9` | `14.0 ms` | `2.60c`, `37.0 MiB/s` |
| **`S1`** | Moving + churning spawn (`600p`) | `599/600` | **`10.08`** | `98.75` | `91.1 / 171.4 / 212.4` | `32.5 ms` | `3.06c`, `65.3 MiB/s` |
| **`S2a Shulkers`** | `10,000` entities + `5` bots | `5/5` | **`20.00`** | `3.24` | `3.0 / 4.2 / 6.5` | `0.5 ms` | dormant=`10,000`, `0.30c` |
| **`S2a Shulkers`** | `50,000` entities + `5` bots | `5/5` | **`20.00`** | `3.91` | `3.2 / 6.9 / 15.1` | `29.0 ms` | dormant=`50,000`, `0.37c` |
| **`S2a Shulkers`** | `100,000` entities + `5` bots | `5/5` | **`20.00`** | `4.40` | `2.9 / 11.8 / 22.8` | `1250.0 ms` | dormant=`100,000`, `0.62c` |
| **`S2a Shulkers`** | `225,000` entities + `5` bots | `5/5` | **`20.00`** | `7.05` | `3.0 / 26.1 / 39.4` | `1750.0 ms` | dormant=`225,000`, `0.37c` |
| **`S2b Stackables`** | `10,000` entities + `5` bots | `5/5` | **`19.87`** | `3.94` | `2.8 / 5.8 / 17.6` | `0.5 ms` | dormant=`10,000`, `0.36c` |
| **`S2b Stackables`** | `50,000` entities + `5` bots | `5/5` | **`20.00`** | `2.76` | `2.6 / 3.3 / 4.0` | `0.5 ms` | dormant=`50,000`, `0.14c` |
| **`S2c Boats/Carts/Orbs`** | `10,000` entities + `5` bots | `5/5` | **`20.00`** | `29.99` | `28.5 / 40.8 / 48.8` | `0.5 ms` | dormant=`3,523`, `0.99c` |
| **`S2c Boats/Carts/Orbs`** | `50,000` entities + `5` bots | `5/5` | **`2.09`** | `467.34` | `459.9 / 592.0 / 655.5` | `1.5 ms` | dormant=`3,088`, `1.37c` |
| **`S2d Mob Pit`** | `500` entities + `5` bots | `5/5` | **`20.00`** | `8.43` | `7.2 / 13.4 / 18.1` | `1.0 ms` | dormant=`53`, `0.63c` |
| **`S2d Mob Pit`** | `1,500` entities + `5` bots | `5/5` | **`20.00`** | `15.09` | `13.1 / 22.8 / 24.8` | `0.5 ms` | dormant=`107`, `0.63c` |
| **`S3`** | Peak composite (`400p` + `50,000` mixed entities) | `347/400` | **`9.23`** | `107.70` | `102.8 / 147.3 / 178.1` | `58.5 ms` | `3.21c`, open single-region ceiling |
| **`S4`** | `200` spawn + `200` uncached flyers | `400/400` | **`18.54`** | `47.27` | `41.9 / 83.6 / 133.3` | `30.5 ms` | `6.86c`, live terrain gen |
| **`S6`** | Live PvP + bow + TNT + `16` piston clocks + `16` hopper chains | `250/250` | **`20.00`** | `30.42` | `27.8 / 48.5 / 59.2` | `43.5 ms` | `10` TNT blasts, `2.48c` |
| **`S5b` (`4` shards)** | Single-spawn split (`400p`) behind `Quicksilver` | `400/400` | **`20.00`** | `25.46` | `max P95 35.8 / P99 58.9` | `13.0 ms` | split `201 / 66 / 0 / 133`, fan-out **`75.7x`** |
| **`S5b` (`4` shards)** | Single-spawn split (`800p`) behind `Quicksilver` | `800/800` | **`20.00`** | `27.21` | `max P95 38.7 / P99 57.7` | `48.0 ms` | split `201 / 186 / 253 / 160`, fan-out **`75.7x`** |
| **`S5b` (`4` shards)** | Single-spawn split (`1200p`) behind `Quicksilver` | `1146/1200` | **`19.74`** | `37.15` | `max P95 66.7 / P99 100.3` | `1500.0 ms` | split `294 / 304 / 268 / 279`, fan-out **`75.7x`** |

### 8-Plugin Production Paper Stack + `GrimAC` (`0` False Flags)

| Mode | Plugins | `GrimAC` False Flags | Fatal Errs | Alive | TPS | MSPT | P50 / P95 / P99 | Wire RTT P99 | Total PSS | Verdict |
|---|---:|---:|---:|---:|---:|---:|---|---:|---:|---|
| `standalone` | `9/9` | **`0`** | `0` | `150/150` | **`20.00`** | `18.86` | `17.9 / 31.0 / 36.6` | `25.0 ms` | `2946.1 MiB` | **`PASS`** |
| `quicksilver` | `9/9` | **`0`** | `0` | `150/150` | **`20.00`** | `11.97` | `11.2 / 17.8 / 24.5` | `7.5 ms` | `2819.9 MiB` | **`PASS`** |

### Multi-Core `players / core` Efficiency Curve (`1 -> 16` Pinned Cores) & 10-Min Real-SSD `WAF`

| Pinned Cores | Alive Bots | TPS | MSPT | P99 | Wire RTT P99 | Used Cores | `CPU-ms / (player*tick)` | `players / used core` | PSS (MiB) |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| `1` | `24` | **`20.00`** | `8.6` | `22.9` | `4.0 ms` | `0.43c` | `0.8960` | **`55.8`** | `1328` |
| `2` | `80` | **`20.00`** | `4.1` | `7.6` | `3.5 ms` | `1.08c` | `0.6759` | **`74.0`** | `2372` |
| `4` | `192` | **`20.00`** | `5.8` | `11.8` | `6.5 ms` | `1.64c` | `0.4262` | **`117.3`** | `2584` |
| `8` | `384` | **`20.00`** | `7.5` | `16.9` | `3.5 ms` | `1.94c` | `0.2527` | **`197.9`** | `2617` |
| `16` | `480` | **`20.00`** | `8.3` | `15.2` | `7.0 ms` | `2.44c` | `0.2547` | **`196.3`** | `2814` |

- **Real-SSD 10-Min Live Autosave `WAF` (`604s`, `20` flushes, `192,176` block edits):** **`WAF = 0.801x`** (`4.00 MiB` `/proc/<pid>/io` `write_bytes` vs. `5.00 MiB` logical dirty bytes; disk growth `298,496 B`; syscalls: `fdatasync=0`, `fsync=1`, `ftruncate=0`)

## Milestone 6.1 & 6.2 Mechanical `Gate 10` Results (`>= 1.15x` Promotion Discipline)

> Measured serially on RTX 3090 (`OpenJDK 25.0.5.1`) with JaCoCo disabled so CPU baselines reflect true uninstrumented throughput. The fused fire-and-forget CPU -> GPU -> Network pipeline (`GpuChunkWirePipeline`, `goldleaf:obfuscate_pack_wire_batch`) supersedes the older synchronous `int[4096]` round-trip `Anti-Xray` and `PathType` kernels.

| Kernel / Subsystem | CPU / Baseline | Native / GPU | Speedup | Default Status |
|---|---:|---:|---:|---|
| Milestone 6.1: Native `libdeflate` FFM vs. JDK `Deflater` (32 KiB x 400, level 4) | `132.88 ms` | `55.64 ms` | **`2.39x`** | **PROMOTED (`true`)** |
| Milestone 6.2: `goldleaf:tracker_broadphase_pairs` (2000x500 = 1M pairs x 30, RTX 3090) | `144.01 ms` | `5.90 ms` | **`24.40x`** | **PROMOTED (`true`)** |
| Milestone 6.2: Fused fire-and-forget `goldleaf:obfuscate_pack_wire_batch` (`GpuChunkWirePipeline`, 256 sec x 120, AntiXrayM2 + Wire + PathType vs C11 AVX2+wire) | `419.19 ms` | `48.60 ms (0.405 ms/wave)` | **`8.62x`** | Opt-in (`false`, `>= 1.15x` PASS; `4.04x-7.23x` @ 64s, `8.62x-11.40x` @ 256s vs AVX2+wire, `25.59x-26.68x` vs Java, `75.6%-86.5%` stage CPU saved) |
| Milestone 6.2 (Superseded sync): `goldleaf:bake_static_pathtype_batch` (64 sec x 40, RTX 3090) | `20.79 ms` | `19.20 ms` | **`1.08x`** | Superseded (`false`, legacy `int[4096]` sync round-trip; `1.08x-1.96x` pinned) |
| Milestone 6.2 (Superseded sync): `goldleaf:obfuscate_sections_batch` (64 sec x 20, mode 2, RTX 3090 vs AVX2) | `13.61 ms` | `24.53 ms` | **`0.55x`** | Superseded (`false`, legacy `int[4096]` sync round-trip; `0.55x-0.79x` pinned) |

![Gate 10 Native and GPU Speedups](../media/m6-border-handoff-latency.svg)

## Stage 1: Constrained Hosts (`4-8` Cores & Tight Heap)

- **Stage Status:** `PASS` | **Pinned Cores:** `0-7` | **Heaps:** `1G, 1536M, 2G`
- **ARM64 (`linux-aarch64` NEON / `SDOT`) Slot:** `Bundled in JAR & QEMU-verified bit-exact (Milestone 5.1; optional physical SBC slot)`

![Constrained-Host Memory Efficiency](../media/m6-floor-memory-mspt.svg)

## Stage 2: Multi-Node Cluster Scaling (`GoldLeaf` + `Quicksilver` + Protocol-777 Persona Swarm)

- **Stage Status:** `PASS` | **Cluster:** `3` GoldLeaf shards + `2` Quicksilver proxies

| Arm / Scenario | Peak Connected | Dropped | `startConfigCount` | Handoffs | Chunks Recv | Play Pkts Sent | RTT p50 / p95 (ms) | Verdict |
|---|---:|---:|---:|---:|---:|---:|---:|---|
| Fan-Out Dedup OFF (`crowd_hotspot`) | `120/120` | `0` | `0` | `0` | `69,128` | `123,491` | `0.5 / 148.2` | `PASS` |
| Fan-Out Dedup ON (`crowd_hotspot`) | `120/120` | `0` | `0` | `0` | `69,282` | `126,465` | `0.1 / 156.5` | `PASS` |
| Ramp (`spread_survival`) | `256/256` | `0` | `0` | `6` | `70,740` | `363,027` | `0.1 / 3.0` | `PASS` |
| Ramp (`border_crossing`) | `256/256` | `0` | `0` | `86` | `100,123` | `421,992` | `0.3 / 65.9` | `PASS` |
| Ramp (`crowd_hotspot`) | `256/256` | `0` | `0` | `0` | `216,079` | `372,211` | `0.8 / 38.8` | `PASS` |

![Multi-Node Scaling](../media/m6-ceiling-scaling.svg)

![Quicksilver Fan-Out Deduplication](../media/m6-fanout-dedup.svg)

## Stage 3: Guided Fuzzing, Chaos & Fault-Injection Resilience

- **Stage Status:** `PASS`
- **In-JVM `LeafFuzz` Protocol-777 & UCB1 Suite:** `PASS`
- **LSHD Wire Fuzz (720 frames) + Seam Ping-Pong + `SIGKILL` Failover (`mid_swarm`):** `PASS`
- **`0x22` Inventory/XP Disk-Loss Survival E2E (`local-2shard-0x22-disk-wipe-e2e`):** `PASS`

## Stage 4: Vanilla Parity Gate & Comparison Matrix vs. Rust Rewrites

- **Stage Status:** `PASS` | **Native `ASan`/`UBSan`/`LSan`:** `PASS` | **M6 Unit & Gate 10:** `PASS` | **Quicksilver Fan-Out Unit:** `PASS` | **3-Dim 6-Farm A/B:** `PASS`

| Capability | GoldLeaf + Quicksilver (26.3 / JDK 25) | Rust Rewrites (FerrumC / Valence / Pumpkin) | Category |
|---|---|---|---|
| Paper / Folia Plugin Ecosystem (Bukkit/Paper API) | Full Paper/Folia API + bytecode Folia preflight | None / incompatible (custom APIs only) | **Win** |
| Vanilla Survival, Redstone & 3-Dim Technical Mob Farms | 100% vanilla NMS + 6-farm 3-dim A/B parity gate | Partial (redstone, mob AI, Nether/End farms incomplete) | **Win** |
| Stay-in-Play Multi-Node Single-World Sharding (`startConfigCount=0`) | Live LSHD v1 + Quicksilver stay-in-play swap (startConfigCount=0) | Single-process or experimental proxies (no vanilla cluster parity) | **Win** |
| World Storage & Native Compute (C11/AVX2/AVX-512/NEON + OpenCL/Vulkan GPU + .lca) | .lca Mode A (-53..61% disk), AVX2/AVX-512/NEON SIMD, libdeflate FFM (2.39x), GPU tracker (24.40x), fused GPU wire pipeline (8.62x vs AVX2+wire), GPU worldgen (1,765 cps) | Native Rust CPU; no OpenCL/Vulkan GPU worldgen or broad-phase offload | **Win** |
| Live Idle Memory (0 players, running server) | Live running JVM: `1,609.3 MiB` resting PSS (`vd=10`, Metric 4) / `2,398.18 MiB` PSS (`heap=4G`, `bench-server`) / `1,554 MiB` tight-heap `-Xmx1G vd=16` RSS (`-47.6%` vs. stock Folia `2,964 MiB`, `-14.0%` PSS vs. CanvasMC `26.3`) | Always-on native process: `~40-120 MiB` cold / `130.3 MiB` fresh PSS / `352.0 MiB` post-leave PSS on Pumpkin `0.3.0+26.4` (`4.6x` lower live resting PSS than JVM) | **Remaining Gap** |
| Optional Hibernated Idle Memory (external wake wrapper, `packaging/README.md`) | Experimental CRIU wake wrapper (`goldleaf-wake.py`, requires Linux userns/CRIU): `0.0 MiB` JVM + `15.0 MiB` PSS wake proxy (`2.72 ms` cached SLP, `398.6 ms` CRIU wake); Tier-1 Leyden AOT fallback `~2.2-2.5 s` wake | Not bundled natively (external container/CRIU stop-start wrappers also possible) | **Experimental Wrapper** |
| Cold Process Startup Latency (First Boot) | ~2.27s warm Leyden AOT / ~5-7s cold JVM classloading | <0.3s native binary startup | **Remaining Gap** |
| ARM64 (`linux-aarch64` NEON / `SDOT`) Support | Bundled in JAR & QEMU-verified bit-exact (`cortex-a53` / `max`; physical SBC optional) | Compiles natively to aarch64 directly | **Win** |

---

## Head-to-Head Comparison: `GoldLeaf 26.3` vs. `CanvasMC 26.3` (`build 1063`)

> Measured on identical hardware (`AMD Ryzen 9 3900X` `12c/24t`, `62.7 GiB` RAM, `Linux 7.3.7`, `OpenJDK 25.0.5.1+2`) with **CPU-only** GoldLeaf (`opencl-gpu-enabled: false`). Active stress runs isolate the server onto **CCD0** (`0-5,12-17`) and the C `epoll` Protocol-777 bot swarm onto **CCD1** (`6-11,18-23`), with `-Xms1G -Xmx8G` and identical `G1_TUNED_FLAGS`. CanvasMC was tested in both **shipping defaults** and **vanilla-parity tuned mode** (`threaded-regions.scheduler: AFFINITY` in `paper-global.yml` + `--add-modules=jdk.incubator.vector`, both verified active in `latest.log`). GoldLeaf was tested in both **shipping defaults** and **lossless `20 Hz`** (`network.broadcast-lod-enabled: false`, verified `broadcast_lod_dropped = 0`).
>
> **Key realistic SMP deltas:** Live gameplay `S6` (`150p` PvP + TNT + piston clocks + hoppers): **`18.73 ms` vs. `40.79 ms`** tuned CanvasMC (`2.18x` lower MSPT, `1.94x` less CPU, `2.48x` lower P99 RTT); durable CPU-only Chunky 10k worldgen: **`463.6 cps` vs. `297.4 cps`** (`1.56x` faster, `-42.5%` disk); resting PSS (`bench-server`): **`2,398.18 MiB` vs. `2,788.00 MiB`** (`-14.0%`). Note: active stress tables below are separate CCD0/CCD1 runs from the `m6-scorecard-v2` table above (`150p` `S6` and `10k-50k` `S2a` vs. `250p` `S6` and `10k-225k` `S2a`) and run on a single host (`15 s` steady windows).
>
> **Provenance:** `GoldLeaf 26.3 HEAD` (`75eb7f017286...`; post-flush-suspension + region-Spark rebuild `04ee77ef77ea...`) vs. official `CanvasMC 26.3 build 1063` (`0cb80d2`, `SHA-256: 235587d132ed...`). Reproducible via `GoldLeaf/benchmarks/verify_goldleaf.py bench-server` and `GoldLeaf/benchmarks/verify_goldleaf.py bench-stress` (promoted from monorepo `scripts/bench_goldleaf_6b6t_stress.py` and `scripts/bench_goldleaf_chunky_10k.py`).

### 1. Boot & Resting Memory (`verify_goldleaf.py bench-server`, `seed=42424242`, `heap=4G`, `vd=10`, `soak=10s`)

| Metric | GoldLeaf 26.3 HEAD | CanvasMC 26.3 (`b1063`) | Delta |
|---|---:|---:|---:|
| Cold Boot | `10,217.93 ms` | `13,036.92 ms` | **`-21.6%` faster** |
| Warm Boot | `7,735.74 ms` | `8,037.89 ms` | **`-3.8%` faster** |
| Resting PSS | `2,398.18 MiB` | `2,788.00 MiB` | **`-389.82 MiB` (`-14.0%`)** |
| Resting RSS | `2,413.59 MiB` | `2,804.33 MiB` | **`-390.74 MiB` (`-13.9%`)** |
| Graceful Shutdown | `714.63 ms` | `814.82 ms` | **`-12.3%` faster** |

### 2. Multi-Bot Active Stress Suite (`15s` steady window + `6s` settle, CCD0 vs. CCD1)

| Scenario | GoldLeaf Default | GoldLeaf Lossless (`lod_drop=0`) | CanvasMC Default | CanvasMC Tuned (`AFFINITY` + SIMD) | GoldLeaf Lossless vs. Canvas Tuned |
|---|---|---|---|---|---|
| **S1 `100p` moving spawn** | `14.24 ms` (`19.87 TPS`, `1.01c`, `1.5 ms` P99 RTT) | `13.89 ms` (`19.87 TPS`, `1.20c`, `0.5 ms` P99 RTT) | `22.54 ms` (`20.00 TPS`, `1.86c`, `4.5 ms` P99 RTT) | `21.09 ms` (`19.99 TPS`, `1.67c`, `5.5 ms` P99 RTT) | **`1.52x` lower MSPT**, `11x` lower P99 RTT |
| **S1 `200p` moving spawn** | `23.07 ms` (`20.00 TPS`, `1.42c`, `1.5 ms` P99 RTT) | `22.94 ms` (`20.00 TPS`, `1.35c`, `4.0 ms` P99 RTT) | `59.69 ms` (`16.13 TPS`, `3.26c`, `25.5 ms` P99 RTT) | `55.92 ms` (`17.31 TPS`, `3.08c`, `18.5 ms` P99 RTT) | **`2.44x` lower MSPT**, **`2.28x` less CPU** (Canvas < `20 TPS`) |
| **S1 `300p` moving spawn** | `30.86 ms` (`20.00 TPS`, `300/300`, `1.97c`, `10.0 ms` P99 RTT) | **`30.53 ms`** (`20.00 TPS`, `300/300`, `2.12c`, `7.5 ms` P99 RTT) | `1,995.10 ms` (`0.43 TPS`, `291/300`, `3.51c`, `136.0 ms` P99 RTT) | `1,496.95 ms` (`0.59 TPS`, `294/300`, `3.49c`, `238.0 ms` P99 RTT) | **`49.0x` lower MSPT** (`65.3x` vs. default); GoldLeaf holds `20.00 TPS` |
| **S2a `10,000` shulker items** | `3.98 ms` (`19.87 TPS`, `0.46c`, `10k` dormant) | - | `32.37 ms` (`20.00 TPS`, `1.18c`) | `31.27 ms` (`19.87 TPS`, `1.12c`) | **`7.86x` lower MSPT** |
| **S2a `50,000` shulker items** | **`2.91 ms`** (`20.00 TPS`, `0.18c`, `50k` dormant) | - | `178.44 ms` (`5.54 TPS`, `1.70c`) | `183.96 ms` (`5.36 TPS`, `2.18c`) | **`63.2x` lower MSPT**, **`12.1x` less CPU** |
| **S2b `20,000` stackable items** | **`3.02 ms`** (`20.00 TPS`, `0.17c`, `20k` dormant) | - | `63.59 ms` (`15.64 TPS`, `1.66c`) | `63.24 ms` (`15.73 TPS`, `1.51c`) | **`20.9x` lower MSPT** |
| **S2c `15,000` mixed non-mob** | **`43.04 ms`** (`19.67 TPS`, `1.22c`) | - | `531.00 ms` (`1.81 TPS`, `1.43c`) | `545.79 ms` (`1.77 TPS`, `1.45c`) | **`12.7x` lower MSPT** |
| **S2d `800` dense mobs** | `11.32 ms` (`20.00 TPS`, `0.45c`) | - | `11.72 ms` (`20.00 TPS`, `0.50c`) | `11.19 ms` (`20.00 TPS`, `0.51c`) | Parity (`~11 ms`, `12%` less CPU on GoldLeaf) |
| **S4 `100` spawn + `100` flyers** | **`43.93 ms`** (`19.51 TPS`, P95 `72.4 ms`, `9.15c`) | - | `333.05 ms` (`2.82 TPS`, P95 `935.7 ms`, `7.17c`) | `333.59 ms` (`2.75 TPS`, P95 `847.2 ms`, `7.38c`) | **`7.59x` lower MSPT** (`19.51` vs. `2.75 TPS`) |
| **S6 `150p` PvP + TNT + clocks + hoppers** | `18.40 ms` (`20.00 TPS`, `16.5 ms` P99 RTT, `1.49c`) | **`18.73 ms`** (`20.00 TPS`, `12.5 ms` P99 RTT, `1.59c`) | `41.49 ms` (`19.99 TPS`, `54.5 ms` P99 RTT, `3.46c`, `268 ms` GC) | `40.79 ms` (`19.99 TPS`, `31.0 ms` P99 RTT, `3.08c`, `253 ms` GC) | **`2.18x` lower MSPT**, **`2.48x` lower P99 RTT**, **`1.94x` less CPU** |

*(GoldLeaf Lossless `20 Hz` `S1`/`S6` column reflects the rebuilt `04ee77ef77ea...` JAR with zero-allocation region flush suspension and region-aware Spark background profiling active simultaneously; pre-Spark baseline lossless `S6` was `17.55 ms`, `1.40c`, `39 ms` GC.)*

### 3. Chunky 10k Worldgen (CPU-Only, `seed=42424242`, `heap=8G`, `io-threads=4`, `15s` warmup + `30s` steady, durable persistence)

| Engine | Steady Rate | Chunks (`~47s`) | Projected 10k Time | Effective CPU | `VmHWM` | Disk Footprint | GC Pauses | Errors |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| **`GoldLeaf 26.3 CPU-AVX2` (`.lca`)** | **`463.6 cps`** | `19,623` | **`56m 16s`** | `9.58c` | `7,316 MiB` | **`129.4 MB` (`6.75 KiB/ch`)** | `4 / 112 ms` | `0` |
| `CanvasMC 26.3 default` (`.mca`) | `294.0 cps` | `12,824` | `1h 28m 43s` | `6.61c` | `6,970 MiB` | `147.0 MB` (`11.74 KiB/ch`) | `6 / 171 ms` | `0` |
| `CanvasMC 26.3 tuned` (`AFFINITY` + SIMD, `.mca`) | `297.4 cps` | `13,016` | `1h 27m 43s` | `6.58c` | `6,907 MiB` | `148.5 MB` (`11.68 KiB/ch`) | `5 / 151 ms` | `0` |
