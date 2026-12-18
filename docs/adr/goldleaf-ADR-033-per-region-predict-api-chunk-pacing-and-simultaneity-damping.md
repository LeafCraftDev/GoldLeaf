# goldleaf-ADR-033 — Per-Region `predict-api` Closed-Loop Chunk Pacing, First-Tick Simultaneity Damping, and Multi-Player Water-Filling Fairness

**Status:** Accepted (Implemented)
**Date:** 2026-11-28

## Context

In live `120s` `VD=16` `8`-bot elytra generation benchmarks on a `4 GiB` heap (`scripts/bench_goldleaf_bot_chunks.py`), switching from G1GC to JDK 25 Generational ZGC (`-XX:+UseZGC -XX:SoftMaxHeapSize=3G`) eliminated stop-the-world GC safepoints and collapsed `goldleaf-gpu` Phase 1 generation Spark 1m MSPT (`med / p95 / max`) from `75.8 / 766.5 / 1,055.8 ms` to **`63.5 / 175.8 / 196.5 ms`** (`goldleaf-cpu`: `80.6 / 862.8 / 1,288.8 ms` -> **`70.4 / 250.5 / 316.7 ms`**).

Even with GC safepoints removed, sustained fresh generation still exhibits `> 50 ms` P95/max MSPT tails due to **GPU/CPU batch first-tick simultaneity** and **open-loop, MSPT-blind chunk admission**:

1. **Unbounded `tickingQueue` Promotion Wave (`RegionizedPlayerChunkLoader`):** Unlike `loadQueue`, `genQueue`, and `sendQueue` — which are governed by `StaggeredRateLimiter` — `RegionizedPlayerChunkLoader.PlayerChunkLoaderData#updateQueues` drains `this.tickingQueue` in an unbounded `while (!this.tickingQueue.isEmpty())` loop. When `WorldgenWaveCoalescer` completes a `16–64` chunk VRAM wave (or native AVX2 workers finish a frontier strip), `16–32` newly generated chunks promote from `GENERATED_TICKET_LEVEL` to `TICK_TICKET_LEVEL` on the exact same `50 ms` tick, detonating their first-tick `LevelTicks` (fresh fluid springs, `20–26%` of tick), `NaturalSpawner` (`15–16%`), and `Mob.tick` (`18–19%`) simultaneously.
2. **Static, MSPT-Blind Chunk-Task Drain Cutoff (`RegionizedTaskQueue`):** `RegionizedTaskQueue.RegionTaskQueueData#drainTasks()` applies a fixed `threading.max-chunk-task-drain-ms` (`12 ms`) elapsed-time cutoff to `chunkQueue` + `globalChunkTask`. It does not account for tick time already consumed before `drainTasks()` executes, nor does it predict whether the next `ChunkFullTask` will push the tick over its target deadline.
3. **Open-Loop Global `GoldLeafPredictPacer`:** `TelemetryAndServicesBootstrapRegistrar` feeds region tick durations into a global singleton `GoldLeafPredictPacer`, but discards the returned `AimdLimiter` lane budgets. Because pacing is neither closed-loop nor isolated per Folia region, a busy exploration region cannot dynamically damp its own chunk admission without affecting unrelated quiet regions.

Meanwhile, `api/predict-api` (Tier 1, zero external dependencies) already ships all required control primitives: `AimdLimiter`, `BudgetPacer`, `EwmaEstimator`, and `WaterFillingAllocator`.

## Decision

GoldLeaf **shall** close the chunk-pacing control loop **per Folia region** by embedding a region-owned `RegionChunkPacer` (`dev.leafcraft.goldleaf.scheduler.RegionChunkPacer`) on `TickRegions.TickRegionData` and wiring it into `TickRegions`, `RegionizedTaskQueue`, and `RegionizedPlayerChunkLoader`.

### 1. Region-Owned `RegionChunkPacer` Lifecycle (`TickRegions.TickRegionData`)

