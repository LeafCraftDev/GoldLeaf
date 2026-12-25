# goldleaf-ADR-060: Region-Safe Vanilla Commands, Command Blocks, and Datapack Continuations (`GLF-11`)

- **Status:** Accepted (Implemented)
- **Date:** 2026-12-19

## Context

Upstream Folia (`0001-Region-Threading-Base.patch`) disables a large surface of vanilla Minecraft commands and execution engines because vanilla assumes a single main server thread owns every loaded chunk, entity, block entity, scoreboard, and timer queue:

1. **Tier 1.5 SMP data-plane gaps** left behind after Tier 1 (`0062-GoldLeaf-GLF-11-Tier-1-region-safe-SMP-commands-and-.patch`): `ServerScoreboard#trackedObjectives` and `dirty` used unsynchronized `HashSet`/`boolean`, `PlayerList` skipped `updateEntireScoreboard` on login and disabled recipe/advancement sync on reload, `ServerLevel` skipped `getScoreboard().entityRemoved(entity)`, `TimeCommand` threw `UnsupportedOperationException`, and `CommandStorage` mutated an unsynchronized `HashMap<String, Container>` and shared mutable `CompoundTag` references across regions.
2. **Tier 2 builder, technical, and tick-rate commands** disabled in `Commands.java`: `/clone`, `/data`, `/item`, `/loot`, `/compute`, `/spreadplayers`, `/tick`, `/dialog`, `/waypoint`, and `/debug`. Running these commands naively across independent Folia regions violates [`F-001`](../DEFINITIONS.md#f-001), [`F-002`](../DEFINITIONS.md#f-002), and [`S-005`](../DEFINITIONS.md#s-005) (off-region chunk/entity reads and mutations, synchronous `getBlockState` chunk loads during `/spreadplayers`, and single-thread `ServerTickRateManager` step/sprint counters).
3. **Tier 3 command blocks and datapacks** disabled in `0001-Region-Threading-Base.patch`: `BaseCommandBlock#performCommand` (early return), `CommandBlock#executeChain` (cross-seam chain termination), `CommandBlockEntity` / `MinecartCommandBlock` / `ServerGamePacketListenerImpl#handleSetCommandMinecart`, `MinecraftServer#getFunctions().tick()`, `LevelData#scheduledEvents` (`TimerQueue`), `MinecraftServer#reloadResources` (`managedBlock` on tick thread), `EntitySelector` cross-region AABB lookup, and `/function`, `/datapack`, `/schedule`, `/trigger`, `/return`, `/reload`.

Vanilla SMPs, technical worlds, adventure maps, and Vanilla Tweaks datapacks (Multiplayer Sleep, Armor Statues, Coordinates HUD, Graves, Wandering Trades, Fast Leaf Decay) depend on these primitives executing deterministically across players and contraptions distributed across independent Folia regions without introducing cross-region locks or tick-thread blocking I/O.

## Decision

GoldLeaf restores the Tier 1.5, Tier 2, and Tier 3 vanilla command, command-block, and datapack execution surface behind a clean [`Layer 1 SPI`](../DEFINITIONS.md#layer-1-spi) seam (`PaperCommandContinuationSpi`) and a lock-free [`Layer 2 Engine`](../DEFINITIONS.md#layer-2-engine) (`dev.leafcraft.goldleaf.commands.*`), extending [`goldleaf-ADR-044`](goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md) ([`Engine-Managed Locality`](../DEFINITIONS.md#engine-managed-locality) and `CausalTicketOrderingQueue`):

1. **Layer 1 SPI Boundary (`PaperCommandContinuationSpi`):**
   - Exposes upstream-candidate records (`RegionKey`, `TickRateSnapshot`, `WaypointSnapshot`, `ContinuationResult`) and static facade methods with zero `dev.leafcraft.goldleaf.*` imports (`REQ-GL-ARCH-002`).
   - Locks safety ceilings: `MAX_CROSS_REGION_HOPS = 64`, `CONTINUATION_HOLDBACK_MS = 250L`, `CONTINUATION_DRAIN_BUDGET_NANOS = 500_000L`, `MAX_CONCURRENT_SPREAD_PROBES = 16`, `MAX_SPREAD_PROBES = 256`, `MAX_TRACE_LINES = 250_000`, and `DEFAULT_NANOS_PER_TICK = 50_000_000L`.
2. **Tier 1.5 Concurrent State Planes:**
   - `ServerScoreboard` uses concurrent `trackedObjectives`, `volatile boolean dirty`, restores login `updateEntireScoreboard` in `PlayerList`, and restores `entityRemoved(entity)` cleanup in `ServerLevel`.
   - `CommandStorage` uses `ConcurrentHashMap` for namespaces and per-namespace tag maps with defensive `CompoundTag#copy()` on reads and writes so cross-region `/data` and datapack macros never share mutable NBT instances.
   - `TimeCommand` serves queries inline on the Global Region Thread and routes mutations and off-region queries asynchronously via `RegionizedServer.getInstance().addTask(...)` while honoring `CommandSourceStack#callback()`.
3. **Tier 2 Lock-Free Multi-Region Commands (`0067`):**
   - **2-Phase Read-Then-Write (`/data`, `/item`, `/loot`, `/compute`):** Source NBT, item stacks, or loot tables are extracted on the source's owning region thread; mutations execute on the target's owning region thread (`CrossRegionCommandRouter#executeReadThenWrite`). Off-region `/data block` lookups defer block-entity access until scheduled onto the block's owning region.
   - **3-Stage `/clone` Pipeline:** Same-region clones execute inline without region hops or extra allocations. Cross-region and cross-dimension clones snapshot source regions on their owning threads, optionally clear source regions for `MOVE`, and apply to destination regions while enforcing `RegionShardFence`.
   - **Bounded Async `/spreadplayers`:** Pure-math repulsion runs off world state; safety probes load chunks asynchronously via `moonrise$loadChunksAsync` bounded by `MAX_CONCURRENT_SPREAD_PROBES = 16` and `MAX_SPREAD_PROBES = 256` (`SpreadProbeSession`), then dispatch `teleportAsync`.
   - **Lock-Free Multi-Region `/tick`:** `RegionSafeTickRateController` publishes an immutable volatile `TickRateSnapshot` from the Global Region Thread. Each `TickRegionScheduler.RegionScheduleHandle` reads `currentNanosPerTick()` and latches `goldleaf$runsSimThisTick` once per region tick using region-local `(lastStepEpoch, remainingStepTicks)` and `(lastSprintEpoch, remainingSprintTicks)` state, cleared on region retirement (`S-002`). `/tick query` aggregates live `RegionizedServer.getGlobalTickData()` percentiles.
   - **Waypoints & Dialogs:** `ServerWaypointManager` uses concurrent maps with immutable `WaypointSnapshot` records and dispatches player connection updates to each player's owning region. `DialogCommand` dispatches `openDialog` and `ClientboundClearDialogPacket` to each target player's owning region.
4. **Tier 3 Command Blocks, Continuations & Datapack Execution (`0068`):**
   - **Suspension-Aware `ExecutionContext` & `BuildContexts`:** Same-region commands execute inline with zero continuation overhead. When `execute as|at|positioned` crosses onto entities or positions owned by another region, `BuildContexts` suspends the parent `ExecutionContext`, steps deterministically across owning regions (`RegionalSelectorCoordinator` grouping consecutive same-region runs), enforces `MAX_CROSS_REGION_HOPS = 64` fail-closed (`S-004`), and resumes remaining frames on the origin affinity with exact return values.
   - **Region-Safe `EntitySelector`:** When a selector AABB is outside or straddles the calling region, `EntitySelector` reads from `ServerLevel#moonrise$getEntityLookup()` rather than calling `Level#getEntities`, preventing off-region chunk reads (`F-001`, `S-005`).
   - **Command Blocks & Cross-Seam Chains:** `BaseCommandBlock#performCommand` executes on the owning region and wires continuation completion back to `successCount`, `lastOutput`, and `markConditionMet()`. `CommandBlock#executeChain` hands off across region seams via `RegionizedServer.getInstance().taskQueue.queueTickTaskQueue(...)` carrying `prevSuccessCount` so conditional chains preserve vanilla semantics across chunk/region boundaries. `ServerGamePacketListenerImpl#handleSetCommandMinecart` verifies owning-region execution before mutating `MinecartCommandBlock`.
   - **Idle-Bypass `#minecraft:tick` & `TimerQueue`:** `ServerFunctionManager` stores `ticking`, `postReload`, and `library` in `volatile` fields, returns in a single null/empty check when no `#minecraft:tick` functions are loaded (`~0 ns` on non-datapack worlds), and coalesces overlapping multi-tick continuations per root function via `tryAcquireTickFunctionRoot`/`releaseTickFunctionRoot`. `TimerQueue` synchronizes heap mutation and pops due events before invoking callbacks (preventing re-entrant deadlocks) with a `volatile boolean goldleaf$empty` fast path ticked from `RegionizedServer#globalTick`.
   - **Off-Tick `/reload` & `/datapack`:** `MinecraftServer#reloadResources` loads packs asynchronously on `Util.ioPool()`, swaps registries and function libraries atomically on the Global Region Thread (eliminating `managedBlock`), and dispatches recipe/advancement sync packets to each player's owning region (`PlayerList#reloadResources`).
   - **Bounded `/debug`:** `/debug function` captures trace lines in memory capped at `MAX_TRACE_LINES = 250_000` and flushes them off-tick on daemon `goldleaf-cmd-trace-io` via `PaperCommandContinuationSpi#flushDebugTraceAsync`. `/debug start|stop` records non-throwing wall-clock and global tick telemetry. (`/perf` remains superseded by `/jfr` and region-aware `/spark`; `/test` GameTest remains outside runtime scope.)

## Invariants & Requirements

| Req ID | Invariant (`shall` / `shall not`) | Locked Default / Bound | Verification Test(s) |
|---|---|---|---|
| `REQ-GL-COMPAT-009` | Tier 1.5/2 commands (`/data`, `/item`, `/loot`, `/compute`, `/clone`, `/spreadplayers`, `/waypoint`, `/dialog`, `/time`) and `CommandStorage`/`ServerScoreboard` shall isolate cross-region reads/writes via owning-region routing and defensive NBT copies with zero cross-region locks or tick-thread sync chunk loads (`S-005`, `F-001`). | `MAX_CONCURRENT_SPREAD_PROBES = 16`, `MAX_SPREAD_PROBES = 256` | `RegionalSelectorAndRouterTest`, `Glf11CommandAndStorageParityTest` |
| `REQ-GL-COMPAT-010` | Multi-region `/tick` (`rate`, `freeze`, `unfreeze`, `step`, `sprint`, `query`) shall coordinate via volatile `TickRateSnapshot` and per-region epoch counters latched once per region tick, releasing retired region entries on teardown (`S-002`, `S-005`). | `DEFAULT_NANOS_PER_TICK = 50_000_000L`, rate `[1.0, 10000.0]` | `RegionSafeTickRateControllerTest` |
| `REQ-GL-COMPAT-011` | Cross-region `execute`/selector continuations shall preserve deterministic ordering, suspend and resume `ExecutionContext` without tick-thread blocking, bound per-tick drains, and fail closed on hop overflow or holdback timeout (`S-004`, `S-005`, `F-001..F-003`). | `MAX_CROSS_REGION_HOPS = 64`, `CONTINUATION_HOLDBACK_MS = 250L`, `CONTINUATION_DRAIN_BUDGET_NANOS = 500_000L` | `RegionSafeExecutionCoordinatorTest`, `RegionalSelectorAndRouterTest` |
| `REQ-GL-COMPAT-012` | Command blocks, cross-seam command-block chains, `#minecraft:tick` datapacks, `TimerQueue` `/schedule`, `/datapack`, `/reload`, and `/debug` shall preserve owning-region execution, `~0 ns` empty-datapack fast paths, per-root `#minecraft:tick` coalescing, and off-tick pack/trace I/O (`S-002`, `S-004`, `S-005`). | `MAX_TRACE_LINES = 250_000`, `0` tick-thread `managedBlock` calls | `RegionSafeExecutionCoordinatorTest`, `Glf11CommandAndStorageParityTest` |

## Alternatives Considered

| Alternative | Why Rejected |
|---|---|
| Global stop-the-world barrier around every `/function`, `/clone`, or command-block tick | Collapses Folia multi-region parallelism under Vanilla Tweaks `#minecraft:tick` packs and violates `F-002`/`S-005`. |
| Synchronous cross-region `CompletableFuture#join()` inside `BuildContexts` or `DataCommands` | Blocks region tick threads and risks A->B / B->A region deadlock (`S-005`, `COMPAT-07`). |
| Leaving `/clone`, `/data`, `/tick`, command blocks, and datapacks permanently disabled like upstream Folia | Prevents vanilla SMPs, technical worlds, and standard Vanilla Tweaks datapacks from running on GoldLeaf (`GLF-11`). |

## Consequences

- **Positive:** Restores vanilla command, command-block chain, and datapack execution across independent Folia regions while maintaining lock-free dispatch, off-tick I/O, and `~0 ns` idle cost when no datapacks are installed.
- **Negative / Trade-offs:** Cross-region `execute as @a` chains spanning `R` regions settle across `O(R)` region hops (sub-millisecond on idle regions, or next-tick under saturation) rather than synchronously within a single tick frame; chains exceeding `64` cross-region hops fail closed to prevent ping-pong loops.

## References

- [`goldleaf-ADR-044`](goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md): Lock-Free Paper Plugin Compatibility & Engine-Managed Locality (`COMPAT-01..10`)
- [`goldleaf-ADR-002`](goldleaf-ADR-002-sub-tick-interrupt-scheduling-and-latency-tiered-routing.md): Sub-Tick Interrupt Scheduling and Latency-Tiered Read/Dispatch Routing
- [`docs/ROADMAP.md`](../ROADMAP.md): Post-GA Track C (`GLF-11`)
- `folia-server/src/main/java/io/papermc/paper/spi/PaperCommandContinuationSpi.java`
- `folia-server/src/main/java/dev/leafcraft/goldleaf/commands/RegionSafeExecutionCoordinator.java`
- `folia-server/src/main/java/dev/leafcraft/goldleaf/commands/RegionSafeTickRateController.java`
- `folia-server/src/main/java/dev/leafcraft/goldleaf/commands/RegionalSelectorCoordinator.java`
- `folia-server/src/main/java/dev/leafcraft/goldleaf/commands/CrossRegionCommandRouter.java`
- `folia-server/minecraft-patches/features/0062-GoldLeaf-GLF-11-Tier-1-region-safe-SMP-commands-and-.patch`
- `folia-server/minecraft-patches/features/0067-GoldLeaf-GLF-11-Tier-2-region-safe-builder-technical-.patch`
- `folia-server/minecraft-patches/features/0068-GoldLeaf-GLF-11-Tier-3-region-safe-command-blocks-and.patch`
