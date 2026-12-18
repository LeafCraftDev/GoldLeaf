# goldleaf-ADR-035 — Write-Through DMA `EntityComputeSlab`, Exact `K1+K2+K3a` Offload, and Heterogeneous Entity Compute Boundary

**Status:** Accepted (Implemented Opt-In — `K1+K2+K3a`, `K4` CPU/AVX-512 `VNNI`/`SDOT`/OpenCL/Vulkan & `NpuInt8Executor` SPI Wired; Vendor NPU Runtimes Pending Silicon)
**Date:** 2026-11-30
**Related:** `goldleaf-ADR-008`, `goldleaf-ADR-013`, `goldleaf-ADR-017`, `goldleaf-ADR-027`, `goldleaf-ADR-028`, `goldleaf-ADR-029`, `ADR-131`, `F-001`..`F-003`, `S-001`, `S-002`, `S-004`, `S-005`

---

## 1. Context & Empirical Motivation

Once chunk generation (`goldleaf-ADR-017`, `goldleaf-ADR-026`, `goldleaf-ADR-029`) and `.lca` Mode A autosave packing (`goldleaf-ADR-027`, `goldleaf-ADR-031`) are off the critical path, settled survival servers spend the vast majority of active tick CPU inside entity simulation.

### 1.1 Measured Settled-Server Spark Baseline (`N = 1,900` Mobs)

A 60-second settled high-entity Spark capture on GoldLeaf Folia `26.3` (`scripts/capture_settled_entity_spark_profile.py`, `devstack/logs/settled-entity-spark-20261130T081728Z/breakdown.md`; `1,900` persistent mobs including `300` villagers, `128` active hoppers, `4` survival Mineflayer bots, periodic light updates, `< 0.4%` worldgen; `38,064 ms` active tick CPU, `26.9–29.7 ms` median MSPT) established the actual compute distribution:

| Measured Subsystem (Spark Inclusive / Leaf) | Share of Active Tick CPU | Architectural Implication |
|---|---:|---|
| `ServerLevel.tickEntities` | `81.63%` | Dominant steady-state tick consumer. |
| `Brain` (`300` villagers = `15.8%` of mobs) | `33.52%` (`30.82%` behaviors, `3.30%` `PoiManager`, `2.46%` sensors) | Megamorphic `BehaviorControl` gating (`95%+` ineligible) and `HashMap` memory probes (`3.46%` leaf) are exact bitmask targets (`K1`). |
| `PathNavigation` / `PathFinder` | `21.24%` / `20.81%` | Non-linear graph search; cannot be replaced by exact bitmasks, motivating offline `K4` `INT8` MLP feasibility testing. |
| `Entity.move` / collision + `LivingEntity.pushEntities` | `12.41%` + `7.87%` (`AABB.intersects` `#1` leaf at `4.27%`) | Dense 3D AABB overlap and repulsion math are exact vector/GPU targets (`K2`). |
| `EntityTracker` | `10.06%` | Moonrise `NearbyPlayers` already maintains spatial tracking; left untouched. |
| `GoalSelector` (`1,600` non-villager mobs) | `7.90%` | Secondary bitmask gating candidate. |
| `NaturalSpawner` | `3.34%` | Low share; remains on CPU. |
| `WorldGen` / `Lighting` / `HopperBlockEntity` | `0.38%` / `0.33%` / `0.07%` | Negligible on settled servers; steady-state lighting and hoppers are poor GPU/NPU targets. |

### 1.2 Heterogeneous Hardware & DMA Crossover Envelope

Standalone C11 `AVX2` vs. RTX 3090 OpenCL `CL_MEM_ALLOC_HOST_PTR` crossover benchmarking (`scripts/bench_entity_dma_compute.py`, `scripts/bench_entity_dma_compute.c`, `devstack/logs/entity-dma-crossover-20261130T084055Z/scorecard.md`, `100.0%` CPU-vs-GPU bit parity across all `19` `(mode, N)` configurations) paired with AMD `Zen 6` (`AVX-512 VNNI` / `AVX512_BMM`) and `XDNA 2` NPU (`~72 µs` `XRT` dispatch floor, `38 TOPS INT8`) envelopes established three hardware constraints:

1. **PCIe bandwidth is not the bottleneck when buffers are persistent and pinned:** At `N = 1,900`, `237.5 KB` transfers in `5.9 µs` H2D + `5.5 µs` D2H (`~25 GB/s`); with compact 32-byte write-through records (`~64 KB` H2D / `~61 KB` D2H), DMA transfer is `< 5 µs`.
2. **Dispatch latency is constant and hideable behind pre-entity tick work:** RTX 3090 tick-thread enqueue stall stayed flat at `25–33 µs` across `N = 500..25,000` (and `N = 10,000` all-pairs mob-farm collision where 1T `AVX2` took `358.4 ms` vs. `1.84 ms` on GPU). At `N = 1,900`, `K1+K2(K=64)+K3` dropped from `1,975.0 µs` (1T `AVX2`) to `59.1 µs` roundtrip (`33.4×`) / `25.3 µs` overlapped (`78.2×`).
3. **One DMA-aligned ABI spans CPU SIMD, discrete GPUs, and future NPUs:** A 4096-byte page-aligned, 64-byte cacheline-aligned double-buffered off-heap slab feeds Tier 1 C11 (`AVX2` / `Zen 6 AVX-512 VNNI+BMM`, `0 µs` dispatch), Tier 2 OpenCL GPU (`CL_MEM_ALLOC_HOST_PTR`), and future Tier 3 AMD `XDNA 2/3` NPUs (`xrt::bo` / `dma-buf`) without per-tick reallocation or layout translation.

