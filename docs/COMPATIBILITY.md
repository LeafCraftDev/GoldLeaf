# Plugin Compatibility

GoldLeaf loads both **Folia** and standard **Paper / Spigot** plugins under one runtime. Compatibility routing is active by default and has no `config/goldleaf.yml` keys.

- **Folia plugins (`folia-supported: true`):** Bypass bytecode intake and execute directly on Folia region threads.
- **Standard Paper and Spigot plugins:** Load through GoldLeaf's `Engine-Managed Locality` router and cached JDK 25 bytecode intake layer ([`goldleaf-ADR-044`](adr/goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md)). Tested production stacks (`49` live-verified plugins across `6` multi-region gauntlet profiles, including `EssentialsX`, `WorldGuard`, `CoreProtect`, `WorldEdit`, `Vault`, `LuckPerms`, `GrimAC`, `PlaceholderAPI`, `CraftEngine`, `QuickShop-Hikari`, `Plan`, `AuthMe`, `SkinsRestorer`, `BetterModel`, `LibsDisguises`, `Chunky`, `GriefPrevention`, `TAB`, `Multiverse-Core`, and `DecentHolograms`) run concurrently across region threads without global tick locks (see [`COMPATIBILITY_MATRIX.md`](COMPATIBILITY_MATRIX.md) for the full version-pinned matrix).
- **Plugins bypassing public Bukkit/Paper APIs:** Plugins that mutate private Minecraft internals via `sun.misc.Unsafe`, NMS/Netty reflection, or direct `region/*.mca` disk reads fail preflight at load time with a `DEVIATION_*` diagnostic.

---

## Offline Plugin Audit

Scan a `plugins/` directory offline without booting the server or writing world files. Compatibility checks run by default; pass `--security` to include static CWE and backdoor rules (see [`PLUGIN_SECURITY_CATALOG.md`](PLUGIN_SECURITY_CATALOG.md)):

```bash
java -jar goldleaf-26.3-<build>.jar --audit-plugins ./plugins
```

Each scanned plugin receives one of five classifications:

| Result | Meaning |
| :--- | :--- |
| `NATIVE_FOLIA` (`SAFE`) | Declares `folia-supported: true`; bypasses intake transformation. |
| `COMPAT_AUTO_BRIDGED` (`SAFE`) | Standard Bukkit/Paper plugin bridged by `Engine-Managed Locality` without bytecode rewrites. |
| `COMPAT_INTAKE_REWRITTEN` (`WARN`) | Standard Paper plugin rewritten at load time and cached in `.goldleaf/compat-cache/`. Verify on staging. |
| `COMPAT_ESCALATED_WARN` (`WARN`) | Uses multi-region or reflection patterns that require staging verification before production deployment. |
| `COMPAT_REJECTED_UNSAFE` (`HAZARD`) | Rejected at startup (corrupt JAR, `Unsafe`/JNI access, or private internal access). Match the emitted `DEVIATION_*` code below. |