- Each `TickRegions.TickRegionData` **shall** own a `RegionChunkPacer` instance and track `currentTickStartNanos` on the owning region tick thread (`F-001`..`F-003`, zero locks, zero `ConcurrentHashMap` lookups).
- `TickRegions.ConcreteRegionTickHandle#tickRegion` **shall** invoke `regionChunkPacer.onTickStart(startTime)` at tick start and `regionChunkPacer.onTickEnd(System.nanoTime() - startTime, now)` at tick end.
- `RegionChunkPacer` **shall** drive a per-region `net.leaf.predict.AimdLimiter` configured for `50 ms` tick responsiveness:
  - Output scale in `[minScale, 1.0]` (default `[0.15, 1.0]`), target MSPT `threading.region-pacer-target-mspt-ms` (default `38.0 ms`), multiplicative decrease factor `0.75`, cooldown `250 ms`, recovery wait `1,000 ms`, recovery window `2,000 ms`.
  - When region MSPT stays below `targetMsptMs`, `aimdScale()` **shall** remain `1.0` and `isPacingActive()` **shall** return `false`, ensuring **zero throttling and zero per-tick allocation overhead** on healthy regions.
- **Region Split & Merge Semantics:**
  - `TickRegions.TickRegionData#split` **shall** propagate the parent region's `RegionChunkPacer` state (`aimdScale` and chunk-task `EwmaEstimator` mean) to child regions via `copyForSplit()` so flying players crossing region boundaries do not lose active pacing state.
  - `TickRegions.TickRegionData#mergeInto` **shall** merge state conservatively via `mergeConservativeFrom(other)`, retaining `Math.min(this.aimdScale, other.aimdScale)` and `Math.max(this.ewmaNanos, other.ewmaNanos)`.

### 2. First-Tick Simultaneity Damping (`tickingQueue`) & Visual Delivery Preservation

- `RegionizedPlayerChunkLoader.PlayerChunkLoaderData#updateQueues` **shall** enforce a per-tick cap (`pacedTickingCap`) on `tickingQueue` promotions (`GENERATED_TICKET_LEVEL -> TICK_TICKET_LEVEL`) whenever the owning region's `RegionChunkPacer` is actively pacing (`isPacingActive() == true`).
- Every player with ready chunks in `tickingQueue` **shall** be guaranteed at least `threading.region-pacer-min-ticking-promotions` (default `1`) promotion per tick for forward progress so no chunk can stall permanently.
- `sendQueue` visual chunk streaming **shall not** be throttled by `RegionChunkPacer`, preserving `0.0%` elytra walls and full visual horizon delivery while simulation activation ramps smoothly across ticks (`S-001` vanilla mechanics parity is strictly preserved).
- GPU `WorldgenWaveCoalescer` batching (`16–64` chunk VRAM waves) **shall** remain intact so GPU compute efficiency is preserved while region-tick admission is decoupled from wave completion.

### 3. Multi-Player Water-Filling Fairness (`WaterFillingAllocator` + `PlayerChunkPrioritySpi`)

- When `pacer.isPacingActive()` is `false` (healthy region), `RegionizedPlayerChunkLoader#tick()` **shall** bypass `WaterFillingAllocator` completely with zero temporary `Map` allocations.
- When `pacer.isPacingActive()` is `true`, `RegionizedPlayerChunkLoader#tick()` **shall** distribute both the region's generation admission budget (`genQueue`) and ticking-promotion budget (`tickingQueue`) across local players using `net.leaf.predict.WaterFillingAllocator#allocate(demands, weights, totalBudget)` via `RegionChunkPacer#allocateIntegerBudgets`:
  - Each player's urgency weight **shall** be computed via a zero-allocation forward ray probe (`1..Math.min(lastSendDistance, 12)` chunks along the player's horizontal velocity vector when speed `>= 0.15` blocks/tick, otherwise along their facing yaw vector consistent with `PlayerChunkPrioritySpi` / `goldleaf-ADR-020`), counting consecutive chunks already present in `sentChunks`.
  - Forward lookahead deficit `deficit = Math.max(0, Math.min(lastSendDistance, 8) - forwardLookahead)` maps to `weight = 1.0 + (deficit * deficit) * (movingFast ? 2.0 : 1.0)`, prioritizing fast flyers nearing an unloaded horizon ahead of players with full lookahead buffered.
  - The per-player paced generation cap **shall** compose with `ChunkLoadBackpressureSpi` (`AdaptiveChunkGenBackpressure` heap guard) via `Math.min(backpressureMaxGens, pacedGenCap)`.