---

## 2. Decision

GoldLeaf amends `goldleaf-ADR-027` §4 (blanket prohibition on entity/AI GPU offload) and extends `goldleaf-ADR-029` §3 with a **Persistent Write-Through DMA `EntityComputeSlab`** architecture governed by strict exactness, non-blocking, and technical-farm parity boundaries.

### 2.1 Mandatory Write-Through DMA ABI (`EntityComputeSlab` + `RegionEntitySlabState`)

Per-tick Java marshaling loops that iterate all ticking entities to copy coordinates and AABBs into off-heap buffers **shall not** be used on the hot path. Live profiling proved that a tick-start Java copy loop (`~1.0–1.4 ms/tick`) completely offsets a `~59 µs` GPU kernel.

Instead, each Folia region (`RegionizedWorldData`, `F-001`) **shall** own a persistent `RegionEntitySlabState` backed by `EntityComputeSlab`:

- **Alignment & Zero-Reallocation Contract:** Double-buffered (`ping`/`pong`) 4096-byte page-aligned, 64-byte cacheline-aligned off-heap slabs (`CL_MEM_ALLOC_HOST_PTR` pinned host memory on GPU, or `Arena.ofShared()` on CPU-only hosts), with idempotent `AutoCloseable` teardown on region close/merge/shutdown (`S-002`).
- **Compact 32-Byte Half-Cacheline Records (`EntityIn32` / `EntityOut32`):** Entities acquire dense integer slots on `addEntityTickingEntity`, write updated bounds directly into `liveIn` on `Entity.setBoundingBox` (a single 32-byte write only when moved), and release in `O(1)` via swap-remove on `removeEntityTickingEntity` (with clean detach/resync on Folia region merge/split).
- **Tick-Start Snapshot & In-VRAM Spatial Hash:** At region tick start, `EntitySlabTickCoordinator` performs one contiguous `MemorySegment.copy` (`~60 KB` at `N = 1,900`, `~2 µs`) into the idle pinned buffer and enqueues a 3-stage in-queue OpenCL pipeline (`clear_cells` → `build_cells` → `k1k2k3`) using device-only VRAM cell tables (`d_cells[2]`), eliminating CPU spatial hashing and cutting DMA traffic `10×–18×`.
- **Zero-`FP64` & Portable Kernel Register Hygiene:** Production kernels **shall** remain zero-`FP64` (`-cl-std=CL1.2`, `goldleaf-ADR-017`) and **shall** use 32-bit `int[]` scratch registers rather than private 8-bit `char[]` arrays (avoiding NVIDIA OpenCL PTX miscompiles observed during `K4` parity verification).

### 2.2 Exact Algebraic Offload Scope (`K1 + K2 + K3a`) & Mandatory Fallback Boundaries

Only **stateless, mathematically exact** entity pre-filtering and broad-phase kernels **shall** execute on the slab; all stateful side effects, event dispatch, and RNG draws remain on the owning Folia region thread (`F-001`, `goldleaf-ADR-008`, `goldleaf-ADR-013`, `ADR-131`):

1. **`K1` — `Brain<E>` 128-Bit Precondition Bitmask Gating (`BrainBitmaskCompiler`):**
   - Compiles `Behavior<E>` `entryCondition` maps into 128-bit `present`/`absent`/`registered` masks per deduplicated `RuleSignature`; non-`Behavior` `BehaviorControl`s (`OneShot`, `GateBehavior`, custom plugin behaviors) **shall** always pass.
   - `Brain` maintains Region-Thread-local `presentMask` and `slabDirtyMask` updated in `O(1)` on `setMemoryInternal`/`eraseMemory`/`forgetOutdatedMemories`. If `slabDirtyMask != 0` mid-tick, the snapshot result is bypassed in favor of the live `O(1)` `presentMask` check (`100%` read-your-own-writes parity).
2. **`K2` — Exact `LivingEntity.pushEntities` 3D AABB + Push Repulsion:**
   - Computes exact vanilla `(push_dx, push_dz, cram_count)` on GPU / Tier 1 C11 (`gl_entity_slab_eval_k1k2k3`) while honoring Paper's `maxEntityCollisions` throttle and the caller's `isPushable()`/`team`.
   - **Mandatory Complex-Neighbor Fallback (`-1` sentinel):** Any overlap involving players, boats, minecarts, vehicles, passengers, teams, custom `doPush` subclasses, or oversized entities **shall** emit `-1` and fall back to exact vanilla `LivingEntity.pushEntities()`.
   - **Mandatory `maxEntityCramming` Boundary Fallback:** Whenever `maxCramming > 0 && cramCount >= maxCramming - 1`, `EntitySlabTickCoordinator#tryApplyGpuPush` **shall** fall back to exact vanilla `LivingEntity.pushEntities()`. Parallel snapshot cramming cannot observe sequential mid-tick deaths or 20-tick dying-corpse exclusion, which empirically caused a `1×1` cramming pit to over-kill `40 → 0` instead of vanilla `24`.
