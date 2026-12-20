# GoldLeaf Benchmark, Parity & Stress Testing Methodology

This document specifies how GoldLeaf's published performance, memory, storage, security, and vanilla-parity metrics in [`SCORECARD.md`](./SCORECARD.md) and [`../ROADMAP.md`](../ROADMAP.md) are measured, which variables are held constant, and what pass/fail boundaries apply.

---

## 1. Provenance, Freshness & Control-Variable Rules (`goldleaf-ADR-019`)

Every multi-fork or release-qualification benchmark enforces four rules before a result enters a scorecard:

1. **Identical controlled inputs across compared servers:** Same Minecraft version (`26.3`), same OpenJDK build (`25`), same `-Xms`/`-Xmx` heap and GC flags, same world seed (`20260601` for `m6-scorecard-v2`, `42424242` for Chunky 10k), same `view-distance` and `simulation-distance`, same host CPU/RAM/NVMe, and same bot/workload schedule.
2. **Cryptographic & hardware provenance header:** Every machine-readable JSON report records exact Git commit SHAs, server JAR SHA-256, `libgoldleaf_native.so` SHA-256, exact `java -version`, CPU model, physical/logical core count, RAM, GPU, and active config digest.
3. **Fail-closed artifact freshness (`S-004`):** Aggregators verify that every parsed metric/log timestamp is newer than the tested server JAR's modification time and that the JAR SHA-256 matches across all stages. Missing metrics, server crashes, watchdog stalls, or incomplete `/stop` drains abort the run with a non-zero exit code and do not emit a partial "PASS" table.
4. **Uninstrumented timing runs:** Throughput and latency benchmarks run without JaCoCo bytecode instrumentation or tracing profilers attached so both baseline and optimized arms reflect uninstrumented C2 JIT execution.

> **Repo-location & portability note:** The portable, path-independent third-party verification kit lives directly in this repository at [`../../benchmarks/verify_goldleaf.py`](../../benchmarks/verify_goldleaf.py). Full multi-fork, soak, falsification, Paper-compat gauntlet, and multi-shard orchestration suites live in the parent LeafCraft monorepo alongside `Quicksilver`, `LeafFuzz`, `LeafAnvil`, and `LeafSleuth`; every procedure is cataloged in [`TEST_PROCEDURES_CATALOG.md`](./TEST_PROCEDURES_CATALOG.md) and audited for external portability in [`BENCHMARK_PORTABILITY_AUDIT.md`](./BENCHMARK_PORTABILITY_AUDIT.md).

---

## 2. Tick Performance: P50/P95/P99 MSPT and External Wire RTT

Minecraft ticks every `50.0 ms`, so rolling `20.0 TPS` averages saturate below `50 ms` and do not capture tail GC pauses, chunk-save stalls, or Netty event-loop saturation. GoldLeaf measures tick and network responsiveness at two boundaries:

- **Internal tick distribution:** Direct `TickRegionScheduler` `rawData()` histograms reporting **average MSPT** plus **P50, P95, and P99 worst-region MSPT** across steady-state windows (`>= 60 s`).
- **Sustainable population gate (`Metric 1`):** `+25`-bot step ramps across `8` regions with real movement, survival mobs, and active vehicles (`minecart`/`boat`), holding `>= 60 s` per step. A step passes only when `TPS == 20.0`, **`P95 <= 45 ms`**, **`P99 <= 50 ms`**, and **`0` bot disconnects**.
- **External client-wire RTT (`Metric 2`):** An external headless protocol client (`scripts/mc_bot_swarm.c` / Protocol 777) measures round-trip wire latency (`P50 / P95 / P99`) across keepalive / ping (`0x26`/`0x3F`) packets from outside the JVM, capturing Netty event-loop saturation, packet queue stalls, and proxy overhead outside internal server timers.

---

## 3. CPU Efficiency: Process-Tree Accounting Under `taskset` Pinning

Main-thread MSPT alone excludes background thread CPU consumption (Netty, async chunk workers, GC threads, native SIMD threads, and proxy processes). `Metric 3` measures total process-tree CPU cost:

