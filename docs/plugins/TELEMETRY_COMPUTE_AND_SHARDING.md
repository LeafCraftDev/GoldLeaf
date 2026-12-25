# Telemetry, GPU/CPU Compute Offload, and Multi-Node Sharding APIs

Back to router: **[`README.md`](./README.md)**.

GoldLeaf exposes three specialized `:folia-api` services for plugins that profile chunk hot spots, offload numeric workloads to GPU/CPU compute pools, or carry player and server state across multi-node `GoldLeaf + Quicksilver` clusters.

---

## 1. Read-Only Region Phase & Chunk Activity Telemetry (`ChunkTelemetryService`)

`io.papermc.paper.telemetry.ChunkTelemetryService` ([`goldleaf-ADR-006`](../adr/goldleaf-ADR-006-native-chunk-telemetry-and-execution-mask-spi.md)) reports region-wide tick phase durations and non-destructive cumulative per-chunk activity counters. This service is strictly observational and cannot mutate or suppress simulation execution. When no phase listeners are registered, runtime cost is a single volatile read per tick (`~0 ns`, `0 B/tick`).

### Measured Region Tick Phases (`TickPhase`)

| `TickPhase` | Scope Measured |
| :--- | :--- |
| `ENTITY` | Elapsed time across the ticking region's entity loop |
| `BLOCK_ENTITY` | Elapsed time across the ticking region's block-entity loop |
| `SCHEDULED_TICK` | Elapsed time across the ticking region's scheduled block and fluid ticks |
| `RANDOM_TICK` | Elapsed time across the ticking region's chunk-source and random block ticks |

### Public Methods

- `isTelemetrySpiEnabled()` / `isTelemetryActive()`
- `registerPhaseListener(PhaseListener)` / `unregisterPhaseListener(PhaseListener)`: receives `onRegionPhaseSample(long regionId, String worldName, int regionCenterChunkX, int regionCenterChunkZ, TickPhase phase, long durationNanos)`. `durationNanos` covers the entire ticking region for `phase`, and `(regionCenterChunkX, regionCenterChunkZ)` identifies the region's center anchor chunk rather than a single-chunk timing attribution.
- `readChunkActivity(Chunk)` -> `@Nullable ActivitySnapshot(redstoneUpdates, hopperTransfers, pistonMoves, blockGrowths, entityTicks)` (with `total()` helper; returns `null` when no activity has been recorded since chunk load). Counters are monotonic `long` totals and are never reset by readers; independent consumers track their own deltas between successive calls.

```java
ChunkTelemetryService telemetry = ChunkTelemetryService.get();
if (telemetry != null && telemetry.isTelemetrySpiEnabled()) {
    ChunkTelemetryService.PhaseListener listener =
        (regionId, world, centerX, centerZ, phase, nanos) ->
            recordRegionPhaseSample(regionId, world, centerX, centerZ, phase, nanos);
    telemetry.registerPhaseListener(listener);

    // Non-destructive cumulative per-chunk counters (compute your own delta per consumer):
    ChunkTelemetryService.ActivitySnapshot snap = telemetry.readChunkActivity(chunk);
    if (snap != null) {
        recordChunkCumulativeCounters(chunk, snap);
    }
}
```