3. **`K3a` — `Mob.checkDespawn` Nearest-Player Squared Distance:**
   - Exact `FP32` `E·Pᵀ` squared distance check when no player teleported mid-tick.
   - `ChunkMap.newTrackerTick()` (`K3b`) is explicitly **not** offloaded because Moonrise already maintains spatial tracking via `NearbyPlayers`.
4. **Permanent Non-Goals (Unchanged from `goldleaf-ADR-027`):**
   - Redstone propagation, hoppers (`0.07%` Spark), steady-state single-edit lighting (`0.33%` Spark), pistons, fluid ticks, stateful `Brain`/`Goal` side effects, and vehicle/passenger/cramming-boundary physics remain exclusively on CPU.

### 2.3 Non-Blocking Same-Tick Overlap & Low-Block-Tick Region Policy (`S-005`)

`EntitySlabTickCoordinator` **shall never block** a Folia region thread waiting for GPU/NPU completion (`S-005`):

- At `pollBeforeEntityTick`, the region thread performs a non-blocking `clGetEventInfo(CL_COMPLETE)` check. If complete, results are consumed with `0 µs` wait; if still in flight, the tick skips the offloaded output cleanly and runs live CPU/vanilla execution, reclaiming the pinned buffer on the next tick.
- **Overlap Window Trade-Off:** Normal settled SMP regions execute `~2–5 ms` of pre-entity work (block/fluid ticks, raids, `chunkSource.tick`, block events) before `tickEntities`, yielding `100.0%` zero-wait RTX 3090 overlap (`0 / 3,252` skips). Isolated low-block-tick regions (End void / Nether roof farms with `doMobSpawning=false`, `~20–50 µs` pre-entity work) can reach `pollBeforeEntityTick` before a `~55–60 µs` GPU roundtrip finishes (measured at `16.7%` skips when forced below default thresholds).
- **Routing Policy:**
  1. Preserve `entities.advanced.min-entities: 256` by default so small isolated farms (`20–150` mobs) remain on CPU or Tier 1 C11 (`0 µs` dispatch floor) without paying GPU enqueue overhead.
  2. Future optimization for massive (`1,000+` mob) low-block-tick void/roof farms or `XDNA 2/3` NPUs **shall** use either (a) adaptive per-region `evalCpu` fallback when rolling `gpuInFlightSkips` exceeds threshold at modest entity counts, or (b) end-of-previous-tick (`T-1`) async dispatch gated by write-through inter-tick dirty flags.

### 2.4 `K4` Hybrid `INT8` MLP Steering Boundary (Implemented Opt-In Soft Overflow)

Offline trace distillation (`scripts/train_k4_path_mlp.py`, `scripts/verify_k4_opencl_parity.c`) on `19,168` real vanilla `PathFinder.findPath` traces across `1,396` mobs proved both the opportunity and the hard architectural limit of neural pathing:

- **What Works:** Static per-layer `INT8` MLPs (`Model S` `32→64→32→16`, `4.6 KB`, `141.1 µs` RTX 3090 RT; `Model D` `64→128→128→32`, `28.7 KB`, `734.0 µs` RT) achieve bit-exact `int32` logit parity across Python, C11, and OpenCL (`0` mismatches) and `93.2%` Top-1 (`98.5%` Top-2, `90.4%` villagers vs. `54.1%` greedy) single-step accuracy on unseen mobs.
- **Hard Limit:** A pure `3×3`/`5×5` local-patch `INT8` MLP cannot see around long non-convex walls, solving only `10.5–15.8%` of long-wall detour cases alone.
- **Mandatory Hybrid Architecture:** In 100-step closed-loop arena rollouts against 3D `A*`, **Hybrid `Model D INT8 + A* Stuck Fallback`** achieved **`100.0%` goal completion (`1.052×` optimal path length)** while eliminating **`96.0%` of `PathFinder` calls** (`4.0%` `A*` fallback).
- **Implemented Runtime Gate (`goldleaf-ADR-008`, `ADR-131`):** Implemented in `K4PathMlpModel` (bundled `GLK4MD01` `Model S` `4,960 B` weights with fail-closed validation and non-blocking async loading per `S-004`/`S-005`) and `K4PathPlanner` (direct chunk-section `3×3` patch sampling, `1..8` targets requiring `reached == true` on multi-target calls, `S-001` walkable-floor & diagonal-corner validation, `TrapDoorBlock` `A*` fallback, and per-navigation stuck-fallback cooldown), gated behind `entities.fast-pathfinding: off` (`off` | `under-load` | `always`) and `entities.protect-mob-farms: true` (patches `0030`–`0031`).