- The server is pinned to exact core budgets (`1, 2, 4, 8, 16` cores) via Linux `taskset`.
- CPU time is read directly from Linux **`/proc/<pid>/stat`** summed across the **entire process tree** (server JVM + all native/GC/Netty threads + `Quicksilver` proxy when clustered).
- Efficiency is reported in two normalized units at `20.0 TPS`:
  - **`CPU-ms / (player * tick)`**: total process-tree CPU milliseconds spent per player per game tick.
  - **`players / used core`**: live `20.0 TPS` players sustained per consumed physical core.

---

## 4. Memory: Process-Tree Kernel `PSS`

Comparing `-Xmx` flags or in-JVM `Runtime.totalMemory()` excludes off-heap memory (`ByteBuf` direct memory, FFM arenas, native `.so` allocations, mmap region files, JVM metaspace/code cache, and sidecar proxies). `Metric 4` measures process-tree residency at the Linux kernel boundary:

- Memory is read from Linux **`/proc/<pid>/smaps_rollup` `PSS` (Proportional Set Size)** across the entire process tree. `PSS` accounts for private dirty pages plus a proportional share of shared libraries, capturing **JVM heap + metaspace + direct buffers + native FFM off-heap slabs + mapped pages**.
- Three separate memory regimes are measured:
  1. **Active marginal slope (`MiB / player`):** Linear regression of process-tree `PSS` across player counts at `view-distance` `10`, `16`, and `24` (requiring `R^2 >= 0.92` on the `ADR-045` Gate 4A slope check).
  2. **Tight-heap residency (`-Xmx1G` at `vd=16`):** Steady-state RSS/PSS, post-disconnect `RSS - NMT` retention, and max GC pause duration compared against Stock Folia under identical `-Xmx1G`.
  3. **Post-leave resting `PSS`:** Measured `10 s` and `5 min` after all players disconnect to detect memory leaks, uncollected chunk/entity graphs, and retained off-heap pools (with CRIU wake-proxy resting PSS measured separately as an opt-in prototype).

---

## 5. Storage, Reload Throughput & Real-SSD Write Amplification (`WAF`)

`Metrics 5 & 6` compare `.lca` against `.mca` and `.pump` on real terrain while separating OS page-cache hits from NVMe I/O and measuring physical device writes:

- **Real terrain corpus:** `4,096` real Overworld chunks (`r.0.0` through `r.-1.-1`) generated from identical seeds, plus full Chunky `10k` worlds (`seed 42424242`).
- **Four distinct storage latencies measured separately:**
  1. On-disk footprint (`bytes / chunk`).
  2. Warm full-chunk read latency (`us / chunk`) and verified zero-copy activation (`0` heap copies).
  3. Single-section probe latency (`us / chunk`).
  4. Multi-threaded (`1T` and `4T`) CoW gather-write latency for 1-dirty-section and all-clean saves.
- **Cold vs. warm reload distinction:** Cold reload tests separate disk-backed reload from warm memory/page-cache reload (and flight tests verify `vd=16` lookahead depth and `0.0%` chunk-wall / void rates at `48 b/s`).
- **10-minute live SSD Write Amplification (`WAF`):** Measured over a `604 s` live hot-chunk autosave workload (`20` autosave flushes, `192,192` block edits):
  - Physical bytes written read from kernel **`/proc/<pid>/io` `write_bytes`**.
  - `WAF = physical_write_bytes / logical_dirty_bytes` (`0.734x` measured).
  - Exact durability syscalls (`fdatasync`, `fsync`, `ftruncate`) counted via an `LD_PRELOAD` syscall shim / `strace -c` to surface any per-flush `ftruncate` amplification.
- **Reversibility & corruption survival:** Every `.lca` test verifies lossless `.mca -> .lca -> .mca --verify` chunk/NBT round-trip equivalence, **mid-autosave `SIGKILL`** crash recovery, and **1-bit pointer corruption injection** proving Hamming `(72,64)` `SEC-DED` single-bit recovery.

---

## 6. Vanilla Parity, Security & Plugin-Stack Testing

`Metrics 7 & 8` verify vanilla mechanics, plugin execution, exploit rejection, and protocol parity across four gates:

### 6.1 Default-Config 3-Dimension Technical Farm A/B Gate
Run under **default shipping configs** (no custom tuning overrides, upstream `paper-world-defaults.yml` and `spigot.yml` untouched) comparing GoldLeaf against upstream Paper/Folia on `6` technical farms across Overworld, Nether, and End:
- Verifies redstone update ordering, comparator clocks, multi-stage hopper chains, item sorters, piston/flying-machine circuits, iron-golem/villager restocking, mob-farm spawn rates, and portal/raid mechanics match baseline behavior with no silent throttling.

