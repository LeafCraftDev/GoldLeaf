# goldleaf-ADR-006: Native Read-Only Region Phase Telemetry and Cumulative Chunk Activity Counter SPI

- **Status:** Accepted (Revised: Read-Only; `ChunkExecutionMask` Removed)
- **Date:** 2026-11-21 (Revised 2026-12-18)

## Context

### 1. The Plugin-Layer Profiling Tax on Stock Paper/Folia

Stock Paper and Folia expose no programmatic region tick-phase timings and no inline chunk mechanism activity counters. Folia's `0010-Region-profiler.patch` (`LProfilerRegistry`) provides manual `/profiler` region-level timers and counters with split/merge journal semantics, but it is operator-CLI-scoped rather than a Java SPI.

Because of this gap, external diagnostic plugins such as `LeafSleuth` (`leafsleuth-ADR-001`, `leafsleuth-ADR-007`) and spatial sharding bridges such as `LeafShard` (`LeafShardSleuthBridge`) must pay three compounding plugin-layer costs on stock Paper/Folia:

1. **Global Bukkit Event Allocation & `HandlerList` Dispatch:** Diagnostic collectors must attach listeners to hot-path events (`BlockRedstoneEvent`, `InventoryMoveItemEvent`, `BlockGrowEvent`, `BlockPistonExtendEvent`) across every loaded chunk, allocating and dispatching thousands of event objects per tick solely to count activity.
2. **Repeated World Scans:** Evaluating nearest-player proximity from plugin space forces repeated `world.getPlayers()` / `world.getLivingEntities()` sweeps.
3. **JVM Safepoint Stack Sampling:** Inferring hot subsystems from outside the tick loop via `tickThread.getStackTrace()` induces stop-the-world safepoint pauses on busy regions.

### 2. Read-Only Observational Boundary

An earlier revision of this ADR bundled a per-chunk `ChunkExecutionMask` bitmask gate (`SUPPRESS_REDSTONE`, `SUPPRESS_HOPPERS`, `SUPPRESS_PISTONS`, `DAMPEN_ENTITY_AI`, and `VIRTUALIZED_BLACKBOX`) into `ChunkTelemetryService`, along with destructive counter drains (`drainChunkActivity`) and region-wide timings labeled as per-chunk samples. That conflated two incompatible responsibilities:

- Telemetry is observational reporting (what a chunk or region executed and what it cost) to support attribution and diagnostics. A telemetry SPI shall not suppress or mutate simulation execution.
- Whole-chunk suppression masks blast unrelated contraptions across a `16x16` chunk rather than targeting a bounded mechanism, while GoldLeaf already maintains dedicated internal overload-mitigation mechanisms (`RegionChunkPacer`, `DynamicSimulationDistanceController`, `EntityOverflowGovernor`, `TicklessEntityScheduler`, `TrackerEntityStormGovernor`, `GoldLeafPredictPacer`).
- Destructive `drainChunkActivity` zeroed `ChunkActivityCounters` on read, causing one consumer to steal counts from independent consumers (`ChunkFarmPinEvaluator`, `WatchdogDiagnosticsRegistry`, and other plugins).

## Decision

GoldLeaf exposes a **read-only Layer 1 Telemetry SPI** (`goldleaf-ADR-001` compliant) with zero simulation mutation or suppression hooks:

### 1. Layer 1: Thin Folia Core Telemetry SPI (`folia-api` & `folia-server`, zero external dependencies)