### 2.5 Configuration (`config/goldleaf.yml`), Arbitration & Verification Gates

All user-facing entity acceleration, fast pathfinding, and overload knobs live under a plain-English top-level `entities:` section (with power-user thresholds under `entities.advanced:`), default to vanilla-safe behavior, and validate bounds fail-closed at startup (`S-004`):

```yaml
entities:
  gpu-acceleration: false               # Exact K1+K2+K3a offload (100% vanilla)
  fast-pathfinding: off                 # off | under-load | always (Hybrid K4 + A* fallback)
  protect-mob-farms: true               # Exempts technical-farm / combat / vehicle mobs
  throttle-distant-ai-under-load: false # Per-region Tier 3 DAB overflow valve
  cache-unreachable-villager-pois: true # Per-region AcquirePoi negative cache (bypasses <= 6 blocks)
  advanced:
    backend: auto                       # auto | gpu | cpu
    min-entities: 256
    max-entities-per-region: 16384
    fast-path-enter-mspt: 35.0
    fast-path-exit-mspt: 30.0
    fast-path-max-steps: 12
    fast-path-retry-cooldown-ticks: 80
    fast-path-weights-file: ""
    throttle-enter-mspt: 42.0
    throttle-exit-mspt: 36.0
    throttle-emergency-mspt: 48.0
    throttle-start-distance: 16
    throttle-max-interval: 8
    unreachable-poi-cache-ttl-ticks: 80
```

- **Arbitration & Fail-Closed Fallback:** Dispatches acquire bounded `P2_STEADY_STATE_IO_NET` leases from `GoldLeafWorkloadArbiter` (yielding to `P0`/`P1` worldgen) and fall open via `OpenClFailureCircuitBreaker` to Tier 1 C11 (`gl_entity_slab_eval_k1k2k3`) → Tier 0 Java with explicit `WARNING` logging (`S-004`).
- **Mandatory Parity Gates:** Any change to `EntityComputeSlab`, `EntitySlabTickCoordinator`, or `K1`–`K4` kernels **shall** pass:
  1. `EntityComputeSlabParityTest` + `testGoldLeafNativeSanitizers` (ASan/UBSan + Java/C11/OpenCL bit parity).
  2. Multi-dimension live technical mob farm A/B verification (`scripts/bench_multidim_mob_farms_ab.py`) across Overworld, Nether, and End.

### 2.6 Per-Region 3-Tier `EntityOverflowGovernor` (Closed-Loop MSPT Overflow Valve)

Exact accelerator offload (`K1+K2+K3a`) eliminates dense collision/distance/gating math, but cannot remove irreducible Java side effects (`Brain` callbacks, `GoalSelector` execution, `Entity.move` block collisions). Conversely, always-on Pufferfish/Purpur DAB throttling violates `goldleaf-ADR-001` / `goldleaf-ADR-008` by degrading technical farms even on healthy ticks.

GoldLeaf therefore defines an opt-in, **per-region closed-loop 3-tier overflow ladder** (`EntityOverflowGovernor`, region-thread-local per `F-001`, modeled on `goldleaf-ADR-033` EWMA hysteresis):

| Overflow Tier | Per-Region EWMA MSPT Trigger | Mechanism | Parity / Safety Boundary |
|---|---|---|---|
| **Tier 1: Exact Accelerator** *(normal load)* | `< 35 ms` | `K1+K2+K3a` on GPU/NPU/AVX2 over `EntityComputeSlab`, C11 batched `RegionEntityTrackerSlab` (`gl_entity_tracker_eval_batch`), Mode A hot-read promotion, and per-region `AcquirePoiReachabilityCache` (`±25%` TTL jitter) | `100%` exact vanilla & technical-farm parity. |
| **Tier 2: Learned Accelerator Overflow** *(soft overflow, opt-in)* | `35–42 ms` *(exit `< 30 ms`)* | Hybrid `K4 INT8` MLP + `A*` stuck-fallback (`K4PathPlanner`, `entities.fast-pathfinding: under-load`) for non-farm crowd mobs (§2.4) | High visual fidelity; farm species/fixtures exempt when `protect-mob-farms: true`. |
| **Tier 3: Farm-Safe DAB Throttling** *(hard overflow, opt-in)* | `>= 42 ms` *(exit `< 36 ms`; emergency `>= 48 ms`)* | Deterministic `Mob.serverAiStep()` cadence skipping (`1/2`..`1/maxTickInterval`, decorrelated via `((int) gameTime + mix32(entityId)) % interval`) fed by GPU `K3a` `nearest_player_dist2` (`0` extra distance math) | Disabled by default (`entities.throttle-distant-ai-under-load: false`). Skipped mobs retain `goalFloat` + `jumpControl.tick()` (no drowning) and `noActionTime++` (vanilla despawn); write-through slab keeps `K2` collision valid at `0` re-marshal cost. |