### 6.2 Production 8-Plugin Paper Stack + `GrimAC` Anti-Cheat Gate
Tests `9` loaded plugins (`LuckPerms`, `WorldGuard`, `WorldEdit`, `EssentialsX`, `CoreProtect`, `Vault`, `GrimAC`, `LeafRTP`, plus workload harness) under **`150` live vanilla-physics bots**, both standalone and behind `Quicksilver`:
- Pass criteria require **`9/9` plugins enabled**, **`20.00 TPS`**, **`0` fatal errors**, and **`0` `GrimAC` false flags**.
- Tick-order, teleport, velocity, or region-handoff divergences trigger `GrimAC` movement or simulation violations even when no server exception is logged.

### 6.3 Server-Authoritative Security Exploit Gate
Automated external exploit probes verify server-side rejection of:
1. `+10,000`-block illegal teleport packets.
2. Obsidian wall `Phase` movement exploits.
3. `100`-block `NoFall` damage-bypass exploits.
All `3/3` must be rejected server-side (`SCORECARD.md` Metric 7).

### 6.4 Paper-vs-GoldLeaf Differential Packet Fuzzing & Bytecode FP/FN Ratchet
- **Plugin bytecode preflight calibration:** Tested against a ground-truth suite of `35` JARs (plus `54` retail Bukkit/Paper/Folia plugins) enforcing **`FN == 0`** (no unsafe `Unsafe`/NMS/raw-`.mca` plugin slips through) and **`FP == 0`** (no compliant plugin falsely flagged).
- **Decoded S2C Play packet differential fuzzing:** Runs identical player/plugin command workloads against Stock Paper `26.3` and GoldLeaf `26.3`, decoding Server-to-Client Play packets and asserting `0` GoldLeaf-only exceptions or protocol desyncs (`EssentialsX`, `FancyNpcs`, `FancyHolograms`, `Towny`, `voicechat`, `Skript`, `BentoBox`).

---

## 7. Adversarial Anarchy Stress & Chaos Scenarios (`S1-S6` & Stage 3)

The adversarial suite (`S1-S6`) tests concentrated single-region hotspots, high-density entity storms, live combat/redstone load, and shard failover:

| Scenario | Workload | Pass / Measured Status |
| :--- | :--- | :--- |
| **`S1`** | `200p` and `400p` **moving and churning** inside a single spawn hotspot | `200p`: `20.00 TPS` (`P99 39.1-44.2 ms`); `400p`: `19.52-19.73 TPS` (`P99 94.8-96.2 ms`, single-region moving ceiling sits near `400p`) |
| **`S2a / S2b`** | Dupe-storm `100k-225k` shulkers (`S2a`) and `50k` item stacks (`S2b`) | `19.80-20.00 TPS` (`3.00-3.97 ms`, `100%` tickless dormancy) |
| **`S2c`** | `10k` and `50k` hard-colliding boats, minecarts, and XP orbs | `10k`: `19.87 TPS` (`28.50 ms`); **`50k` open ceiling**: `1.36 TPS` (`699.5 ms`) during initial 40-tick settle prior to dormancy |
| **`S2d`** | `1,500` active survival mobs in one hotspot | `20.00 TPS` (`14.32 ms`) |
| **`S3`** | Peak composite: `400` moving players + `50,000` mixed entities in one region | **Open single-region ceiling**: `10.01 TPS` (`99.06 ms`, flat profile dominated by vanilla physics of overlapping items/boats + `362` live players) |
| **`S4`** | Concurrent `400` spawn players + `200` uncached worldgen flyers | `19.76-19.78 TPS` (`47.36-48.34 ms`, live terrain generation) |
| **`S5b`** | Single-spawn split across **`4` GoldLeaf shards** behind `Quicksilver` (`400p / 800p / 1,000-1,200p`) | `19.73-20.01 TPS`, `startConfigCount == 0` (no loading screen), `80-82x` proxy entity fan-out; single proxy saturates near `~1,000-1,100p` |
| **`S6`** | Live gameplay hotspot: `250` players doing PvP + bows + TNT blasts + `16` piston clocks + `16` hopper chains | `20.00 TPS` (`26.1-29.4 ms`, `P99 58.4-62.6 ms`, wire RTT `P99 38.5-43.5 ms`) |
| **Stage 3 Chaos** | `720`-frame `LSHD` wire fuzzing, seam ping-pong handoffs, live `SIGKILL` mid-swarm failover, and `0x22` inventory/XP disk-wipe survival | `PASS` (no item/XP loss or corruption across failover) |