For full CLI flags (`--json`, `--markdown`, `--fail-on-warn`, `--sharded`), see [`OPERATORS_GUIDE.md`](OPERATORS_GUIDE.md#2-offline-plugin-audit-runbook---audit-plugins).

---

## Incompatible Plugins and Supported Alternatives

Plugins that bypass Bukkit/Paper APIs to mutate chunk memory, Netty connection fields, or `.mca` files directly fail preflight. Supported alternatives use public APIs or GoldLeaf SPIs:

| Plugin / Category | Blocked Boundary | Supported Alternative |
| :--- | :--- | :--- |
| **FAWE** | Edits raw chunk memory arrays via `Unsafe` and reads/writes `.mca` files directly | Standard **WorldEdit** (GoldLeaf accelerates bulk block edits via `PaperBulkBlockEditSpi` while preserving claim checks and lighting) |
| **ProtocolLib** *(NMS-reflecting builds)* | Older builds mutate private network fields via reflection or `ByteBuddy` (`ProtocolLib 5.5.0-SNAPSHOT` dev-builds boot and serve `FastLogin` and `InteractiveChat` in live testing, while raw chunk-packet consumers such as `Orebfuscator 5.6.2` hit null byte arrays on sparse `.lca` buffers; `ProtocolLib2PacketEvents 1.0.6` hits upstream `ByteBuddy` JDK 25 errors under live client traffic) | **PacketEvents** (Folia build, uses standard Netty handlers; see [`COMPATIBILITY_MATRIX.md`](COMPATIBILITY_MATRIX.md#protocollib-vs-packetevents-empirical-verification)) |
| **squaremap** (`1.3.13.6`) | Reflects into private chunk-holder/region-loader internals (`DEVIATION_REGIONIZER_INTERNALS`) and reads/writes `region/*.mca` directly (`DEVIATION_LCA_DISK_FORMAT`) | **LeafMap**, **Pl3xMap**, or **BlueMap 5** with `bluemap-lca-addon` (or `storage.format: mca`) |
| **Iris** & NMS worldgen hooks | Reflects into private Minecraft noise/generator internals | Bukkit `ChunkGenerator` plugins or **datapack worldgen** (accelerated on CPU/GPU) |
| **Direct `.mca` disk writers & NMS storage hooks** *(region trimmers, `FAWE //anvil`)* | Writes `region/*.mca` directly or reflects into `RegionFileStorage`, which conflicts with `.lca` worlds (plugin-private `.mca` sidecars outside Minecraft `region/` directories, such as `CraftEngine 26.11`, remain allowed) | `PaperChunkDataReadSpi`, **LeafMap**, **`api/anvil-api`** `.lca` adapters, Bukkit async chunk APIs, `--goldleaf-migrate`, or `storage.format: mca` when a legacy disk tool is required |
| **Read-only `.mca` disk readers** *(Chunky status scan, BlueMap, Pl3xMap)* | Reads `region/*.mca` off disk on `.lca` worlds | Allowed with `DEVIATION_LCA_READ_ONLY_MCA` warning (unmodified Chunky falls back to `World#isChunkGenerated`). For live world reads on `.lca` and `.mca` worlds without custom file parsers, call `PaperChunkDataReadSpi` directly (example below). For BlueMap 5, drop the release-attached `bluemap-lca-addon-26.3-<build>.jar` (`bluemap-lca-addon/`) into `plugins/BlueMap/packs/`. Set `storage.format: mca` when a legacy `.mca`-only disk tool is required. |
| **Standalone `Geyser-Spigot` + `Floodgate-Spigot`** | Calls `LevelChunk#getSections()` directly (`SPARSE_LCA_EAGER_MATERIALIZATION`), mutates Netty pipelines inside the server JVM, and bridges region reads with blocking futures | Deploy **`Geyser-Velocity` + `Floodgate-Velocity`** on **Quicksilver** in front of GoldLeaf backends (see Cross-Play and Multi-Version Support below) |

---

## Cross-Play and Multi-Version Support

GoldLeaf and Quicksilver support Bedrock cross-play (`Geyser` + `Floodgate`) and multi-version Java clients (`ViaVersion` + `ViaBackwards`) without reimplementing Bedrock protocol translation inside GoldLeaf.

### Recommended Topology: Proxy-Tier Translation on Quicksilver

Install `Geyser-Velocity`, `Floodgate-Velocity`, `ViaVersion`, and `ViaBackwards` on Quicksilver in front of GoldLeaf `26.3` backends, with zero protocol-translation plugins installed on GoldLeaf:

- **Backend isolation:** GoldLeaf shards remain on native `26.3` direct-wire chunk buffers, sparse `LcaNativeChunk` residency, and `ConnectionPacketRing`.
- **Per-client wire gating (`QuicksilverCrossPlayDetector`):** Quicksilver inspects each connection's Netty pipeline for active ViaVersion translation (`Via` connection state) and Floodgate/Geyser `LocalChannel` sessions (`floodgate-player` channel attribute). Only native `26.3` pass-through clients enter the raw `quicksilver:chunk_ref` and `quicksilver:entity_fanout` fast-paths; translated clients stay on standard Velocity packet pipelines.
- **Protocol-scoped chunk dedup (`QuicksilverChunkFanOutStore`):** `ChunkContentKey` includes the client's negotiated protocol version so mixed-version clients never cross-contaminate cached chunk payloads.
- **Direct-play shard transfer guard:** `ConnectedPlayer#connectSeamless` restricts in-Play shard handoffs (skipping the Configuration state round-trip) to native, non-translated clients whose protocol matches the backend; ViaVersion-translated and protocol-mismatched clients fall back to standard Velocity server transfers.
- **Shard metadata propagation:** `QuicksilverProxyTagCodec` v3 and `GoldLeafProxyTagCodec` v3 forward the client's negotiated protocol version and Bedrock/translated flags to `GoldLeafShardEngine` and `GoldLeafKinematicTelemetryService`.
- **Floodgate username prefix:** GoldLeaf's `StringUtil.isReasonablePlayerName` allows `[a-zA-Z0-9_.]`, so Floodgate's default `.` prefix passes username validation without disabling validation checks.

### Standalone `ViaVersion` and `ViaBackwards` on GoldLeaf

Running `ViaVersion` and `ViaBackwards` directly on a single-node GoldLeaf `26.3` server is supported. `SharedBroadcastPacketEncoder` and `QuicksilverChunkRefSender` inspect each connection's Netty pipeline for `via*`, `geyser*`, `floodgate*`, and `packetevents*` handlers; connections carrying per-player interceptors bypass shared pre-encoded broadcast buffers and direct `quicksilver:chunk_ref` shortcuts so ViaVersion translates packets per client while native `26.3` connections stay on the shared broadcast path.

### Standalone `Geyser-Spigot` Caveats

Deploying `Geyser-Spigot` directly on GoldLeaf is not recommended for production. Its `WorldAdapter` reads `LevelChunk#getSections()` directly, which triggers `--audit-plugins` warning `SPARSE_LCA_EAGER_MATERIALIZATION` because it eagerly hydrates sparse `LcaNativeChunk` sections into JVM heap. It also translates Bedrock traffic inside the server JVM and uses `CompletableFuture#join()` bridges across region threads. Use `Geyser-Velocity` + `Floodgate-Velocity` on Quicksilver instead.

---

## Public Data-Access APIs (Replacing Direct `.mca` Readers)

Plugins that previously opened `region/*.mca` files or mutated chunk section arrays for live world data do not need custom `.lca` parsers or format-specific addons. GoldLeaf exposes null-safe public `:folia-api` services that work across both `.lca` and `.mca` worlds while falling back on stock Paper and Folia:

```java
// 1. Off-tick chunk/region NBT read without waking regions or opening region files
if (io.papermc.paper.spi.PaperChunkDataReadSpi.isRegistered()) {
    io.papermc.paper.spi.PaperChunkDataReadSpi.readRegionNbtAsync("world", regionX, regionZ)
        .thenAccept(snapshot -> { /* decode uncompressed Mojang chunk NBT off-tick */ });
}

// 2. Region-partitioned, claim-checked bulk block edits (works on loaded and cold .lca chunks)
if (io.papermc.paper.spi.PaperBulkBlockEditSpi.isRegistered()) {
    io.papermc.paper.spi.PaperBulkBlockEditSpi.submitCuboidFill(request, claimVerifier);
}
```

Full API contracts and offline `api/anvil-api` usage live in [`docs/plugins/README.md`](plugins/README.md) and [`docs/plugins/IO_AND_SCHEDULING.md`](plugins/IO_AND_SCHEDULING.md).

---

## Issue Triage

- **GoldLeaf compatibility issue:** Open a GoldLeaf issue when a plugin using public Bukkit, Paper, or Folia APIs hits a missing method, exception, or behavioral discrepancy. General API gaps are fixed in the engine layer.
- **Plugin-side or fork-specific issue:** Report to the plugin author (or switch to a supported alternative above) when a plugin fails due to `Unsafe`/NMS reflection, direct `.mca` disk reads, or APIs exclusive to another fork (Purpur, LeafMC, CanvasMC). GoldLeaf does not add per-plugin workarounds or emulate other forks' proprietary APIs.

Include the following in a GoldLeaf compatibility report:
1. GoldLeaf build, Java version (`25`), and plugin version.
2. Output of `java -jar goldleaf-26.3-<build>.jar --audit-plugins ./plugins`.
3. Stack trace or `DEVIATION_*` code from the console log.

---

## Reference: Console Error Codes and JVM Flags

### `DEVIATION_*` Codes

When `--audit-plugins` or startup logs emit a `DEVIATION_*` code, it identifies the internal boundary crossed by the plugin:

| Code | Action | Cause | Supported Alternative |
| :--- | :--- | :--- | :--- |
| `DEVIATION_SPARSE_LCA_RESIDENCY` | Blocked | Directly mutates raw chunk section arrays or lighting arrays instead of public block APIs. | Use standard **WorldEdit** backed by `PaperBulkBlockEditSpi`. |
| `SPARSE_LCA_EAGER_MATERIALIZATION` | Warning | Direct `LevelChunk#getSections()` or `ChunkAccess#getSections()` call eagerly hydrates sparse `LcaNativeChunk` sections into JVM heap. | Use `PaperChunkDataReadSpi` for off-tick reads or move protocol translators (`Geyser-Velocity`) to Quicksilver. |
| `DEVIATION_LCA_DISK_FORMAT` | Blocked *(allowed when `storage.format: mca`)* | Opens `region/*.mca` for writes or accesses NMS `RegionFileStorage` internals directly. | Use `PaperChunkDataReadSpi`, **LeafMap**, **`api/anvil-api`** `.lca` adapters, async chunk APIs, `--goldleaf-migrate`, or `storage.format: mca`. |
| `DEVIATION_LCA_READ_ONLY_MCA` | Warning | Opens `region/*.mca` read-only on an `.lca` world. | Unmodified Chunky falls back to `World#isChunkGenerated`. For map renderers on `.lca` worlds, use **LeafMap**, the BlueMap `.lca` `RegionType` addon (`PaperChunkDataReadSpi`), `api/anvil-api` `.lca` adapters, or `storage.format: mca`. |
| `DEVIATION_ZERO_ALLOC_CONNECTION` | Blocked | Modifies private network connection or chunk-packet fields via reflection / `ByteBuddy`. | Use Folia-native **PacketEvents**. |
| `DEVIATION_REGIONIZER_INTERNALS` | Blocked | Reflects into private chunk-holder or region-loader classes assuming all visible chunks are loaded in JVM memory. | Use public `World#isChunkLoaded` / `getChunkAtAsync` APIs. |
| `DEVIATION_NATIVE_WORLDGEN_PIPELINE` | Blocked | Reflects into private worldgen classes (`NoiseChunk`, `ChunkStatus`, etc.). | Use a pure Bukkit `ChunkGenerator` or **datapack worldgen**. |
| `DEVIATION_ENTITY_AI_BITMASK` | Warning *(auto-bypassed)* | Reflects into private mob `Brain` / `GoalSelector` fields. | GoldLeaf disables the affected AI fast-path automatically; prefer Folia-native releases or GoldLeaf's `/bot` SPI where available. |

### Developer and CI JVM Flags

Paper plugin compatibility has no `config/goldleaf.yml` toggles. Two JVM flags control strict auditing in development and CI:

- **`-Dgoldleaf.locality.strict=true`**: Disables GoldLeaf's cross-region compatibility routing and restores stock-Folia `TickThread` exceptions so plugin authors can verify upstream Folia portability.
- **`-Dgoldleaf.compat.strict=true`**: Rejects `COMPAT_ESCALATED_WARN` plugins on startup (matching `--audit-plugins --fail-on-warn`).

### Multi-Server Sharding (`--sharded`)

When distributing one world across multiple servers with `Quicksilver`, each server runs an isolated JVM heap; GoldLeaf does not replicate arbitrary plugin maps across machines. Running `--audit-plugins --sharded` adds a cluster classification to each plugin:

- **`SHARD_READY`**: Stateless, backed by an external database (SQL/Redis), or uses GoldLeaf's shard-state hook.
- **`SHARD_WARN_LOCAL_HEAP`**: Runs on a single GoldLeaf server, but stores mutable state in local JVM memory that can diverge when players transfer between nodes.
- **`SHARD_UNSUPPORTED_LOCAL_CLOSURE`**: Uses cross-region callbacks or multi-entity mutations that cannot cross server boundaries; rejected when targeting a remote node.

---

## Native World History & Audit Integration (`WorldHistoryService`)

Scanning, protection, anti-grief, and restoration plugins (including CoreProtect-style tools and claim plugins) can use GoldLeaf's native 4D snapshot and causal action audit layer (`goldleaf-ADR-054`, `goldleaf-ADR-055`) through `io.papermc.paper.history.WorldHistoryService` instead of maintaining a separate SQLite/MySQL block-logging database or forcing `InventoryMoveItemEvent` on hopper ticks.

### Discovering the Service

`WorldHistoryService` is part of `:folia-api` (`io.papermc.paper.history.WorldHistoryService`) and is registered at server bootstrap via both `WorldHistoryService.get()` and `Bukkit.getServicesManager().load(WorldHistoryService.class)`:

```java
WorldHistoryService history = WorldHistoryService.get();
if (history != null && history.isActionsEnabled()) {
    // Log custom plugin block or container mutations directly into the per-region primitive ring
    long causeId = history.allocateRootCauseId();
    history.recordBlockPlace("world", player.getUniqueId(), player.getName(), x, y, z, "minecraft:air", "minecraft:stone", causeId);

    // Run non-blocking off-tick queries (never blocks Folia region tick threads, S-005)
    history.inspectBlockAsync("world", x, y, z, Long.MIN_VALUE, Long.MAX_VALUE)
        .thenAccept(records -> { /* inspect ActionRecord entries */ });

    // Execute conflict-aware selective player rollback, causal undo, or 4D snapshot rewind
    history.rollbackCauseAsync("world", causeId, "preserve-newer", "quarantine-diff", adminUuid, adminName)
        .thenAccept(outcome -> {
            if (outcome.isSuccess() && outcome.undoId() != null) {
                // Reversible via history.undoAsync(outcome.undoId(), adminUuid, adminName)
            }
        });
}
```

### Key Capabilities for Scanning & Restoration Plugins

| Need | Native GoldLeaf Surface | Behavior |
| :--- | :--- | :--- |
| **Server-captured actions** | `history.actions.enabled: true` in `config/goldleaf.yml` | Captures player block breaks/places, fluid buckets, fire ignition/burn, piston bursts, causal explosion chains, player container clicks (`AbstractContainerMenu`), hopper and double-chest transfers (with `hopper.disable-move-event: true`), sign edits, chat, commands, and `PaperBulkBlockEditSpi` bulk edits automatically (internal restores do not self-log). |
| **Claim protection (`S-003`)** | `registerClaimHook(hookId, hook)` / `unregisterClaimHook(hookId)` | Protection plugins register per-block claim callbacks enforced on live `rewind`, `rollback`, and `undo` operations unless an operator holds `goldleaf.history.override`. |
| **Custom plugin mutations** | `recordBlockPlace`, `recordBlockBreak`, `recordContainerTransaction`, `allocateRootCauseId` | Appends 24-byte packed records into the owning region's primitive ring without tick-thread heap allocation or SQL writes. |
| **Off-tick scanning & lookups** | `inspectBlockAsync`, `lookupRadiusAsync`, `lookupActorAsync`, `listSnapshotsAsync` | Drains pending rings and queries Zone Maps and `.lcax` sidecars on GoldLeaf's bounded off-tick worker pool (`CompletableFuture`). |
| **Selective rollback & PITR rewind** | `rollbackPlayerAsync`, `rollbackCauseAsync`, `rewindBoxAsync`, `undoAsync`, `createCheckpointAsync` | Enforces `preserve-newer` conflict detection and container anti-dupe policies, and executes writes through `GoldLeafBulkBlockEditService` (including cold `.lca` edits on unloaded chunks). |

### Opt-In `CoreProtectAPI` v10 Compatibility View

Plugins already written around `CoreProtectAPI` Java call patterns can consume `history.coreProtectCompat()` when `history.actions.enabled: true` (in `config/goldleaf.yml`) and `actions.coreprotect-api-compat: true` (in `config/goldleaf-history.yml`):

```java
WorldHistoryService history = WorldHistoryService.get();
if (history != null && history.isCoreProtectCompatEnabled()) {
    WorldHistoryService.CoreProtectCompatView cp = history.coreProtectCompat();
    // cp.apiVersion() == 10, cp.testApi() == true
    cp.logPlacement("Alice", "world", x, y, z, "minecraft:air", "minecraft:oak_planks");
    cp.hasPlacedAsync("Alice", "world", x, y, z, Long.MIN_VALUE, Long.MAX_VALUE)
        .thenAccept(placed -> { /* handle result */ });
    cp.blockLookupAsync("world", x, y, z, Long.MIN_VALUE, Long.MAX_VALUE)
        .thenAccept(rows -> { /* [tick, actor, x, y, z, newState, oldState, action, worldId, causeId] */ });
}
```

**Scope boundary:** `CoreProtectCompatView` covers Java API logging (`logPlacement`, `logRemoval`, `logContainerTransaction`), point and radius lookups (`blockLookupAsync`, `performLookupAsync`), and existence checks (`hasPlacedAsync`, `hasRemovedAsync`) backed by `LCAU-1.0` without SQLite or MySQL. Direct JDBC queries against legacy `co_*` SQL tables and bundled `net.coreprotect.*` classes are not included in the server JAR; unmodified third-party plugins calling `net.coreprotect.CoreProtect` directly require an external bridge plugin delegating to `WorldHistoryService#coreProtectCompat()`.

---

## Technical Details

For the engineering specification behind plugin intake, region routing, and safety invariants, see [`goldleaf-ADR-044`](adr/goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md). For the third-party plugin vulnerability catalog, CWE static-analysis coverage, and security enforcement status, see [`PLUGIN_SECURITY_CATALOG.md`](PLUGIN_SECURITY_CATALOG.md). For plugin author APIs (`PaperChunkDataReadSpi`, `PaperBulkBlockEditSpi`, `AsyncReadRouter`, `api/anvil-api`, `WorldHistoryService`, `ChunkTelemetryService`, `ComputeService`, and `ShardStateService`), see [`docs/plugins/`](plugins/README.md). For CLI runbooks and `config/goldleaf.yml`, see [`OPERATORS_GUIDE.md`](OPERATORS_GUIDE.md).
