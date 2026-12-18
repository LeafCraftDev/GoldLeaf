# GoldLeaf Benchmark, Parity & Stress Testing Methodology

This document specifies **exactly how** GoldLeaf's published performance, memory, storage, security, and vanilla-parity numbers in [`SCORECARD.md`](./SCORECARD.md) and [`../ROADMAP.md`](../ROADMAP.md) are measured, what variables are held constant, and why each metric is defined the way it is.

If a claim cannot be explained down to the exact measurement boundary, OS counter, and failure condition, it does not belong in GoldLeaf's documentation.

---

## 1. Provenance, Freshness & Control-Variable Rules (`goldleaf-ADR-019`)

Every multi-fork or release-qualification benchmark enforces four strict rules before a result is allowed into a scorecard:

1. **Identical controlled inputs across compared servers:** Same Minecraft version (`26.3`), same OpenJDK build (`25`), same `-Xms`/`-Xmx` heap and GC flags, same world seed (`20260601` for `m6-scorecard-v2`, `42424242` for Chunky 10k), same `view-distance` and `simulation-distance`, same host CPU/RAM/NVMe, and same bot/workload schedule.
2. **Cryptographic & hardware provenance header:** Every machine-readable JSON report records exact Git commit SHAs, server JAR SHA-256, `libgoldleaf_native.so` SHA-256, exact `java -version`, CPU model, physical/logical core count, RAM, GPU, and active config digest.
3. **Fail-closed artifact freshness (`S-004`):** Aggregators verify that every parsed metric/log timestamp is strictly newer than the tested server JAR's modification time and that the JAR SHA-256 matches across all stages. Missing metrics, server crashes, watchdog stalls, or incomplete `/stop` drains abort the run with a non-zero exit code—never emitting a partial "PASS" table.
4. **Zero profiler distortion during timing runs:** Throughput and latency benchmarks run **without** JaCoCo bytecode instrumentation or invasive tracing profilers attached so both baseline and optimized arms reflect uninstrumented C2 JIT execution.

> **Repo-location & portability note:** The portable, zero-hardcoded-path third-party verification kit lives directly in this repository at [`../../benchmarks/verify_goldleaf.py`](../../benchmarks/verify_goldleaf.py). Full multi-fork, soak, falsification, Paper-compat gauntlet, and multi-shard orchestration suites live in the parent LeafCraft monorepo alongside `Quicksilver`, `LeafFuzz`, `LeafAnvil`, and `LeafSleuth`; every procedure is cataloged in [`TEST_PROCEDURES_CATALOG.md`](./TEST_PROCEDURES_CATALOG.md) and audited for external portability in [`BENCHMARK_PORTABILITY_AUDIT.md`](./BENCHMARK_PORTABILITY_AUDIT.md).

---

## 2. Tick Performance: Why We Measure P50/P95/P99 MSPT + External Wire RTT (Not Just TPS)

**The misconception:** Showing `TPS: 20.0, 20.0, 20.0` proves a server is lag-free.

**The reality:** Minecraft ticks once every `50.0 ms`. A server averaging `48 ms/tick` with periodic `140 ms` GC pauses or chunk-save stalls still reports near-`20.0 TPS` on rolling averages while players experience rubber-banding, broken block-breaks, and missed hits. Furthermore, a server can appear fast internally while choking its Netty I/O threads.

**How GoldLeaf measures tick and network responsiveness:**
- **Internal tick distribution:** Direct `TickRegionScheduler` `rawData()` histograms reporting **average MSPT** plus **P50, P95, and P99 worst-region MSPT** across steady-state windows (`>= 60 s`).
- **Sustainable population gate (`Metric 1`):** `+25`-bot step ramps across `8` regions with real movement, survival mobs, and active vehicles (`minecart`/`boat`), holding `>= 60 s` per step. A step passes **only** when `TPS == 20.0`, **`P95 <= 45 ms`**, **`P99 <= 50 ms`**, and **`0` bot disconnects**.
- **External client-wire RTT (`Metric 2`):** An external headless protocol client (`scripts/mc_bot_swarm.c` / Protocol 777) measures round-trip wire latency (`P50 / P95 / P99`) across keepalive / ping (`0x26`/`0x3F`) packets from outside the JVM. This catches Netty event-loop saturation, packet queue stalls, and proxy overhead that internal server timers cannot see.

---

## 3. CPU Efficiency: Process-Tree Accounting Under `taskset` Pinning

**The misconception:** Reporting only main-thread MSPT hides background thread burn (Netty, async chunk workers, GC threads, native SIMD threads, or proxy processes).