1. **Region-Level Phase Telemetry (`ChunkTickTelemetry` / `RegionTickTelemetryListener` / `ChunkTelemetryService.PhaseListener`):**
   - Reports elapsed region-wide durations via `onRegionPhaseSample(long regionId, String worldName, int regionCenterChunkX, int regionCenterChunkZ, TickPhase phase, long durationNanos)` across the four measured region phases: `ENTITY`, `BLOCK_ENTITY`, `SCHEDULED_TICK`, and `RANDOM_TICK`.
   - `(regionCenterChunkX, regionCenterChunkZ)` identifies the region's center anchor chunk rather than a single-chunk timing attribution.
   - **Zero-Cost Idle Guard:** All `System.nanoTime()` calls, chunk lookups, and listener dispatches are guarded behind a single `volatile boolean telemetryActive` check (`false` when no listener is registered). When idle, the hot loop pays one predicted branch (`~0 ns` measurable delta) and zero object allocations.
   - **Fault Isolation (`S-004`):** Any listener throwing an uncaught exception is logged once at `WARNING` and automatically quarantined (unregistered) so a faulty plugin never stalls a region tick thread.
   - **Folia Split/Merge Semantics:** Region telemetry accumulators attach to `RegionizedWorldData` via `PaperRegionLocals.TELEMETRY_ACCUMULATOR` and reset cleanly on split, merge, and pool return (`S-002`, `S-005`).
2. **Lazily Allocated Monotonic `LevelChunk` Activity Counters (`ChunkActivityCounters`):**
   - Adds a nullable `@Nullable ChunkActivityCounters paper$activityCounters` sidecar field on `LevelChunk`, allocated lazily only when `telemetryActive` is true and a chunk records activity, and cleared on chunk unload (`S-002`).
   - Tracks cumulative primitive `long` counters (`redstoneUpdates`, `hopperTransfers`, `pistonMoves`, `blockGrowths`, `entityTicks`), incremented inline on the owning region thread with zero boxing and zero Bukkit event allocation.
   - Consumers read counters non-destructively via `ChunkTelemetryService#readChunkActivity(Chunk)` / `ChunkActivityCounters#snapshot()` and compute their own deltas independently without zeroing or stealing counts from `ChunkFarmPinEvaluator`, `WatchdogDiagnosticsRegistry`, or other plugins.
3. **No Execution Suppression on Telemetry:**
   - `ChunkExecutionMask`, `LevelChunk#paper$executionMask`, `paper$maskEpoch`, `paper$exemptionFlags`, `paper$recordBlockExemption`, and `PaperTelemetrySpi#isExecutionSuppressed` are removed completely. Telemetry hooks never alter vanilla redstone, hopper, piston, or entity execution.
4. **Region-Local Proximity View (`RegionProximityView`):**
   - Exposes a region-local read-only query backed by existing chunk/player tracking maps with zero synchronous chunk loads and zero cross-region world locks (`S-005`).

### 2. Companion Consumers (`LeafSleuth`, `LeafShard`, `:config-bit-api`)

1. **`LeafSleuth` Read-Only Native Telemetry with Stock Fallback:**
   - `GoldLeafTelemetryBridge` binds `ChunkTelemetryService` via direct `PhaseListener#onRegionPhaseSample` and reads cumulative `readChunkActivity(Chunk)` snapshots while computing per-chunk deltas locally inside the bridge.
   - On stock Paper/Folia, `LeafSleuth` retains its existing Bukkit-listener fallback without behavioral change.
2. **`LeafShard` Spatial Load Attribution:**
   - `LeafShardSleuthBridge` consumes `onRegionPhaseSample` region durations to feed `LeafShardRuntime#updateLiveMsptTelemetry`.

### 3. Minimal `goldleaf.yml` Configuration Surface

```yaml
diagnostics:
  log-hardware-envelope-on-startup: true
  chunk-telemetry-spi: true        # Exposes Layer 1 read-only telemetry SPI (idle cost ~0 ns)
  chunk-telemetry-max-listeners: 4 # Bounded listener cap to prevent runaway plugin fan-out
```

Disabling `diagnostics.chunk-telemetry-spi` prevents any plugin from activating `telemetryActive`.

### 4. Mandatory Verification & Non-Regression Gates