### 4. Predictive Chunk-Task Drain (`BudgetPacer` + `EwmaEstimator` in `RegionizedTaskQueue`)

- `RegionizedTaskQueue.RegionTaskQueueData#drainTasks()` **shall** gate `chunkQueue` and `globalChunkTask` execution using the owning region's `BudgetPacer` (`EwmaEstimator` initialized to `500 µs`, safety multiplier `1.10`) against `computeChunkDrainBudgetNanos(nowNanos, staticMaxDrainNanos) = Math.min(staticMaxDrainNanos, Math.max(0L, targetMsptNanos - tickElapsedNanos))`.
- Each executed chunk task's measured duration **shall** be recorded into `regionChunkPacer.recordChunkTaskDuration(durationNanos)`.
- `drainTasks()` **shall** guarantee at least `1` chunk task executes per tick when chunk tasks are queued (forward-progress invariant, even when `remainingHeadroom == 0`) and **shall** re-arm `regionData.setHasTasks()` whenever chunk tasks remain so overflow drains in `TickRegions#runRegionTasks` inter-tick slack (`goldleaf-ADR-002`).
- When `this.regionData == null` (standalone unit harnesses) or `threading.region-chunk-pacer-enabled` is `false`, `drainTasks()` **shall** fall back cleanly to the static `threading.max-chunk-task-drain-ms` cutoff.

### 5. Configuration Surface (`config/goldleaf.yml`, Fail-Closed `S-004`)

All settings live under `threading` in `GoldLeafConfig.Threading` and **shall** fail closed to safe defaults with `WARN` logging on out-of-range values:

| Config Key | Default | Valid Range | Purpose |
|---|---:|---|---|
| `threading.region-chunk-pacer-enabled` | `true` | `boolean` | Master toggle for per-region `RegionChunkPacer` |
| `threading.region-pacer-target-mspt-ms` | `38.0` | `[15.0, 48.0]` | Per-region MSPT target for `AimdLimiter` and `BudgetPacer` headroom |
| `threading.region-pacer-min-scale` | `0.15` | `[0.05, 1.0]` | Floor on `AimdLimiter` scale to prevent starvation under heavy load |
| `threading.region-pacer-base-ticking-promotions` | `8` | `[1, 64]` | Base per-player `tickingQueue` promotions/tick when pacing is active |
| `threading.region-pacer-min-ticking-promotions` | `1` | `[1, 16]` | Guaranteed minimum `tickingQueue` promotions/tick per player with ready chunks |

### 6. Architecture Overview

```mermaid
graph LR
  TickStart[TickRegion Start] --> RP[TickRegionData RegionChunkPacer]
  RP -->|Headroom + EWMA| DQ[drainTasks BudgetPacer]
  DQ -->|Overflow| Slack[TickRegions Inter-Tick Slack]
  RP -->|aimdScale < 1.0| WF[WaterFillingAllocator]
  Prio[PlayerChunkPrioritySpi Lookahead] -->|Urgency Weights| WF
  WF -->|Gen Cap| GenQ[genQueue + Backpressure]
  WF -->|Ticking Cap| TickQ[tickingQueue Damper]
  SendQ[sendQueue Visuals Unthrottled] --> Net[Off-Tick Wire Send]
  TickEnd[TickRegion End MSPT] -->|Feedback| RP
```

### 7. Verification Gates (`Gate 1` & `Gate 10`)