**How GoldLeaf measures true CPU cost (`Metric 3`):**
- The server is pinned to exact core budgets (`1, 2, 4, 8, 16` cores) via Linux `taskset`.
- CPU time is read directly from Linux **`/proc/<pid>/stat`** summed across the **entire process tree** (server JVM + all native/GC/Netty threads + `Quicksilver` proxy when clustered).
- Efficiency is reported in two normalized units at `20.0 TPS`:
  - **`CPU-ms / (player * tick)`** — total process-tree CPU milliseconds spent per player per game tick.
  - **`players / used core`** — how many live `20.0 TPS` players each consumed physical core sustains.

---

## 4. Memory: Kernel `PSS` vs. `-Xmx` Heap Lies

**The misconception:** Comparing `-Xmx` flags or in-JVM `Runtime.totalMemory()` ignores off-heap memory (`ByteBuf` direct memory, FFM arenas, native `.so` allocations, mmap region files, JVM metaspace/code cache, and sidecar proxies).

**How GoldLeaf measures real memory residency (`Metric 4`):**
- Memory is read from Linux **`/proc/<pid>/smaps_rollup` `PSS` (Proportional Set Size)** across the entire process tree. `PSS` accounts for private dirty pages plus a proportional share of shared libraries, capturing **JVM heap + metaspace + direct buffers + native FFM off-heap slabs + mapped pages**.
- Three separate memory regimes are measured:
  1. **Active marginal slope (`MiB / player`):** Linear regression of process-tree `PSS` across player counts at `view-distance` `10`, `16`, and `24` (requiring `R^2 >= 0.92` on the `ADR-045` Gate 4A slope check).
  2. **Tight-heap floor (`-Xmx1G` at `vd=16`):** Steady-state RSS/PSS, post-disconnect `RSS - NMT` retention, and max GC pause duration compared against Stock Folia under identical `-Xmx1G`.
  3. **Post-leave resting `PSS`:** Measured `10 s` and `5 min` after all players disconnect—specifically catching memory leaks, uncollected chunk/entity graphs, and retained off-heap pools (and measuring CRIU wake-proxy resting PSS separately as an opt-in prototype).

---

## 5. Storage, Reload Throughput & Real-SSD Write Amplification (`WAF`)

**The misconception:** Testing chunk storage on synthetic empty chunks, ignoring OS page cache (measuring RAM copies instead of NVMe I/O), or ignoring SSD wear caused by rewriting entire headers/files on every autosave.

**How GoldLeaf tests `.lca` vs. `.mca` and `.pump` (`Metrics 5 & 6`):**
- **Real terrain corpus:** `4,096` real Overworld chunks (`r.0.0` through `r.-1.-1`) generated from identical seeds, plus full Chunky `10k` worlds (`seed 42424242`).
- **Four distinct storage latencies measured separately:**
  1. On-disk footprint (`bytes / chunk`).
  2. Warm full-chunk read latency (`us / chunk`) and verified zero-heap-copy activation.
  3. Single-section probe latency (`us / chunk`).
  4. Multi-threaded (`1T` and `4T`) CoW gather-write latency for 1-dirty-section and all-clean saves.
- **Cold vs. warm reload distinction:** Cold reload tests explicitly separate disk-backed reload from warm memory/page-cache reload (and flight tests verify `vd=16` lookahead depth and `0.0%` chunk-wall / void rates at `48 b/s`).
- **10-minute live SSD Write Amplification (`WAF`):** Measured over a `604 s` live hot-chunk autosave workload (`20` autosave flushes, `192,192` block edits):
  - Physical bytes written read from kernel **`/proc/<pid>/io` `write_bytes`**.
  - `WAF = physical_write_bytes / logical_dirty_bytes` (`0.734x` measured).
  - Exact durability syscalls (`fdatasync`, `fsync`, `ftruncate`) counted via an `LD_PRELOAD` syscall shim / `strace -c` so per-flush `ftruncate` amplification cannot hide.
- **Zero lock-in & corruption survival:** Every `.lca` test verifies lossless `.mca -> .lca -> .mca --verify` chunk/NBT round-trip equivalence, **mid-autosave `SIGKILL`** crash recovery, and **1-bit pointer corruption injection** proving Hamming `(72,64)` `SEC-DED` automatic single-bit self-healing.

---

## 6. Vanilla Parity, Security & Real Plugin-Stack Testing

**The misconception:** "It booted with plugins loaded" or "my friends played on it for 20 minutes" proves vanilla and plugin compatibility.

**How GoldLeaf actually verifies parity and safety (`Metrics 7 & 8`):**

