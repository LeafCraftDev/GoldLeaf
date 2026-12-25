# Plugin Compatibility, Safety Rules, Preflight Auditing, and CI

Back to router: **[`README.md`](./README.md)**.

GoldLeaf runs both Folia-native plugins and standard Paper/Spigot plugins under one multithreaded runtime ([`goldleaf-ADR-044`](../adr/goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md)). This guide covers how plugin authors stay on the fast Folia-native path, avoid `DEVIATION_*` preflight blocks, and validate JARs in CI.

---

## 1. Folia-Native vs. Paper Compatibility Intake

- **Folia-native plugins (`folia-supported: true` in `plugin.yml` or `paper-plugin.yml`):** Bypass GoldLeaf's bytecode intake layer completely and run directly on Folia region threads. Use Folia's `RegionScheduler`, `EntityScheduler`, `GlobalRegionScheduler`, and `AsyncScheduler` (plus GoldLeaf's optional `:folia-api` extensions).
- **Standard Paper / Spigot plugins (no `folia-supported: true`):** Load through GoldLeaf's `Engine-Managed Locality` router and disk-cached JDK 25 bytecode intake transformer (`.goldleaf/compat-cache/`). Standard Bukkit/Paper API calls are routed without global tick locks.
- **Direct internal / NMS / `Unsafe` access:** Plugins that mutate private chunk arrays, Netty fields, or mounted `region/*.mca` files fail preflight closed ([`S-004`](../DEFINITIONS.md#s-004)).

---

## 2. Core Safety Rules for GoldLeaf Plugins

1. **Zero blocking I/O on tick or region threads ([`S-005`](../DEFINITIONS.md#s-005)):** Execute all file, `api/anvil-api`, SQL, Redis, and HTTP work off-tick; marshal world/entity changes onto Folia region/entity schedulers or `PaperBulkBlockEditSpi`.
2. **Release resources on every exit path ([`S-002`](../DEFINITIONS.md#s-002)):**
   - Close `LcaRegionFileStorage`, `LcaLiveArchive`, `LcauArchiveEngine`, `LcpArchiveEngine`, `ComputeKernelHandle`, `PacedSession`, and `ShardStateService.RegistrationHandle` instances deterministically (`try-with-resources` or `onDisable()`).
   - Unregister `ChunkTelemetryService.PhaseListener` instances, `WorldHistoryService` claim hooks (`unregisterClaimHook`), `RegionFormatRegistry` extensions, and bulk-owned handles (`ComputeService#closeAllForOwner`, `ShardStateService#unregisterAllForOwner`) in `onDisable()`.
3. **Fail closed on errors (`S-004`):** Log or propagate `IOException`, `CorruptRegionEntryException`, `SecurityException`, and failed `CompletableFuture` completions rather than swallowing exceptions or silently returning partial state.
4. **Never bypass region ownership or claim hooks (`S-003`):** Pass a real `ClaimVerifier` to `PaperBulkBlockEditSpi` and register protection plugins via `WorldHistoryService#registerClaimHook`.

---

## 3. Avoiding `DEVIATION_*` Preflight Blocks

GoldLeaf's bytecode preflight scanner (`BytecodeFoliaPreflightProvider`) inspects plugin JARs without classloading them and flags internal boundary crossings. Target the public `:folia-api` or `api/anvil-api` surface instead:

| Preflight Code | Triggered By | Recommended Developer Surface |
| :--- | :--- | :--- |
| `DEVIATION_SPARSE_LCA_RESIDENCY` | Mutating raw `LevelChunkSection` / `PalettedContainer` or lighting arrays directly | `PaperBulkBlockEditSpi` ([`IO_AND_SCHEDULING.md`](./IO_AND_SCHEDULING.md)) or public Bukkit block APIs |
| `SPARSE_LCA_EAGER_MATERIALIZATION` | Direct `LevelChunk#getSections()` or `ChunkAccess#getSections()` calls that eagerly hydrate sparse `LcaNativeChunk` sections (warning) | `PaperChunkDataReadSpi` for off-tick chunk reads, or proxy-tier translation (`Geyser-Velocity` on Quicksilver) |
| `DEVIATION_LCA_DISK_FORMAT` | Opening mounted `region/*.mca` for writes or reflecting into NMS `RegionFileStorage` | `PaperChunkDataReadSpi` (reads), `PaperBulkBlockEditSpi` (writes), or `api/anvil-api` for offline paths ([`REGION_FILES_AND_ANVIL_API.md`](./REGION_FILES_AND_ANVIL_API.md)) |
| `DEVIATION_LCA_READ_ONLY_MCA` | Opening mounted `region/*.mca` read-only on `.lca` worlds (warning) | `PaperChunkDataReadSpi` for non-hydrating off-tick chunk/region NBT reads |
| `DEVIATION_ZERO_ALLOC_CONNECTION` | Reflecting into private Netty connection or chunk-packet fields | Standard Netty channel handlers (e.g., Folia-native `PacketEvents`, `ViaVersion`, `ViaBackwards`; `SharedBroadcastPacketEncoder` automatically bypasses shared broadcast buffers for pipelines containing `via*`, `geyser*`, `floodgate*`, or `packetevents*` handlers) |
| `DEVIATION_REGIONIZER_INTERNALS` | Reflecting into private chunk-holder or region-loader internals | `World#isChunkLoaded`, `World#getChunkAtAsync`, or `PaperChunkDataReadSpi` |
| `DEVIATION_NATIVE_WORLDGEN_PIPELINE` | Reflecting into private `NoiseChunk` / `ChunkStatus` internals | Standard Bukkit `ChunkGenerator` or datapack worldgen |
| `DEVIATION_ENTITY_AI_BITMASK` | Reflecting into private mob `Brain` / `GoalSelector` fields (auto-bypassed warning) | Public Paper Mob Goals API |

For operator-side triage and end-user compatibility tables, see [`../COMPATIBILITY.md`](../COMPATIBILITY.md). For third-party plugin CWE vulnerability rules, security preflight coverage, and runtime guard behavior, see [`../PLUGIN_SECURITY_CATALOG.md`](../PLUGIN_SECURITY_CATALOG.md).

---

## 4. Offline Bytecode Preflight & CI Integration

Run GoldLeaf's offline auditor against your build output in CI without starting a server or generating worlds (`OfflinePluginAuditCli`):

```bash
# Single-server compatibility verification (exits non-zero on WARN or HAZARD; add --security for CWE/backdoor checks)
java -jar goldleaf-26.3-<build>.jar --audit-plugins ./build/libs --fail-on-warn

# Multi-node GoldLeaf + Quicksilver cluster readiness audit (adds SHARD_* verdict)
java -jar goldleaf-26.3-<build>.jar --audit-plugins ./build/libs --sharded --fail-on-warn --json ./audit-report.json
```

Verdict taxonomy:
- **Single-node:** `NATIVE_FOLIA` (`SAFE`), `COMPAT_AUTO_BRIDGED` (`SAFE`), `COMPAT_INTAKE_REWRITTEN` (`WARN`), `COMPAT_ESCALATED_WARN` (`WARN`), `COMPAT_REJECTED_UNSAFE` (`HAZARD`).
- **Sharded (`--sharded`):** `SHARD_READY`, `SHARD_WARN_LOCAL_HEAP` (local JVM state may diverge across node transfers; see `ShardStateService` in [`TELEMETRY_COMPUTE_AND_SHARDING.md`](./TELEMETRY_COMPUTE_AND_SHARDING.md)), `SHARD_UNSUPPORTED_LOCAL_CLOSURE`.

---

## 5. Staging JVM Flags for Portability Testing

Paper compatibility routing has no `config/goldleaf.yml` toggles. Two JVM flags enforce strict developer checks on staging servers:

- **`-Dgoldleaf.locality.strict=true`**: Disables GoldLeaf's cross-region Paper compatibility router and restores stock-Folia `TickThread` exceptions so you can verify upstream Folia portability before release.
- **`-Dgoldleaf.compat.strict=true`**: Rejects `COMPAT_ESCALATED_WARN` plugins on startup (matching `--audit-plugins --fail-on-warn`).