1. **Idle Overhead Gate:** Benchmark `diagnostics.chunk-telemetry-spi: true` with zero listeners attached and verify `< 0.5%` MSPT delta and `0 B/tick` extra allocation.
2. **Non-Destructive Multi-Consumer Gate:** Verify successive `ChunkActivityCounters#snapshot()` / `readChunkActivity(Chunk)` calls return identical cumulative values without zeroing counters, and verify `ChunkFarmPinEvaluator` and `WatchdogDiagnosticsRegistry` retain uninterrupted counter deltas.
3. **Region Split/Merge & Unload Hygiene (`S-002`, `S-004`, `S-005`):** Verify chunk unloads release `paper$activityCounters`, throwing listeners are quarantined on first fault, and unregistering the last listener returns `telemetryActive` to `false`.

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| **Keep `ChunkExecutionMask` whole-chunk suppression flags inside `ChunkTelemetryService`** | Violates read-only telemetry separation, applies chunk-wide blast radius to unrelated contraptions, and duplicates/conflicts with GoldLeaf's internal overload-mitigation mechanisms. |
| **Keep destructive `drainChunkActivity` counter resets** | Causes the first consumer that reads a chunk to zero counters needed by `ChunkFarmPinEvaluator`, `WatchdogDiagnosticsRegistry`, and concurrent telemetry plugins. |
| **Label region-wide phase durations as per-chunk samples (`onChunkPhaseSample`) and expose unemitted `REDSTONE`/`HOPPER` phases** | Misattributes an entire region's tick duration to its center chunk and advertises phases with zero server emitters. |
| **Rewrite Folia's `0010-Region-profiler.patch` (`LProfilerRegistry`)** | Expands rebase conflict surface against upstream Folia's operator `/profiler` patch. |

## Consequences

- **Positive:**
  - Telemetry is observational only and cannot interfere with vanilla redstone, hopper, piston, or entity simulation.
  - Multiple independent consumers (`ChunkFarmPinEvaluator`, `WatchdogDiagnosticsRegistry`, `LeafSleuth`, `LeafShard`, third-party profilers) read monotonic `long` counters without stealing counts or overflowing `int`.
  - Region-wide phase timings are honestly typed and named (`onRegionPhaseSample`) across the four actually measured phases.
  - Idle redstone, hopper, piston, and entity hot loops skip `getChunkIfLoaded(...)` altogether behind the single `isTelemetryActive()` volatile check.
- **Negative / Trade-offs:**
  - Plugins that need per-chunk timing attribution (not just per-chunk activity counts and region-wide phase timings) must wait for a dedicated future read-only attribution design tracked in `GLF-23`.
  - Consumers of `readChunkActivity(Chunk)` maintain their own previous-snapshot map to compute per-interval deltas.

## References

- Folia & GoldLeaf core files:
  - `GoldLeaf/folia-api/src/main/java/io/papermc/paper/telemetry/ChunkTelemetryService.java`
  - `GoldLeaf/folia-server/src/main/java/io/papermc/paper/spi/PaperTelemetrySpi.java`
  - `GoldLeaf/folia-server/src/main/java/io/papermc/paper/spi/ChunkActivityCounters.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/telemetry/ChunkTickTelemetry.java`
  - `GoldLeaf/folia-server/src/main/java/dev/leafcraft/goldleaf/config/GoldLeafConfig.java`
  - `GoldLeaf/docs/adr/goldleaf-ADR-001-folia-26x-thin-spi-fork-and-world-engine-plan.md`
- `LeafSleuth`, `LeafShard`, and `:config-bit-api` consumers:
  - `resource/LeafSleuth/docs/adr/leafsleuth-ADR-001-confounder-resistant-lag-attribution-and-clock-periodicity.md`
  - `resource/LeafSleuth/docs/adr/leafsleuth-ADR-007-tiered-stochastic-farm-discovery-and-lazy-blackbox-ingestion.md`
  - `resource/LeafSleuth/sleuth-paper/src/main/java/net/leaf/sleuth/paper/GoldLeafTelemetryBridge.java`
  - `resource/LeafShard/leafshard-paper/src/main/java/net/leaf/shard/paper/LeafShardSleuthBridge.java`
  - `api/config-bit-api/src/main/java/io/github/dailystruggle/rtp/common/bit/config/SleuthDiagnosticSnapshotSource.java`
