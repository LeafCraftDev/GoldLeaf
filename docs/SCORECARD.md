# GoldLeaf + Quicksilver Milestone 6 Barbell Scorecard

> **Release CI Gate:** `PASS` | **Schema:** `m6-scorecard-v1` | **Generated (UTC):** `2026-12-12T01:53:40.163757+00:00`

## Provenance (`goldleaf-ADR-019`)

| Field | Value |
|---|---|
| Monorepo / GoldLeaf / Quicksilver Git SHA | `ad1c8f078121` / `bfcc91924eee` / `294985bfc0bc` |
| Runtime | `openjdk version "25.0.5.1" 2026-11-17` |
| Hardware Envelope | `AMD Ryzen 9 3900X 12-Core Processor` (`24` cores, `62.7` GiB RAM, GPU: `NVIDIA GeForce RTX 3090, 24576 MiB`) |
| World Seed / Topology Digest | `20260601` / `b5c750b9e7920580` |
| `GoldLeaf` JAR SHA-256 | `a730dbefe565f5a568a0bef0...` |
| `Quicksilver` JAR SHA-256 | `0fda05f3214732b12bc58662...` |
| `LeafFuzz` JAR SHA-256 | `a3de542658067fa77633a939...` |
| `libgoldleaf_native.so` SHA-256 | `df729f1efeb53ce9352d8989...` |
| Artifact Freshness Verified (`S-004`) | `True` |

## Milestone 6.1 & 6.2 Mechanical `Gate 10` Results (`>= 1.15x` Promotion Discipline)

| Kernel / Subsystem | CPU / Baseline | Native / GPU | Speedup | Default Status |
|---|---:|---:|---:|---|
| Milestone 6.1 — Native `libdeflate` FFM vs. JDK `Deflater` (32 KiB x 400, level 4) | `232.99 ms` | `95.32 ms` | **`2.44x`** | **PROMOTED (`true`)** |
| Milestone 6.2 — `goldleaf:tracker_broadphase_pairs` (2000x500 = 1M pairs x 30, RTX 3090) | `153.05 ms` | `4.44 ms` | **`34.46x`** | **PROMOTED (`true`)** |
| Milestone 6.2 — `goldleaf:bake_static_pathtype_batch` (64 sec x 40, RTX 3090) | `6.57 ms` | `36.89 ms` | **`0.18x`** | Opt-in (`false`, PCIe > CPU) |
| Milestone 6.2 — `goldleaf:obfuscate_sections_batch` (64 sec x 20, RTX 3090 vs AVX2) | `16.46 ms` | `109.78 ms` | **`0.15x`** | Opt-in (`false`, PCIe > CPU) |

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

- **Stage Status:** `PASS` | **Native `ASan`/`UBSan`/`LSan`:** `PASS` | **M6 Unit & Gate 10:** `PASS` | **Quicksilver Fan-Out Unit:** `PASS` | **3-Dim 6-Farm A/B:** `PASS`

| Capability | GoldLeaf + Quicksilver (26.3 / JDK 25) | Rust Rewrites (FerrumC / Valence / Pumpkin) | Category |
|---|---|---|---|
| Paper / Folia Plugin Ecosystem (Bukkit/Paper API) | Full Paper/Folia API + bytecode Folia preflight | None / incompatible (custom APIs only) | **Win** |
| Vanilla Survival, Redstone & 3-Dim Technical Mob Farms | 100% vanilla NMS + 6-farm 3-dim A/B parity gate | Partial (redstone, mob AI, Nether/End farms incomplete) | **Win** |
| Seamless Multi-Node Single-World Sharding (Zero Loading Screens) | Live LSHD v1 + Quicksilver stay-in-play swap (startConfigCount=0) | Single-process or experimental proxies (no vanilla cluster parity) | **Win** |
| World Storage & Native Compute (C11/AVX2/AVX-512/NEON + OpenCL/Vulkan GPU + .lca) | .lca Mode A (-53..61% disk), AVX2/AVX-512/NEON SIMD, libdeflate FFM (2.44x), GPU tracker (34.46x), GPU worldgen (1,765 cps) | Native Rust CPU; no OpenCL/Vulkan GPU worldgen or broad-phase offload | **Win** |
| Idle Baseline Memory Floor (0 players) | ~550-720 MiB RSS (-Xmx1G JVM + metaspace floor; -47.6% vs Stock Folia) | ~40-120 MiB RSS (no JVM runtime overhead) | **Remaining Gap** |
| Cold Process Startup Latency (First Boot) | ~2.27s warm Leyden AOT / ~5-7s cold JVM classloading | <0.3s native binary startup | **Remaining Gap** |
| ARM64 (`linux-aarch64` NEON / `SDOT`) Support | Bundled in JAR & QEMU-verified bit-exact (`cortex-a53` / `max`; physical SBC optional) | Compiles natively to aarch64 out of the box | **Win** |
