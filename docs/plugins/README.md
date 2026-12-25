# GoldLeaf Plugin Developer Documentation

Plugin, addon, and offline-tool developer documentation router for GoldLeaf (`MC 26.3+`, Java 25) and standalone `api/anvil-api` (Java 17+).

Preexisting plugin supplements and companion adapters referenced across these guides (such as `bluemap-lca-addon`, `CoreProtectCompatView`, and `LeafTreeGen`) serve strictly as concrete integration examples of each contract rather than suggestions.

---

## Topic Router

Load only the document that matches your task:

| What You Are Building | Read This Guide | Key APIs & Surfaces |
| :--- | :--- | :--- |
| Non-hydrating chunk/region readers, map renderers, sub-tick schedulers, or bulk block editors | **[`IO_AND_SCHEDULING.md`](./IO_AND_SCHEDULING.md)** | `PaperChunkDataReadSpi`, `AsyncReadRouter`, `RegionScheduler` mid-tick hooks, `EntityScheduler` / `GlobalRegionScheduler` `executeImmediate`, `PaperBulkBlockEditSpi` |
| Offline region-file readers/writers, in-place block patchers, `.lca` <-> `.mca` transcoders, terrain probes, or custom region formats | **[`REGION_FILES_AND_ANVIL_API.md`](./REGION_FILES_AND_ANVIL_API.md)** | `RegionFormatRegistry`, `RegionFileReaderProvider` (`ServiceLoader`), `RegionFormatDetector`, `RegionFileResolver`, `RegionFileReader`, `AnvilPrefilter`, `LcaRegionReader`, `LcaRegionWriter`, `LcaRegionFileStorage` |
| Block loggers, anti-grief/forensic tools, claim-aware rollbacks, 4D world snapshots, or standalone compact audit storage | **[`HISTORY_AND_BLOCK_LOGGING.md`](./HISTORY_AND_BLOCK_LOGGING.md)** | `WorldHistoryService`, `CoreProtectCompatView`, `LCAU-1.0` + `LCAX-1.0` (`LcauArchiveEngine`), `LCP-ICD-1.0` (`LcpArchiveEngine`), `--goldleaf-history` (`LcaHistoryCli`) |
| Read-only region/chunk telemetry, GPU/CPU compute kernels, or multi-node cluster plugins | **[`TELEMETRY_COMPUTE_AND_SHARDING.md`](./TELEMETRY_COMPUTE_AND_SHARDING.md)** | `ChunkTelemetryService`, `ComputeService` (`BuiltInKernels`, OpenCL C99 `KernelDescriptor`, `PacedSession`), `ShardStateService`, `ShardStateContributor` |
| Folia-native or Paper-compatible plugins, `DEVIATION_*` avoidance, CI bytecode preflight, and strict-locality testing | **[`COMPATIBILITY_AND_CI.md`](./COMPATIBILITY_AND_CI.md)** | `folia-supported: true`, `Engine-Managed Locality`, `--audit-plugins`, `--sharded`, `-Dgoldleaf.locality.strict=true`, `-Dgoldleaf.compat.strict=true` |

---

## Gradle Dependencies

Plugins targeting GoldLeaf's public server APIs compile against `:folia-api` without depending on `:folia-server` or NMS internals:

```kotlin
dependencies {
    compileOnly("dev.folia:folia-api:<goldleaf-version>")

    // Optional: standalone MIT-licensed region-file & history archive library (Java 17, zero Bukkit/NMS imports;
    // Java package namespace `io.github.dailystruggle.anvil.*` preserved for binary compatibility across releases).
    // Bundled on GoldLeaf's server classpath; add as a dependency for standalone or cross-server tools.
    compileOnly("io.github.leafcraftdev:anvil-api:1.0.9")
}
```

Plugins needing live chunk NBT reads, bulk block writes, or action history on mounted servers should prefer the null-safe `:folia-api` services below (`PaperChunkDataReadSpi`, `PaperBulkBlockEditSpi`, `WorldHistoryService`) over writing custom `.mca`/`.lca` file readers; a single plugin JAR runs across GoldLeaf, stock Folia, and stock Paper when guarded by `isRegistered()` or `!= null`.

Declare `folia-supported: true` in `plugin.yml` or `paper-plugin.yml` so GoldLeaf runs the plugin directly on region threads with zero load-time bytecode intake rewriting ([`goldleaf-ADR-044`](../adr/goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md)).

---

## Static Service Discovery (`null`-Safe on Stock Paper/Folia)

GoldLeaf binds its public `:folia-api` services onto static holder methods during `PaperConfigurations` startup (before `PluginManager` or Bukkit `ServicesManager` exists). Check `isRegistered()` or `!= null` so a single plugin JAR runs on GoldLeaf, stock Folia, and stock Paper:

| `:folia-api` Service / SPI | Discovery Method | Behavior When Absent |
| :--- | :--- | :--- |
| `io.papermc.paper.spi.PaperChunkDataReadSpi` | `PaperChunkDataReadSpi.isRegistered()` / static methods | Built-in no-op provider returns empty `Optional` / empty snapshot |
| `io.papermc.paper.spi.PaperBulkBlockEditSpi` | `PaperBulkBlockEditSpi.isRegistered()` / `get()` | `get()` returns `null`; static submit methods return failed `CompletableFuture` (`UnsupportedOperationException`) |
| `io.papermc.paper.threadedregions.scheduler.AsyncReadRouter` | `AsyncReadRouter.get()` | Always non-null; defaults to `DefaultAsyncReadRouter.INSTANCE` |
| `io.papermc.paper.history.WorldHistoryService` | `WorldHistoryService.get()` | Returns `null` (when present, check `isActionsEnabled()` / `isSnapshotsEnabled()`) |
| `io.papermc.paper.telemetry.ChunkTelemetryService` | `ChunkTelemetryService.get()` | Returns `null` (when present, check `isTelemetrySpiEnabled()`) |
| `io.papermc.paper.compute.ComputeService` | `ComputeService.get()` | Returns `null` (when present, check `isEnabled()` / `isGpuAvailable()`) |
| `io.papermc.paper.sharding.ShardStateService` | `ShardStateService.get()` | Returns `null` (when present, check `isShardingActive()`) |

---

## Related Documentation

- **[`../COMPATIBILITY.md`](../COMPATIBILITY.md):** Operator-facing plugin compatibility matrix, `--audit-plugins` classifications, and `DEVIATION_*` triage codes.
- **[`../OPERATORS_GUIDE.md`](../OPERATORS_GUIDE.md):** `config/goldleaf.yml` and `config/goldleaf-history.yml` keys, `--goldleaf-migrate`, and offline audit runbooks.
- **[`../DEFINITIONS.md`](../DEFINITIONS.md):** Canonical definitions for safety rules ([`S-002`](../DEFINITIONS.md#s-002), [`S-004`](../DEFINITIONS.md#s-004), [`S-005`](../DEFINITIONS.md#s-005)), diagnostic registries, and architecture terms.
- **[`../adr/README.md`](../adr/README.md):** Architecture Decision Records (`goldleaf-ADR-001`..`055`).
- **[`../testing/README.md`](../testing/README.md):** Verification methodology, automated suites, and third-party self-verification commands.