### 6.1 Default-Config 3-Dimension Technical Farm A/B Gate
Run under **default out-of-the-box configs** (zero custom tuning overrides, upstream `paper-world-defaults.yml` and `spigot.yml` untouched) comparing GoldLeaf against upstream Paper/Folia on `6` technical farms across Overworld, Nether, and End:
- Verifies redstone update ordering, comparator clocks, multi-stage hopper chains, item sorters, piston/flying-machine circuits, iron-golem/villager restocking, mob-farm spawn rates, and portal/raid mechanics exhibit **zero silent throttling**.

### 6.2 Production 8-Plugin Paper Stack + `GrimAC` Anti-Cheat Gate
Tests `9` loaded plugins (`LuckPerms`, `WorldGuard`, `WorldEdit`, `EssentialsX`, `CoreProtect`, `Vault`, `GrimAC`, `LeafRTP`, plus workload harness) under **`150` live vanilla-physics bots**, both standalone and behind `Quicksilver`:
- Pass criteria require **`9/9` plugins enabled**, **`20.00 TPS`**, **`0` fatal errors**, and **`0` `GrimAC` false flags**.
- Anti-cheat testing is critical because subtle tick-order, teleport, velocity, or region-handoff bugs immediately trigger `GrimAC` movement/simulation violations even when server logs look clean.

### 6.3 Server-Authoritative Security Exploit Gate
Automated external exploit probes verify server-side rejection of:
1. `+10,000`-block illegal teleport packets.
2. Obsidian wall `Phase` movement exploits.
3. `100`-block `NoFall` damage-bypass exploits.
All `3/3` must be rejected server-side (`SCORECARD.md` Metric 7).

### 6.4 Paper-vs-GoldLeaf Differential Packet Fuzzing & Bytecode FP/FN Ratchet
- **Plugin bytecode preflight calibration:** Tested against a ground-truth suite of `35` JARs (plus `54` retail Bukkit/Paper/Folia plugins) enforcing **`FN == 0`** (no unsafe `Unsafe`/NMS/raw-`.mca` plugin slips through) and **`FP == 0`** (no clean plugin falsely flagged).
- **Decoded S2C Play packet differential fuzzing:** Runs identical player/plugin command workloads against Stock Paper `26.3` and GoldLeaf `26.3`, decoding Server-to-Client Play packets and asserting `0` GoldLeaf-only exceptions or protocol desyncs (`EssentialsX`, `FancyNpcs`, `FancyHolograms`, `Towny`, `voicechat`, `Skript`, `BentoBox`).

---

## 7. Adversarial Anarchy Stress & Chaos Scenarios (`S1–S6` & Pillar 3)

Real Minecraft servers fail under **concentrated hotspots and malicious entity spam**, not evenly spaced peaceful players. GoldLeaf's adversarial suite (`S1–S6`) intentionally tests worst-case single-region and cluster failure modes:

| Scenario | What It Actually Stresses | Pass / Honest Status |
| :--- | :--- | :--- |
| **`S1`** | `200p` and `400p` **moving and churning** inside a single spawn hotspot | `200p`: `20.00 TPS` (`P99 39.1–44.2 ms`); `400p`: `19.52–19.73 TPS` (`P99 94.8–96.2 ms`, single-region moving ceiling sits near `400p`) |
| **`S2a / S2b`** | Dupe-storm `100k`–`225k` shulkers (`S2a`) and `50k` item stacks (`S2b`) | `19.80–20.00 TPS` (`3.00–3.97 ms`, `100%` tickless dormancy) |
| **`S2c`** | `10k` and `50k` hard-colliding boats, minecarts, and XP orbs | `10k`: `19.87 TPS` (`28.50 ms`); **`50k` open ceiling**: `1.36 TPS` (`699.5 ms`) during initial 40-tick settle prior to dormancy |
| **`S2d`** | `1,500` active survival mobs in one hotspot | `20.00 TPS` (`14.32 ms`) |
| **`S3`** | Peak composite: `400` moving players + `50,000` mixed entities in one region | **Open single-region ceiling**: `10.01 TPS` (`99.06 ms`, flat profile dominated by vanilla physics of overlapping items/boats + `362` live players) |
| **`S4`** | Concurrent `400` spawn players + `200` uncached worldgen flyers | `19.76–19.78 TPS` (`47.36–48.34 ms`, live terrain generation) |
| **`S5b`** | Single-spawn split across **`4` GoldLeaf shards** behind `Quicksilver` (`400p / 800p / 1,000–1,200p`) | `19.73–20.01 TPS`, `startConfigCount == 0` (zero loading screens), `80–82x` proxy entity fan-out; single proxy saturates near `~1,000–1,100p` |
| **`S6`** | Live gameplay hotspot: `250` players doing PvP + bows + TNT blasts + `16` piston clocks + `16` hopper chains | `20.00 TPS` (`26.1–29.4 ms`, `P99 58.4–62.6 ms`, wire RTT `P99 38.5–43.5 ms`) |
| **Pillar 3 Chaos** | `720`-frame `LSHD` wire fuzzing, seam ping-pong handoffs, live `SIGKILL` mid-swarm failover, and `0x22` inventory/XP disk-wipe survival | `PASS` (zero item/XP loss or corruption across failover) |