---

## 8. `Gate 10`: Native SIMD & GPU Promotion Discipline

Native C11 and OpenCL/Vulkan offloads incur FFM marshalling and PCIe transfer overhead that can outweigh compute savings compared to C2-compiled Java.

GoldLeaf enforces a mechanical admission bar (`REQ-GL-COMP-005`):
- **Native C11 SIMD micro-kernels:** Must prove **`>= 2.0x` warmed post-C2 speedup** or **`>= 50%` allocation reduction** with bit-exact parity against Java Tier-0 fallback.
- **Codec and GPU offloads:** Must prove **`>= 1.15x` warmed end-to-end speedup** (including all DMA/marshalling overhead) with JaCoCo disabled.

Examples of this gate applied in [`SCORECARD.md`](./SCORECARD.md):
- **Promoted (`true`):** Native `libdeflate` FFM (**`2.39x`**), OpenCL GPU tracker broad-phase (**`24.40x`** on RTX 3090).
- **Opt-in (`false`, passes `>= 1.15x`):** Fused fire-and-forget `GpuChunkWirePipeline` (**`8.62x-11.40x`** vs. C11 AVX2+wire, **`25.59x-26.68x`** vs. Java).
- **Rejected / Superseded (`false`):** Older synchronous `int[4096]` round-trip GPU `Anti-Xray` (**`0.55x`**, slower than AVX2 CPU) and synchronous GPU `PathType` (**`1.08x`**, below `1.15x`). Both remain disabled and documented publicly.

---

## 9. OS-RAM OOM Envelopes, Mixed Survival & Controlled Falsification

Additional harnesses test fixed OS-RAM limits, mixed survival workloads, and single-variable architectural hypotheses (full script index in [`TEST_PROCEDURES_CATALOG.md`](./TEST_PROCEDURES_CATALOG.md)):

- **4 GiB OS-RAM OOM Envelope (`bench_goldleaf_4g_oom_envelope.py`, `goldleaf-ADR-037`):** Enforces a `4 GiB` total process RAM ceiling (`--ram-limit 4G`) across `vd=16`, `vd=24`, and `8`-region ramps. Within the same `4 GiB` total envelope, Stock Paper and Stock Folia receive the full non-overhead heap budget (`-Xmx3328m`, **`+256 MiB` more Java heap** than GoldLeaf CPU) while GoldLeaf reserves off-heap slab headroom. Runs classify exact collapse modes (`OutOfMemoryError`, G1 `To-space exhausted` / Full-GC death spiral, watchdog stall, or player drop).
- **Persona-Driven Mixed-Activity Survival (`bench_goldleaf_mixed_survival.py`):** Drives survival settlements, hopper sorters, mob farms, night combat, explorers, session churn, and periodic `save-all` flushes across Paper, Folia, Pumpkin, and GoldLeaf (CPU/GPU) under `4G` and `8G` RAM budgets, exercising live chunk, entity, and persistence workloads.
- **Controlled Falsification Experiments (`bench_adr053_experiments.py`, `bench_goldleaf_questions_ab.py`):** Isolates single variables (equal-`-Xmx` vs. `vram-chunk-tier`, `60 s` JFR CPU/allocation attribution, G1 Aikar vs. G1 Tuned vs. ZGC tenuring matrices, shared-broadcast threshold sweeps, and repeated parity trials) so GC, heap-budget, and GPU effects are measured separately.
- **Unified Alpha 4-Axis Qualification Gate (`goldleaf_alpha_verify.py`):** Binds static/bytecode self-audit (`Axis A`), multi-seed Folia & Paper-vs-GoldLeaf S2C packet differential fuzzing (`Axis B`), multi-process leak-slope soak + mid-autosave `SIGKILL` recovery (`Axis C`), and single-JAR scorecard provenance (`Axis D`) to one SHA-256 artifact (`REQ-GL-OPS-009`).