- **`Gate 1` Unit Tests (`RegionChunkPacerTest`, `RegionizedChunkTaskDrainBudgetTest` in `GoldLeafTestSuite`):**
  - Healthy region (`< targetMsptMs`) keeps `aimdScale() == 1.0` and `isPacingActive() == false`.
  - Overloaded region (`> targetMsptMs`) cuts `aimdScale()` multiplicatively and recovers additively once MSPT drops below target.
  - `WaterFillingAllocator` allocates dominant budget to a fast-moving low-lookahead player while preserving `>= minTickingPromotions` for high-lookahead players.
  - `BudgetPacer` stops `drainTasks()` before crossing remaining tick headroom, executes `>= 1` task for forward progress, re-arms `setHasTasks()`, and falls back safely when `regionData == null`.
  - `copyForSplit()` and `mergeConservativeFrom()` preserve pacer state accurately across region splits and merges.
- **`Gate 10` Live A/B Benchmark:**
  - `120s` `VD=16` `8`-bot Generational ZGC Spark + `--mem-probe` run (`scripts/bench_goldleaf_bot_chunks.py --forks goldleaf-gpu,goldleaf-cpu --bots 8 --view-distance 16 --duration-s 120 --heap-gb 4 --gc zgc --soft-max-heap-gb 3 --spark-jar ~/Downloads/spark-1.10.186-build36-folia.jar --mem-probe`) comparing Spark `10s`/`1m` `med/p95/max` MSPT, forward lookahead, and wall `%` against the pre-pacer ZGC baseline (`goldleaf-gpu` Phase 1 `63.5 / 175.8 / 196.5 ms`; `goldleaf-cpu` `70.4 / 250.5 / 316.7 ms`).

## Alternatives Considered

| Alternative | Why Rejected |
|-------------|--------------|
| Central `ConcurrentHashMap<Long, RegionChunkPacer>` in `GoldLeafPredictPacer` keyed by region ID | Adds per-tick hash lookups, concurrent map contention, and explicit teardown hooks (`S-002` leak risk) when `TickRegions.TickRegionData` already provides single-threaded region ownership (`F-001`) and exact `split`/`mergeInto` hooks. |
| Shrinking GPU `WorldgenWaveCoalescer` batch size to `1–4` chunks | Destroys RTX 3090 SM saturation and multiplies PCIe/OpenCL dispatch overhead without fixing `tickingQueue` simultaneity on CPU-generated chunks. |
| Throttling `sendQueue` alongside `tickingQueue` | Introduces visual elytra walls even when chunks are already `FULL` and off-tick packet encoding (`goldleaf-ADR-031`) already keeps `sendChunk()` off the region tick thread. |
| Modifying `LevelTicks` / `NaturalSpawner` / `Mob.tick` rates directly | Violates `S-001` vanilla technical-survival parity; damping `tickingQueue` admission smooths first-tick bursts without altering vanilla mechanics once chunks are ticking. |

## Consequences

- **Positive:**
  - Smooths GPU and native-CPU first-tick simultaneity waves without reducing GPU VRAM wave efficiency or causing visual elytra walls (`sendQueue` remains unthrottled).
  - Isolates pacing strictly per Folia region (`F-001`), keeping quiet regions at `1.0` scale with zero throttling and zero extra allocations.
  - Prioritizes fast-flying players nearing an unloaded horizon over well-buffered players under multi-player region contention via `WaterFillingAllocator`.
  - Prevents `RegionizedTaskQueue#drainTasks()` from overshooting tick deadlines by predicting `ChunkFullTask` cost via `BudgetPacer` + `EwmaEstimator` and deferring overflow to inter-tick slack.
- **Negative / Trade-offs:**
  - Under extreme sustained `8`-bot `VD=16` fresh generation with `simulation-distance` matching `view-distance`, steady-state ticking of already-active chunks still establishes a vanilla simulation floor; pacing eliminates arrival spikes and bounds admission bursts, while operator `simulation-distance` tuning controls the steady-state active-chunk floor.
  - Adds `5` fail-closed configuration keys under `threading` in `GoldLeafConfig.Threading`.