---

## 8. `Gate 10`: Native SIMD & GPU Promotion Discipline

Writing C11 or OpenCL/Vulkan code does **not** automatically make Minecraft faster—JNI/FFM marshalling and PCIe round-trips routinely make naive offloads *slower* than C2-compiled Java.

GoldLeaf enforces a mechanical admission bar (`REQ-GL-COMP-005`):
- **Native C11 SIMD micro-kernels:** Must prove **`>= 2.0x` warmed post-C2 speedup** or **`>= 50%` allocation reduction** with bit-exact parity against Java Tier-0 fallback.
- **Codec and GPU offloads:** Must prove **`>= 1.15x` warmed end-to-end speedup** (including all DMA/marshalling overhead) with JaCoCo disabled.

Examples of this gate working honestly in [`SCORECARD.md`](./SCORECARD.md):
- **Promoted (`true`):** Native `libdeflate` FFM (**`2.39x`**), OpenCL GPU tracker broad-phase (**`24.40x`** on RTX 3090).
- **Opt-in (`false`, passes `>= 1.15x`):** Fused fire-and-forget `GpuChunkWirePipeline` (**`8.62x–11.40x`** vs. C11 AVX2+wire, **`25.59x–26.68x`** vs. Java).
- **Rejected / Superseded (`false`):** Older synchronous `int[4096]` round-trip GPU `Anti-Xray` (**`0.55x`** — slower than AVX2 CPU) and synchronous GPU `PathType` (**`1.08x`** — below `1.15x`). Both were kept disabled and documented publicly rather than hidden.

---

## 9. Strict OS-RAM OOM Envelopes, Mixed Survival & Controlled Falsification

Beyond isolated throughput runs, GoldLeaf validates real hosting constraints and tests its own architectural hypotheses against falsification harnesses (full script index in [`TEST_PROCEDURES_CATALOG.md`](./TEST_PROCEDURES_CATALOG.md)):

- **Strict OS-RAM OOM Envelope (`bench_goldleaf_4g_oom_envelope.py`, `goldleaf-ADR-037`):** Enforces a hard `4 GiB` total process RAM ceiling (`--ram-limit 4G`) across `vd=16`, `vd=24`, and `8`-region ramps. To prevent unfairly handicapping upstream baselines, Stock Paper and Stock Folia receive the full non-overhead heap budget (`-Xmx3328m`, **`+256 MiB` more Java heap** than GoldLeaf CPU) while GoldLeaf reserves off-heap slab headroom within the same `4 GiB` total envelope. Runs classify exact collapse modes (`OutOfMemoryError`, G1 `To-space exhausted` / Full-GC death spiral, watchdog stall, or player drop).
- **Persona-Driven Mixed-Activity Survival (`bench_goldleaf_mixed_survival.py`):** Drives realistic survival settlements, hopper sorters, mob farms, night combat, explorers, session churn, and periodic `save-all` flushes across Paper, Folia, Pumpkin, and GoldLeaf (CPU/GPU) under `4G` and `8G` RAM budgets so optimizations cannot cheat by assuming empty flat worlds or idle bots.
- **Controlled Falsification Experiments (`bench_adr053_experiments.py`, `bench_goldleaf_questions_ab.py`):** Isolates single variables (equal-`-Xmx` vs. `vram-chunk-tier`, `60 s` JFR CPU/allocation attribution, G1 Aikar vs. G1 Tuned vs. ZGC tenuring matrices, shared-broadcast threshold sweeps, and repeated parity trials) so GC, heap-budget, and GPU effects are never conflated.
- **Unified Alpha 4-Axis Bug-Hunting Gate (`goldleaf_alpha_verify.py`):** Binds static/bytecode self-audit (`Axis A`), multi-seed Folia & Paper-vs-GoldLeaf S2C packet differential fuzzing (`Axis B`), multi-process leak-slope soak + mid-autosave `SIGKILL` recovery (`Axis C`), and strict single-JAR scorecard provenance (`Axis D`) to one SHA-256 artifact (`REQ-GL-OPS-009`).