Unregister phase listeners on plugin disable ([`S-002`](../DEFINITIONS.md#s-002)). Any listener that throws an uncaught exception is logged once at `WARNING` and automatically quarantined so a faulty plugin never stalls a region tick thread ([`S-004`](../DEFINITIONS.md#s-004)).

---

## 2. Off-Tick GPU/CPU Compute Offload (`ComputeService`)

`io.papermc.paper.compute.ComputeService` ([`goldleaf-ADR-004`](../adr/goldleaf-ADR-004-worldgen-patching-boundary-and-gpu-offload-spi.md), [`goldleaf-ADR-017`](../adr/goldleaf-ADR-017-typed-ast-ir-opencl-worldgen-pipeline-and-throughput-envelope.md), [`goldleaf-ADR-027`](../adr/goldleaf-ADR-027-steady-state-gpu-cpu-workload-arbiter-and-non-worldgen-offload.md)) executes bounded numeric batch kernels off-tick ([`S-005`](../DEFINITIONS.md#s-005)) on non-PoCL OpenCL GPU devices with mandatory CPU fallback (`ExecutionBackend.OPENCL_GPU` vs. `ExecutionBackend.CPU_FALLBACK`), strict VRAM quotas (`S-002`), and optional `1..20 Hz` latest-frame-wins pacing.

### Opening Built-In vs. Custom Kernels

- **Built-in audited kernels:** `openBuiltInKernel(String ownerId, String builtInKernelId)` (inspect available IDs via `builtInKernelIds()`, including `BuiltInKernels.MASS_EXPLOSION_RAYCAST = "paper:mass_explosion_raycast"`).
- **Admin-allowlisted custom OpenCL C99 kernels:** `registerCustomKernel(KernelDescriptor)` fails closed with `SecurityException` ([`S-004`](../DEFINITIONS.md#s-004)) unless `compute.allow-custom-opencl` is enabled and `descriptor.ownerId()` is listed in `compute.custom-kernel-allowlist`. Custom kernels must supply a mandatory `CpuKernelExecutor` fallback and match the packed ABI:

```c
__kernel void <kernelName>(
    __global const uchar* in_buf,
    __global uchar* state_buf,
    __global uchar* out_buf,
    __constant const int* params,
    const int param_count,
    const int global_items
)
```

### One-Shot Dispatch and Latest-Frame-Wins `PacedSession`

```java
ComputeService compute = ComputeService.get();
if (compute != null && compute.isEnabled()) {
    ComputeService.ComputeKernelHandle handle = compute.openBuiltInKernel(
        "my-plugin",
        ComputeService.BuiltInKernels.MASS_EXPLOSION_RAYCAST
    );

    // 1. One-shot off-tick batch dispatch
    ComputeService.DispatchRequest req = new ComputeService.DispatchRequest(
        inputBuf, inputBytes,
        outputBuf, outputBytes,
        new int[] { param0, param1 },
        globalWorkItems,
        /* localWorkItems = */ 0,
        /* clearOutputBeforeDispatch = */ true
    );
    handle.dispatchAsync(req).thenAccept(res -> {
        // res.backend(), res.computeNanos(), res.readbackNanos(), res.outputBytes(), res.frameSequence()
    });

    // 2. Bounded 2-slot mailbox paced at 1..20 Hz (drops stale unstarted frames instead of queuing)
    ComputeService.PacedSession session = handle.startPacedSession(10, result -> {
        // Runs off-tick when each completed frame finishes
    });
    session.submitLatest(req);
}
```

On plugin disable, close every `PacedSession` and `ComputeKernelHandle`, or call `compute.closeAllForOwner("my-plugin")` to release native `cl_mem`/`cl_kernel`/`cl_program` resources and VRAM reservations (`S-002`).

---

## 3. Multi-Node Cluster State (`ShardStateService` and `ShardStateContributor`)

`io.papermc.paper.sharding.ShardStateService` and `ShardStateContributor` ([`goldleaf-ADR-034`](../adr/goldleaf-ADR-034-disaggregated-sharded-storage-and-player-state-handoff.md)) allow plugins to carry per-player state, runtime companion entities, and shared server registries across `GoldLeaf + Quicksilver` shard transfers (`LSHD` frames `0x15` and `0x1B`).

When sharding is disabled in `config/goldleaf.yml`, `isShardingActive()` returns `false`, `localShardId()` returns `"local"`, contributor registration still succeeds, and `publishSharedState` updates the local store with zero network I/O.

### A. Per-Player Handoff & Companion Entities (`ShardStateContributor`)

Implement `ShardStateContributor` (`contributorId()`, `ownerId()`, `capturePlayerState(PlayerStateContext)`, `applyPlayerState(PlayerStateContext, StateContribution)`) and register via `service.registerContributor(contributor)`.

Callbacks run on the player's owning Folia region thread immediately before emitting the `0x15` handoff packet and after spawning on the destination shard. **Never perform synchronous disk, SQL, or network I/O inside these callbacks (`S-005`).** Choose the matching `PayloadFormat`:

| `PayloadFormat` | Intended Use | Size Limit |
| :--- | :--- | :--- |
| `CACHE_FENCE_TOKEN` | Compact monotonic epoch/invalidation token for plugins backed by shared SQL/Redis | `<= 64 KiB` (`MAX_CONTRIBUTION_PAYLOAD_BYTES`) |
| `FIELD_DELTA` | Field-level diff for per-UUID flat-file stores (YAML/JSON/NBT) | `<= 64 KiB` |
| `BINARY_SNAPSHOT` | Opaque binary snapshot for in-memory plugin state | `<= 64 KiB` |
| `COMPANION_ENTITIES` | Up to `16` `CompanionEntityRecord` entries (`VEHICLE`, `MOUNT`, `PET`, `LEASHED`, `CUSTOM`; each NBT payload `<= 16 KiB`) | `<= 16` companions |

```java
ShardStateService sharding = ShardStateService.get();
if (sharding != null) {
    ShardStateService.RegistrationHandle handle = sharding.registerContributor(new ShardStateContributor() {
        @Override public String contributorId() { return "myplugin:player-cache-fence"; }
        @Override public String ownerId() { return "my-plugin"; }

        @Override
        public StateContribution capturePlayerState(PlayerStateContext ctx) {
            byte[] fenceBytes = encodeMonotonicVersion(ctx.playerId());
            return StateContribution.ofPayload(PayloadFormat.CACHE_FENCE_TOKEN, 1L, fenceBytes);
        }

        @Override
        public void applyPlayerState(PlayerStateContext ctx, StateContribution contribution) {
            applyCacheFence(ctx.playerId(), contribution.payload());
        }
    });
    // Close handle or call sharding.unregisterAllForOwner("my-plugin") in onDisable()
}
```

### B. Replicated Shared Server State (`SharedStateEntry`)

For global plugin registries (teams, bossbars, claim caches, network flags) up to `32 KiB` per entry (`MAX_SHARED_STATE_PAYLOAD_BYTES`), use the built-in last-writer-wins `(version, timestampMs, originShardId)` store:

```java
ShardStateService sharding = ShardStateService.get();
if (sharding != null) {
    sharding.subscribeSharedState("my-plugin", "claims:regions", entry -> {
        // Never block (S-005); marshal world/entity changes onto a Folia region/global scheduler
        updateLocalClaimCache(entry.key(), entry.payload(), entry.version());
    });

    sharding.publishSharedState(
        "claims:regions",
        "spawn-safezone",
        ShardStateContributor.PayloadFormat.BINARY_SNAPSHOT,
        nextVersion,
        encodedClaimBytes
    );
}
```

Release all contributors and subscriptions during `onDisable()` via `RegistrationHandle#close()` or `sharding.unregisterAllForOwner("my-plugin")` (`S-002`).