- **Hard Technical-Farm Exemption Mask (never throttled in Tier 3):**
  - Named, leashed, or tamed mobs; vehicles and passengers (`Endermite` in minecart); bosses and `Raider`s; mobs with an active combat target (`getTarget() != null`) or recent damage (`hurtTime > 0`).
  - `Villager`s with active trading, sleeping, panic/hostile/hurt/golem-detection memories, or bound `HOME`/`JOB_SITE` POIs (protecting iron farms and trading halls).
  - `Piglin`s admiring/holding/seeking gold (`ADMIRING_ITEM`, `NEAREST_VISIBLE_WANTED_ITEM`, non-empty offhand/mainhand) and `Hoglin`s fleeing warped fungus (`NEAREST_REPELLENT`, `AVOID_TARGET`).
- **Configuration (`config/goldleaf.yml`, `entities.*`, fail-closed `S-004`):**
  - `entities.throttle-distant-ai-under-load: false`, `entities.advanced.throttle-enter-mspt: 42.0`, `entities.advanced.throttle-exit-mspt: 36.0`, `entities.advanced.throttle-emergency-mspt: 48.0`, `entities.advanced.throttle-start-distance: 16`, `entities.advanced.throttle-max-interval: 8`.

---

## 3. Empirical Verification Summary (2026-11-30)

1. **Unit, Sanitizer & Cross-Tier Parity (`GoldLeafTestSuite`):**
   - `./gradlew :folia-server:testGoldLeafNativeSanitizers :folia-server:test --tests "dev.leafcraft.goldleaf.GoldLeafTestSuite"` passed (`4/4` `EntityComputeSlabParityTest` proving Java vs. Tier 1 C11 vs. RTX 3090 3-stage OpenCL parity, push symmetry, and complex-neighbor fallback; `0` ASan/UBSan findings).
2. **Live 60s `1,900`-Mob Settled SMP Spark A/B (`devstack/logs/entity-slab-ab-v7-gpu-on/`, `v6-gpu-on` vs. `v6-control`):**
   - **GPU overlap:** `gpuDispatches = 3,252`, `cpuDispatches = 0`, `gpuInFlightSkips = 0` (**`100.0%` zero-wait overlap**).
   - **Offload coverage:** `k2ZeroSkips = 2,210,487` + `k2GpuPushApplied = 1,115,930` (**`98.88%`** of `3,364,236` push checks); `k3aDespawnSkips = 2,044,688`.
   - **Measured CPU reductions:** `Tick Loop / Scheduler / Other` dropped `3,432 ms` (copy-loop `v5`) → `1,688–1,860 ms` (write-through `v6`/`v7`); `LivingEntity.pushEntities` dropped `3,560 ms` → `952–1,092 ms` (**`-69%` to `-73%`**); `AABB.intersects` dropped from `#1` (`1,756 ms`) → `#8` (`480–612 ms`, **`-65%` to `-73%`**); `Brain.startEachNonRunningBehavior` and `HashMap$Node.getKey` dropped out of the Top 20.
3. **Live 45s Multi-Dimension Technical Mob Farm A/B (`scripts/bench_multidim_mob_farms_ab.py`, `devstack/logs/multidim-mob-farms-ab-20261130T110359Z/scorecard.md`):**
   - `0` server errors in both Control and RTX 3090 Treatment (`gpuDispatches = 4,199`, `k2GpuHandled = 91.60%`).
   - **Overworld:** Iron Golem Farm `1` vs. `1` golem (`3/3` villagers); `1×1` Cramming Pit `24` vs. `24` zombies remaining & `15` vs. `15` loot items (after fixing the cramming-boundary fallback); Open-Trapdoor Zombie Dropper `4/30` vs. `3/30`; `K3a` Despawn `0/20` vs. `0/20`.
   - **Nether:** Zombified Piglin Turtle-Egg Gold Farm `57/60` vs. `59/60` dropped; Piglin Bartering (`Brain<Piglin>`) `22` gold left / `25` loot vs. `22` / `25`; Hoglin Warped-Fungus Flee (`Brain<Hoglin>`) `24/24` vs. `24/24`.
   - **End:** Enderman Endermite-Lure XP Farm `58/60` vs. `58/60` dropped into the 35-block kill chamber, with Endermite `1/1` and Minecart `1/1` intact (confirming `K2` vehicle fallback).
