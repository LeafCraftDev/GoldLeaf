# Plugin Compatibility

GoldLeaf loads both **Folia** and standard **Paper / Spigot** plugins under one runtime. Compatibility routing is active by default and has no `config/goldleaf.yml` keys.

- **Folia plugins (`folia-supported: true`):** Bypass bytecode intake and execute directly on Folia region threads.
- **Standard Paper and Spigot plugins:** Load through GoldLeaf's `Engine-Managed Locality` router and cached JDK 25 bytecode intake layer ([`goldleaf-ADR-044`](adr/goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md)). Tested production stacks (`EssentialsX`, `WorldGuard`, `CoreProtect`, `WorldEdit`, `Vault`, `LuckPerms`, `GrimAC`, `PlaceholderAPI`) run concurrently across region threads without global tick locks.
- **Plugins bypassing public Bukkit/Paper APIs:** Plugins that mutate private Minecraft internals via `sun.misc.Unsafe`, NMS/Netty reflection, or direct `region/*.mca` disk reads fail preflight at load time with a `DEVIATION_*` diagnostic.

---

## Offline Plugin Audit

Scan a `plugins/` directory offline without booting the server or writing world files:

```bash
java -jar goldleaf-26.3-paperclip.jar --audit-plugins ./plugins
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
| **ProtocolLib** *(NMS-reflecting builds)* | Modifies private network connection fields via reflection / `ByteBuddy` | **PacketEvents** (Folia build, uses standard Netty handlers) |
| **Iris** & NMS worldgen hooks | Reflects into private Minecraft noise/generator internals | Bukkit `ChunkGenerator` plugins or **datapack worldgen** (accelerated on CPU/GPU) |
| **Direct `.mca` disk tools** *(disk-mode map renderers, region trimmers)* | Reads `region/*.mca` directly off disk, which fails on `.lca` worlds | Bukkit async chunk APIs, **`api/anvil-api`**, `--goldleaf-migrate`, or `storage.format: mca` when a legacy disk tool is required |

---

## Issue Triage

- **GoldLeaf compatibility issue:** Open a GoldLeaf issue when a plugin using public Bukkit, Paper, or Folia APIs hits a missing method, exception, or behavioral discrepancy. General API gaps are fixed in the engine layer.
- **Plugin-side or fork-specific issue:** Report to the plugin author (or switch to a supported alternative above) when a plugin fails due to `Unsafe`/NMS reflection, direct `.mca` disk reads, or APIs exclusive to another fork (Purpur, LeafMC, CanvasMC). GoldLeaf does not add per-plugin workarounds or emulate other forks' proprietary APIs.

Include the following in a GoldLeaf compatibility report:
1. GoldLeaf build, Java version (`25`), and plugin version.
2. Output of `java -jar goldleaf-26.3-paperclip.jar --audit-plugins ./plugins`.
3. Stack trace or `DEVIATION_*` code from the console log.

---

## Reference: Console Error Codes and JVM Flags

### `DEVIATION_*` Codes

When `--audit-plugins` or startup logs emit a `DEVIATION_*` code, it identifies the internal boundary crossed by the plugin:

| Code | Action | Cause | Supported Alternative |
| :--- | :--- | :--- | :--- |
| `DEVIATION_SPARSE_LCA_RESIDENCY` | Blocked | Directly mutates raw chunk section arrays or lighting arrays instead of public block APIs. | Use standard **WorldEdit** backed by `PaperBulkBlockEditSpi`. |
| `DEVIATION_LCA_DISK_FORMAT` | Blocked | Opens `region/*.mca` files directly on disk. | Use async chunk APIs, **`api/anvil-api`**, `--goldleaf-migrate`, or `storage.format: mca`. |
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

## Technical Details

For the engineering specification behind plugin intake, region routing, and safety invariants, see [`goldleaf-ADR-044`](adr/goldleaf-ADR-044-lock-free-paper-plugin-compatibility-engine.md). For CLI runbooks and `config/goldleaf.yml`, see [`OPERATORS_GUIDE.md`](OPERATORS_GUIDE.md).