## Amendment (2026-12-14) — RegionChunkPacer Ownership of Per-Region Fresh-Gen MSPT Gating (`Patch 0053`)

1. **Single Authoritative Per-Region MSPT Gate (`RegionChunkPacer` + `RegionizedPlayerChunkLoader`):** Moved fresh chunk-generation MSPT gating (`30.0 ms` soft ramp down to `0.02`, `42.0 ms` hard pause `0`, disk loads and visual `sendQueue` unthrottled) strictly onto the region-owned `RegionChunkPacer` (`#computeRegionGenMsptScale`, `#regionGenMsptScale`, `#isGenMsptGatingActive`, `#computeRegionGenBudget`), eliminating duplicate clamping and cross-region global-peak leakage from `AdaptiveChunkGenBackpressure` (`goldleaf-ADR-012` 2026-12-14 Amendment, `F-001`).
2. **Exact Zero-Leak Hard Pause & Tick-Path Separation:** `RegionizedPlayerChunkLoader#tick()` engages the `genQueue` water-filling path whenever `pacer.isPacingActive() || pacer.isGenMsptGatingActive()`, keeps `tickingQueue` pacing strictly behind `pacer.isPacingActive()` (so `tickingQueue` stays untouched until AIMD breaches `targetMsptMs`), and passes `genBudget.minPerPlayer()` (`0` during `[30, 42)` and `>= 42 ms` pauses) as the fallback in `genAllocations.getOrDefault(loader.idBoxed, genFallbackCap)` so overloaded regions pause cleanly at `0` fresh generations/tick rather than leaking `1`/tick.
3. **Split/Merge & Verification:** `RegionChunkPacer#copyForSplit()` and `#mergeConservativeFrom()` preserve `regionEwmaMsptMs` across region splits and merges. Verified by `RegionChunkPacerTest#perRegionGenMsptGatingIsolatesHotRegionAndHardPausesWithoutOneChunkLeak` and live `bamboo` `8 GiB` mixed-activity survival benchmarks.

## References

- `api/predict-api/src/main/java/net/leaf/predict/AimdLimiter.java`
- `api/predict-api/src/main/java/net/leaf/predict/BudgetPacer.java`
- `api/predict-api/src/main/java/net/leaf/predict/EwmaEstimator.java`
- `api/predict-api/src/main/java/net/leaf/predict/WaterFillingAllocator.java`
- `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/scheduler/RegionChunkPacer.java`
- `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/scheduler/GoldLeafPredictPacer.java`
- `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/config/GoldLeafConfig.java`
- `GoldLeaf/folia-server/src/minecraft/java/io/papermc/paper/threadedregions/TickRegions.java`
- `GoldLeaf/folia-server/src/minecraft/java/io/papermc/paper/threadedregions/RegionizedTaskQueue.java`
- `GoldLeaf/folia-server/src/minecraft/java/ca/spottedleaf/moonrise/patches/chunk_system/player/RegionizedPlayerChunkLoader.java`
- Related ADRs: [goldleaf-ADR-001](goldleaf-ADR-001-folia-26x-thin-spi-fork-and-world-engine-plan.md), [goldleaf-ADR-002](goldleaf-ADR-002-sub-tick-interrupt-scheduling-and-latency-tiered-routing.md), [goldleaf-ADR-012](goldleaf-ADR-012-per-player-chunk-gen-backpressure-and-decode-time-exploit-hardening.md), [goldleaf-ADR-020](goldleaf-ADR-020-velocity-and-direction-aware-player-chunk-prioritization.md), [goldleaf-ADR-026](goldleaf-ADR-026-worldgen-gpu-pipelining-priming-and-inline-continuation.md), [goldleaf-ADR-031](goldleaf-ADR-031-bidirectional-cpu-gpu-section-codec-and-unified-ram-disk-sinks.md)