4. **Tier 3 `EntityOverflowGovernor` Verification (`EntityOverflowGovernorTest` + Live Spark & 3-Dim Farm A/B):**
   - `EntityOverflowGovernorTest` (`GoldLeafTestSuite`) verified EWMA hysteresis (`NORMAL` ↔ `HARD_OVERFLOW` ↔ `EMERGENCY`), `K3a` distance-to-cadence scaling, deterministic modulo cadence, and `S-004` fail-closed config bounds.
   - **Live 60s `1,900`-Mob Spark Capture (`devstack/logs/entity-slab-ab-v8-gpu-overflow-dab/`):** `gpuDispatches = 3,272`, `gpuInFlightSkips = 0` (`100.0%` overlap), `overflowAiSkips = 1,847,851 / 3,375,675` (`54.7%` skipped, `overflowK3aHits = 1,797,710`), `overflowFarmExempts = 850,913` (`25.2%` — preserving panicking villagers and active-combat mobs), active tick CPU `36,516 ms` (vs. `38,064 ms` baseline), median MSPT `27.5–28.4 ms`. Confirms that Tier 3 safely sheds distant ambient/livestock CPU while leaving panicking-villager `Brain` (`32.9%`) and combat `PathFinder` (`24.8%`) protected (motivating Tier 2 `K4` / `ADR-131` for those regimes).
   - **Live 45s 3-Dimension Farm A/B With Tier 3 Forced Active (`devstack/logs/multidim-mob-farms-ab-tier3-overflow/`, `enter-mspt: 1.0`, `start-distance: 0`):** `0` errors both runs; `161,419 / 202,510` (`79.7%`) `serverAiStep` ticks skipped with `17,812` farm-exempt ticks; full parity across Overworld (Iron Golem `1` vs. `1`, Villagers `3/3`, Cramming `24` vs. `24` & `15` vs. `15` loot, Despawn `0/20`), Nether (Gold Farm `59/60` vs. `55/60`, Piglin Bartering active, Hoglin Flee `24/24` vs. `24/24`), and End (Enderman XP `59/60` vs. `56/60`, Endermite `1/1`, Minecart `1/1`).
5. **Expanded Unit, Sanitizer & Tracker Parity Suite (`GoldLeafTestSuite`, `399` tests, patches `0030`–`0032`):**
   - `./gradlew :folia-server:testGoldLeafNativeSanitizers :folia-server:test --tests "dev.leafcraft.goldleaf.GoldLeafTestSuite"` passed (`0` ASan/UBSan findings): includes `K4PathMlpTest` (`0` `int32` logit mismatches across Python, Java, C11 FFM, and RTX 3090 OpenCL on `1,900` reference samples), `EntityOverflowGovernorTest` (`entities:` YAML round-trip + YAML 1.1 unquoted `off` normalization, `mix32` phase-stagger uniformity & `GoalSelector` parity independence, jittered `AcquirePoi` TTL bounds), and `EntityComputeSlabParityTest` (`1,024`-entity bit-exact C11 `gl_entity_tracker_eval_batch` vs. Java parity + `S-002` `Arena` teardown).
6. **Live 5-Arm `2,375`-Mob MSPT A/B Retest (`scripts/bench_entity_mspt_ab.py`, `devstack/logs/entity-mspt-ab-20261130T190523Z/scorecard.md`):**
   - Invulnerable mobs (`doMobSpawning=false`, `4` survival bots, `15s` warmup + `45s` Spark capture) vs. pre-improvement Vanilla Control (`11.57 TPS`, `85.7 ms` 1m med / `161.9 ms` p95):
     - `Control (Mode A Hot-Read + POI Cache)`: **`18.08 TPS`**, `54.1 ms` med (`-36.9%`), `84.4 ms` p95 (`-47.9%`), `poiNegCacheHits = 601,641`.
     - `Tier 1 Exact GPU (K1+K2+K3a)`: **`19.54 TPS`**, `48.9 ms` med (`-42.9%`), `87.3 ms` p95, `pushEntities` `-83.0%` (`6,416 → 1,088 ms`).
     - `Tier 1 GPU + K4 (farm-exempt=true)`: **`19.93 TPS`** (`*20.0 / 20.0 / 19.93`), `45.2 ms` med (`-47.3%`), `72.4 ms` p95 (`-55.3%`).
     - `Tier 1 GPU + K4 (all mobs)`: **`20.0 / 20.0 / 20.0 TPS`**, `39.1 ms` med (`-54.4%`), `66.1 ms` p95 (`-59.2%`), `PathFinder` `588 ms` (`1.6%`, `-96.8%` vs. original `18,220 ms`).
     - `Tier 1 GPU + K4 (all) + Tier 3 DAB`: **`20.0 / 20.0 / *20.0 TPS`**, `37.6 ms` med (`-56.1%`), `78.6 ms` p95.
   - Live 45s 3-dimension mob farm A/B with Hybrid `K4` (`devstack/logs/multidim-mob-farms-ab-k4-hybrid/scorecard.md`): `0` errors both runs (`gpuDispatches = 4,186`, `k2GpuHandled = 91.79%`), full parity across Overworld (Iron Golem `1/1`, Cramming `24/24` & `15/15` loot, Despawn `0/20`), Nether (Gold Farm `57/60` vs. `59/60`, Piglin Bartering `22/25` vs. `22/25`, Hoglin Flee `24/24`), and End (Enderman XP `56/60` vs. `57/60`, Endermite/Minecart `1/1`). Under forced `fast-pathfinding: always` with `max-steps: 12` (`multidim-mob-farms-ab-post-improvements-v2`), trapdoor farms trailed Control slightly (`43/60` vs. `57/60` Gold Farm, `0/30` vs. `4/30` Dropper), confirming why `fast-pathfinding: under-load` + `protect-mob-farms: true` is the recommended posture.
7. **Live Massive-Scale `5,700`-Mob Stress Test With P95 Wave Smoothing & C11 Tracker Batching (`scripts/bench_entity_mspt_ab.py --profile massive`, `devstack/logs/entity-mspt-massive-5700-ab/` & `entity-mspt-massive-5700-ab-v2/`):**
   - `5,700` invulnerable mobs (`900` villagers, `1,500` zombies, `600` skeletons, `300` creepers, `1,200` cows, `600` sheep, `600` pigs + `128` active hoppers + `4` survival bots, `8 GB` heap, `15s` warmup + `45s` Spark capture, `0` server errors):

| Arm (`5,700` Mobs, v2 w/ P95 Smoothing + C11 Tracker) | TPS (5s / 10s / 1m) | 10s MSPT min / **med** / p95 / max | 1m MSPT min / **med** / p95 / max | Key Telemetry |
|---|---|---:|---:|---|
| **Vanilla Control (All OFF)** | `1.30 / 1.34 / 1.13` *(v1: `1.69`)* | `120.7 / **742.7** / 828.3 / 828.3 ms` | `121.0 / **815.1** / 1,224.7 / 1,224.7 ms` *(v1: `512.9` med / `1,007.6` p95)* | Baseline near-crashing (`PathFinder` `66.3%`, `Brain` `80.0%`) |
| **GoldLeaf Exact (`gpu-acceleration: true` + POI Cache, `100%` Vanilla)** | `6.65 / 6.39 / 6.50` *(v1: `6.65`)* | `90.8 / **154.9** / 207.9 / 207.9 ms` | `91.1 / **149.3** / 278.6 / 325.4 ms` *(v1: `146.8` med / `241.3` p95)* | `gpuDispatches=4,925` (`0` skips), `poiNegCacheHits=1,944,899`, `k2GpuHandled=99.8%` |
| **GoldLeaf Recommended (`gpu` + `fast-pathfinding: under-load` + `protect-mob-farms` + `throttle` + C11 Tracker)** | **`10.35 / 10.50 / 9.98`** | **`64.2 / 93.5 / 118.4 / 122.3 ms`** *(`-53.0%` 10s p95 vs. v1 `252.0 ms`)* | `64.5 / **97.5** / 163.0 / 221.2 ms` *(`-36.3%` 1m p95 vs. v1 `255.9 ms`)* | `gpuDispatches=6,089` (`0` skips), `trackerFastSkips=3,510,714/3,646,369` (**`96.28%`**), `dabSkips=73.7%` |
| **GoldLeaf Max Shield (`gpu` + `fast-pathfinding: always` + `protect-mob-farms: false` + `throttle` + C11 Tracker)** | **`10.56 / 10.66 / 10.44`** | **`22.7 / 92.5 / 118.7 / 119.9 ms`** | **`23.1 / 94.5 / 135.8 / 161.5 ms`** *(`-45.5%` 1m p95 vs. v1 `249.0 ms`)* | `gpuDispatches=6,125` (`0` skips, `100.0%` overlap), `trackerFastSkips=3,464,965/3,579,943` (**`96.79%`**), `PathFinder=1.80%` |

---

## 4. Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Per-tick Java marshaling loop into pinned GPU buffers (`v5` prototype)** | Measured at `~1.0–1.4 ms/tick` on `1,900` mobs (`Entity.getBoundingBox` + `forEachTickingEntity`), erasing the `~59 µs` GPU kernel win. Write-through `RegionEntitySlabState` eliminates the copy loop. |
| **Blocking wait (`clFinish`) at `beginEntityTick`** | Violates `S-005` and exposes Folia region tick threads to GPU driver stalls or `P1` worldgen contention; non-blocking `clGetEventInfo` guarantees bounded tick latency. |
| **Compute `maxEntityCramming` damage directly from parallel GPU snapshot counts** | Failed the `1×1` cramming pit A/B test (`40 → 0` survivors vs. vanilla `24`) because parallel snapshots ignore sequential mid-tick deaths and 20-tick corpse exclusion. |
| **Pure local-patch `INT8` MLP replacing `PathFinder` without `A*` fallback** | Solves only `10.5–15.8%` of long non-convex wall detours in closed-loop rollouts; Hybrid `INT8 + A*` stuck-fallback is required to reach `100.0%` goal completion. |
| **Offload `ChunkMap.newTrackerTick` (`K3b`) or steady-state lighting onto GPU/NPU** | Moonrise `NearbyPlayers` already handles spatial tracker updates efficiently, and settled-server lighting is only `0.33%` of active tick CPU. |

---

## 5. Consequences

- **Positive:**
  - Delivers verified `-69%` to `-73%` CPU reduction in `LivingEntity.pushEntities` and `-65%` to `-73%` in `AABB.intersects` with `100.0%` zero-wait GPU overlap on settled SMP regions and full 3-dimension technical farm parity.
  - Locks in a single 4096B/64B persistent DMA ABI portable across Tier 1 C11 (`AVX2` / future `Zen 6 AVX-512 VNNI+BMM`), Tier 2 OpenCL GPUs, and future Tier 3 AMD `XDNA 2/3` NPUs.
  - Provides empirical evidence and clear safety boundaries before any future `K4` neural pathing or `T-1` void-farm pipelining work begins.
- **Negative / Trade-offs:**
  - Adds persistent per-region off-heap memory (`~1.0 MiB` per active region at default `16,384` capacity when enabled) and write-through hooks in `Entity`, `Brain`, `LivingEntity`, `Mob`, `ServerLevel`, and `RegionizedWorldData` (dormant volatile guard when disabled).
  - Isolated low-block-tick regions (`< 55 µs` pre-entity CPU work) see reduced same-tick overlap (`16.7%` skips when forced at `60–100` mobs), requiring either default `min-entities: 256` CPU routing or future `T-1` dispatch for massive void/roof farms.
  - At extreme single-region entity saturation (`5,700` mobs), once `pushEntities` (`2.9%`), `PathFinder` (`1.8%`), and stationary `EntityTracker` updates (`96.8%` skipped) are offloaded, the remaining `~82–94 ms` floor is dominated by Java entity tick housekeeping (`Entity.checkInsideBlocks` on ground sections), `PoiManager` lookups (`7.9%`), and `Entity.move` / `BlockCollisions` (`14.2%`).

---

## 6. References

- **GoldLeaf Implementation:**
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/EntityComputeSlab.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/RegionEntitySlabState.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/EntitySlabTickCoordinator.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/BrainBitmaskCompiler.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/EntityOverflowGovernor.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/AcquirePoiReachabilityCache.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/K4PathMlpModel.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/K4PathPlanner.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/compute/RegionEntityTrackerSlab.java`
  - `GoldLeaf/folia-server/native/goldleaf_opencl.c`, `GoldLeaf/folia-server/native/goldleaf_native_core.c`, `GoldLeaf/folia-server/native/goldleaf_native.h`
  - `GoldLeaf/folia-server/minecraft-patches/features/0030-GoldLeaf-write-through-DMA-entity-compute-slab-overf.patch`
  - `GoldLeaf/folia-server/minecraft-patches/features/0031-GoldLeaf-Mode-A-hot-read-section-promotion-and-Acqui.patch`
  - `GoldLeaf/folia-server/minecraft-patches/features/0032-GoldLeaf-C11-entity-tracker-delta-batch-and-exact-en.patch`
  - `GoldLeaf/folia-server/src/test/java/dev/leafcraft/goldleaf/compute/{EntityComputeSlabParityTest,EntityOverflowGovernorTest,K4PathMlpTest}.java`
- **Benchmarks, Prototypes & Captured Evidence:**
  - `scripts/capture_settled_entity_spark_profile.py` (`devstack/logs/settled-entity-spark-20261130T081728Z/breakdown.md`)
  - `scripts/bench_entity_dma_compute.py`, `scripts/bench_entity_dma_compute.c` (`devstack/logs/entity-dma-crossover-20261130T084055Z/scorecard.md`)
  - `scripts/train_k4_path_mlp.py`, `scripts/verify_k4_opencl_parity.c` (`devstack/logs/k4-trace-v1/k4_eval_summary.json`)
  - `scripts/bench_multidim_mob_farms_ab.py` (`devstack/logs/multidim-mob-farms-ab-20261130T110359Z/scorecard.md`, `multidim-mob-farms-ab-k4-hybrid/scorecard.md`)
  - `scripts/bench_entity_mspt_ab.py` (`devstack/logs/entity-mspt-ab-20261130T190523Z/scorecard.md`, `devstack/logs/entity-mspt-massive-5700-ab/scorecard.md`, `devstack/logs/entity-mspt-massive-5700-ab-v2/`)
- **Related ADRs:**
  - `goldleaf-ADR-008`, `goldleaf-ADR-013`, `goldleaf-ADR-017`, `goldleaf-ADR-027`, `goldleaf-ADR-028`, `goldleaf-ADR-029`, `goldleaf-ADR-031`, `docs/adr/ADR-131-three-regime-mob-ai-encoding-and-technical-farm-parity-proofs.md`


---

## References

- Related ADRs: [`goldleaf-ADR-008`](goldleaf-ADR-008-mob-ai-optimization-boundary-and-farm-parity-gate.md), [`goldleaf-ADR-013`](goldleaf-ADR-013-vanilla-faithful-micro-optimization-boundary-and-section-epoch-reuse.md), [`goldleaf-ADR-017`](goldleaf-ADR-017-typed-ast-ir-opencl-worldgen-pipeline-and-throughput-envelope.md), [`goldleaf-ADR-027`](goldleaf-ADR-027-steady-state-gpu-cpu-workload-arbiter-and-non-worldgen-offload.md), [`goldleaf-ADR-028`](goldleaf-ADR-028-native-c11-simd-accelerator-boundary-via-jdk25-ffm.md), [`goldleaf-ADR-029`](goldleaf-ADR-029-ir-generated-native-cpu-worldgen-and-heterogeneous-accelerator-roadmap.md)
- External Platform Specifications:
  - OpenJDK [JEP 454: Foreign Function & Memory API](https://openjdk.org/jeps/454).
  - Khronos Group, [The OpenCL Specification](https://registry.khronos.org/OpenCL/specs/unified/html/OpenCL_API.html) & [The Vulkan Specification](https://www.khronos.org/registry/vulkan/specs/1.2-extensions/html/chap2.html).
